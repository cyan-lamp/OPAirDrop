# OPAirDrop 更新日志

## 1.0.0（开发中 / 未发布）

- **2.4G Wi-Fi + 5G AWDL 真双频 DBS 共存彻底打通**：修复 Peach v2 单 RXDMA 共享环 `mac=0` 误丢 `src_link_id=1` 5 GHz AWDL 帧、`opairsharerx0` 跨频段动态 LMAC 重调与 2.4G STA 四次握手 EAPOL 保护，2.4G ↔ 5G 反复切换互不失联；
- **发送吞吐大幅突破（3.6 → 持续均速 16.93 MB/s / 峰值 24.72 MB/s）**：默认启用静默 AP RAW（`passthru_fwtype=1` + `passthru_awdl_target_assoc=1` + 自动 `DISABLE_CABQ` 消除 30 s 停顿）与 `passthru_awdl_dp_tx=2` 8 子帧 11.4 KB A-MSDU 硬件 DP TX + VHT80 2SS MCS9（866.7 Mbps）+ `AC_VI (tid=5)`；同步升级 App `SO_SNDBUF` 至 1 MiB、`awdld` 4 MiB `SO_SNDBUFFORCE` / `WINDOW_FRAMES=256` / `QUEUE_LIMIT=512` / slot-8 跨槽位尾保护修复，以及隧道拥塞控制 `cubic (hystart=0)`；2.4G/5G 真双频 DBS 下 469.5 MB 发送实测持续均速 16.93 MB/s、峰值达 24.72 MB/s；
- **接收吞吐再创新高（峰值 50+ MB/s）**：真 EHT80（80 MHz，2×2 双空间流）硬件 A-MPDU 零内核丢帧；
- **首次启动「流体云显示实时活动」与「横幅通知」引导授权**：在常规运行时权限与后台白名单之后，自动检测 `canPostPromotedNotifications()` 与 ColorOS 应用级横幅通知开关（`OplusNotificationManager#getAppBanner` + 渠道 `mShowBanner` 兜底），任一未开时弹出毛玻璃引导浮窗并一键直达系统「通知管理 → OPAirDrop」同页开启，返回自动刷新确认；若跳过则在首页「环境」顶部提供一键补开入口，开齐后自动隐去；
- **按需省电休眠、亮灭屏可靠感知与 10 分钟实时倒计时（方案 A+B）**：控制中心「AirDrop」与首页「接收文件」默认开启 10 分钟自动关闭（到期时活跃传输不受影响，传完后自动关闭）；常驻通知改为标题 `AirDrop`、内容 `正在接收·mm:ss后将关闭接收` 逐秒实时倒计时（息屏停表省电，亮屏瞬时同步）。亮灭屏改走 `DisplayManager.DisplayListener`（绕开 ColorOS 17 后台 `oplus skip sp` 广播丢弃），空闲/息屏 **0.5 秒**后轻量休眠 AWDL（耗时 ~0.5 s，释放两把内核唤醒锁并停 BLE 广播，Wi-Fi 全程不断），同时消除 `doSleep`/`doWake` 并发竞态，满足「亮屏且接收开」或「打开发送面板」任一条件时 ~1–2 s 自动恢复并重绑 mDNS/BLE；
- **发送面板对端稳定保活与 ~1.2 秒极速离场**：针对 iPhone `sharingd` 约 18 秒主动关闭 8770 端口且对静态 BLE 广播去重的特性，在 `Peers.knock()` 首次遇到 `ECONNREFUSED`（`miss 1`）时事件驱动触发新随机 3 字节 `tag` 的 BLE `reknock()`（~150 ms 内拉起 8770，使 `miss 2` 直接敲通、长驻面板不闪不消失）；若经 `reknock()` 后仍连续 3 次拒连（`peer.gone = true`），说明对端确实关闭了 AirDrop，UI 约 **1.2 秒**立刻隐藏（原需等 4 秒 `SERVICE_WINDOW_MS`），对齐 iPhone 体验；
- 支持 App 收发**流体云通知**与接收弹窗震动、音效反馈；
- 支持 分享面板**「发送到 iPhone」入口**（需在「更多」编辑收藏）；
- 支持 控制中心**「AirDrop」磁贴开关**，启用 AirDrop 接收服务；
- 支持 双向**实况照片收发**（初步适配）；
- 支持 默认相册/视频归档目录 `DCIM/AirDrop`，其余文件归档目录 `Download/AirDrop`；
- 修复 ColorOS 17 App 后台 HANS 强制冻结与强拆 socket 问题。

