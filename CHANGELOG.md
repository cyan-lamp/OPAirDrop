# OPAirDrop 更新日志

## 1.0.8（2026-12-19）

### 三层修复 `netdev_run_todo` 内核崩溃、动态白名单 CRC 同步与诊断增强
- **根因定位与三层修复 `netdev_run_todo()`（`BUG_ON(!list_empty(&dev->ptype_all))`）内核 Panic**：
  - **根因**：`wondertap0` 停止超时（`-110`）进入隔离态时跳过 `opairshare_aux_stop()`，导致 `opairshare_aux_tap` 仍挂在 `opairsharerx0->ptype_all` 上；后续脚本执行 `iw dev opairsharerx0 del` 触发 `netdev_run_todo()` 内核 BUG 重启。
  - **内核第一层（`kernel/source/driver/wlan_hdd_opairshare_aux_rx.h`）**：注册 `NETDEV_UNREGISTER` `netdevice_notifier`，在 `opairsharerx0` 注销前强制 `dev_remove_pack(&opairshare_aux_tap)` + `dev_put()` 兜底摘除。
  - **内核第二层（`kernel/source/driver/wlan_hdd_wondertap.c`）**：`opairshare_pas_mgmt_stop()` 失败返回前强制调用 `opairshare_aux_route_stop()` 摘除 `ptype_all` 挂钩，并在 `register_ops`/`unregister_ops` 成对注册/注销 notifier（重编 SM8750 `qca_cld3_peach_v2.ko` 裸 `20,211,872 B` / `.ko.gz` `5,335,435 B`，`vermagic` 原生对齐，KMI `604/604` 零新增零变动）。
  - **脚本第三层（`tools/awdl-stack.sh`）**：新增 `safe_del_aux_rx()`，当 `wondertap0` 仍存活时仅 `ip link set opairsharerx0 down`、不再盲删 `opairsharerx0`；同步引入预载 `wonder` 模块清理与 `cnss2` 符号校验。
- **安装期白名单双段 CRC 动态同步（`KoCrcSync.java`、`KoCrcSyncTest.java`、`DriverSetup.java`、`BootModuleManager.java`）**：
  - 移植 `sm8850` 的纯 Java ELF64 双段同步器至 SM8750（`6.6.x-android15-8-...-4k`），兼容官方 OGKI / OTA 基线与本地编译基线之间的 12 个已验证 0 ABI 变化 QMI/IPA/CNSS 符号 CRC 差异；任何非白名单符号差异或异源 `vermagic` 严格拒绝修改。
- **`WCNSS_qcom_cfg.ini` 固件路径兜底与热唤醒 `-95` 故障自愈（`tools/awdl-stack.sh`）**：
  - 新增 `prepare_wlan_fw_fallback()` / `restore_wlan_fw_fallback()`：若标准固件目录缺少 `WCNSS_qcom_cfg.ini`（第三方模块/ROM 导致 `probe err=-1`），优先检索 `peach_v2` 配置并临时挂载至 `/sys/module/firmware_class/parameters/path`，加载完成后以换行写入恢复原值。
  - 修复 2.4 GHz Wi-Fi 共存下 `hot-resume` 偶发 `-95` 回退 `wake-iface` 时 `link_up()` 仅凭 `wonder0` `carrier=1` 误判跳过重建、导致 `wondertap0 NO-CARRIER` / `opairsharerx0` 缺失且与 iPhone 互不可见的问题：`link_up()` 与 `cmd_wake_iface()` 联合校验 `passthru_hot_suspend=0` 与 `wondertap0` `carrier=1`，异常时主动拆建并清零挂起标志。
- **控制中心隔空投送 / 5 GHz 个人热点实时前置仲裁（`CoexDialogHook.java`、`CoexArbiter.java`、`HotspotState.java`、`AirdropTile.java`、`ReceiveModeReceiver.java`、`ReceiveService.java`）**：
  - **SystemUI 0 ms 前置拦截**：`CoexDialogHook` 挂载 `HotspotControllerImpl.setHotspotEnabled(boolean)` 与 `TetheringManager.startTethering(...)` 前置拦截钩子；隔空投送开启时点按 5 GHz/6 GHz 个人热点不再先启热点再延迟补弹，而是直接拦截启动并即时弹出毛玻璃裁决窗（用户点「开启」才关闭隔空投送并放行拉起热点；2.4 GHz 可共存热点直接放行）。
  - **双向零滞后与连点防抖**：SystemUI 实时同步 SoftAP 配置频段至应用侧，`HotspotState.activeOrEnabling()` 覆盖热点 `ENABLING (12)` 瞬态，修复 `invalidateCache()` 沿用旧 `lastProbeOk` 导致快点绕过弹窗的问题；新增 `isDialogOrTransitionActive()` 防重入锁、拦截/取消即时重刷 `HotspotControllerImpl` 回调复原控制中心磁贴状态、用户点「取消」立即清零反向冷却避免设置页连续重开被吞、`WIFI_AP_STATE_DISABLING` + 2.4 GHz 频段校验杜绝关闭 2.4G 热点误弹窗。
- **修正 Wi-Fi 芯片型号标识为 `WCN7861`（FastConnect 7900 / `peach_v2`）**：将应用首页/功能页/开机校验/预检诊断与全部代码文档中对 PCI `17cb:110e`（`qca_cld3_peach_v2`）的误标 `WCN7851` 统一更正为 `WCN7861`，同时将 `17cb:1107`（`kiwi_v2` / FastConnect 7800）的不兼容提示更正为 `WCN7850/7851`。
- **修复可点击行按住超过 100 ms 点击无响应（PR #4，感谢 `@jason5545`）**：`Chrome.pressableRow()` 的 `OnTouchListener` 在 `ACTION_UP` 时仅对不可点击行手动清 `pressed`，可点击行交回 `View.onTouchEvent()` 在 `performClick()` 后撤销，避免滚动容器内按住 ≥ `TAP_TIMEOUT`（100 ms）时提前清除 `PFLAG_PRESSED` 导致正常手指点击被吞。
- **诊断包采集增强（`DiagBundle.java`）与实机验证**：
  - `dmesg.log` 新增抓取 `ueventd: firmware:`、`wlan:.*(:E:|:F:|probe|hdd|pld)`、`peach_v2:.*(:E:|:F:)`；
  - `pstore.log` 自动识别 Oplus `SYSTEM_LAST_KMSG*.dat.gz` 实为 `.tar.gz` 压缩包，并从内嵌 `minidump.bin` 自动提取 `Kernel panic`/`BUG:`/`Call trace:` 摘要；
  - **一加 13（`646e00bd`，`6.6.118-android15-8-ge10635625ae9-abogki577807702-4k`）实机验证通过**：`KoCrcSync` 自动核验 `status=matched / patchedCount=0`，热换装新 `qca_cld3_peach_v2.ko`（`ko_sha=a66cbbb6b450`）成功，`/proc/kallsyms` 检出 `opairshare_aux_netdev_nb` 活跃，`sleep-iface -> wake-iface` 与 `sleep -> wake` 全程 `rc=0`、开机模块自动同步 `7/7`、`dmesg` 零异常。`versionCode` 升至 `10008`。

## 1.0.7（2026-12-18）

### 内核驱动、数据通路与漫游追踪优化
- **零窗口 ACK 驻留、异步 cgroup 提权、MLO 频率兜底与原厂驱动重载检测**：
  - **对端长离开前零窗口 ACK 驻留（`crates/awdl/src/{link.rs,schedule.rs,bin/awdld.rs}`）**：对挂在异信道 AP 上的稀疏时隙苹果对端（单次离开 ≥ 200 ms），在离开前提前发送 TCP 零窗口 ACK 暂停对端发送、返回后 +1 TU 立即重开，避免离开期间触发 XNU 伪超时与真超时（默认 `--ack-park-tu 6`，`0` 可关），内置 15–150 ms 误判重开与 60 s 拉黑保护，并在 STAT 行输出 `park=关窗/重开/误判`。
  - **异步 cgroup 提权（`crates/awdl/src/bin/awdld.rs`）**：将 `boost_app_cgroups()` 移至后台线程并缓存 App PID、限频 5 秒，消除在射频主循环中同步扫 `/proc/<pid>/cmdline` 抢占 mmap 锁引起的偶发卡顿。
  - **Wi-Fi 7 MLO STA 频率兜底（`tools/awdl-stack.sh`、`RadioSession.java`、`IwOutput.java`、`RadioSessionIwTest.java`）**：`iw dev wlan0 info` 无 `channel` 行时自动回退解析 `iw dev wlan0 link` 的 `freq:`，避免 MLO 关联下被误判为未连接 Wi-Fi。
  - **原厂 `qca` 重载检测（`tools/awdl-stack.sh`）**：新增 `our_qca_loaded()`，检测到系统触发 `wifiDriverReload` 换回原厂驱动时直接中止 `link_up`，`status` 输出 `qca=ours|factory`。
  - **验证（一加 13，5745 MHz 共存，15/16 满槽对端，40 个视频 1.88 GB）**：TX 5 秒采样稳定 **63.9–67.5 MB/s**，RX 正文峰值 **79.23 MB/s**（L3 峰值 **76.69 MB/s**），零拷贝批量落盘 `40/40 (403 ms)`，全程 `txerr=0 / drop=0 / rxerr=0 / bad=0`，满槽位零误触发、无吞吐回退。
- **稀疏 Map 反向 ACK 防阻塞、取消传输身份轮换与驱动稳定性加固**：
  - **稀疏 Map 扩窗与反向 ACK 防阻塞（`crates/awdl/src/{schedule.rs,link.rs}`）**：`offer_map()` 在对端从稀疏发现表扩窗至活跃传输（`>=8` 槽且含新增槽位）时绕过 `SEQ_HOLD_US`（1.05 s）扣押；`peer_live()` 区分 `ch=0` 空闲槽与显式异频槽，不再截断反向 TCP ACK；`flush()` 遇队首关窗改为跳过而非 `break`，避免多播/大包阻塞纯 ACK（`awdld` 排队均时降至 `~47–56 µs`）。
  - **取消传输后 AWDL MAC/IPv6 轮换（`AwdlPower.java` + `Listener.java`）**：大文件接收异常中止或取消 `1.6 s` 后删除 `files/awdl-mac` 并重建 AWDL 身份，避开对端 XNU 缓存中残留的 `rmx_ssthresh` 限制；正常完成的传输保持原地址不轮换。
  - **TX BA 僵死升级 Peer 重建（`wma_opairshare_awdl_target.h` + `wma_opairshare_pas_mgmt.h`）**：`struct opairshare_target_peer` 新增 `ba_reneg_consec`（>30 s 清零），连续 2 次 `DELBA+ADDBA` 自愈无效后第 3 次经 `opairshare_bridge_worker()` 升级为 `opairshare_target_rebuild_wedged_peer()` 拆建僵死 peer，并在 `opairshare_awdl_target_state` 暴露 `ba_rebuild` 计数。
  - **卸载假 BSS Peer 清理（`wma_utils.c`）**：`opairshare_sta_bss_abandon()` 在清空 `opairshare_sta_bss_vdev_id` 前主动调用 `wma_remove_peer()` 清理残留假 BSS peer，避免卸载/重启链路时触发内核崩溃。
  - **验证（20 MHz ch 149 Wi-Fi SCC 在线）**：VHT80 对端发送 `58.1 MB/s`（`2.70 GB / 46.42 s`）、接收 `66.6 MB/s`（峰值 `70.1 MB/s`）；HE80 对端发送 `75.9–88.2 MB/s`、接收 `104.7 MB/s`（`2.61 GB / 25 s`）。`qca_cld3_peach_v2.ko`（裸 SHA256 `d6ca2a82…`，`.ko.gz` SHA256 `367d10a0…`）通过 KMI `__versions` `604/604` 零差异与 4 导出零差异校验。
- **冷启动接收爬坡治理（持久化 AWDL MAC）+ `/Ask` 预切 80 MHz 满槽 + 接收稳态保护**：
  - **根因**：① `wonder.ko` `wondertap_init()` 每次重建 `wonder0`/`wondertap0` 都调用 `eth_random_addr()` 生成新 MAC，导致冷唤醒/重启后 `awdltun0` IPv6 `fe80::` 改变，iPhone XNU 路由度量缓存（`rt_metrics`）失效并重新走 12–15 s LEDBAT 慢爬坡；② 传输开始前处于 `4/16` 稀疏发现槽 + `20 MHz` 窄频，直到 `/Upload` 首批数据到达后才切换；③ `awdld` `RATECTL_RECOVER_WIDE` 在纯 RX 期间误把 `tx_delta == 0` 判为宽态停滞，中途切回 `bw=0 nss=1` 打断高吞吐接收；④ `tcp_rmem` 默认窗较一加 13 原厂偏小。
  - **修复**：
    - **持久化 AWDL MAC（`tools/awdl-stack.sh` + `kernel/source/wonder/{mac80211.c,wondertap.c}`）**：`awdl-stack.sh` 在 `files/awdl-mac` 持久化本地单播 MAC 并在创建 `wonder0` 后立即写入；`wonder.ko` `wonder_start()` 读取 `wonder0->dev_addr` 透传给 `wondertap_init()`（有合法 MAC 时直接沿用，不再无条件随机化），确保 `wonder0` / `wondertap0` / `awdltun0` 的 MAC 与 EUI-64 `fe80::` IPv6 跨冷唤醒与重启永久稳定，持续命中 iPhone `rt_metrics` 热缓存（重编 `wonder.ko` `87,936 B`，KMI `__versions` `92/92` 零变动、`vermagic` 原生对齐）。
    - **`/Ask` 预升宽与预满槽（`RadioSession.java` + `awdld.rs`）**：`RadioSession.enterTransfer()` 免 `su` 写入 `files/transfer-prep`，`awdld` 通过 `CtlWatch` inotify 零延迟唤醒，调用 `set_sparse_discovery(false)` + `IDLE_MCC_QUOTA=0` + `RateController::pre_widen()` 在 `/Upload` 到达前即就绪 `16/16` 满槽与 `80 MHz` 宽频（且不误踢出站 `TX_ADDBA`）。
    - **接收稳态保护与低延迟 ACK（`awdld.rs` + `tools/awdl-stack.sh`）**：`RATECTL_RECOVER_WIDE` 改为仅在已触发出站 `tx_addba_kicked && tx_delta == 0 && rx_delta == 0` 的真实 TX 停滞时执行，避免纯 RX 中途切回 20 MHz 1SS；`RX_DRAIN` 由 `48` 收紧至 `32` 降低 TCP ACK 排队延迟；`tcp_rmem` 恢复至一加 13 原厂 `2097152 6291456 16777216`。
  - **实机验证（一加 13）**：`cargo test -p opairdrop-awdl` 126/126、Gradle `:app:testDebugUnitTest :app:assembleDebug`、`tools/verify-payload.sh` 5/5 与开机模块 `sha256sum -c` 7/7 全部通过；热换装新 `wonder.ko` 后连续 2 轮 `sleep-iface` + `wake` 完整拆口重建，`wonder0`/`wondertap0` MAC（`3e:bc:6d:54:2d:11`）与 `awdltun0` IPv6（`fe80::3cbc:6dff:fe54:2d11`）100% 保持不变，`tcp_rmem` 与 `TRANSFER_PREP` 预升宽均实时生效（待配对 iPhone 复测冷/热起速）。
