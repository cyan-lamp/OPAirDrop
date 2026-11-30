# 接收吞吐：诊断与改造方案

2026-11-30 实测与结论。**现状：iPhone → Android 约 0.5 MB/s，同一台 iPhone → PC（nekodrop）
20~35 MB/s。** 本文记录已经排除的、已经确认的，以及下一步要改的确切位置。

## 已经排除的（都有真机数据）

| 假设 | 实验 | 结果 |
|---|---|---|
| 发送队列太浅 | `SO_SNDBUF` 64 KiB 与 512 KiB 各跑一趟 | 3.01 vs 3.22 MB/s，波动内，**无影响** |
| 落盘没缓冲 | 临时文件包 4 MiB `BufWriter` | 0.503 → 0.503 MB/s，**无影响** |
| 写盘走 FUSE 太慢 | `receive.directory` 指到 ext4 的 App 私有目录 | 0.70 MB/s，与 `/sdcard` 一致，**排除** |
| ACK 副本太多拖慢 | 纯 TCP ACK 只发 1 份 | **7.8 MiB 处 abort**，副本是保命的，已撤回 |
| 聚合没开 | 读 `passthru_awdl_*` 与 `opairshare_agg_stats` | 已开：`addba=Y ba_window=256 amsdu=2`，4.52 MSDU/聚合 |
| 时隙不够 | 传输中读 `peer_map` | 15/16 个槽在 149，94% 空口 |

## 已经确认的

`ss -tin` 抓接收连接（`app_limited` 是决定性字段）：

```
ESTAB … :8770   bbr wscale:6,8 rtt:122.141/60.012 rto:384 mss:1386 cwnd:12
  bytes_received:1159705  rcv_rtt:1245.74  rcv_space:310464  app_limited
```

- **`app_limited` 置位**：内核在等应用来读
- **`rcv_rtt` 最长 1245 ms**：数据在接收队列里躺了一秒多才被读走
- **`cwnd:12`**：发送端停在初始拥塞窗口，从没进过慢启动增长
- 失败都停在 **6.9 / 7.1 / 7.8 MiB**，正好是接收队列的容量

结论：**读的节奏**。写盘、CPU、ACK 数量、时隙都不是瓶颈。接收是**一条线程串行**
「读 socket → 解压 → cpio → 写盘」，任何一环停顿都会让 socket 停止被抽，窗口随之关上，
发送端被憋住。

## 为什么不能直接拆线程

`crates/ffi/src/jni.rs` 里，`Stream` 与 `Sink` 存的是 **`env: *mut JNIEnv`** —— 一个线程
本地的环境，在创建它的线程上有效。把读或写搬到别的线程，等于在错误的线程上用 `JNIEnv`。
这就是 `decode_behind(...)` 编译不过（`R: Send` 不成立）的根因。

## 改造步骤

### 1. 桥接层换成 `JavaVM`（独立可验证，先做这一步）

`crates/ffi/src/jni.rs`：

- `Stream` / `Sink` 的字段 `env: *mut JNIEnv` → `vm: *mut jni_sys::JavaVM`
- `unsafe fn new(env, stream)` 里：
  - `((**env).GetJavaVM)(env, &mut vm)` 取到 VM
  - `NewGlobalRef` 把 `stream` 与 `buffer` 从局部引用升级为全局引用（局部引用只在创建线程
    的栈帧里有效）
- 每次回调：
  ```rust
  fn env_for(vm: *mut JavaVM) -> Option<(*mut JNIEnv, bool /* 是否由本线程 attach */)>
  ```
  - 先 `GetEnv(vm, &mut env, JNI_VERSION_1_6)`：成功说明线程已 attach（JNI 线程本身），
    **用完不 detach**
  - 否则 `AttachCurrentThread`，用完 `DetachCurrentThread`
- `Drop`：先 attach，再 `DeleteGlobalRef`
- `unsafe impl Send for Stream {}` / `for Sink {}`，理由写在旁边：它们现在只持有 VM 指针与
  全局引用，按 JNI 规范可任意线程使用；真正的线程约束由 `env_for` 的 attach 语义保证。

**验证**：`cargo test --workspace`（468）+ `bash crates/ffi/jvm/check.sh`（**395** 条 ok）
+ 真机收发各一次。这一步不改行为，只改引用的生命周期，应该零风险。

### 2. 接收拆成两段

`crates/airdrop/src/server.rs`：

```rust
fn decode_behind<R: Read, T: Send>(
    body: R,
    consume: impl FnOnce(&mut (dyn Read + Send)) -> T + Send,
) -> T
```
- 主线程：`read` → 有界队列（8 × 1 MiB）
- 子线程：`consume(&mut Ahead)` 做解码 + 落盘
- 队列满时阻塞 = 正确背压；消费者提前返回时队列被丢弃，读线程在下一次 `send` 上退出

`Server::serve` / `upload` 恢复 `In: Read`（读留在原线程，可回调 Java）。

**验证**：`cargo test -p opairdrop-airdrop`（92）+ 真机大文件接收，判据是
`ss -tin` 上 **`app_limited` 消失**、`rcv_rtt` 降到几十毫秒、速率明显上升。

### 3. 顺带要查的

- `setReceiveBufferSize(8 MiB)` 是否真的生效：实测 `rcv_space:310464`，而
  `net.core.rmem_max` 是 16 MiB，按理允许。若不生效，窗口上限就只有 ~300 KB。
- 失败点集中在 7~8 MiB：确认是队列容量（第 2 步之后应消失）还是别的。

## 不要重走的弯路

- **不要**把 `--burst` 降到 1：AWDL 没有链路层重传，丢 ACK 就是等 RTO，等够就放弃。
- **不要**指望调 `collect_us`：1500 → 200 实测反而慢 10%（聚合比 4.52 → 3.72）。
- **不要**把 `receive.directory` 指到 App 私有目录做常规接收：落盘走 MediaStore，会
  `Primary directory (invalid)`，数据收完也发布不了（用于排除 FUSE 的对照实验可以，记得改回）。
- 重启栈之后 **App 必须跟着重开**，否则 announcer 绑在旧接口上，满屏 `ENETUNREACH`。
