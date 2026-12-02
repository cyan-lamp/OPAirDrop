# EHT80 / VHT80 实现方案与接收慢的根因归因

2026-12-01 调研。**起点是用户的两个问题**：① 怎么真正实现 EHT80 或 VHT80（优先 EHT80）；
② 为什么慢机（iPhone）→ PC（nekodrop）是 20 MB/s，→ 我们却只有 0.61 MB/s。

## 一、先看两个实测基线的真相

| 链路 | 速度 | 网卡/芯片 | 关键能力 |
| --- | --- | --- | --- |
| iPhone → PC（nekodrop） | **53 MB/s** | Intel AX201，用户态驱动 | **HE80** + MTU 1500 + 流式接收 |
| iPhone → 本机（OnePlus 13） | **0.61 MB/s**（接收） | 高通 WLAN，内核 patch | VHT80/2SS/MCS9（宣称），实际串行处理 |
| 本机 → iPhone | 3.24 MB/s 稳态 | 同上 | VHT80/2SS/MCS9 |

**nekodrop 的 53 MB/s 不是靠 AWDL 帧里宣告 EHT 拿到的。** 它靠的是
`--he80`：驱动/固件层直接跑 Wi-Fi 6 HE（802.11ax），配合 8 KiB RX DMA + RX A-MSDU +
8 MiB Wintun 环。HE 能力是**对端在传输态实际使用的速率档**——iPhone 看到对端通告 HE80，
就在传输态用 HE 发送，PC 才能跑到 53 MB/s。

## 二、为什么 iPhone → 我们慢：三条独立的原因，缺一不可

### 原因 A：AWDL presence 帧没有宣告 HE/EHT 能力（纯 Rust 可改，不重编译）

`crates/awdl/src/action.rs` 里的能力 TLV **只有两个**：

```rust
const TLV_HT_CAPABILITIES: u8 = 7;     // 已实现，宣告 HT
const TLV_VHT_CAPABILITIES: u8 = 17;  // 已实现，宣告 VHT
```

**没有 HE/EHT 能力 TLV。** 但这只能说明本端尚未通过这条路径显式宣告 HE/EHT，
**不能据此断定 iPhone 实际发送 PHY 是 VHT，或认定 AWDL 必有某个 HE/EHT TLV 类型号**。
需要先从 iPhone→PC 的参考抓包及本端 RX 描述符确定真实 PHY/BW/NSS/MCS，再从参考实现
确认能力宣告的实际协议位置；不得猜一个 TLV 编号就广播。VHT80 2SS MCS9 的理论 PHY
速率为 866.7 Mbps，0.61 MB/s 远低于这个上限，**仅仅升级 HE/EHT 无法解释数十倍差距**。

**证据**：`Plan.md` §833「80 MHz 的三道闸」与 §1180「11 字节 HT Capabilities TLV 是必要条件」
都指向同一个事实——presence 帧里的能力 TLV 是**唯一不需要重编译驱动**就能让对端改变发送
档位的通道。`houji-airdrop` 零改 MAC、只靠「HT Cap + VHT Cap 同时宣告」就从
3.42 MB/s 跳到 13.00 MB/s，就是这条路。

### 原因 B：两阶段带宽切换在驱动里不存在（需重编译驱动）

这是 `Plan.md` §3.6.7 / §3.6.8 用真机反证钉死的事实：

- **发现阶段必须 20 MHz**。对端非传输态（槽位图 8×149 + 1×6）只按 20 MHz 收，
  任何高于它的 PPDU 都收不到。
- **传输阶段才应该切 80 MHz**。等对端槽位图变成 ~15×149 + 1×6 后，vdev 抬到 80 MHz。
- **但这个切换目前不存在**。`tools/awdl-stack.sh` 的注释直说：
  *"Until that two-phase switch exists in the driver, the wide profile buys only the
  A-MSDU ceiling, not the radio width."*

当前配置是「**信道 80 MHz（EHT80）+ 固定速率 HT20/1SS/MCS7**」——发得保守、听得宽。
vdev 的 fixed_tx_rate 被 `wonder-ven feed` 硬编码成 `1/0/1/1/7`（HT/20MHz/1SS/MCS7），
脚本从不下发，所以这个 bug 一直在替发现阶段兜底（§3.6.7）。

**修法**：发现阶段用窄档（`VEN_PRE=1 VEN_BW=0 VEN_NSS=1 VEN_MCS=7`），
传输态检测到对端槽位图变宽后，走驱动内的 vdev restart 把 vdev 抬到 80 MHz + HE/EHT preamble。
**不能靠重下 `freq`**：`wonder-ven wonder0 freq 5745 0` 在 vdev 已 up 时返回 `EBUSY`（§3.6.8）。