- **休眠期驱动漂移自愈（修复 `wlan_passthrough` 异常持锁与唤醒后 iPhone 不可见）+ 并发 `prepare` 同名碰撞修复（2026-12-17）**：
  - **根因（`wlan_passthrough` 持锁 3h25m + 唤醒后隐身）**：热挂起休眠期间，若 Wi-Fi 框架/驱动重置并重建 `wondertap0`，`wlan_hdd_wondertap_init()` 会重新持锁 `wlan_passthrough` 并将 `passthru_hot_suspend` 复位为 `0`，但 `awdld` 仅阻塞在 `poll([ctl_fd], -1)` 无法感知，导致唤醒锁一直持有；后续热唤醒时 `try_hot_resume()` 见 `passthru_hot_suspend=0` 直接 `2 ms` 空返回并复用旧 `awdltun0`（旧 MAC 派生的 IPv6 `fe80::`），造成 `wondertap0` 新 MAC 与 `awdltun0` IPv6 EUI-64 不一致，iPhone 侧丢弃全部 mDNS 帧而不可见。同时发现 `awdl-stack.sh` `find_wonder_phy()` 在 `wonder0` 被拆后误回退至 `wondertap0/phy80211`（`phy25` 而非 `wonder`），导致 `wake-iface` 重建失败（`rc=-95`）。
  - **修复**：
    - `crates/awdl/src/bin/awdld.rs`：休眠环路新增零定时唤醒的 `RtnlLinkWatch`（`AF_NETLINK / NETLINK_ROUTE / RTMGRP_LINK`），与 `ctl_fd` 共用 `poll_fixed([ctl_fd, rtnl_fd], -1)`；一旦检测到热挂起态 `passthru_hot_suspend != 1`、`wondertap0` `ifindex` 或 MAC 漂移，立即打印 `POWER_SLEEP_DRIFT`、释放保活 TUN 并执行 `sleep-iface` 释放 `wlan_passthrough` / `monitor_mode_wakelock`；热唤醒前二次校验漂移（若漂移则自动回退 `wake-iface`），且 `open_link_with_tun()` 复用 TUN 时核验 `awdltun0` link-local IPv6 与 `wondertap0` MAC EUI-64 一致性（不一致即刻 `TUN_RECONFIG`）。
    - `tools/awdl-stack.sh`：`find_wonder_phy()` 优先直读 `/sys/class/ieee80211/wonder` 与 `wonder0/phy80211`，不再误查 `wondertap0/phy80211`。
    - `android/app/src/main/java/com/oshare/airdrop/receive/Publish.java`：修复 4 线程并发 `prepare` 接收 50 个同名视频时触发 MediaProvider 同秒 `.pending-<epoch_sec>-<DISPLAY_NAME>` 碰撞（`48/50`、`SecurityException`），同名组第 2 个起在 `prepare` 阶段用唯一临时名 `op<idx>_<name>` 插入，`commitPending` 时再按原生策略还原或赋唯一兜底名。
  - **实机验证（一加 13）**：`cargo test -p opairdrop-awdl` 126/126、Gradle `:app:testDebugUnitTest` 全部通过；真机实测正常热挂起 `143 ms`（`wlan_passthrough` / `monitor_mode_wakelock` `active_time_ms=0`）→ 热唤醒正常；模拟休眠期驱动漂移后 `awdld` 立即触发 `POWER_SLEEP_DRIFT` + `STACK_SLEEPING_IFACE` 销毁 `wonder0` 并释放 `wlan_passthrough`；随后 `wake` 走 `wonder_phy=wonder` + `wake-iface`（`965 ms`）自愈，新 `wondertap0` MAC 与 `awdltun0` IPv6 EUI-64 完全对齐。50 视频并发 `prepare` 碰撞修复已实机复测通过：**`50/50` 份（`2.35 GB`）零报错**，收尾耗时 **`1,278 ms`**（`prepare=93ms, move=505ms, commit=679ms`，较优化前 `4,790 ms` 提速 **3.7×**）。
- **接收 100% 收尾落盘提速（4.79s → 1.44s）、日志收敛与文档/许可同步**：
  - **`Publish.java` / `Listener.java` / `PublishFastMoveTest.java`**：`tryBatchFastMove()` 按目标目录合并 `chown`/`chmod`/`chcon`（每组仅 1 次 `stat` 与 1 次批量授权，50 文件 `450 → 54` 次 fork）；`prepare`（`specs.size() >= 4 && !overwrite`）启用 4 线程并发；`commit`（`IS_PENDING=0`）按 `(directory, lowercase name)` 分组并发（不同名组全程 4 线程并发；同名组保留系统原生 `(1)..(32)` 命名，一旦触发 32 次同名上限即免探测赋唯一兜底名并扇出至 4 线程池并发提交）；`Listener` 将 `finally` 中 `keepStaged` / `discard` 异步化至 `AppExecutors.io()`，新增 `批量落盘耗时` 计时日志并清理过时的 2026-11-26 实况注释。一加 13同 50 个同名视频（`2.35 GB`）实测：`prepare=82ms`（`7.8×`）、`move=506ms`（`6.5×`）、`commit=848ms`、`total=1,436ms`（`3.3×`，减少 `3.35s`，同名组饱和并发扇出待复测进一步压低 `commit`）。
  - **APP 日志收敛**：`Publish.java` 实况配对扫描不再全量倾倒 100+ 原始文件名（无配对时降为 `Log.d` 计数）；`Listener.java` 仅在 `POST /Upload` 缺少 `totalbytes` 时打印请求头原文（消除 `/Discover`、`/Ask` 刷屏）；`BleRadio.java` 将 `alt-v1/alt-v3` 轮换成功日志降为 `Log.d`。
  - **许可与源码映射同步**：`android/tools/licenses.py` 改为直接生成 `open_source_licenses.txt`（自动拼接根 `LICENSE` 并解析 `android/app/build.gradle` 的 `implementation` / `compileOnly` / `testImplementation` 依赖），`open_source_licenses.txt` 已补齐 `io.github.libxposed:service:102.0.0`（Apache-2.0）依赖声明；核对 WSL 构建树 `wonder/` 23/23 与 `driver/` 52/52 全部一致，刷新 `kernel/source/source-map.json` 10 条陈旧 sha256，并同步更新 `README.md`、`kernel/README.md`、`kernel/source/README.md`、`docs/` 四篇文档与 `Plan.md`（历史归档至 `.work/archive/Plan-archive-20261217.md`）。
- **更新驱动后自动同步开机模块载荷**：
  - `DriverSetup.java`：`boot()` 成功装入/更新驱动后自动异步调用 `BootModuleManager.syncIfNeededAsync()`；`unpack()` 在解包并校验完所有载荷后同步落盘 `files/kernel/SHA256SUMS`。
  - `BootModuleManager.java`：`needsModuleSync()` 改为直接比对 APK 内置 `assets/kernel/SHA256SUMS` 的 SHA-256 与 `/data/adb/modules/opairdrop_boot/payload/SHA256SUMS` 并检查全部 7 个载荷文件（不再受限于 `versionCode` 未变或旧盘面清单）；新增 `SYNC_IN_FLIGHT` 防并发竞态，同步时将 `SHA256SUMS` 置于最后复制确保原子一致性；补齐 `BootModuleManagerTest` 单测并在一加 13实测覆盖安装后自动将开机模块载荷同步至最新 `.ko`（`sha256sum -c` 7/7 OK）。
- **同步 `sm8850` 内核加固：`wonder.ko` SSR/卸载防死锁 + SG 尾分片 RX 调制遥测与 BA 请求窗口日志（2026-12-17）**：
  - **`wonder.ko`（`beta17`）**：`kernel/source/wonder/{mac80211.h,mac80211.c,ssr.c}` 新增 `NETDEV_UNREGISTER` 处理与 `wonder_pdev_unregister()`（同步解除 `rx_handler`、`WRITE_ONCE(wonder->pdev, NULL)`、`synchronize_net()` 并 `dev_put(pdev)`），消除固件 SSR / 卸载 `qca_cld3_peach_v2.ko` 时的 RTNL AB-BA 死锁隐患，并补齐 `wonder_tx()` `READ_ONCE` 与 `NETDEV_DOWN` `wonder->vdev` 判空。
  - **`qca_cld3_peach_v2.ko`（`beta16`）**：`kernel/source/driver/dp_rx.c` `dp_rx_prepare_raw_passthru()` 在 `skb_linearize()` 前遍历 `frag_list` 尾分片读取 `HAL_RX_MSDU_END`，修复 2-buffer SG RAW A-MSDU 调制遥测字段偶尔为 0 的问题；`wma_opairshare_awdl_ba.h` 的 `OPAIRSHAREBA: response` 补充对端 `req=%u` 请求窗口日志。
  - **构建与 KMI 审计（SM8750）**：重编 `wonder.ko`（`87,344 B`，`vermagic` 对齐 `6.6.118-android15-8-o-g6028f47fadda-4k`，`__versions` `91→92`，仅新增 `synchronize_net`）与 `qca_cld3_peach_v2.ko`（`20,188,760 B`，`vermagic` 对齐 `6.6.118-android15-8-o-4k`，`__versions` `604/604` 零差异），`tools/verify-payload.sh` 5/5 OK。
- **三层 AWDL 电源模型优化：内核热挂起/热唤醒 + 发现态稀疏槽位 + 两阶段活性租约**：
  - **应用层（方案一）**：`AwdlPower.java` / `BleWakeScanner.java` / `Announcer.java` / `Responder.java` / `Listener.java` / `StackKeeper.java` / `DriverSetup.java` 移除亮屏/解锁无条件强拉 AWDL 与高功率 BLE 广播（改为瞬时拉升 BLE 扫描档位），引入两阶段活性租约（12s 探针确认窗 / 18s 未验证上限 / 20s 真实 mDNS+TCP 对端活性滚动续期 / 10s 传输冷却窗），收紧 BLE 硬件过滤至 `{0x05, 0x12}` 并改为 4s 短脉冲防双机互敲自激；补齐 `AwdlPowerTest` 单测。
  - **守护进程与脚本（方案二）**：`crates/awdl/src/bin/awdld.rs` / `link.rs` / `tools/awdl-stack.sh` 休眠期保活 `awdltun0` 与 IPv6 策略路由，优先走内核热挂起/热恢复（零 `sh` fork、支持 `sleep-full` 供 149↔44 换频），清醒无流量 4s 后自动切入 4/16 稀疏社交槽并同步 `<ctl>/peer-activity` 至应用层（首包数据即刻切回 16/16 满槽）。
  - **内核驱动（方案三）**：`wlan_hdd_wondertap.c` 新增 `passthru_hot_suspend` 热挂起/热恢复（保活 `wondertap0`/`wonder0` netdev，仅停 PAS vdev 与 `opairsharerx0` 并释放 `wlan_passthrough` / `wondertap_rtpm_lock` / `monitor_mode_wakelock`、恢复 IMPS 与 STA BMPS）；`wlan_hdd_tx_rx.c` 补齐挂起态直通 TX 判空保护；`wma_opairshare_pas_mgmt.h` 新增 `passthru_mcc_idle_quota`（`20..50`% 发现态稀疏 MCC 配额）。
  - **实测验收（一加 13 ↔ iPhone 联调通过）**：SM8750 重编 `qca_cld3_peach_v2.ko`（`20,188,696 B`，KMI `__versions` `604/604` 零差异）；单机 3 轮连续热挂起 **139–149 ms**、热唤醒 **194–200 ms**（0 次冷回退，`awdltun0` 保活，休眠期 `wlan_passthrough` / `monitor_mode_wakelock` 增量 **+0 ms**），异频 5G MCC 自动落至 `20%/80%`。真机配对 iPhone 全链路验证通过：亮屏/解锁零误唤醒 AWDL（仅瞬时提速 BLE 硬件扫描）、热挂起下 iPhone BLE 敲醒至完成 TLS `/Discover` 仅 **0.59–0.78 s**、长选图 35s+ 稀疏 4/16 槽平滑不断连、关分享面板后自动热挂起（同步修复旁观 Apple 设备 `peer_map=none` 触发无限空口续期隐患，过滤无效空口帧并封顶纯空口续期 1 次）、大文件接收（50 份 / **2.35 GB**）首包即切回 `16/16` 满槽 + `80 MHz` 跑满 **68.4–70.1 MB/s**（`txerr=0 / drop=0 / rxerr=0`），传完自动回落稀疏槽并 **126 ms** 热挂起。
