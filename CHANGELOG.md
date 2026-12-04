# OPAirDrop 更新日志

## 1.0.0（开发中 / 未发布）

- **2.4G Wi-Fi + 5G AWDL 真双频 DBS 共存彻底打通**：修复 Peach v2 单 RXDMA 共享环 `mac=0` 误丢 `src_link_id=1` 5 GHz AWDL 帧、`opairsharerx0` 跨频段动态 LMAC 重调与 2.4G STA 四次握手 EAPOL 保护，2.4G ↔ 5G 反复切换互不失联；
- **发送吞吐翻倍突破（3.6 → 7.10 MB/s 均速 / 8.45 MB/s 峰值）**：默认启用静默 AP RAW（`passthru_fwtype=1` + 自动 `DISABLE_CABQ` 消除 30 s 停顿）与 `passthru_awdl_dp_tx=2` 8 子帧 11.4 KB A-MSDU 硬件 DP TX + VHT80 2SS MCS9（866.7 Mbps）+ `AC_VI (tid=5)`；同步升级 App `SO_SNDBUF` 至 1 MiB、`awdld` 4 MiB `SO_SNDBUFFORCE` / `WINDOW_FRAMES=256` / `QUEUE_LIMIT=512` / slot-8 跨槽位尾保护修复，以及隧道拥塞控制 `cubic (hystart=0)`；
- **接收吞吐再创新高（峰值 50+ MB/s）**：真 EHT80（80 MHz，2×2 双空间流）硬件 A-MPDU 零内核丢帧；
- 支持 App 收发**流体云通知**与接收弹窗震动、音效反馈；
- 支持 分享面板**「发送到 iPhone」入口**（需在「更多」编辑收藏）；
- 支持 控制中心**「AirDrop」磁贴开关**，启用 AirDrop 接收服务；
- 支持 双向**实况照片收发**（初步适配）；
- 支持 默认相册/视频归档目录 `DCIM/AirDrop`，其余文件归档目录 `Download/AirDrop`；
- 修复 ColorOS 17 App 后台 HANS 强制冻结与强拆 socket 问题。