### 原因 C：接收是串行处理，`app_limited` 置位（纯 Rust 可改，不重编译）

`docs/RECEIVE-THROUGHPUT.md` 已经把这条钉死：

- `ss -tin` 抓接收连接：`app_limited` 置位、`rcv_rtt` 最长 1245 ms、`cwnd:12`
- 接收是**一条线程串行**「读 socket → 解压 → cpio → 写盘」，任何一环停顿都让 socket
  停止被抽，窗口关上，发送端被憋住
- 失败点集中在 7~8 MiB，正好是接收队列容量

**这与带宽无关**，是应用层读的节奏。即使空口带宽翻十倍，串行处理也把速度压在这。
`jni.rs` 里 `Stream`/`Sink` 存的是 `env: *mut JNIEnv`（线程本地），是拆线程的障碍——
文档 §1 已给出把字段换成 `vm: *mut JavaVM` + `env_for()` attach 的桥接方案。

### 三条的优先级

| 顺序 | 改动 | 需重编译驱动 | 预期收益 | 风险 |
| --- | --- | --- | --- | --- |
| 1 | 接收拆线程（app_limited 消解） | 否 | 0.61 → 数 MB/s（直接） | 中（JNI 引用生命周期） |
| 2 | presence 帧补 HE/EHT 能力 TLV | 否 | 对端发送档位抬到 HE | 低 |
| 3 | 驱动两阶段带宽切换 | 是 | 传输态真正跑 80 MHz | 中（需真机验证发现期不丢） |
| 4 | vdev 固定速率抬到 HE/EHT | 是 | 发送档位匹配 | 中 |

**第 1 项是最快的一刀**：用户报的 0.61 MB/s 是 app_limited 压的，先把这条解掉，
即使空口还是 VHT80，接收也能从 0.61 提到 2~4 MB/s（§118 已记接收两阶段切换后的 2.09 MB/s）。

## 三、EHT80 vs VHT80：诚实结论

用户要求「优先 EHT80」。但证据给出的是**分层结论**：

### 对 Apple 对端，EHT80 可能不是正确目标

- nekodrop 的 53 MB/s 来自 **HE80**（Wi-Fi 6 / 802.11ax），**不是 EHT80**（Wi-Fi 7 / 802.11be）。
- iPhone 的 AWDL 传输态，从 iOS 26 起支持 HE。**Apple 对端是否在 EHT（Wi-Fi 7）上发送，
  目前没有任何实测证据。** 宣告 EHT80 而对端不跟进，等于白宣告。
- 驱动层 `wondertap.h` 确实定义了 `WONDERTAP_EHT_NSS_MAX = 8` 和
  `WONDERTAP_RATEMASK_EN_EHT`，`wlan_hdd_wondertap.c` 也支持
  `eCSR_DOT11_MODE_11be`（EHT80）——**驱动能力是现成的**。
  但 `Plan.md` §939 说：EHT 从 `preamble_type`（5 位字段）够不着，唯一通道是
  `wmi_vdev_param_fixed_rate`（preamble 在 bit 8），即 `wonder-ven rate` 的 `VEN_PRE=4`。
  而脚本注释说 EHT 刻意不做默认，因为 vdev 创建在 chanmode VHT80，
  高于 vdev 自身模式的 preamble 没有速率表可查。

### 所以实际的推进顺序是

1. **先做 HE80**（与 nekodrop 对齐）：presence 帧补 HE 能力 TLV + 驱动两阶段切换到
   HE preamble（`VEN_PRE=3`，wonder-ven 尺度：LEGACY=0 HT=1 VHT=2 HE=3 EHT=4）。
  这是 nekodrop 验证过的、对 Apple 对端有效的档位。
2. **再做 EHT80**（Wi-Fi 7）：需要 vdev 本身创建在 `11BE_EHT80` chanmode，
   驱动已支持（`wlan_hdd_wondertap.c` 的 `eCSR_DOT11_MODE_11be` 分支），
   然后 `VEN_PRE=4`。**这需要 Apple 对端也支持 EHT 才有收益**，属于待验证的增量。

### 为什么不能只改信道宽

`README.md` 已知限制与 `Plan.md` §3.4 闸 (d) 都记了：**AWDL 的社会信道按规格是 20 MHz**，
iPhone 是否在 80 MHz 上发是它决定的，本端没有旋钮。所以「改信道宽」单独做不成立——
必须配合对端能力通告（原因 A）和两阶段切换（原因 B）。