- **修复内核 RX ADDBA 固件滞留 `setup_failed rc=16` 竞态**：
  - 根因：对端发出的 ADDBA Request 获应答后，若我方 ADDBA Response 管理帧在固件侧滞留（约 0.5–1.0 s），`dp_rx_tid.ba_status` 会停留在 `DP_RX_BA_IN_PROGRESS`；期间对端每 ~200 ms 换新 dialog token 重试时，`cdp_delba_process()` 忽略 `IN_PROGRESS`，而 `cdp_addba_requestprocess()` 直接返回 `rc=16`（`QDF_STATUS_E_FAILURE`），导致 RX BA 建链失败或退化至小窗口。
  - 修复：`kernel/source/driver/wma_opairshare_awdl_ba.h` 新增 32 槽 `(peer, tid)` 代次追踪表与 `opairshare_ba_dp_lock`（`spin_lock_bh`），串行化 `cdp_delba_process` / `cdp_addba_requestprocess` / `cdp_addba_responsesetup` / `cdp_addba_resp_tx_completion`；当 `IN_PROGRESS` 期间收到新 token 请求时，立即递增代次、以 `WMI_MGMT_TX_COMP_TYPE_DISCARD` 复位旧挂起状态并重试新请求（新增 `opairshare_ba_stats` `superseded` 计数），并在 `opairshare_ba_finish()` 严格校验代次丢弃迟到的旧帧回调（`complete-stale`），同步修复 `IN_PROGRESS` 期收到 `DELBA(Initiator=1)` 漏清状态的风险。
  - 验证：SM8750 重编 `qca_cld3_peach_v2.ko`（`20,175,784 B`，KMI `__versions` `604/604` 零差异），一加 13 实机现场触发并成功拦截 `gen=4 (superseded)` + `complete-stale gen=2 cur=4`，`setup_failed=0 / window_eff=64 / oor_drop=0`，11ac VHT80 对端实测 TX L3 **65.5–66.0 MB/s** / RX L3 **70.1–72.8 MB/s**（正文 **68.6–70.2 MB/s**）。
- **Rust 发送管线零压缩 / TLS 帧对齐与 `awdld` 双向稳态提速**：
  - **消除可压缩大文件发送 `APP_LIM` 瓶颈与 TLS 小尾包**：`crates/cpio/src/dvzip.rs` 新增 `Encoder::new_stored()`（`128 KiB` 零拷贝直出 DVZip stored 帧）并由 `crates/ffi/src/send.rs` 启用，跳过 `< 8 GiB` 可压缩镜像/文档在移动端的单线程实时 DEFLATE 压缩开销；`crates/cpio/src/zip.rs` 以直写 RFC 1951 stored-block 替代 `DeflateEncoder(Compression::none())`；`crates/cpio/src/lib.rs` 读块由 `16 KiB` 扩至 `256 KiB`；`crates/http/src/lib.rs` 将 `UPLOAD_CHUNK` 对齐为 `262,135 B`（含 chunked 帧头尾精确 `256 KiB = 16 × 16 KiB` TLS 1.3 记录），`crates/ffi/src/jni.rs` 同步升至 `256 KiB` 单次 JNI 写出，消除 `TCP_NODELAY` 下 9 B 尾记录小包并减少 8× JNI 跨界。
  - **收发双向空口隔离优化**：`crates/awdl/src/link.rs` 将离频前硬件 TQM 排空护栏 `OFF_CHAN_LAST_TU` 收紧至 `40` 且仅作用于批量数据帧（纯 TCP ACK 与控制帧保持 `WINDOW_LAST_TU=56` 不提前阻塞），并对已建连批量上传中的 TCP 小尾段降为单份发射；`crates/awdl/src/bin/awdld.rs` `RateController` 改为按出站 `tx_delta >= 512 KiB/s && tx_delta >= rx_delta` 触发固件 TX ADDBA，消除纯接收传输中途误发 `FWDELBA` 造成的 35 秒跌速。
  - **一加 13 实测（连 20 MHz 149 信道 Wi-Fi SCC 共存）**：对 Wi-Fi 6 HE80 iPhone 发送 `2.70 GB` 可压缩镜像由 ~20 MB/s 提至 **应用端到端 84.4 MB/s（L3 89.5–95.3 MB/s、`app_limited=0`）**、接收正文峰值 **97.2–100.6 MB/s（L3 104.0–104.6 MB/s、0 `FWDELBA`、0 `oor_drop`）**；对 Wi-Fi 5 802.11ac VHT80 iPhone 双向实测 **TX L3 64.6–68.9 MB/s / RX 正文 66.3–70.4 MB/s（L3 72.1 MB/s）**，逼近 11ac 物理上限。
- **HE80 双向稳态提速与上游 SG REO OOR 丢包修复**：
  - 修复高通 `dp_rx_err.c` 在 2-buffer scatter-gather（SG）RAW A-MSDU（如 `3006 B`）拼包路径中误将 `tail_nbuf` 传给 `dp_rx_err_populate_mpdu_desc_info()` 导致 `peer_id=0`、全部多缓冲 OOR 帧被丢弃的上游缺陷；同步移植并修正 `dp_rx.c` `opairshare_pas_deliver_rx_err_frame()`（`passthru_rx_err_deliver=1`，SG 分片由 `dp_rx_sg_create()` 已剥离 TLV 不再二次 `pull_head`，且屏蔽 PASSTHRU 误发 `DELBA`）。
  - `wlan_dp_bus_bandwidth.c` 导出 `opairshare_passthru_bulk_active()`，`wlan_hdd_scan.c` 改为**仅在高速传输期避让多信道后台扫描（`>4` 信道返回 `-EBUSY`）**，既消除关 Wi-Fi 时 Android 定位每 ~52s 触发的 26 信道全扫离频跌速，又不拦截平时扫描及单信道（`<=4` 信道）连网/漫游扫描。
  - 修复 `tools/awdl-stack.sh` 3 处 `tr '\0' ' ' < /proc/$pid/cmdline` 在 Android toybox 下遇进程退出死循环吃满 98% CPU 的隐患（改为 `dd | tr`），移除 `fq nopacing` 恢复 `fq flow_limit 4000 pacing`，`awdld` 亲和性恢复 `taskset fe`（避免与 App 收发线程在大核 6–7 互抢），`awdld.rs` 恢复 `RX_DRAIN=48` 缩短 ACK 反馈延迟。
  - 一加 13（连 20 MHz 149 信道 Wi-Fi 共存）实测：**接收 L3 达 84.8–85.3 MB/s（应用层正文 80.3–82.2 MB/s，330/330 SG OOR 帧 100% 救回、`bad=0`、0 扫描打断）**；**发送 `awdld` L3 由 60.15 MB/s 升至 71.2–72.8 MB/s（`wait` 延迟减半，TCP `delivery_rate` 峰值 90.1 MB/s）**。
- **稳态单播直通 DP TX 快路径与热路径去锁**：`wma_opairshare_pas_mgmt.h` 在 `passthru_awdl_dp_tx=2` + `NATIVE_WIFI` 下将稳态单播直接交由 `hdd_hard_start_xmit_passthru -> dp_start_xmit_passthru -> dp_tx_send_passthru`（零分配、零 kworker 跳变并补齐 `dp_intf->stats` 激活 PCIe/DDR 总线投票与 PM QoS）；`dp_tx.c` / `dp_rx.c` 移除热路径全局自旋锁与原子争用（改 per-ring / per-CPU 统计）、新增 4 槽无锁 AST 缓存（`dp_peer.c` unmap 自动失效）与批量单次 `osif_rx` 投递；同步修复单队列 `wondertap0` WMM pause 越界、`wondertap_deinit` `vdev_sync` 双释放、16-peer × 16-TID 序列号隔离、256 槽 O(1) RX 去重、对端 DELBA 自愈及 SSR 全量软件状态复位。一加 13（5745 MHz Wi-Fi + 5G 移动数据双在线）实测 **8.64 GB 接收稳态 83.1–83.9 MB/s（0 `RAW_INCOMP` / 0 `fcs_err`）**、**发送稳态 65.0–65.7 MB/s（100% HE80 MCS11、ACK 确认率 99.96%）**。
- **共存、扫描与 MCC 调度加固**：新增 `passthru_mcc_latency`（默认 100 ms）并同步关闭 `policy_mgr` 动态 MAS、`target_if_p2p_mcc_quota.c` 新增 `OPAIRSHAREMCC: EVT` 日志、MWS 抑制改为快照成对恢复；区分扫描/同频段漫游与新增并发端口，传输活跃期 `wlan0` 后台扫描直接返回 `-EBUSY` 防离频打断；补齐反向 STA→PAS 与 3-port DBS/SBS 动作；`OPAIRSHARESTA149WIDE` 严格仅升 20/40 MHz，避免误降 160/320 MHz。
- **`crates/awdl` 对端漫游与槽位追踪修复**：`action.rs` 过滤 6 GHz operating class（`131..=137`）避免与 5 GHz ch 149 冲突；`schedule.rs` 改按 16-bit 本信道可达掩码去抖，避免对端异频轮换卡死旧表；`link.rs` 在已锚定对端漫游换表时即时同步新时钟相位（消除 4–8 秒锁死）、屏蔽旁路设备误开 `live_override` 并在离频边界前 4 TU 收紧步调；`awdld` 按 `peer_window_open` 门控固件 ADDBA 触发。
- **飞行模式 + 关闭 Wi-Fi 冷唤醒发送面板发现修复**：`Peers.java` 在冷启动 `open()` 遇到无可用组播网卡（`ENODEV`）时改为 `openWithRetry()`（按 `200 ms` 节拍最长等待 15 秒并由 `wakeNudged` 即刻打断），避免在 `AwdlPower.wake()` 拉起 `awdltun0` 前浏览线程永久退出；网卡刚就绪时补发新 tag BLE 敲门与 600 ms 二次 recall，同步加固 `rebind()` `socket == null` 恢复。

### 内核驱动与无线共存升级
- **149 窄频 Wi-Fi（20/40 MHz）超集 80 MHz 真 SCC + 蜂窝/MCC 驱动共存基础设施**：`target_if_vdev_mgr_tx_ops.c` 与 `wma_opairshare_pas_mgmt.h` 新增 `passthru_sta_149_wide`（`awdl-stack.sh` 装入驱动时自动启用），将 5745 MHz 窄频 STA vdev 容器升格为 `80 MHz / center1=5775` 超集而保持 AP 侧协商频宽不变，`RadioSession` 同步识别放行不再临时断网；一加 13 实测在 20 MHz 149 Wi-Fi 与 5G 移动数据双在线下，9.36 GB 大文件全程落盘均速 **79.19 MB/s**（空口 **85–88 MB/s**、**0 乱序**、不断网且零蜂窝唤醒）。同步在 `wma_coex.c` / `wma_opairshare_pas_mgmt.h` 补齐 `passthru_coex_mws_query` 五态 MWS 固件实时诊断、`passthru_coex_modem_mode` `0..4` 压制档位及 `passthru_mcc_quota` / `passthru_mcc_rtscts` 异频 5G MCC 动态配额运行时控制；`RadioSession` 修复连续传输 2.5 s 延迟恢复防抖与传输期零 `su` 冲突巡检竞态。
- **内核稳定性加固与高速收发优化**：`dp_rx.c` 修复 `dp_rx_sg_create()` 空指针防崩、`wma_opairshare_pas_mgmt.h` 移除冗余 `WQ_MEM_RECLAIM` 标志、`dp_rx.c`/`dp_rx_err.c` 新增 `opairshare_dp_rx_stats`、`dp_tx.c` 新增 `bulk_bw` 带宽遥测；`awdld` 将 `AF_PACKET` `RX_SLOT_CAP` 提升至 `12288`，增强高并发大文件突发接收缓冲余量。

### 驱动安装防护与诊断增强
- **崩溃日志自动抓取扩展（Minidump / Dropbox `LAST_KMSG`）与重复安装幂等加固（2026-12-19）**：
  - `DiagBundle.java`：除 `/sys/fs/pstore/` 外，自动扫描 `/data/oplus/log/DCS/de/minidump`、`/data/persist_log/DCS/de/minidump`、`/data/persist_log/TMP/kernel`、`/data/persist_log/kernel`、`/data/oplus/log/minidump`、`/data/vendor/ramdump` 及 `/data/system/dropbox` 下的 `SYSTEM_LAST_KMSG*`/`*panic*`/`*minidump*`，脱敏归档最新文件清单并自动提取文本/`tar.gz`/`.gz`/`.zip` 中的 `kmsg`/`dmesg`/`summary`/`panic` 片段（跳过大体积原始二进制镜像，命令超时放宽至 15 s）。
  - `tools/awdl-stack.sh`：`link_up()` 在调用 `wonder-ven feed` 前检测 `wonder0` + `wondertap0` + `carrier=1` 健康态，已在线时直接保留现存链路并补刷 `apply_tuning`（不再触发删建接口导致的 `-EPERM`）；`cmd_boot` 已替换驱动分支同步清理残留 `passthru_hot_suspend=1`。
- **开机自动加载驱动锁屏休眠与解锁秒级接管修复**：`BootModuleManager` 在 `opairdrop_boot/service.sh` 换装完 4 颗内核驱动后立刻调用 `awdl-stack.sh sleep`（`sleep rc=0`），消除重启未解锁期间 `wlan_passthrough` 唤醒锁常驻耗电，并支持无须升版本号自动升级旧版 `service.sh`；`App` / `BootModuleManager` / `BootDriverJob` / `MainActivity` 补齐冷启自动接管与提前解锁等待 `service.sh` 逻辑（绕开 ColorOS 拦截 `BOOT_COMPLETED` 导致首页停留在「本次未装」或重复跑 `boot`），`FeaturePage` 在接管窗口内显示「启动中」并平滑切换至「已就绪」。
- **冲突 Root 模块前置拦截（`rc=24`）**：`tools/awdl-stack.sh` 在清理旧栈与预检阶段扫描 `/data/adb/modules/*`（跳过自身 `opairdrop_boot` 及已禁用/待移除模块），发现竞品模块（如 `owly`）包含 `qca_cld3_peach_v2.ko` 或 `wonder.ko` 时立即安全中止（`CONFLICTING_MODULE_DETECTED`），避免直接卸载竞品驱动引发内核崩溃或 `rc=12`；应用内五语言提示自动点名冲突模块并指引禁用重启。
- **`rmmod EPERM` 精准区分（`rc=18`）与深度诊断采集升级**：`load_stack()` 捕获 `rmmod qca_cld3_peach_v2` 的 `Operation not permitted` / `Permission denied` 并上报专用 `rc=18`（不再误判为 HAL 占用 `rc=10`），五语言文案指引检查 Root 完整 Capabilities 与限制模块装卸的安全/隐藏模块；`dump_driver_diag()` 新增 `DIAG_PERM`（`uid`/SELinux/`CapEff`/`NoNewPrivs`/`modules_disabled`）与脱敏 `DIAG_ADB_MODS`；`DiagBundle` / `Diagnostics` 全面扩容现场采集，快照新增 `权限/内核门禁`、`Root模块`（自动标注含冲突 `.ko` 的 `[CONFLICT:ko]` 模块）、`已加载模块` 持有者列表、全量无线/聚合驱动参数（含 `passthru_sta_149_wide`/`passthru_mcc_quota`/`passthru_awdl_tx_he` 等）、`聚合/转发统计`（`opairshare_agg_stats`/`opairshare_wmi_action_fwd`）、`ko_sha`/`boot_mod` 状态与 `/proc/last_boot_reason` 异常重启原因，自动归档脱敏 `daemon/boot-module.log`，并将 `dmesg.log` 扩展至 600 行（新增 `Kernel panic`/`KCFI`/`vermagic`/`opairshare_wonder_provider`/`mac80211` 关键过滤）。

