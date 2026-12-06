# OPAirDrop 更新日志

## 1.0.1（2026-12-06）

- **发送面板设备分类图标与动态本机副标题**：按对端 `model`、设备昵称及 8770 端口 Apple CA TLS 证书链自动区分 `iPhone`、`iPad`、`MacBook`、`iMac` 与非苹果/未知设备（默认联系人头像），采用圆形矢量徽章并完整适配浅色/深色模式；标题下方「本设备」副标题改为动态读取「设备名（厂商市场机型）」。
- **接收发现与弹窗响应优化**：收紧 mDNS 公告间隔（`1000 ms → 500 ms`）、新增开启接收首轮 3 连发与收到对端 mDNS 报文顺势补发机制，缩短 iPhone 分享面板发现本机的时间；缓存接收端设置解析与 HANS 检查并移出 `accept()` 非必要阻塞，加快来件弹窗速度。
- **跨版本实况照片落库兼容**：`Publish.insert()` 捕获 MediaStore `Invalid column`（如部分 ColorOS / Android 版本缺失 `o_video_width`、`o_video_height` 等 Oplus 扩展列）时自动逐列降级重试并保留受支持列，避免已合成的 Motion Photo 落库失败。
- **流体云进度条动画加速与导航栏修复**：通过静态 `ValueAnimator` Hook 缩短 ColorOS 流体云确定进度条插值时长（兼容 LSPosed Xposed API 调用保护），解决小文件进度条视觉滞后；修复首页快速上下滑动时底部导航栏胶囊 `scaleX` 累积拉伸出屏的问题。
- **老款 iPhone 实况零转码兼容**：基于 `/Discover` 返回的 `ReceiverMediaCapabilities`（`VTMaxDecodeLevel < 180` 或 `VTIsHDRAllowedOnDevice = false`）自动识别老一代硬件解码机型（如 A12 机型）；仅对高像素大图（`> 8 MB`）或单关键帧长 GOP（`stss <= 1`）的 HLG 实况视频就地覆写 6 字节 `colr nclx`（BT.2020 HLG → BT.709），零转码解决长按播放透明问题，现代 iPhone 与普通分辨率实况完整保留原版 10-bit HLG HDR。
- **流体云进度刷新优化**：将收发两侧进度节流由 `1000 ms` / `1600 ms` 调整为 `150 ms` 自适应刷新（含 2% 增量门槛与 500 ms 保底刷新），并修复接收侧收尾计算未使用实际已绘百分比的问题。
- **小文件收尾提速**：收紧进度卡切至独立终态完成卡的等待窗口（小文件短窗口 `220 ms`，大文件 `180–550 ms`），显著减少小文件传输完成后的界面滞后，同时保持进度卡与完成卡分离避免重叠。

## 1.0.0（2026-12-06）

### 传输与无线
- **2.4 GHz / 5 GHz 全频段 STA 共存**：支持 2.4 GHz 真双频 DBS、5 GHz 同频 SCC 与非 DFS 固件 MCC，Wi-Fi 频段切换不断网、不掉发现。
- **硬件原生自适应速率（Smart RC）**：驱动新增 `passthru_awdl_auto_rate`（`WMI_FIXED_RATE_NONE=0xff`），解锁 WCN7851 固件按帧毫秒级速率自适应；空闲保持 20 MHz 保障秒发现，传输自动切 80 MHz 2SS，彻底消除晚高峰同频干扰卡死。
- **高吞吐收发**：2.4 GHz DBS 下接收峰值 **50+ MB/s**（稳态 39–44 MB/s），发送稳态 **15–21.5 MB/s**（8 子帧 A-MSDU 硬件 DP TX + 跨信道 slot 8 护栏 + 禁用 `tcp_mtu_probing` 防 MSS 跌落）。
- **多设备并发锚点对齐**：房间内多台 Apple 设备同时在线时，`awdld` 自动将时隙锚点切换至当前活跃传输对端，避免跨设备调度丢包。

### 实况照片（Live Photo）
- **双向实况收发**：支持与 iPhone 双向互传实况照片，保留原图 EXIF / GPS 与 HDR GainMap。
- **接收端兼容**：支持 iPhone 后置无损重封装、前置自动拍平镜像与无 `ftyp`（`wide` 开头）MOV 自动补头，输出 ColorOS 17 相册与微信双兼容宽 `ftyp` Motion Photo。
- **发送端重构**：单 `mdat` 标准 QuickTime（`ftyp=qt  `）重建 + 对齐时基的 `still-image-time` 轨 + 标准 QuickTime `mp4a` v1 音频头，消除多数 iPhone 播放透明问题。

### 交互与系统集成
- **发送面板**：系统分享面板「发送到 iPhone」入口与首页直发；毛玻璃面板上方左右圆角自适应对齐屏幕物理圆角；支持传输中对端稳定保活与 ~1.2 秒快速离场。
- **控制中心与省电**：快捷磁贴「AirDrop」默认 10 分钟自动关闭（附 `mm:ss` 实时倒计时，活跃传输自动顺延）；息屏/空闲自动轻量休眠释放内核唤醒锁，亮屏或开发送页 1–2 秒无感恢复。
- **流体云与权限引导**：支持 ColorOS 流体云实时进度/结果卡、接收弹窗震动音效，以及首次启动流体云与横幅通知一站式引导。
- **落盘与保活**：照片/视频归档 `DCIM/AirDrop`，其余归档 `Download/AirDrop`；LSPosed 模块豁免 ColorOS 17 HANS 后台冻结与强拆 socket。