## 四、彻底方案（分阶段，每阶段可独立验证）

### 阶段 1：接收拆线程（解 app_limited，不动驱动）

文件：`crates/ffi/src/jni.rs`、`crates/airdrop/src/server.rs`

- `Stream`/`Sink` 的 `env: *mut JNIEnv` → `vm: *mut jni_sys::JavaVM`
- 新增 `unsafe fn env_for(vm) -> Option<(*mut JNIEnv, bool)>`，先 `GetEnv`，
  失败则 `AttachCurrentThread`
- `NewGlobalRef` 把 stream/buffer 从局部引用升级为全局引用
- `unsafe impl Send for Stream/Sink`，线程约束由 `env_for` 的 attach 语义保证
- `Server::serve`/`upload` 恢复 `In: Read`，`decode_behind()` 做读线程 + 有界队列

**判据**：`ss -tin` 上 `app_limited` 消失、`rcv_rtt` 降到几十毫秒。

### 阶段 2：presence 帧补 HE/EHT 能力 TLV（不动驱动）

文件：`crates/awdl/src/action.rs`

- 从真机 iPhone 的 presence 帧抓一份，照抄 HE/EHT 能力 TLV 的字节形态
- 新增 `TLV_HE_CAPABILITIES`、`TLV_EHT_CAPABILITIES` 常量与构造函数
- 参考 nekodrop/houji-airdrop 的实测：HE 能力是让对端从 VHT 切到 HE 的关键

**判据**：抓包看 iPhone 传输态的帧，MCS 档位从 VHT 抬到 HE。

### 阶段 3：驱动两阶段带宽切换（重编译驱动）

文件：`kernel/source/driver/wlan_hdd_wondertap.c`、`tools/awdl-stack.sh`

- 发现阶段：`VEN_PRE=1 VEN_BW=0 VEN_NSS=1 VEN_MCS=7`（保持现状）
- 传输态检测：读对端槽位图，当变成 ~15×149 + 1×6 时触发切换
- 切换：驱动内 vdev restart，把 vdev 抬到 80 MHz + HE/EHT preamble
  （不能靠重下 `freq`，会 `EBUSY`）
- 同步改 `kernel/source-map.json` 里对应文件的 sha256

**判据**：发现期两机仍互相可见，传输态速率抬升。

### 阶段 4：vdev 固定速率匹配（重编译驱动）

文件：`kernel/source/wonder/`、`tools/awdl-stack.sh`

- `wonder-ven feed` 的硬编码 `1/0/1/1/7` 改为跟随阶段：发现期窄档，传输态 HE/EHT
- 这是 §3.6.7「最大的一条」的根治：vdev 的 `fixed_rate` 附带写进去的 chwidth
  不再把 80 MHz 盖回 20 MHz

**判据**：dmesg 的 `Set fixed TX rate` 回显与传输态实际一致。

## 五、待用户睡醒验证的点

1. **前置实况镜像样本**：`/sdcard/DCIM/AirDrop/mirror-fixed6.jpg` 已在设备上，
   封面像素已翻转、视频像素已水平镜像，等待在相册/微信/小红书/抖音验证
   （镜像矩阵方案已证伪，播放器不认反射矩阵，改走像素翻转）。
2. **EHT80 的对端支持**：iPhone 在传输态是否真用 EHT，需真机抓包确认。
   若 iPhone 只到 HE，则阶段 2 应先补 HE 而非 EHT。

## 六、参考来源

- `ref/nekodrop/docs/USAGE.zh-CN.md`、`docs/HOW-IT-WORKS.zh-CN.md`、
  `iwxradio/src/iwx_sta.cpp`（HE80 能力判定与实现）
- `ref/houji-airdrop`（A-MSDU 3.42 → 13.00 MB/s 的台阶）
- `repo-src/Plan.md` §3.4、§3.6.7、§3.6.8、§3.6.10、§833
- `repo-src/docs/RECEIVE-THROUGHPUT.md`（app_limited 与拆线程方案）
- `repo-src/crates/awdl/src/action.rs`（能力 TLV 现状）
- `repo-src/kernel/source/wonder/include/wonder/wondertap.h`（EHT/HE/VHT NSS 上限）
- `repo-src/kernel/source/driver/wlan_hdd_wondertap.c`（EHT80 的 `eCSR_DOT11_MODE_11be` 分支）