### 更新、界面与单平台隔离
- **首页「ColorOS 版本」图标重绘与设备信息图标去重**：新增 `IconView.COLOROS` 及三层悬浮琉璃叠片矢量图标 `ic_home_coloros.xml`（浅色 `#EC4899` / 深色 `#F472B6`，同步补齐 `IconView.coloros()` Canvas 绘制并兼容璃光 / COUI / Material 3 三套界面风格），原 8 针 SoC 芯片矢量拆分独立为 `ic_home_chip.xml`（`IconView.CHIP` / `@color/home_icon_chip`）专用于「处理器」行，消除首页设备信息卡中「处理器」与「ColorOS 版本」两行图标样式及配色重复。
- **平台感知应用内更新（`AppUpdater`）与浮窗交互细节优化**：切至 GitHub `/releases/latest` 自动跳过预发行版，SM8750 主分支仅匹配 `-sm8750.apk` 或兼容无平台后缀 `.apk`，防止单平台双分支并行发行时误推 SM8850 安装包；优化更新弹窗下载进度条底轨背景色为自适应中性半透明（浅色 `0x29000000` / 深色 `0x2EFFFFFF`），显著提升浅/深色卡片上的底轨对比度；应用内全部非选项悬浮窗（通知引导、保存路径/设备名输入、开机校验失败提示、诊断包导出回执、运行日志查看器及兜底提示框）统一设为点击空白处不关闭，保留下拉选项菜单点击空白处关闭体验。

## 1.0.6（2026-12-15）

### 内核驱动与纯驱动无线共存
- **修复 `opairshare_aux_stop()` 释放 `rtnl_lock` 死锁与 `wonder.ko` 全面加固**：修复 `qca_cld3_peach_v2.ko` 在持 `rtnl_lock` 期间误调 `rtnl_unlock()`/`rtnl_lock()` 导致与 `cfg80211`/`iw dev wonder0 del` 交错死锁（修复 Wi-Fi 断流与扫描卡死）；重编 `wonder.ko` 收敛 `wonder_configure_filter()` 支持掩码消除 `dmesg` 刷屏，并同步补齐 `wondertap_ops_rwsem` 读写锁、`wonder_top_filter_policy` netlink 策略、`dev_get_by_name()` 判空 + `strscpy()`、`rcu_read_lock()` 与 `skb` 判空保护。
- **纯驱动层 4G/5G 蜂窝共存升级**：修复 `WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM` 极性反转（传输活跃期置 `0` 禁用 4G 快速 FTDM、空闲恢复 `1`），默认启用 `passthru_coex_modem_mode=2`，并在 `wma_mgmt.c` 屏蔽 `QDF_PASSTHRU_MODE` 虚拟 BSSID 误报 `STA kickout`；彻底移除应用层断数据依赖，保持移动数据开启即可满速接收。
- **开机自启老版本自动迁移与加急调度修复**：`BootModuleManager` 在覆盖升级或启动时自动将老版本（`1.0.4` 及以前）残留的 `mode=job` 迁移为零挂载开机模块 `opairdrop_boot` 并接管开机状态；兜底 `BootDriverJob` 升级为 `setExpedited(true)` 加急调度（失败回退 `PRIORITY_HIGH`），解决 ColorOS 16 / Android 16 开机延后 1–2 分钟挂载驱动的问题；`tools/awdl-stack.sh` 修正 `guard` 启动顺序并重定向 `stdin`，`choose_radio()` 在 `wifi_before=0` 时不再白等 20 秒 Wi-Fi 状态超时。

### 全量批量零拷贝落盘、收发并发与交互优化
- **消除接收 100% 落盘卡顿**：`Publish.save()` 重构为 `tryBatchFastMove()` 三阶段批量同卷原子 `mv` 零拷贝落盘（取消 16 MiB 下限，任意大小与实况合成图全部走零拷贝，每 64 个文件合并为 1 次 `su` 调用，还原精确属主/权限/SELinux 标签后提交 `IS_PENDING=0`，异常无缝回退 512 KiB 流式拷贝；实机 9.36 GB 单文件约 102 ms 落盘）；保持流体云「n 个文件 · …」文案自然过渡至完成卡；debug 留副本 `keepStaged()` 增加 50 MiB 上限避免大文件二次拷贝。
- **后台接收时发送面板保活与页面回弹修复**：修复后台正在接收文件时打开发送面板导致在线对端被误清理的问题（`SendActivity` / `RadioSession`）；修复功能页卡片无法垂直滑动及一屏内从可点击行起拖无法触发纵向橡皮筋回弹的问题（`BounceScrollView`）。

### 诊断导出与兼容性
- **脱敏诊断包并行提速与内核崩溃留证**：`DiagSanitizer` / `DiagBundle` 升级并行脱敏与快速打包（10+ MB 多日日志约 1–2 秒导出完成），`dmesg` 过滤补充 `WARNING:` / `BUG:` / `Oops` / `Call trace:` / `hung_task` / `soft lockup` / 模块格式与符号不匹配等关键内核现场；`OshareIdentity` 统一改用 `Su.suBinary()` 兼容非标准 `PATH` 临时 Root。

## 1.0.5（2026-12-14）

### 内核驱动、唤醒与无线稳定性
- **修复 RX 热路径 `qcom_rx_wakelock` 异常唤醒**：移除 `dp_rx_packet_cbk_passthru()` 中冗余的逐包 `cds_host_diag_log_work()` 与 `qcom_rx_wakelock` 持锁（`wlan_passthrough` 已在 `wonder0` 存活期全程持锁），消除百万级热路径 PM 锁争用与耗电（实机 >4.6 GiB 接收期间 `qcom_rx_wakelock` 计数归零，息屏 10 秒后唤醒锁完整归零释放）。
- **修复 RX BA `rc=16` 竞态与长开机碎片化装驱动失败**：拦截 PASSTHRU AWDL RX ADDBA/DELBA 帧避免 `dp_rx_tid.ba_status` 竞态；`mac80211.ko` 将 `local->cvars` 由 `kcalloc()` 改为 `kvcalloc()`/`kvfree()`（允许回退 `vmalloc`），消除长开机内存碎片化导致的 `wonder.ko` 注册 `-ENOMEM`（`rc=16`）；`wonder` 修正 `configure_filter` 掩码；`awdl-stack.sh` 在拆除 `wonder0` 前先优雅退出 IBSS。
- **双 LMAC RXDMA 恢复与保守 5G 失明自愈守卫**：驱动在 `opairshare_aux_stop()` 恢复后无条件重建双 LMAC 常规 STA RXDMA 环并补齐 `powersave` 恢复；新增低开销保守 `heal-5g` 留证自愈守卫与 `5g-blind.log` 诊断采集。
- **后台接收多核与 cgroup 保护**：`awdld` 升级 `RX_DRAIN=48`、立即排空 `awdltun0` ACK、传输期自动将接收进程提权至 `top-app` 与根 `blkio` 并在唤醒后重设 `rps_cpus=fe`，切后台接收稳定保持 **65–67.5 MB/s**。

### 开机自动加载驱动与后台保活
- **零挂载点开机自动加载模块 + 三重硬件/内核安全校验**：新增 `BootModuleManager`，开启前强制校验处理器（`SM8750`/`sun`）+ 内核（`6.6.x-android15`）+ Wi-Fi 芯片（`WCN7861`）。检测到持久化 Root 管理器（Magisk / KernelSU / APatch）时自动部署零挂载点标准模块 `/data/adb/modules/opairdrop_boot/`（无任何分区挂载点，不干扰手动装卸，支持 OTA 换内核自动自禁、卸载 App 自动自清、覆盖升级自动增量同步载荷）；无管理器或临时 Root 自动降级为 `BootDriverJob` 广播兜底；修复休眠态误醒问题。
- **划掉任务卡片收发不断传**：`KeepAlive` 新增 `OplusAthenaAmManager.notifyAppKillReason`、`Process.killProcess` 与 `Process.killProcessGroup` 钩子，拦截 ColorOS 17 划卡触发的 `o-kill(40)` 软杀，传输途中划掉后台任务卡片不再中断传输。
- **发送面板秒级发现、取消即时销卡与流体云计数修复**：发送结束新增 15 秒暖窗并去重并发 recall（冷唤醒实测 **1.4 秒**显示对端）；`AwdlPower` 休眠态自动对账链路防空转；点击「取消接收」先降级前台再移除通知实现即时销卡零残留；修复传输中途关闭发送页导致流体云卡显示「0 个文件」的问题；`DriverSetup.unpack()` 报错补全文件名、异常类型与剩余空间。

### 多风格个性化与界面体验
- **三套界面风格与深度个性化**：设置页新增「个性化」，支持 **璃光 / COUI / Material 3** 三套界面风格、深浅色与颜色模式、悬浮/固定底栏切换、全局实时模糊、Material 3 动态取色与主题色板，以及跟随系统主题的适配桌面图标。
- **开屏与交互细节精修**：冷启动在窗口放大进场过程中即刻同步起绘双环；重构功能页「驱动」「传输与设备」与关于页「开源项目」合并卡片，重排开源许可阅读页；统一全页圆角箭头、行内垂直居中与弹窗/行按压圆角高亮。

## 1.0.4（2026-12-13）

### 吞吐与无线稳定性
- **HE80 256 帧聚合与零拷贝批量直投**：Wi-Fi 6 对端升级 256 帧 TX BA 与高优先级批量零拷贝发送路径（11ac 老机型自动保持 VHT80 + 64 帧兼容），实机稳态 **L3 69.8 MB/s / 纯 TCP 66.3 MB/s**，零丢包零重传。
- **窄频 5G Wi-Fi（20 MHz）接收提速**：恢复窄频 5G 冲突检测并默认开启「大文件临时断开 5G Wi-Fi」，收到 ≥50 MiB 文件请求即提前避让并重同步信道，20 MHz 5G Wi-Fi 环境下接收大文件稳态达 **68–71 MB/s**，传完自动重连。
- **修复接收期 6–20 MB/s 周期锯齿**：收发大文件期间自动暂停高频 BLE 刷新并将 BLE 广播降档至低功耗模式，驱动层补齐 ADDBA 去重与旧 REO 状态清理，8.7 GiB 连续接收恢复 **70–80.8 MB/s** 满速稳态。

### 界面材质、多语言与交互
- **全应用 5 语种适配**：支持 **简体中文、繁體中文、English（默认兜底）、日本語、한국어**，自动跟随系统语言并支持 Android 13+ 单应用语言切换，覆盖全部页面、通知、流体云、磁贴与系统级仲裁浮窗。
- **流体云进度条零延迟实时绘制**：移除系统流体云进度条 5 秒缓动动画并为应用豁免通知限频，刷新率提至 `20 Hz`、精度提升至千分位，进度条紧贴实时传输推进。
- **ColorOS 17 原生材质与动效统一**：
  - 关于页、开源许可页、发送面板返回按钮、系统级仲裁浮窗、应用内浮窗及卡片按钮全面采用 ColorOS 17 原生模糊、边光/内阴影与按压形变弹簧动效；
  - 底部导航栏采用原生描边与滑动跟手高亮；选项浮窗补齐橡胶跟手位移、胶囊追踪与跨项微震动；
  - 发送面板新增顶部透明 GPU 模糊层与双态上滑回弹（设备区柔性回弹、整面板高阻尼刚性上滑回弹）。
- **页面精简与新入口**：设置页「运行日志」一键导出脱敏诊断包，新增「群聊」入口；功能页精简「无线共存」「省电策略」「保存位置」单行文案。

### 包体瘦身、后台保活与可靠性
- **APK 体积直降 5.37 MB**：剥离 `mac80211.ko` 冗余调试符号（驱动压缩包体积从 5.93 MB 降至 0.56 MB），内核驱动同时完成多处无锁化、防卸载竞态与 16 槽位 TDLS 30 秒空闲 LRU 淘汰加固。
- **后台保活与唤醒体验优化**：`KeepAlive` 拦截非前台 `ReceiveService` 空闲停服并保护进程优先级；手动装驱动完成后自动按需休眠；进程重建时保留 5 秒 BLE 交接窗避免对端 iPhone 闪掉；修复冷启动「root 权限」偶发卡在「检测中」的问题。
- **全栈安全与诊断增强**：加固 `bplist` / `zip` 解码边界、JNI 异常清理、系统级广播调用方鉴权及脚本原子锁回滚；脱敏诊断包新增 `pstore` 上次崩溃日志采集，优化硬件预检防误判与应用内中文失败提示。

## 1.0.3（2026-12-12）

- **接收端剩余存储空间预检（对齐一加互传口径）**：在 `crates/ffi/src/serve.rs` 的 `Store::upload()` 拿到对端总大小（`TotalBytes` / `/Ask` 全量大小 / `Content-Length`）后、落盘写首字节前通过 `statvfs` 检查目标分区可用空间（`available < total`），空间不足时立即中止 `/Upload` 并由 `Explains.readable()` 弹出「隔空投送失败」流体云卡（附原因「本机存储空间不足，无法接收」）。
- **ColorOS 17 控制中心 2×1 / 2×2 磁贴副标题实时 `mm:ss` 倒计时**：新增 `TileUiHook`（复用 `FluidModule` 的 `com.android.systemui` 作用域，无需额外勾选），Hook `OplusQSHighlightTileViewLabelTextHandler.handleSpecialCases*` 放行 `AirdropTile` 的 `secondaryLabel`，并 Hook `OplusQSResizeableTileViewTwoXOne/TwoXTwo.updateLabelDescText*` 对跳秒中的 `mm:ss` 改用 `TextSwitcher.setCurrentText()` 原地更新 + `tnum` 等宽数字，消除整串闪烁；`AirdropTile` 仅在控制中心展开时按秒刷新，收起即停。
- **驱动 `link_up` 遇到 `EINVAL` 自动全量重绑**：`tools/awdl-stack.sh` 在 `ip link set wonder0 up` 报 `EINVAL` 时触发完整重绑恢复。
- **应用层无线共存精细化（`RadioSession`、`SendActivity`、`Listener`、`CoexArbiter`、`HotspotState`、`FeaturePage`）**：
  - 发送端开启「异频 5G 传输期独占射频」后，由点击设备即断网改为对端同意 `/Ask`、真正进入 `/Upload`（`Native.Progress.SENDING`）再断网，拒绝/超时零断网；
  - 收发两端新增 **10 MiB** 门限，`< 10 MiB` 小文件直接走驱动层 MCC 共存不触发 2–4 秒 Wi-Fi 断网重连；
  - 接收端在字节收完 `meter.close()` 后即提前释放传输期独占，早 1–3 秒恢复 Wi-Fi（不等 `Publish.run()` 搬运与实况封装）；
  - `HotspotState` 广播回调中的 `CoexArbiter.isHotspotHardConflict()` 全部异步化至 `CoexArbiter.IO`，消除主线程同步 `su -c iw dev` 阻塞；`RadioSession.isDown()` 优先无 root 直读 `/sys/class/net/wlan0/flags` 并清理残留死代码 `pollShareSettled()`。
- **AWDL 睡眠唤醒与 BLE 省电策略升级（`AwdlPower`、`BleWakeScanner`、`Peers`、`FeaturePage`）**：
  - `AwdlPower` 新增 `BluetoothAdapter.ACTION_STATE_CHANGED` 监听，关蓝牙再重开蓝牙后自动恢复 BLE 硬件过滤省电待机并补发广播；
  - `BleWakeScanner` 新增 **RSSI ≥ -78 dBm** 近距离门限（减少公共场所远距陌生 Apple 设备误唤醒）与 **15 秒低延迟分段降档**（亮屏/开接收/重开蓝牙前 15 秒 `SCAN_MODE_LOW_LATENCY`，之后自动降回 `SCAN_MODE_BALANCED`）；
  - 活跃传输与打开发送页期间自动暂停 BLE 扫描；收完文件后将剩余唤醒窗收敛至 15 秒；BLE 待机到期改用 300 ms 快睡；唤醒时与 `awdl-stack.sh wake` 并行拉起 BLE 广播；发送页空列表 mDNS 查询 10 秒后由 300 ms 自动退避至 1000 ms；省电策略文案统一改为「Apple 设备」。
- **临时 Root `su` 路径自动探测与诊断增强（`Su`、`DriverSetup`、`RootInfo`、`Diagnostics`）**：`Su.suBinary()` 在默认 `PATH` 找不到 `su` 时自动探测常见临时 root / KSU / APatch / Magisk 绝对路径；`Diagnostics` 改走 `Su.sh()` 并在无 root 时显式输出失败明细。
- **驱动板块全面加固（临时 Root / 软重启 / 安装前预检 / 失败干净回滚，`awdl-stack.sh`、`DriverSetup`、`BootDriverJob`、`StackState`）**：
  - 临时 Root 兼容：`DriverSetup` 在装驱动前重置 `su` 缓存并在非零退出且无脚本输出时显式提示「Root 授权未通过或已失效」；`awdl-stack.sh` 新增 `insmod_safe()` 在 SELinux 拒绝私有目录加载时自动暂存 `/data/local/tmp/opairdrop-ko/` 重试并清理；
  - 软重启适配：`BootDriverJob` 校验 `awdltun0` 存活状态（`boot_id` 不变但隧道已死时自动走短路径重建），`cmd_boot` 短路径补齐 `ensure_tun_route`，`waitForWlan0()` 兼容收紧 `/sys` 权限的 ROM；
  - 预检与干净后撤：动 Wi-Fi / `rmmod` 前校验 `.ko` 完整性（`rc=20`）、GKI KMI `vermagic` 兼容性（`rc=21`）以及硬件平台 `sun` + WCN7861 PCI ID `17cb:110e`（`rc=22`），并动态定位原厂模块路径；`restore_drivers()` 改为 best-effort 回滚确保必定恢复 HAL 与 Wi-Fi；`wifi_wait`/`load_stack` 失败补齐 Wi-Fi 恢复与 `guard`/锁清理，`cmd_guard` 自动清理死 PID 残留的 `boot-running` 并在检测到 App 卸载时主动停 `awdld` 退出；脚本 5 个 root 入口固定输出 `STACK_SCRIPT_BEGIN` 供 `DriverSetup` 精准判定 Root 失败。
- **实时诊断日志与电源状态机重构（`DriverSetup`、`FeaturePage`、`Diagnostics`、`Log`、`AwdlPower`）**：
  - `DriverSetup` 逐行实时落盘驱动脚本输出（保留每步真实时间戳），`dump_radio_snapshot()` 补充 `DIAG_STA`（STA 频段/速率/标准/MLO），导出诊断快照自动附带过滤后的最近 20 行驱动 `dmesg`；日志默认保持 `debug` 且不做单日体积封顶（保留最近 7 天自动清理）。
  - `AwdlPower` 收敛为单锁 `State` 枚举状态机（`AWAKE / SLEEPING_OUT / SLEEPING / WAKING`）并剥离 `needAwake()` 的 `BleWakeScanner.sync()` 副作用，消除多线程竞态；冷启动 `install()` 按 `awdltun0` 与驱动就绪态自动对齐 `SLEEPING`/`AWAKE` 并异步裁决，修复进程重启后内存态停留在 `AWAKE` 导致开个人热点误弹仲裁窗的问题；`HotspotState` 反向仲裁判据收敛为真实业务活跃态（接收运行/开关、活跃收发、发送面板打开），不再把休眠防抖尾巴误判为活跃。
- **`awdld` 零 `su` 休眠/唤醒控制通道与内核脚本去重（`awdld.rs`、`awdl-stack.sh`、`DriverSetup`、`tools/kernel/`）**：
  - `awdld` 复用 `--ctl` `inotify` 监听 `files/power-req`（`sleep <seq>` / `wake <seq>`）并回写 `files/power-state`，在进程内完成接口拆建（`sleep-iface` / `wake-iface` / `post-wake`）与纯阻塞休眠 `poll([ctl_fd], -1)`，免去每次亮息屏/BLE 唤醒 fork `su`（守护未运行时自动回退 `su`），实测休眠 `~489 ms`、唤醒 `~1.39 s`。
  - 合并 3 份重复 `wondertap.h` 与 `tools/kernel/` 构建脚本为单一源头，`awdld.rs` 新增 CLI/控制协议单元测试。
- **修复接收 iPhone 实况照片播放无声（`QuickTimePcm`、`MotionPhoto`、`VideoMirror`）**：
  - 根因：iPhone 原生实况 `.MOV` 常带 QuickTime v2 `lpcm` 线性 PCM 音轨，Android `MediaExtractor` 将其报成 `application/octet-stream` 导致重封装与前置翻转均丢弃音轨。
  - 新增 `QuickTimePcm` 纯字节解析 `lpcm`/`sowt`/`twos`/`in24`/`in32`/`fl32`/`raw ` 并经 `MediaCodec` 编码为 AAC-LC（128 kbps）混流进 MP4（原生 AAC 仍零重编码直通），同时覆盖后置重封装与前置翻转链路并补齐单元测试（含真实 `apple.mov` 样本）。
- **工程结构整理与线程池统一（`AppExecutors`、`PeerProber`、`OshareIdentity`、`SendIntents`、`tools/dev/`）**：
  - 新增 `AppExecutors` 统一命名 daemon 线程池，收拢 14 个类中的 25 处零散 `new Thread(...)`；从 `Peers.java` 拆出 `PeerProber` 与 `PortProbe.warm()`（减 670 行），从 `SendActivity.java` 拆出 `OshareIdentity` 与 `SendIntents`（减 ~250 行）。
  - 归档开发/抓包脚本至 `tools/dev/`，删除不参与编译的 `kernel/source/driver/legacy/`，精简 `DriverSetup` 重复解析逻辑并补充 `DriverSetupTest` / `AwdlPowerTest` / `QuickTimePcmTest`（Android 单元测试增至 120 项）。
- **控制中心磁贴展开面板与移除常驻通知（`TileUiHook`、`AirdropTile`、`ReceiveModeReceiver`、`ReceiveService`、`AwdlPower`、`StackKeeper`）**：
  - 控制中心「隔空投送」磁贴支持展开切换接收模式（接收关闭 / 所有人 10 分钟），行内字号字重（`15sp` / `13sp` 常规）、配色（`#E6FFFFFF` / `#8AFFFFFF`）、分隔线（`0.33dp` / `#33FFFFFF`）及右侧 `24dp` 单选圆环（选中 `#FF1A8CFF` 实心圆 + `6dp` 白芯、未选中 `9.2dp` 半径 / `1.3dp` 描边 `#4DFFFFFF`）完全对齐一加互传原生 `layout_oshare_inline_view` 规格，并与首页实时同步；
  - 移除接收服务常驻通知，保持通知栏清爽（邀请、传输进度与结果流体云/通知不受影响）；
  - 功能页新增「通知管理 → 流体云自动关闭」开关（默认关闭），开启后发送/接收完成卡弹出 5 秒自动销卡，手动关闭或覆写时自动取消旧定时器。
- **首页图标重绘与发送面板交互精修（`IconView`、`HomePage`、`SendActivity`、`SendPanel`、`SendViews`、`GlassDialog`）**：
  - 重绘首页 11 枚矢量图标，优化首页与发送面板文案、返回按钮左对齐与分隔线；
  - 移除发送面板窗口级 `FLAG_DIM_BEHIND` 全屏压暗，改为仅在毛玻璃内部叠加 35% 自适应罩层（浅色 `0x59F2F3F5` 灰白亮罩、深色 `0x59000000` 黑色暗罩），同步增强「本设备：…」文字对比度；删除文件数量/大小副标题行，选择已删/失效文件时弹出「无效文件，请重新选择」Toast 并自动关闭；
  - 浅色模式发送面板顶缘升级为双层边界（外侧 `0.75 dp` 暗描边 + 内侧 `1.0 dp` 白高光，沿顶角淡出）并配单次高斯柔化外阴影（`EdgeShadow`，`clipOutPath` 挖空内部无多层色带）；返回按钮新增跟随 `BevelCircle` 上下光效淡化的单层柔护外阴影（`BevelHalo`），深色模式保持不变；设备列表区域顶部与分隔线视觉间距增至 2 倍（`ScrollView` 顶部留白 `8 dp`，总视觉间距由 `8 dp` 增至 `16 dp`）。
- **发送面板防闪烁修复与 AWDL 睡眠唤醒全链路提速（`LivenessState`、`PeerProber`、`Peers`、`SendActivity`、`AwdlPower`、`SendSession`、`Announcer`、`Listener`、`awdl-stack.sh`）**：
  - 针对 iOS 接收端 ~20 s 硬换班机制，将二次 BLE 补敲由依赖探测回调改为独立 **480 ms** 定时器并将事件冷却降至 **350 ms**，`VERIFY_WINDOW_MS` 压回 **1,500 ms**（锁屏/离场不可达 2 次 ~1.0 s 快退），实测连续换班 **233–234 ms 无感唤醒、0 闪烁**；
  - 修复关闭 Wi-Fi 时的休眠/唤醒异常及息屏时发送面板未释放导致的 AWDL 不休眠；
  - `awdl-stack.sh` 唤醒热路径跳过 `settings get`（省 ~300–500 ms）与 `wait_sta` 并异步化 `post-wake` 杂项；`Peers` 增加刚切上 `awdltun0` 前 2 秒 `deaf` 冷同步保护；`AwdlPower` 增加亮屏/解锁 **8 秒预热唤醒** 与关闭发送面板 **5 秒 BLE 扫描交接窗口**（消除关面板瞬间先睡发撤回再被对端敲醒导致的 iPhone 侧闪掉）。
- **一键导出脱敏诊断包与运行日志压缩导出（`DiagSanitizer`、`DiagBundle`、`Diagnostics`、`SettingsPage`、`.github/ISSUE_TEMPLATE/bug_report.md`）**：
  - 新增 `DiagSanitizer` 与 `DiagBundle`，在设置页「日志与诊断包」提供**一键导出脱敏诊断包**（`opairdrop-diag-YYYYMMDD-HHmmss.zip`），单次 Root 探测打包脱敏环境快照（含硬件平台/PCI ID/`lsmod`/`passthru_*`/`stack-state`/路由）、过滤后内核 `dmesg.log`、`daemon/` 守护日志（`awdld.log`/`guard.log` 及可选 `hans.log`/`netfix.log`）、脱敏 `settings.conf` 与全部留存运行日志（纯 `.log` 后缀，杜绝 `.log.txt` 双重后缀），无 Root 时仍优雅降级完成导出。
  - 「导出日志」升级为单包 ZIP 压缩导出（`opairdrop-logs-YYYYMMDD-HHmmss.zip`，保留多日纯 `.log` 原始日志），与脱敏诊断包共用毛玻璃完成弹窗并支持「立即分享」；单日志导出 `MediaStore` MIME 修正为 `application/octet-stream` 防止系统追加 `.txt`。
  - 补充 GitHub Bug Report Issue 模板与 `DiagBundleTest` 单元测试（Android 单元测试增至 125 项）。
- **复核加固：诊断隐私、驱动栈互斥与唤醒退避（`awdl-stack.sh`、`DriverSetup`、`AwdlPower`、`Diagnostics`、`DiagSanitizer`、`ReceiveModeReceiver`）**：
  - `DIAG_STA` 只取连接状态、频率、Wi-Fi 标准、RSSI、速率和是否 MLO，不再把 SSID、BSSID、MAC、IP 写进日志；「复制诊断」整段经过 `DiagSanitizer`，并补上 `connected to "<SSID>"` 与 config key（`"<SSID>"wpa2-psk`）两种写法的脱敏（用本机真实 `cmd wifi status` 输出验证无残留）。
  - `ReceiveModeReceiver` 要求发送方持有 `STATUS_BAR_SERVICE`（只有 SystemUI 有），其他 App 不能再用一条广播把接收打开成「所有人」。
  - `awdl-stack.sh` 新增驱动栈互斥锁：boot / stop / sleep / wake 以及 `awdld` 调用的 sleep-iface / wake-iface 同一时刻只跑一个，拿不到锁以 `rc=23`（`STACK_BUSY`）退出、不写回执；guard 在锁被占用时不再 revive；`link_up` 每个失败出口写明原因。`awdld` 已应答的 power-req 超时后不再回退 `su`，序号以 `power-req` / `power-state` 里已有的值为下限。`awdld` 的 sleep-iface 失败（如被锁拒绝）后，下一次 sleep 请求会重做 sleep-iface，不再直接回「sleeping」而让 wonder0 一直开着。
  - `AwdlPower` 唤醒连续失败按 30 秒、2 分钟退避，第 3 次后暂停自动唤醒，直到手动打开接收、打开发送页或重装驱动；`su` 回退的 wake/sleep 逐行写入日志。
- **修复接收期 BA 误重协商、老机型 TX TID 5 掉聚合与接收期发送面板掉设备（`qca_cld3_peach_v2.ko.gz`、`dp_tx.c`、`awdl-stack.sh`、`awdld.rs`、`PeerProber.java`）**：
  - **消除接收期 TCP ACK 误触发 TX BA 重协商（`dp_tx.c`）**：接收文件期间回传的 ~100 B 稀疏 TCP ACK 天然为单帧 PPDU，此前会每 10 秒触发 `opairshare_dp_u_unaggr_streak >= 64` 执行 `DELBA + 10ms + ADDBA`（83 秒内触发 11 次）拖慢接收。现仅对 `tx_len >= 1024` 载荷帧计入未聚合连击，实测 iPhone XS Max → 一加 13 接收稳定 **53.3–61.8 MB/s**（`OPAIRSHARERAWDROP=0`）。
  - **TX 默认切至 `TID 0`（BE），修复 802.11ac 老机型发送不聚合（`awdl-stack.sh`、`awdld.rs`）**：实测 iPhone XS Max 忽略 `TID 5` 上的 TX Block Ack（21.8 万帧 `aggr_ppdus=0`、仅 ~1 MB/s），切至 `TID 0` 后立即开启硬件聚合（单 PPDU 均 38.6 帧、峰值 57 帧，3 秒发出 9.17 万帧 ≈ 45 MB/s）。同步修改 `awdl-stack.sh`（`TUNE_INSMOD` 与 `TUNE_RUNTIME`）及 `awdld.rs` `ADDBA_PARAM`（`"all:5"` → `"all:0"`）。
  - **修复接收期打开发送面板掉对方设备（`PeerProber.java`）**：iOS 向本机发送文件期间会主动关闭自身 `8770` 端口；`recallOne()` 遇到 `host.isBusy() && PortProbe.refused(why)` 时不再把 `ECONNREFUSED` 判为离场而是继续展示为可达，`verifyStep()` 标 `gone=true` 前在锁内复核 `host.isBusy()`。
- **修复 iPhone → 一加 13 接收偶发掉速、TLV 12 动态偏移嗅探与同频窄带宽共存漏判（`qca_cld3_peach_v2.ko.gz`、`dp_rx.c`、`wma_opairshare_awdl_target.h`、`RadioSession.java`）**：
  - **消除满载 1541 B 原始 802.11 帧误丢（`dp_rx.c`）**：`opairshare_pas_raw_admit()` 此前线性长度上限硬减 `7` 字节（`1664 - 120 - 7 = 1537`），导致合法满载 `1541 B` 帧偶发触发 `OPAIRSHARERAWDROP: why=lin_len` 并引发 TCP 瞬时塌缩（`52.7 → 4.0 MB/s`）。改为读取真实 `l3_pad`（`hal_rx_msdu_end_l3_hdr_padding_get()`）并与 `qdf_nbuf_len + qdf_nbuf_tailroom` 精确校验。
  - **修复 AWDL TLV 12 对端 HE 能力动态偏移解析（`wma_opairshare_awdl_target.h`）**：`opairshare_awdl_sniff_peer_he()` 不再硬编码 `body[13..14]`，改为按 TLV 12 `flags` 位图动态推进偏移（兼容 47 B 真实 Apple 帧，准确识别 11ax `ext_flags=0x117d` 与 11ac `ext_flags=0x107d`），首次识别或变更时输出 `OPAIRSHAREHECAP` 诊断日志。
  - **异频 5G Wi-Fi 传输期独占精调（`RadioSession.java`、`FeaturePage.java`）**：不限制带宽，仅针对非 149 信道 5G Wi-Fi（含 DFS，`5000–5954 MHz`）触发按需独占，放行 2.4G / 6G / 149 信道 Wi-Fi（任何带宽）；大文件触发门限由 `10 MiB` 提升至 **`50 MiB`**，并精简功能页「无线共存」行副标题、细化浮窗 Wi-Fi 说明文案。
- **TX Wi-Fi 6 HE80 默认启用、按对端 MAC 动态兼容老机型、TCP 缓冲调优与接收期发送面板防掉线（`qca_cld3_peach_v2.ko.gz`、`wma_opairshare_awdl_target.h`、`wma_mgmt.c`、`wma_utils.c`、`awdl-stack.sh`、`Peers.java`）**：
  - **HE80 默认开启与老机型自动兼容**：补齐 `16 µs` PE padding（`DEFPE=4` / `peer_ppet=0x38e38`）、`1x LTF + 0.8µs GI`、`32BITBA=1` 与 `fake_bss` 对齐后，`passthru_awdl_tx_he` 默认升为 `3`（实测最高 **112 MPDU/PPDU** 聚合，一加 13 → iPhone 15 Pro 稳定 **55.5–56.9 MB/s**、峰值 **67.8–81 MB/s**，→ iPhone 13 稳定 **54.1 MB/s**、硬件丢包 `0.0186%`）；同时驱动被动嗅探对端 AWDL TLV 12（`Data Path State`）能力位并按 MAC 缓存，Wi-Fi 6+ 机型自动协商 HE80、802.11ac 老机型（iPhone XS/XR/X/8/7 等）自动回退 VHT80。
  - **TCP 发送缓冲与 TUN 队列调优**：`tools/awdl-stack.sh` 在 `cubic + fq` 基础上持久化 `net.core.wmem_max=16777216`、`net.ipv4.tcp_wmem="524288 2097152 16777216"` 与 `awdltun0 txqueuelen 1000`，停止栈时完整还原原值。
  - **修复接收文件后发送面板瞬间掉设备**：`Peers` 在活跃传输期间暂停 `deaf` 重开 mDNS 套接字，并在传输结束时刷新在册设备存活时间戳与探测计数，避免接收刚结束时附近 iPhone 被误判过期移除。
- **内核驱动 7 项吞吐、稳定性与 Wi-Fi 6 TX 协商优化（`qca_cld3_peach_v2.ko.gz`、`dp_tx.c`、`wma_opairshare_awdl_target.h`、`wma_opairshare_pas_mgmt.h`、`wlan_hdd_opairshare_aux_rx.h`、`wlan_hdd_opairshare_awdl_rx_dedup.h`、`wlan_hdd_wondertap.c`）**：
  - **TX BA 掉聚合自动自愈**：持续单播发送连续 `>= 64` 个未聚合 PPDU 时自动调度工作队列执行 `DELBA + ADDBA(buf=64)`（每 peer 10 s 冷却，支持 `passthru_awdl_ba_auto_reneg` 实时开关），自愈偶发 BA 未建成导致的发送掉速。
  - **TX 协商速率升级（实验开关 `passthru_awdl_tx_he`）**：远端 AWDL peer 关联新增运行期可写参数 `passthru_awdl_tx_he`（默认关闭走全速 VHT80，实测一加 13 → iPhone 15 Pro 发送 **55.3 MB/s**、硬件丢包 `0.0018%`、平均 37 MPDU/PPDU；设为 `1` 可测试 `11AX_HE80` + 2×2 MCS 0–11，待后续补齐 PE padding / fake BSS 对齐后再评估默认开启）。
  - **TX/RX 热路径减负**：稳态 `NATIVE_WIFI` DP TX 跳过冗余 `cds_packet_alloc(~10 KB)` 与二次全帧拷贝，`opairshare_target_learn()` 增加已学习 peer 快速返回；RX 去重缓存由 147 KB 关中断全包拷贝重构为 2.5 KB L1 友好紧凑键表且仅 Retry 帧查表。
  - **生命周期与容量加固**：修复 `opairshare_aux_inject_mgmt()` RCU 卸载竞态与 `opairshare_pas_rx_auto_start()` 失败时的辅助监听泄漏；AWDL 目标 peer 槽位由 8 扩至 16 并新增 `full=`/`ba_reneg=`/`tx_he=` 状态诊断。

## 1.0.2（2026-12-10）

### 吞吐突破（双向 45–65 MB/s 硬件 A-MPDU）
- **零固件修改打通 WCN7861 原厂 `amss20.bin` 硬件 TX A-MPDU（发送提速 2.5×–3×，从 ~17 MB/s 跃升至 47–51 MB/s）**：
  - **架构突破**：由 `AP RAW` 切换至 `STA (2) + TDLS (2) + NATIVE_WIFI (1)` 路径（TDLS 空口天然 `ToDS=0, FromDS=0` 且 `BSSID=00:25:00:ff:94:73`，与 Apple AWDL 帧头逐比特一致），在不修改任何固件字节的前提下激活 WCN7861 TQM 硬件 A-MPDU（实测单 PPDU 最大聚合 `139` 帧，硬件 ACK 率 **99.0%**）。
  - **两项核心驱动修复**：① 置 `passthru_sta_action_rx=0` 释放被主机监控环抢走的 `ADDBA_RESP`，让固件自主完成 TX Block Ack 协商；② 在 `wma_mgmt.c` 与 `wlan_hdd_opairshare_aux_rx.h` 中新增 `opairshare_aux_inject_mgmt()`，将 `WMI_MGMT_RX` 上送的 AWDL Vendor Action（`Category=127, OUI 00:17:f2`）补 16 B radiotap 头转发至 `wondertap0`，实现 BA 协商与 AWDL 发现双通。
  - **修复 `dp_tx=1` 绕过 `ackfilter` 导致的 RX 掉速**：`tools/awdl-stack.sh` 默认固化 `passthru_awdl_dp_tx=2`、`passthru_awdl_collect_us=0`、`passthru_awdl_ackfilter=1`，保留冗余 TCP ACK 过滤（避免 `awdld --burst 4` 4 倍 ACK 灌爆队列）同时跳过软件 A-MSDU 零延迟直交硬件 A-MPDU。
  - **实机验证（OnePlus 13 ↔ iPhone）**：2.4G DBS 发送 991.1 MB（20 文件）耗时 **20.8 s**（均速 **47.6 MB/s**、5s 持续 **49.5 MB/s**），关 Wi-Fi 发送 991.6 MB 耗时 **21.4 s**（均速 **46.4 MB/s**、5s 持续 **50.9 MB/s**）；接收 671.7 MiB 峰值 **64.8 MB/s**（2.4G DBS）/ **50.0 MB/s**（关 Wi-Fi）。
  - 完整逆向过程、证伪路线与参数归档至 [`docs/WCN7861-HW-AMPDU-REVERSE-ENGINEERING.md`](docs/WCN7861-HW-AMPDU-REVERSE-ENGINEERING.md)。
- **接收端稳定性与落盘修复**：
  - `RadioSession.isTransferring()` 联动 `Peers`，接收大文件期间同样暂停后台 8770 探活与单播催问，消除 RX 过程中偶发的短暂掉速。
  - `Publish.numbered()` 在 MediaStore 默认 32 次同名编号耗尽后追加短时间戳兜底候选名，避免重复接收同一文件时触发 `Failed to build unique file` 落盘失败。

### 发现与体验
- **打通 OnePlus 13 ↔ PC `nekodrop`（Non-QoS 802.11 Data 帧）互见与高速互传**：
  - **根因**：PC `nekodrop` 发送的是 Non-QoS Data 帧（`FC=0x0008`，24 字节 802.11 头），而 iPhone 发送的是 QoS Data 帧（`FC=0x0088`，26 字节头）。`wondertap0` 收包时先由 `ptype_all` 给 `awdld` 的 `AF_PACKET` 套接字塞入共享线性缓冲区的 `skb_clone()`，紧接着 `wonder.ko`（`mac80211.c`）仅做了 `skb_share_check()` 未解克隆线性缓冲区便送入 `ieee80211_rx_ni()`；mac80211 的 `ieee80211_data_to_8023_exthdr()` 对 24 字节 Non-QoS 头在 `o+10..o+16` 原地写入 802.3 目的 MAC（本机 MAC），把共享缓冲区中的 `Address 2 (SA)` 覆写成本机 MAC，导致 `awdld` 将对端全部数据包误判为 `rx_echo` 丢弃（实测 10s 内 `+32` 帧 1:1 全部落入 `echo`）。
  - **修复**：在 `kernel/source/wonder/mac80211.c` 的 `wonder_rx_adhoc_handler()`（`wonder_fill_rx_status()` 之后）与 `wonder_rx_80211_frame()` 送入 `ieee80211_rx_ni()` 前，对 `skb_cloned(skb) && ieee80211_is_data(hdr->frame_control)` 调用 `skb_unclone(skb, GFP_ATOMIC)`，确保 mac80211 仅修改私有副本、零污染 `awdld` 抓包队列；同时在 `crates/awdl/src/link.rs` 新增 `note_data_peer()` 粘性保护，防止多设备同时在线时后台小包（mDNS / 探测 `< 512 B`）抢占活跃大流量对端的 AWDL 锚点。
  - **实机验证**：热替换 `wonder.ko.gz` 后，OnePlus 13 立即发现 PC `nekodrop`（`DESKTOP-0OSMHUV`），`awdld` `rx` 计数升至 `43,194` 帧（`echo` 仅 3 帧），实测发送 **939.1 MB** 文件一次完成，峰值速率 **41.8 MB/s**。
- **修复 iPhone 轮换 AWDL MAC 或首次发现新设备时发送面板长达数十秒空白的 DMS ↔ `dp_tx` 建表死锁**：
  - 根因：`awdld` 开启 L2 DMS 后把出站 mDNS 查询封装为单播发往对端 MAC，但驱动 `opairshare_target_learn()` 此前仅识别 TCP（`next_header == 6`），导致无历史 TCP 连接的新 MAC 无法进入 `dp_tx`、被迫回退至 AP 模式 WMI 管理桥并被固件以 `status=1`（`DISCARD`）丢弃约 `83.7%`。
  - **双管齐下修复**：① 用户态 `crates/awdl/src/link.rs` 在向未建表的活跃 DMS 对端发送首个单播包前，主动发 1 个 60 字节无害 IPv6/TCP RST 预热帧（RFC 9293 §3.10.7，对端静默丢弃），兼容存量驱动在 ~4 ms 内拉起 `dp_tx`；② 驱动 `wma_opairshare_awdl_target.h` 同步放行单播 UDP mDNS（`next_header == 17` 且端口 `5353`）触发 `opairshare_target_reserve()`。实机轮换新 MAC 复测：WMI `status1` 丢包由 `29,521` 降至 **`0`**，对端唤醒 AWDL 后发现耗时由 **35.5 s** 缩短至 **~310 ms**。
- **修复 iPhone 在发送面板偶发闪退回弹，并提速关闭 AirDrop 后的清屏响应**：
  - 修复 iOS 在「所有人（10 分钟）」下每 ~20.8 秒自然会话到期关闭 8770 并偶发 mDNS `TTL=0` goodbye 导致的 0.5–5 秒闪烁离场：`Peers.absorb()` `case "gone"`、`watch()` 与 `knock()` 首次 `ECONNREFUSED` 统一交由 `beginVerify()`，暂留上屏、0 ms 立即触发新 3 字节 tag 的 BLE reknock，并通过 `ScheduledExecutorService` 在 `1,150 ms` 复核窗口内每 `250 ms` 精准探测 8770（`LivenessState.verifyNextDelayMs()`，`PortProbe.VERIFY_TIMEOUT_MS=600 ms`），自然休眠 100% 无感唤醒（零闪烁），真正关闭 AirDrop 约 `1.2 s` 内确认并立刻清屏；同时修复 `Peers.ready()` 排除已隐藏对端，并收紧 `WATCH_EVERY_MS=250 ms` / `KNOCK_EVERY_MS=350 ms`。
  - `SendActivity` 事件驱动 `onPortRefused()` 后自动顺延周期性 `bleRefresh` 消除背靠背 BLE 停启抖动；最后一台设备离场回到雷达态时立刻将 BLE 轮换切回 `2.0 s` 空态快档（`BLE_REFRESH_EMPTY_MS`），加快关闭后重开 AirDrop 的回屏速度。
- **发送面板 5 类设备矢量图标重绘**：按统一立体高光与双色主题重绘 `ic_peer_{iphone,ipad,macbook,imac,other}`（`c5ea91d`），并修正 `SendActivity.preview(5)` 覆盖全部 5 种图标形态。

### 无线与共存
- **全栈省电与去 Shell 轮询架构升级（方案 C + D + E）**：
  - **去 Shell 化速率控制（`crates/awdl/src/bin/awdld.rs`）**：将原 `awdl-stack.sh ratewatch`（每秒约 10 次 fork/exec 的后台 shell 循环）收编进 `awdld` 进程内 `RateController`（直读 `/sys/class/net/awdltun0/statistics/{rx,tx}_bytes` 与内存 `peer_map`，仅在宽/窄带宽切换时调用一次 `wonder-ven` 并在退出时自动复位 `passthru_coex_modem_active=0`）；同时通过 Linux `inotify` 监听 `--ctl` 目录，取消 `awdld` 主循环 50 ms 固定空转上限，`start_daemon()` 唤醒轮询步进收紧至 `0.2 s`。
  - **休眠态零轮询（`awdl-stack.sh`、`StackKeeper.java`）**：`cmd_guard` 在检测到 `stack-sleeping` 时立即退出而不再每 2 秒轮询；`StackKeeper` 在 `AwdlPower.sleeping()` 期间挂起于 `wait()`，仅由 `nudge()` / `unwatch()` 唤醒。
  - **BLE 硬件敲门按需唤醒与待机降功耗（`BleWakeScanner.java`、`AwdlPower.java`、`BleRadio.java`、`FeaturePage.java`、`Notices.java`）**：功能页新增独立 **「省电策略 → BLE 按需唤醒（省电）」** 开关（默认打开，并将 `BLUETOOTH_SCAN` 合并进「附近设备」权限申请；无权限或关蓝牙时自动无缝退回亮屏常醒），亮屏接收待机时仅由蓝牙控制器硬件过滤扫描 Apple `0x004c / 0x05` 敲门广播、保持 5 GHz AWDL 与内核唤醒锁休眠，检测到附近 iPhone 打开分享面板时秒级拉起 AWDL（45 秒活跃窗口，自动续期）；接收端 BLE 广播 5 秒后自动退避至 `BALANCED / MEDIUM` 省电档。
- **覆盖升级一键更新驱动与交互细节统一（`DriverSetup.java`、`awdl-stack.sh`、`HomePage.java`、`FeaturePage.java`、`SendActivity.java`、`strings.xml`）**：
  - 换驱动成功写入 `.ko` SHA-256 指纹（`files/stack-ko-sha`），从 `v1.0.0`（`/data/local/tmp/opairdrop`）或 `v1.0.1` 覆盖升级到 `v1.0.2` 后首页与功能页自动提示 **「检测到新版内核驱动 / 更新驱动」**，点击一键自动卸旧装新并清理旧目录。
  - 控制中心磁贴与系统分享面板入口统一命名为 **「隔空投送」**；优化发送面板底部提示文案。
- **全场景无线共存升级（Phase 0 / Phase 1 / Phase 3 实机通过，Phase 2 驱动就绪，详见 [`docs/COEXISTENCE-MASTER-PLAN.md`](docs/COEXISTENCE-MASTER-PLAN.md)）**：
  - **Phase 0（休眠态零干扰）**：修复 `awdl-stack.sh cmd_sleep` 与 `wlan_hdd_wondertap.c` 错误清理路径（`session_added` / `mgmt_started` 保护），休眠时拆除 `wonder0` 与 `opairsharerx0` 并归还 `policy_mgr` 会话，不残留 `PM_PASSTHRU_MODE` / `QDF_MONITOR_MODE`。
  - **Phase 1（关 Wi-Fi + 5G 蜂窝 MWS Coex 驱动级治理）**：新增运行时参数 `passthru_coex_modem_mode`（默认 `1`），在高速传输期动态下发 `WMI_MODEM_POWER_STATE_CMDID(OFF)` 临时暂停 WCI-2 退让、空闲/退出即恢复 `ON`；5G NR SA 关 Wi-Fi 接收实测消除 5–6s 锯齿掉速，峰值达 **64.0 MB/s**（708 MB 耗时 ~18 s）且通话/5G 驻网正常。
  - **Phase 2（驱动层全频段升级，待 160 MHz / 6 GHz / MLO AP 实测）**：新增 `passthru_sta_coexist=5`，放开 6 GHz 扫描与白名单、`policy_mgr_are_sbs_chan` SBS 引导及 Wi-Fi 7 MLO 多链路归并。
  - **Phase 3（2.4 GHz SAP 并发 + 5G/6G 热点双向系统级高斯模糊仲裁弹窗 + 双 WLAN / 双通道加速）**：
    - 驱动放开 `2.4 GHz SAP + 5G STA + 5745 MHz AWDL` 并发（修复 `policy_mgr_check_mon_concurrency` 放行 `opairsharerx0`）以及 ColorOS 双 WLAN 加速（5G + 2.4G）与双通道网络加速（WLAN + 蜂窝），均已实机验证收发正常。
    - `HotspotState` + `CoexArbiter` 升级为频段感知：2.4 GHz 个人热点直接共存无弹窗；5 GHz / 6 GHz 个人热点冲突在 **快捷磁贴、首页接收开关、发送面板（`SendActivity` 恢复纯雷达，开启前先拦截仲裁）以及反向开启/切换 5G 热点（兼容 `state=14` 失败与无 STA 时 `state=13` 已放行两条路径）** 统一由 LSPosed `CoexDialogHook` 在 `com.android.systemui`（`TYPE_SYSTEM_ERROR` 高于控制中心与通知中心）弹出居中 iOS 风格高半径（`84 dp`）实时高斯模糊毛玻璃弹窗（上下渐隐细高光、柔和外阴影、锁定空白点击防误关）。
    - 用户确认关闭隔空投送以启用 5G 热点时，先等待 `ReceiveService` 停稳并预留 `1000 ms` 让 `Responder.stop()` 发完 3 份 mDNS `TTL=0` 撤回包后再 `sleep`，确保 iPhone 分享面板即时撤掉本机不残留。
- **脱敏诊断日志与一键「复制诊断」增强（`Diagnostics` / `SettingsPage` / `awdl-stack.sh`）**：
  - 启动自动记录 1 行脱敏环境基线（App 版本、机型/ROM、Android API、内核版本、页大小 4K/16K、LSPosed 作用域）；
  - `awdl-stack.sh` 遇到驱动安装失败（`DRIVER_SWAP_FAILED`）时自动采集内核版本、页大小、`qca_cld3_peach_v2.ko` 字节与 SHA-256、`/vendor/lib/modules` 列表、`lsmod` 与最近 12 条相关 `dmesg` 拒载日志，建链成功时记录 1 行无线拓扑快照；
  - 设置页「运行日志」浮窗新增「复制诊断」胶囊按钮，且「导出日志」自动在最新日志头部附带完整脱敏诊断快照（含 Wi-Fi 世代/频段/信道/带宽/MLO 链路数、热点与蜂窝制式/双通道状态、驱动参数，不含 SSID/BSSID/MAC/IP/文件名）。
- **修复 5 GHz 同频↔异频漫游（如 `5745 ↔ 5220 MHz`）及异频重连后辅助监听接口 `opairsharerx0` 失明**：`wlan_hdd_opairshare_aux_rx.h` 的 `opairshare_aux_schedule_dbs_resync()` 由仅追踪 2.4G/5G 二态升级为追踪真实 `sta_freq`（`opairshare_aux_last_sta_freq`），任意 STA 信道变更（涵盖 2.4G DBS 进出、5G 同频 SCC ↔ 5G 异频 MCC 漫游及非 5745 信道重连）均在 300 ms 防抖后自动重调谐 `mon_vdev` 回 `5745 MHz` 并同步 LMAC，避免异频漫游后 `opairshare_aux_seen` 停滞与 `dms_peers` 为空。
- **修复退出 2.4 GHz DBS 时辅助监听接口失明导致丢失对端时隙表（`peer_map=none`）**：`wlan_policy_mgr_core.c` 在 `policy_mgr_update_hw_mode_conn_info()` 触发 `opairshare_coexist_sync_lmac()` 时，同步调用 `opairshare_aux_schedule_dbs_resync(hw_mode.dbs_cap ? 2437 : 0)`。无论是切入 2.4 GHz DBS（`lmac 0 -> 1`）还是退出 DBS 切回单 MAC（关闭 Wi-Fi 或切换至 5 GHz SCC/MCC，`lmac 1 -> 0`），均自动将 `opairsharerx0`（`mon_vdev=1`）重新调谐至 5745 MHz 并重绑 LMAC，消除退出 DBS 后收不到 iPhone PSF/MIF 时隙广播与 slot 8 盲发撞包的问题。

## 1.0.1（2026-12-07）

### 发现与协议兼容
- **AirDrop 开关秒显与瞬间消失（二层 DMS + RFC 6762 原生对齐）**：
  - `awdld` 新增二层 Directed Multicast Service（DMS），在保持三层 IPv6 目标为 `ff02::fb`（满足 iOS `mDNSResponder` 对 `TTL=0` goodbye 的防欺骗校验）的同时，二层封装为面向活跃 AWDL 对端 MAC 的 802.11 单播 QoS Data 帧走硬件 ACK 送达，彻底绕开 AP 模式 CABQ 组播丢弃；配合 `service-state` 双向递增非零 `sui`、50 ms 轮询实时触发 PSF/MIF 刷新，以及 `sleep`/`wake` 间持久化设备名（`boot-name`）与锁屏前 450 ms 撤回排空窗口。
  - `crates/mdns` 与 `crates/ffi/src/respond.rs` 对齐 iOS 原生报文布局：常规公告改为 `1/0/4`（共享 `PTR` 放 Answer，唯一 `SRV/TXT/AAAA/NSEC` 放 Additional 并置 RFC 6762 §10.2 Cache-Flush 位 `0x8001`）；撤回时发三层 `ff02::fb` 组播 `TTL=0` 全记录（全部置于 Answer）。
  - 修复发送面板与接收端共用 `5353` 时的回环自应答饿死与单播抢占问题：`Responder` 入口过滤本机地址并双向转发远端 mDNS 报文给 `Peers`，开启接收时强制轮换全新 3 字节 BLE tag 立即唤醒对端重查，关闭接收时若发送面板仍开则保留其 BLE 广播；`DriverSetup.wake()` 自动热同步包内 `awdld` 与 `awdl-stack.sh`。实测无论发送面板是否打开，关闭 AirDrop 接收后 iPhone 分享面板均**立即清除**本机，开启接收后 1–3 秒显示。
- **旧版 iOS（iOS 15 / 16）AirDrop 1.0 发送兼容与唤醒诊断**：默认继续走 AirDrop 2.0 `/Ask`；当旧版 iOS 接收端在 `< 500 ms` 内秒回 `401` 拒绝 AirDrop 2.0 字段时，自动换新连接以 AirDrop 1.0 格式（12 位小写十六进制 `SenderID`、省略 `TransferID`/`TransferType`/空 `Items`、逐文件 `ConvertMediaFormats`）重试（实测 iOS 15.8.8 收发通过，对现代 iOS 人工点拒绝无影响）。同步补充 `/Discover` 的 `IsAirDropable` 日志与 `AwdlPower` 休眠/唤醒失败的脚本尾部输出，便于排查外机 `wake failed`。
- **接收发现与弹窗响应优化**：缓存接收端设置解析与 HANS 检查并移出 `accept()` 非必要阻塞，加快来件弹窗速度。
- **iPhone 开闭 AirDrop 接收时的发送面板显隐提速与路由自愈**：
  - **修复 `PTR TTL=0` Goodbye 漏解与幽灵回弹**：`crates/mdns` 新增 `Record::ptr()` 并在 `crates/ffi/src/browse.rs` 正确解析 `PTR _airdrop._tcp.local` 的 `TTL=0` 实例名，收到 goodbye 后立即移出列表并立墓碑挡住滞留缓存；`Peers.heard()` 不再因同地址其他 mDNS 包或缓存应答清零 `knocks`/`gone`，端口恢复仅认真实 8770 TCP 接通，消除已关 AirDrop 的 iPhone 回弹闪烁。
  - **秒级回屏与快速离场**：补齐 `Peers.knock()` 与 `watch()` 测通 8770 复活对端时的即时 `feed.publish()`（消除端口已通仍白等 2–3 秒刷新的问题）；`watch()` 探测周期缩至 `400 ms` 并在收到 `ECONNREFUSED` 时立即转交 `knockNow()`、`KNOCK_EVERY_MS` 收紧至 `350 ms`、`MdnsLink` `SO_TIMEOUT` 降至 `150 ms`、`NAME_HOLD_MS` 收紧至 `800 ms`；`SendActivity` 将 BLE 唤醒 tag 轮换缩短为列表空态 `3.5 s` / 非空态 `6 s`（解决多设备时第二台新开 AirDrop 叫不醒的问题）；冷启动未绑 `awdltun0` 时按 `200 ms` 快检重绑并由 `AwdlPower.doWake()` 主动 `Peers.nudgeAwake()` 触发并发短超时 `recall()`（不再串行阻塞 `knocker`）。
  - **IPv6 策略路由自愈**：`tools/awdl-stack.sh` 新增 `ensure_tun_route()`，在每次 `wake`（含 `WAKE_ALREADY_UP`）与 `guard` 巡检中自动补齐 `pref 100 -> table 1087` 路由规则，配合 `AwdlPower.repairLink()` 修复系统网络切换冲掉策略路由后导致 8770 全量 `ENETUNREACH` 与 20 秒超时离场的问题。

### 实况照片与落盘
- **老款 iPhone 实况零转码兼容**：基于 `/Discover` 返回的 `ReceiverMediaCapabilities`（`VTMaxDecodeLevel < 180` 或 `VTIsHDRAllowedOnDevice = false`）自动识别老一代硬件解码机型（如 A12 机型）；仅对高像素大图（`> 8 MB`）或单关键帧长 GOP（`stss <= 1`）的 HLG 实况视频就地覆写 6 字节 `colr nclx`（BT.2020 HLG → BT.709），零转码解决长按播放透明问题，现代 iPhone 与普通分辨率实况完整保留原版 10-bit HLG HDR。
- **跨版本实况照片落库兼容**：`Publish.insert()` 捕获 MediaStore `Invalid column`（如部分 ColorOS / Android 版本缺失 `o_video_width`、`o_video_height` 等 Oplus 扩展列）时自动逐列降级重试并保留受支持列，避免已合成的 Motion Photo 落库失败。

### 界面与流体云
- **发送面板对齐一加互传 `IOSShareActivity` 与滚动兼容**：
  - **几何、材质与描边**：面板距顶 `40 dp`、顶部双角 `45 dp`、内部顶距 `10 dp`，通过 `ViewRootManager.setBlurParams(OplusBlurParam)` 套用 ColorOS 原生实时毛玻璃材质（`radius=100 dp`、`blurType=2`、`smoothCornerType=1`、`smoothCornerWeight=3.0`，深/浅色实时切换），移除外围亮白描边并改用窗口级 `FLAG_DIM_BEHIND` 柔和暗罩；拖动/滑入/滑出时仅对 `content` 子树启用硬件层，避免 `sheet` 脱离 SurfaceFlinger 实时模糊通道而发灰。
  - **设备列表滚动与本机副标题**：多设备超出可视区时支持上下滚动并在列表刷新时保留滚动位置，`SendPanel` 下滑手势在列表未滚回顶部时自动让行；标题下方「本设备」副标题对齐 `IOSShareActivity`（通过 `su -mm` 读取一加互传账号名 + 蓝牙/系统设备名，显示 `本设备：账号名（设备名）` 或 `本设备：设备名`）。
  - **发送面板设备分类图标**：按对端 `model`、设备昵称及 8770 端口 Apple CA TLS 证书链自动区分 `iPhone`、`iPad`、`MacBook`、`iMac` 与其他设备，采用圆形矢量徽章并适配浅色/深色模式。
  - **单独禁用发送面板浮窗分享**：LSPosed `system_server` 模块（`KeepAlive.hookSendNoZoom`）新增针对 `FlexibleWindowUtils.isSupportFlexibleWindow` 与 `OplusZoomWindowConfig.isSupportZoomMode` 的精确拦截，仅对 `com.oshare.airdrop/.SendActivity` 返回 `false`；即使系统开启「自由浮窗 → 浮窗分享」，发送面板仍以原生全屏底部面板打开，主界面及其他应用不受影响。
- **流体云进度刷新与动画提速**：将收发两侧进度节流由 `1000 ms` / `1600 ms` 调整为 `150 ms` 自适应刷新（含 2% 增量门槛与 500 ms 保底刷新），修复接收侧收尾计算未使用实际已绘百分比的问题；通过静态 `ValueAnimator` Hook 将 ColorOS 流体云确定进度条插值时长缩短至 `80 ms`（兼容 LSPosed Xposed API 调用保护）；收紧小文件进度卡切至终态完成卡的等待窗口（小文件 `220 ms`、大文件 `180–550 ms`），显著减少传输结束后的界面滞后。
- **导航栏交互、主界面功耗与全端毛玻璃体系升级**：
  - 修复首页快速上下滑动时底部导航栏胶囊 `scaleX` 累积拉伸出屏、变形半透明及切回后模糊截断问题；修复 `HomePage` 点击「root 权限」刷新时的整页重绘闪烁与残影，改用原地更新与首帧前 `scrollY` 恢复。
  - 修复 `RealtimeBlurView.Hub` 在 GPU 路径下未清零 `dirty` 且在 600 ms 跟帧分支里每帧自续期 `captureUntil` 导致主界面静止时持续 120 FPS 全屏重录烧电的死循环（实机静止 CPU 由 `50%` 降至 `0.0%`、GPU 由 `38%` 降至 `0%`）。
  - 统一全应用毛玻璃视觉语言：主界面顶部渐隐霜面、标题胶囊、底部导航胶囊与底部提示条统一 `26 px` 多级串联 GPU 高斯模糊消除慢滑文字/图标闪烁，关于页与开源许可页接入同款顶部渐隐霜面、圆形毛玻璃返回按钮（`70 px`）及单文件整合的开源许可展示（`res/raw/open_source_licenses.txt`），关于页新增「开发作者」板块与应用内自更新下载进度通知支持；所有应用内悬浮窗改用独占 `RenderNode` 的实时动态 GPU 高斯模糊（`96 px`）、统一 `28 dp` 大圆角、上下细高光与单层外阴影、同步缩放淡入淡出及触发行高亮随关动画、全圆角胶囊按钮与 10%/15% 透明内框底色，并修复后台恢复后 `RenderNode` display list 丢失导致模糊消失的问题。
- **5 GHz 异频（非 149）/ DFS 传输期按需独占射频（`ed2fbf7`, `fddc93e`）**：功能页新增「无线共存 → 异频 5G 传输期独占射频」（默认关闭，采用与设置页「日志级别」一致的毛玻璃下拉选项弹窗，静默生效无 Toast）。开启后，发现与空闲期仍保持 Wi-Fi 不断开；当收发文件（不限大小）开始时，若检测到 `wlan0` 处于非 149 信道的 5 GHz（含 DFS）网络，自动临时断开 `wlan0` 独占 5 GHz 射频提速，传输结束/取消后自动恢复 Wi-Fi 重连（2.4 GHz DBS 与 5 GHz 149 信道 SCC 不受影响）。
- **2.4 GHz DBS 真双频双向不可见修复（`6d58f80`）**：修复 `wlan0` 位于 2.4 GHz、`wondertap0` 位于 5 GHz `mac=1` 时，`opairshare_coexist_sync_lmac()` 传入 `0xff` 导致辅助监控接口 `opairsharerx0` 错绑在 2.4 GHz `lmac=0` 的缺陷；新增 `policy_mgr_opairshare_pas_mac()` 实时对齐 `PM_PASSTHRU_MODE` 所在硬件 MAC，实机确认 2.4 GHz DBS 下快速互见与满速收发。
- **驱动冷启动防僵尸 `awdld` 竞态与 `-EOPNOTSUPP` / `wonder0` 丢失自愈（`512c757`）**：`tools/awdl-stack.sh` 在 `cmd_boot` 重建链路期间增加 `boot-running` 状态锁，并在冷启动或重建 `wonder0` 后强制清理旧 `awdld`；当系统 Wi-Fi 开关/HAL 重建 wiphy 清空 `wondertap` vendor ops 导致 `ip link set wonder0 up` 报 `Operation not supported on transport endpoint` 时，`cmd_boot` 与 `cmd_wake` 自动卸载旧栈并全量重绑（恢复原 Wi-Fi 开关状态），修复重装驱动卡在「一半」（`stack partial`）的问题；`cmd_guard` 新增 `revive_link()`，监听期间若 `wonder0` 意外消失自动触发重建。
- **发送端全量零拷贝与大文件准备状态机（`d0522ee`）**：`ShareIntake` 不限文件大小优先通过 `ParcelFileDescriptor` + `/proc/self/fd/<fd>` 校验直读原文件（0 拷贝、0 额外缓存占用、传输与日志仅使用纯文件名不暴露本地目录），10 GB+ 视频可直接开始发送；纯虚拟流/受限 URI 自动回退至独立会话子目录的 1 MiB 可取消流式拷贝；`SendActivity` 新增准备中进度提示与提前点击设备自动排队续发，关闭/重进面板时取消旧拷贝线程，修复大视频拷贝期间点击发送误报「没有可发送的内容」及并发清空缓存目录的问题。

### 构建与工程
- **驱动运行目录迁入应用私有目录**：`DriverSetup` 与 `tools/awdl-stack.sh` 直接在 `/data/user/0/com.oshare.airdrop/files/kernel/` 下运行（不再向 `/data/local/tmp/opairdrop` 额外复制一份 38 MB 载荷），卸载应用即彻底清理无残留；首次升级运行时自动迁移历史 `state/` 并清理 `/data/local/tmp/opairdrop` 中的旧运行文件。
- **纯应用侧「开机自动加载驱动」（`2354aaa`）**：功能页新增「开机自动加载驱动」（默认关闭，统一改为毛玻璃下拉选项弹窗，不依赖 APatch / KernelSU / Magisk 开机脚本）。开启并允许应用自启动后，系统首次解锁投递 `BOOT_COMPLETED` 时由 `BootReceiver` 调度短时 `BootDriverJob`（延迟等待 `wlan0` 就绪后后台静默执行 `DriverSetup.boot`），加载完成立即交由 `AwdlPower` 按需休眠释放内核唤醒锁，兼顾开机即用与零额外待机耗电。
- **CI 与代码规范收口**：适配分包后的 `crates/ffi/jvm/check.sh` 路径检查，规范化 GitHub Actions 中 Android 17（API 37）`source.properties` 并跳过 AGP 8.9 对 `libxposed` `CheckAarMetadataTask` 的误报，全部通过 `rustfmt` 与全平台 `clippy` 门禁。

## 1.0.0（2026-12-06）

### 传输与无线
- **2.4 GHz / 5 GHz 全频段 STA 共存**：支持 2.4 GHz 真双频 DBS、5 GHz 同频 SCC 与非 DFS 固件 MCC，Wi-Fi 频段切换不断网、不掉发现。
- **硬件原生自适应速率（Smart RC）**：驱动新增 `passthru_awdl_auto_rate`（`WMI_FIXED_RATE_NONE=0xff`），解锁 WCN7861 固件按帧毫秒级速率自适应；空闲保持 20 MHz 保障秒发现，传输自动切 80 MHz 2SS，消除晚高峰同频干扰卡死。
- **高吞吐收发**：2.4 GHz DBS 下接收峰值 **50+ MB/s**（稳态 39–44 MB/s），发送稳态 **15–21.5 MB/s**（8 子帧 A-MSDU 硬件 DP TX + 跨信道 slot 8 护栏 + 禁用 `tcp_mtu_probing` 防 MSS 跌落）。
- **多设备并发锚点对齐**：房间内多台 Apple 设备同时在线时，`awdld` 自动将时隙锚点切换至当前活跃传输对端，避免跨设备调度丢包。

### 实况照片（Live Photo）
- **双向实况收发**：支持与 iPhone 双向互传实况照片，保留原图 EXIF / GPS 与 HDR GainMap。
- **接收端兼容**：支持 iPhone 后置无损重封装、前置自动拍平镜像与无 `ftyp`（`wide` 开头）MOV 自动补头，输出 ColorOS 17 相册与微信双兼容宽 `ftyp` Motion Photo。
- **发送端重构**：单 `mdat` 标准 QuickTime（`ftyp=qt  `）重建 + 对齐时基的 `still-image-time` 轨 + 标准 QuickTime `mp4a` v1 音频头，消除多数 iPhone 播放透明问题。

### 交互与系统集成
- **发送面板**：系统分享面板「发送到 iPhone」入口与首页直发；毛玻璃面板上方左右圆角自适应对齐屏幕物理圆角；支持传输中对端稳定保活与 ~1.2 秒快速离场。
- **控制中心与省电**：快捷磁贴「AirDrop」默认 10 分钟自动关闭（附 `mm:ss` 实时倒计时，活跃传输自动顺延）；息屏/空闲自动轻量休眠释放内核唤醒锁，亮屏或开发送页 1–2 秒自动恢复。
- **流体云与权限引导**：支持 ColorOS 流体云实时进度/结果卡、接收弹窗震动音效，以及首次启动流体云与横幅通知一站式引导。
- **落盘与保活**：照片/视频归档 `DCIM/AirDrop`，其余归档 `Download/AirDrop`；LSPosed 模块豁免 ColorOS 17 HANS 后台冻结与强拆 socket。

