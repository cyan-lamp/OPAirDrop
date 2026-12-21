# OPAirDrop

为「骁龙 8 至尊版（`SM8750` / `sun`）+ WCN7861 ColorOS」设备接入 Apple AirDrop 的独立应用服务。以普通 APK 安装，不改系统分区：需要的只有 root、一次驱动安装，以及随包 LSPosed 模块所要求的框架环境。

> **分支说明**：`main` 分支专用于 **高通骁龙 8 至尊版（`SM8750` / `sun` / Linux 6.6）+ WCN7861** 单平台发行版；**第五代骁龙 8 至尊版（`SM8850` / `canoe` / Linux 6.12）+ WCN7861** 请切换至 [`sm8850`](../../tree/sm8850) 分支。两分支目录结构统一，但内核载荷、硬件校验与应用内更新资产匹配严格隔离。

协议栈自行实现：mDNS 发现、BLE 广播唤起与硬件过滤按需唤醒、TLS 1.3 握手与证书指纹钉住、`/Discover` `/Ask` `/Upload` 三个端点、cpio/DVZip 分块与 >8 GiB 双向流式 ZIP64 归档，全部在手机本地完成，不经过一加互传、Quick Share、Mosey，也不依赖任何 Google 服务。

## 组成

三层各管一段：Java 负责入口与界面，Rust 负责协议、编码与 AWDL 调度，内核侧以 `insmod` 顶替原厂 WLAN 驱动取得 AWDL 数据面。三层之间只传字节与状态码，Java 侧没有任何 bplist、cpio 或 HTTP 的字节操作。

## 功能

- **发送文件**：从系统分享面板选「隔空投送」，或在首页点「发送文件」直接选文件（可多选，选中已删/失效文件时弹出「无效文件，请重新选择」提示）。发送端默认启用**全量零拷贝直读**（不限文件大小，支持 >8 GiB 单文件双向流式 ZIP64，10 GB+ 视频直接开始发送、0 额外缓存占用且不暴露本地目录路径；纯虚拟流自动回退 1 MiB 可取消流式拷贝，准备期间点击设备自动排队续发）。底部面板高度、圆角、ColorOS 原生 `OplusBlurParam` 实时毛玻璃材质（浅色叠加 35% 灰白亮罩、双层顶缘描边与单层高斯外阴影，返回按钮带跟随光效淡化的单层柔护阴影；深色叠加 35% 黑色暗罩，均不压暗底层页面）及「本设备」标题均与一加互传 `IOSShareActivity` 对齐，设备列表按类型区分图标（iPhone / iPad / MacBook / iMac / 其他设备）并在多设备超出时支持上下滚动，点一下即发；对方确认后进度环按真实字节走，卡上与页面均提供【取消发送】。支持 iPhone 开闭 AirDrop 秒级显隐（`PTR TTL=0` goodbye 即时离场 + `1,500 ms` 复核窗口与独立 `480 ms` BLE 补敲实现 20 s 换班零闪烁 + 锁屏不可达 ~1.0 s 快退 + `2.0 s` 空态 BLE 快档 + `table 1087` IPv6 策略路由自愈），兼容 iOS 15/16 等老设备 AirDrop 1.0 `/Ask` 自动回退（500 ms 内 `401` 重试），并由 LSPosed `system_server` 模块单独为发送面板豁免系统「浮窗分享」小窗化。
- **双向实况照片**：支持与 iPhone 双向互传实况照片，保留 EXIF/GPS 与 HDR GainMap；接收端支持 iPhone 后置无损重封装、前置镜像拍平与无 `ftyp`（`wide` 开头）MOV 自动补头，输出 ColorOS 17 相册与微信双兼容的宽 `ftyp` Motion Photo，并在 `Publish.insert()` 中按版本自动兼容 MediaStore 扩展列差异；发送端自动重建干净单 `mdat` QuickTime（含 `still-image-time` 轨与 QuickTime `mp4a` v1 音频头），并按 `/Discover` 解码能力表对老款 iPhone 的高像素 / 单关键帧 HLG 实况做 6 字节零转码 `colr`（BT.2020 HLG → BT.709）降级避免长按透明。
- **接收文件与空间预检**：打开后前台常驻，8770 端口在听、mDNS 与 BLE 广播同时在场，不必停在任一页面（单次接收上限默认 `1 TiB`）。iPhone 发起时通知上给「接受 / 拒绝」两个键，60 秒无人应答按放弃处理（`files/settings.conf` 的 `receive.decision_timeout_ms` 可改，5 秒到 5 分钟）；接受之后在 `/Upload` 拿到对端文件总大小即先按一加互传口径（`statvfs` 可用空间 `<` 总大小）预检本机剩余存储，空间不足立刻中止传输并弹出「隔空投送失败」流体云卡（附原因「本机存储空间不足，无法接收」），避免白传写爆存储；正常接收时进度卡提供【取消接收】（点击即时降级前台并销卡，零残留），且传输期由 `awdld` 自动将接收进程提权至 `top-app` 与多核 RPS，切后台仍可维持 65+ MB/s 高速接收。网络字节收完后对全部接收文件（不限大小、含实况合成图）统一采用 `/data/media/0/` 同卷批量原子零拷贝落盘（每目录合并 1 次 `stat` 与 1 次批量 `chown`/`chmod`/`chcon`，50 文件由 `450 → 54` 次 fork；`prepare` 与无重名 `commit` 启用 4 线程并发，`Listener` 异步收尾，异常无缝回退 512 KiB 流式拷贝；50 个同名视频 `2.35 GB` 实测 `4.79 s → 1.44 s`，单文件 `9.36 GB` 约 `102 ms` 落盘），消除接收 100% 后的拷贝卡顿。
- **控制中心磁贴与全栈省电**：磁贴上的【隔空投送】就是接收开关，与首页「接收文件」同一份状态（切换广播只认 SystemUI 发出，其他 App 无法代开接收），且支持在 ColorOS 17 控制中心直接展开切换接收模式（关闭 / 所有人 10 分钟，字号、配色与单选圆环样式对齐一加互传磁贴），默认开启 **10 分钟自动关闭**（到期时若有活跃传输会顺延至传完再关），不占用通知栏常驻通知；2×1 / 2×2 磁贴副标题由 LSPosed `TileUiHook` 放行并改用 `setCurrentText()` + 等宽数字（`tnum`）原地无闪烁刷新实时 `mm:ss`（仅在控制中心展开时按秒跳动，收起即停）。关闭接收时通过二层 DMS 单播投递 `ff02::fb` `TTL=0` 撤回包，Apple 设备分享面板立即清除本机。功能页「传输与设备」默认启用 **「BLE 按需唤醒」**：息屏立即休眠、亮屏/解锁预热 8 秒（关闭发送面板保留 5 秒 BLE 交接窗防对端闪掉、收发传完各保留 15 秒暖窗）后自动零 `su` 轻量 `sleep` 释放 `wlan_passthrough` 与 `monitor_mode_wakelock` 唤醒锁（驱动 RX 热路径同时消除逐包 `qcom_rx_wakelock` 争用，`AwdlPower` 休眠态自动对账链路防空转），仅由蓝牙控制器硬件过滤扫描近距离（RSSI ≥ -78 dBm）Apple `0x004c / 0x05` 敲门广播（前 15 秒低延迟加速，随后自动降档平衡扫描；监听蓝牙开关自动恢复），检测到附近 Apple 设备打开分享面板或本机打开发送面板时快速恢复 AWDL 链路。
- **实时通知**：Android 16 起引入的实时通知跟着真实字节走（150 ms 自适应节流 + 流体云进度条 80 ms 动画提速，小文件秒传 220 ms 后直接切完成态），ColorOS 把它画在流体云的位置，形态是胶囊，点开是通知栏里那张卡。收完切成结果卡（可直接打开落盘目录；功能页「传输与设备 → 流体云自动关闭」开启后发送/接收完成卡 5 秒自动收起），失败时切「隔空投送失败」简要原因卡（5 秒自动销卡），邀请给「接受 / 拒绝」两键。卡片走 `live_card_2` 渠道并申请提升为常驻，应用退到后台或划掉任务卡片也不会消失。
- **内核驱动随包、覆盖升级与开机自动加载**：APK 自带四个内核模块、`wonder-ven` 与拉起脚本，直接在应用私有目录 `files/kernel/` 校验 SHA-256 并运行（卸载零残留）；装驱动前自动扫描冲突 Root 模块（`rc=24`，拦截含 `qca_cld3_peach_v2.ko` / `wonder.ko` 的竞品模块如 `owly` 防强卸崩溃）并精准识别 `rmmod EPERM`（`rc=18`，输出 `DIAG_PERM` / `DIAG_ADB_MODS` 权限与模块现场）。覆盖安装新版后首页与功能页自动比对 `.ko` 指纹并提示「更新驱动」，一键卸旧装新并清理旧版残留目录。功能页「驱动」板块集成内核驱动安装/卸载与「开机自动加载驱动」：开启前强制校验处理器（`SM8750`/`sun`）+ 内核（`6.6.x-android15`）+ Wi-Fi 芯片（`WCN7861`），检测到持久化 Root 管理器（Magisk / KernelSU / APatch）时自动部署零挂载点标准模块 `/data/adb/modules/opairdrop_boot/`（无任何分区挂载点，不干扰手动装卸，支持开机状态自动接管、OTA 换内核自动自禁、卸载 App 自动清理、覆盖升级自动同步载荷），无管理器/临时 Root 时自动降级为加急 `BootDriverJob` 应用广播兜底，老版本残留 `mode=job` 覆盖升级后自动迁移为零挂载模块，加载完成后由 `AwdlPower` 按需休眠省电。
- **版本更新、个性化、诊断与界面体验**：设置页集成「个性化」（支持**璃光 / COUI / Material 3** 三套界面风格、颜色模式、默认悬浮/固定底栏模式、全局实时模糊、Material 3 动态取色与主题色板，以及跟随系统主题的适配图标）、语言切换（支持简/繁中文、英语、日语、韩语、西班牙语、阿拉伯语、法语、德语、俄语、印地语，默认跟随系统）、「诊断」（日志级别、查看日志、并行脱敏加速的一键导出诊断包 ZIP，含 `/proc/last_boot_reason` 重启原因与 DP RX/TX/BA 遥测采集，10+ MB 多日日志约 1–2 秒完成打包）与「版本更新 / 群聊 / 关于」（内置更新器仅检查 `/releases/latest` 正式版并按当前平台严格匹配 `-sm8750.apk` 或兼容旧版无后缀 APK，跳过预发行版且不误装 `sm8850` 包；关于页合并「开源项目」入口并重排多协议开源许可阅读页）；支持开屏放大过程同步绘制双环、全子页左右回弹与抛物线选项浮窗动效，以及统一圆角箭头与行内垂直居中排版。
- **按类型落盘**：照片与视频进 `DCIM/AirDrop`（相册直接扫得到），其余进 `Download/AirDrop`；也可指定单一目录。同名不覆盖，默认加编号另存（32 次编号耗尽后自动追加短时间戳兜底）。
- **失败有话说**：对方拒绝、邀请过期、身份指纹不符、本机存储空间不足，各是一句话，而不是笼统的「传输失败」。

## 适配基线

| 项目 | 当前配置 |
| --- | --- |
| 处理器平台 | 高通骁龙 8 至尊版（`SM8750` / `sun`） |
| Wi-Fi 芯片 | **高通 WCN7861**（FastConnect 7900，PCI ID `17cb:110e`，原厂 `qca_cld3_peach_v2.ko`）；暂不支持 WCN7850/WCN7851（FastConnect 7800 / `kiwi_v2`，`17cb:1107`）等其他芯片 |
| 内核版本 | Android 15 GKI `6.6.x-android15-8-o-4k`（模块基线 `6.6.118-android15-8-o-4k`，同 KMI 跨小版本兼容） |
| 已验证机型 | 一加 13（PJZ110）、一加 13T（PKX110）、OPPO Find X8 Ultra（PKJ110）、OPPO Find X8 Ultra 卫星通信版（PKU110）、OPPO Find N5（PKH110）、真我 GT7 Pro（RMX5010） |
| 理论支持机型 | 一加 Ace 5 Pro（PKR110）、一加 13s、一加平板 2 Pro / OnePlus Pad 3（已核对官方设备树同属 `SM8750` + `WCN7861`；同属 SM8750 的一加 Ace 6 与真我 GT8 实为 WCN7850/WCN7851（`kiwi_v2`），不支持） |
| 适配系统 | ColorOS 17、ColorOS 16（可自行验证） |
| Android  | 17（API 37）；`minSdk 35`、`targetSdk 37`、`compileSdk 37` |
| 架构     | `arm64-v8a` |
| Root     | 必需。KernelSU、KernelSU Next、APatch、Magisk 均可识别，首页报出管理器与版本 |
| 框架     | 必需。LSPosed（libxposed API 102）加本应用模块，作用域 `com.android.systemui`、`system`（流体云展开 + 划卡保活含 `o-kill(40)` `Process.killProcess`/`killProcessGroup` 收发不断传保护 + ColorOS 17 HANS 后台冻结与拆链豁免 + 发送面板防浮窗分享 + SystemUI 系统级射频冲突仲裁浮窗 + 控制中心 2×1/2×2 磁贴副标题 `mm:ss` 原地刷新） |
| 无线链路 | 100% 原厂 `amss20.bin` 固件；AWDL 固定信道 149（5745 MHz），**HE80 / EHT80（80 MHz，2×2 双流）** 与 **双向硬件 A-MPDU**（支持 `RX_SLOT_CAP=12288`，实测接收稳态 L3 **97.2–100.5 MB/s** / 应用层均值 **91.4 MB/s**，发送稳态 L3 **86.0–91.8 MB/s** / 应用层均值 **79.5 MB/s**，`txerr=0 / drop=0 / rxerr=0`，11ac 老机型自动回退 VHT80 + 64 帧 BA）；默认全频段共存（149 窄频超集 SCC `passthru_sta_149_wide=1` + 2.4G 真双频 DBS + 纯驱动 4G/5G 蜂窝 `passthru_coex_modem_mode=2` 传输期抑制 + 异频 5G MCC 动态配额 `passthru_mcc_quota` + 冲突/窄频 5G Wi-Fi 大文件按需临时断网；6 GHz / Wi-Fi 7 MLO 未实测） |
| 蓝牙     | 需要 BLE 广播与硬件过滤扫描：用于唤起 iPhone AirDrop 服务及在接收待机期实现零唤醒锁按需唤醒 |

驱动与射频是硬前提：接收要 `wonder0` 与 `awdltun0` 都在、8770 在听；发送要 `awdltun0` 上的组播出得去（mDNS 走这条隧道，不是 `wonder0`）。首页「环境」给出 root 状态，功能页给出驱动状态（未安装 / 已就绪 / 一半 / 失败），两处都不靠猜。

三组权限各管一件事。**首次启动一次问全**，只问从没问过的：问过又被拒的，系统不再弹框，缺口交给首页与磁贴上的状态胶囊和副标题说明。

- **通知**：接收状态、邀请确认、进度与结果。未授时接收端仍在听，但没人能应答邀请，等满 60 秒按放弃处理。
- **流体云显示实时活动与横幅通知**：这两项在 Android 16/17 与 ColorOS 上没有系统原生运行时弹窗；首次启动完成常规权限后，若检测到任一未开会自动弹出毛玻璃引导浮窗，点「前往开启」一键直达系统「通知管理 → OPAirDrop」同页打开。若暂时跳过，首页「环境」板块顶部也会保留一键补开入口，两项开齐后自动隐去。
- **附近的设备**（蓝牙广播、连接与扫描）：`BLUETOOTH_ADVERTISE` 决定能否外发 BLE 唤起广播，`BLUETOOTH_CONNECT` 决定能否查询适配器，`BLUETOOTH_SCAN` 用于接收待机期的 BLE 硬件过滤按需唤醒（未授或关闭蓝牙时自动无缝退回亮屏常醒）。
- **网络与组播**：发现与传输，安装即授予。

## 驱动

随包的四个内核模块不是原厂的，也不是另找一个版本替换：**相对原厂只动该动的地方，其余字节保持原样**。每次装载前都验一遍，不依赖「看着能跑」。

| 模块 | 改了什么 | 硬读数 |
| --- | --- | --- |
| `qca_cld3_peach_v2` | 开出一条 passthru 通路，把 802.11 帧的收发从固件交回主机 | 符号 CRC 588/588 与原厂逐条相同；新增 12 条依赖全在 KMI 白名单；导出 2 个符号给 provider；64 个 `passthru_*` 参数（含 `passthru_hot_suspend` 热挂起与 `passthru_mcc_idle_quota` 稀疏发现；原厂 6 个参数，无一 passthru） |
| `mac80211` | 把 minstrel_ht 编进模块本身 | 原厂 `sun_perf.config` 未开速率控制，`wonder.ko` 因此注册不上（`Failed to select rate control algorithm` / `Ret: -2`）；RC 符号 317→319，导出 136 条不变 |
| `wonder` | 新模块，`wonder0` 的驱动 | 装载后创建 IBSS `wonder0`：ch149 / 80 MHz（`11BE_EHT80`，center1 `5775 MHz`，BSSID `00:25:00:ff:94:73`） |
| `opairshare_wonder_provider` | 新模块，把 qca 导出的两个符号接到 wonder 上 | 缺它 `wonder_probe` 找不到 wiphy，`insmod wonder` 报「registered no wiphy」 |

四颗的 `vermagic` 与原厂逐字符相同（`6.6.118-android15-8-o-4k SMP preempt mod_unload modversions aarch64`）。顶掉原厂而**不是**替换文件，靠 `insmod` 加符号 CRC 一致：`/vendor` 分毫未动，`rmmod` 或重启即回原厂，这是这条路线唯一的回滚保证。

驱动字节的源码就在本仓库 `kernel/source/`：上游覆盖层（52 个文件，`source-map.json` 逐条给出平台树落点）、12 个编号补丁，以及构建脚本。载荷清单、每个文件的 sha256、重建进度写在 [kernel/README.md](kernel/README.md)。现状一句话：**未打补丁的基线已从官方源码复现**（1359/1359 actions 通过，`__versions` 588/588 与原厂一致，真机上 `rmmod` 原厂 → `insmod` 自建零报错）；**打过补丁的这一颗也已逐字节复现**，`pristine HEAD + 覆盖层 + 12 个补丁` 与实际构建树的 116 个改动文件比，114 个逐字节相同、0 个不同，余下 2 个是归档为「预期不复现」的死文件。判据命令是 `bash tools/kernel/verify-reproduce.sh`。

吞吐与共存参数跟着脚本走，不留在手输历史里。`tools/awdl-stack.sh` 默认拉起安全真 EHT80（`passthru_ht=0`、`passthru_chan_11ac=1`、`freq 5745 2`、`80MHz`、`capacity=512 / lowmark=256`、`tid=0`、`awdld --he80`）、**STA+TDLS `NATIVE_WIFI` 硬件 TX A-MPDU 与Wi-Fi 6 HE80**（`passthru_fwtype=2`、`passthru_sta_action_rx=0`、`passthru_tx_encap=1`、`passthru_awdl_dp_tx=2`、`passthru_awdl_collect_us=0`、`passthru_awdl_ackfilter=1`、`passthru_awdl_fw_addba=1`、`passthru_awdl_target_assoc=1`、`passthru_awdl_tx_he=3`、`passthru_awdl_tx_ampdu_size=256` 按对端 AWDL TLV 12 动态偏移嗅探自动为 Wi-Fi 6+ 机型启用 HE80 + 256 帧 BA、11ac 老机型自动回退 VHT80 + 64 帧 BA、`passthru_awdl_ba_auto_reneg=Y` 仅对 `>= 1024 B` 数据帧触发掉聚合自愈、`passthru_awdl_auto_rate=Y`，配合 `WMI_MGMT_RX` 转发 AWDL Vendor Action 帧实现固件 BA 协商与发现双通，内核侧同步合入 `dp_rx_sg_create()` 空指针崩溃防护、`opairshare_dp_rx_stats` 与 `dp_tx` `bulk_bw` 统计）、`awdld` 二层 DMS 组播转单播与全场景共存（`passthru_sta_coexist=5`、`passthru_sta_149_wide=1`、`passthru_coex_modem_mode=2`（支持 `0..4` 与五态 MWS 固件查询 `passthru_coex_mws_query`）、`passthru_mcc_quota` 异频 5G MCC 动态配额，含 149 窄频超集 80 MHz 真 SCC、2.4G DBS 共享 `rxdma_err_dst_ring[0]` `src_link_id` 放行、动态 LMAC 重调、`opairshare_aux_resync` 窄频断网重同步、2.4G SAP 并发与纯驱动层 4G/5G 蜂窝 WCI-2 + Quick FTDM 传输期抑制，不关闭移动数据即可满速接收，并在功能页「传输与设备」支持 149（5745 MHz）/ 44（5220 MHz）双社交信道零 `su` 热切，且默认开启「AWDL 传输期独占 5G」（动态对齐当前 AWDL 社交信道：非当前社交信道 / DFS 或窄频（`<80 MHz`，149 启用超集 SCC 除外）的 5G Wi-Fi 在 ≥50 MB 传输期按需临时断网、传完自动重连；热点射频仲裁 `CoexArbiter` 同步按当前社交信道判定））；发现期保持 20 MHz + `auto_rate`，传输期由 `awdld` 进程内 `RateController`（配合 `inotify` 零轮询）自动切 80 MHz 2SS + WCN7861 硬件原生 Smart RC（`WMI_FIXED_RATE_NONE=0xff`），隧道拥塞控制采用 `cubic`（`hystart=0` + `beta=870` + `tcp_mtu_probing=0` + `fq flow_limit 1000` + `wmem_max=16 MiB` + `tcp_wmem="524288 2097152 16777216"` + `awdltun0 txqueuelen 1000`），App 发送端 `SO_SNDBUF` 提升至 `1 MiB`、`awdld` 放开 8 MiB `SO_SNDBUFFORCE` 与跨槽位尾保护修复。链路起来后再写一遍并逐项读回，读回不符打印 `TUNING_MISMATCH`。实机验证（2026-12-15，`passthru_coex_modem_mode=2` 纯驱动蜂窝共存，50 个视频共 2.35 GB，`txerr=0 / drop=0 / rxerr=0`）：**发送稳态 L3 86.0–91.8 MB/s（峰值 91.8 MB/s，应用层全链路均值 79.5 MB/s；→ iPhone XS Max 11ac 稳定 36.3–45 MB/s）**，**接收稳态 L3 97.2–100.5 MB/s（峰值 100.5 MB/s，应用层全链路均值 91.4 MB/s，2.35 GB 仅 25.68 s 完成）**。

## 使用入口

1. 安装 APK 并打开，一次问全常规权限（通知、附近的设备、允许后台运行），随后按引导弹窗点「前往开启」打开系统「通知管理 → OPAirDrop」中的**「流体云显示实时活动」**与**「横幅通知」**。
2. 看首页「环境 → root 权限」：显示「已获取」，副标题是授权管理器与版本；显示「未获取」则先去管理器授权。
3. 进功能页 → 驱动 →【安装】。约 15 秒，中途 Wi-Fi 会断一下（驱动不能在 Wi-Fi 活着时替换）；安装前会自动检测冲突 Root 模块（`rc=24`，如已启用 `owly` 等含同源 WLAN 驱动的模块）与内核模块卸载权限（`rc=18`）；装好右边胶囊变「已就绪」。如需重启后免手动重装，可顺手打开下方「开机自动加载驱动」开关（需通过 `SM8750`/`sun` + `6.6.x-android15` + `WCN7861` 校验；有 Root 管理器时自动部署零挂载点开机模块，无管理器时允许自启动走应用广播兜底）。
4. 在 LSPosed 里启用本应用模块，作用域勾选「系统界面」与「系统」；回首页确认「环境 → 框架」报出 LSPosed 版本且作用域齐全，缺失时点那一行按提示申请。
5. 在控制中心编辑页把【隔空投送】拖进快捷开关并点亮（控制中心展开后，2×1 / 2×2 磁贴可实时显示 `mm:ss` 倒计时并支持直接展开切换接收模式），或回首页点「接收文件」那一行的胶囊。
6. iPhone 侧把 AirDrop 设为「所有人」（控制中心里那项，10 分钟有效），屏幕保持解锁亮着；从相册或文件分享，在列表里选本机，本机通知上按「接受」。

### 接收

接收端一次服务一台设备，第二台排队，不会两路同时往同一个目录写。接受之后进度同时出现在通知与实时通知上；收完的结果卡写清文件名、大小与落盘目录。拒绝与超时对发送端都是失败，在本机是两句话：拒绝是「已拒绝」，超时是「邀请已过期」，没人看见这条邀请，不等于他拒绝。

### 发送

两条入口、一条路径：系统分享面板，或首页「发送文件」的文件选择器，选完都交给同一个发送页。面板先显示「正在搜索附近设备……」，设备出现后点头像，等对方在 iPhone 上确认，环走完写「发送完成」。发送不需要本机处于接收状态，也不需要打开接收开关。

### 保存位置

| 收到的东西 | 落在哪 |
| --- | --- |
| 照片、视频 | `DCIM/AirDrop` |
| 其余：文档、压缩包、安装包、无扩展名文件 | `Download/AirDrop` |
| 功能页「传输与设备 → 保存位置」填了目录 | 全部进那一个目录，不再分类型 |

同名文件默认并排留两份（`IMG_0001.jpg` 与 `IMG_0001 (1).jpg`）。卡片上报的是落盘后回查到的真名，不是提交时的名字。

## 已知限制

- **全场景无线共存（149 窄频超集 SCC + 2.4 GHz 热点并发 + 5G/6G 热点双向系统级仲裁浮窗 + 纯驱动 4G/5G 蜂窝共存 + 双 WLAN / 双通道加速）**：驱动默认启用 `passthru_sta_coexist=5`、`passthru_sta_149_wide=1` 与 `passthru_coex_modem_mode=2`（纯驱动层在传输期暂停 WCI-2 退让并禁止 4G Quick FTDM，保持移动数据开启即可满速接收；149 窄频 20/40 MHz Wi-Fi 自动升格 80 MHz 容器实现不断网真 SCC），支持 `2.4 GHz 个人热点 + 5G Wi-Fi + AWDL`、`双 WLAN（5G+2.4G）` 与 `双通道网络加速（WLAN+蜂窝）` 直接并发；实测 6 GHz 热点与部分 6 GHz Wi-Fi 环境同样无法与 AWDL 稳定共存，因此 5 GHz 与 6 GHz 个人热点均由 LSPosed `CoexDialogHook` 在控制中心/通知中心之上弹出 ColorOS 17 原生 `45 dp` 超椭圆实时高斯模糊系统浮窗进行双向一键切换（仅纯 2.4 GHz 热点可共存；确认关闭隔空投送前完整等待 mDNS `TTL=0` 撤回包送达 iPhone）。5 GHz 160 MHz 已有用户实测可共存；详见 [`docs/COEXISTENCE-MASTER-PLAN.md`](docs/COEXISTENCE-MASTER-PLAN.md)。
- **原厂固件零修改双向硬件 A-MPDU（已突破）**：此前 AP RAW 模式（`passthru_fwtype=1`）受限于商用 `amss20.bin` 固件禁止 RAW 路径 TQM 聚合，发送上限止步于 ~21.5 MB/s。现已通过 **`STA (2) + TDLS (2) + NATIVE_WIFI (1)` + `passthru_sta_action_rx=0` + `WMI_MGMT_RX` AWDL Action 转发 + `dp_tx=2 / collect_us=0 / ackfilter=1` + 256 帧 TX BA** 在 100% 原厂固件上激活硬件 TX A-MPDU，实机发送稳态 **L3 86.0–91.8 MB/s**、接收稳态 **L3 97.2–100.5 MB/s**；完整逆向与排坑过程归档于 [`docs/WCN7861-HW-AMPDU-REVERSE-ENGINEERING.md`](docs/WCN7861-HW-AMPDU-REVERSE-ENGINEERING.md)。
- **按需休眠唤醒与省电已落地**：`AwdlPower` + `awdl-stack.sh sleep/wake` 已默认启用「10 分钟接收自动关闭（传输中顺延）+ 息屏或关面板无传输 1.2 s 自动休眠释放 `wlan_passthrough` 与 `monitor_mode_wakelock`、亮屏或开发送页 ~1–2 s 自动自动恢复且不断 Wi-Fi」；内核同步开启 `passthru_ap_no_ps=0` 允许固件浅休眠并移除热路径调试日志。唤醒失败按 30 秒、2 分钟退避，第 3 次起暂停自动唤醒（手动开接收、开发送页或重装驱动即恢复）；`awdld` 零 `su` 休眠若被驱动栈锁挡下，下一次休眠请求会补做接口拆除，不会谎报已休眠。
- **重启后驱动加载**：内核模块随系统重启自动回退原厂（`/vendor` 分毫未动）。默认可在功能页一键重装（约 15 秒）；也可在功能页开启「开机自动加载驱动」：通过严格硬件与内核校验后，具备持久化 Root 管理器时由零挂载点模块 `/data/adb/modules/opairdrop_boot/` 在开机早期自动加载（OTA 换内核自动自禁、卸载 App 自动自清、覆盖升级自动同步），否则回退应用广播兜底，加载后随即按需休眠省电。
- **证书指纹「相符也照常发」那一支还没在真实 iPhone 上走过。**「不符就拒」已用错误指纹的握手验过，能给出可读原因。

## 项目结构

```text
OPAirDrop/
├── crates/            Rust 协议栈，八个 crate，协议知识只在这里
│   ├── bplist/        Apple 二进制 plist 读写
│   ├── cpio/          cpio odc/newc、DVZip 分块、gzip 识别
│   ├── mdns/          DNS 报文编解码
│   ├── http/          双向流式 HTTP/1.1 解析
│   ├── awdl/          AWDL 数据面、/dev/tun 与 AF_PACKET、awdld 守护进程
│   ├── airdrop/       三端点语义、客户端、服务端、收件箱
│   ├── settings/      参数表：键、区间、文案三合一
│   └── ffi/           C ABI 与 JNI，Java 侧唯一入口
├── android/           Android 应用（Release 启用 R8 强混淆，关闭 shrinkResources 以保留音频资源）
│   ├── app/           根目录入口与按模块分包（live/ net/ send/ receive/ ui/ hook/）
│   └── build.sh       一条命令出 APK：先 Rust，后 Gradle
├── kernel/            随包内核模块、驱动源码覆盖层与校验清单
├── tools/             链路拉起（awdl-stack.sh）、内核构建（tools/kernel/）与开发调试脚本（tools/dev/）
├── fuzz/              四个解析器的 libFuzzer 入口
├── CHANGELOG.md
└── LICENSE
```

界面没有 XML 布局，全部代码绘制。`dependencies` 只有三条：`compileOnly 'io.github.libxposed:api:102.0.0'`（框架在目标进程注入，不进包）、`implementation 'io.github.libxposed:service:102.0.0'`（读框架版本与作用域，须进包）、`testImplementation junit`。没有 AndroidX、没有 Kotlin，APK 里只有框架类、Rust 库与内核载荷。

## 开发入口

在仓库根目录：

```sh
# 出包：先交叉编译 aarch64 的 Rust，再打 APK
bash android/build.sh assembleDebug
bash android/build.sh assembleRelease
bash android/build.sh clean

# 全量测试
cargo test --workspace          # 492 passed / 0 failed / 1 ignored
bash crates/ffi/jvm/check.sh    # 395 条 ok，桌面 JVM + -Xcheck:jni

# 门禁
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
```

JDK、SDK 与 Gradle 放在 `tools/` 下，脚本按名字取而不查 `PATH`，可用 `JAVA_HOME`、`GRADLE_BIN`、`CARGO_BIN` 覆盖。产品脚本在 `tools/`（`awdl-stack.sh`、`make-kernel-assets.sh`、`verify-payload.sh`、`tools/kernel/`）；真机抓包与调试脚本已归整至 `tools/dev/`（`capture.sh`、`tap.sh`、`awdld-probe.sh`、`hans_guard.sh`、`hans_netfix.sh` 及 `tools/dev/pcap/` 读包分析脚本）。

日志默认按 `debug` 记（可在设置页调整 `log.level`），不做单日体积封顶并自动保留最近 7 天，落在应用私有日志目录，可在设置页「诊断」查看日志或一键导出脱敏诊断包。

## 文档

- [更新日志](CHANGELOG.md)：每个版本做了什么。
- [内核载荷与驱动源码](kernel/README.md)：四个模块的来源、改动与复现方法。
- [实况照片格式与收发规范](docs/LIVE-PHOTO.md)：iPhone / ColorOS / 微信三端实况结构、无损保真与老机型 HDR 兼容策略。
- [EHT80 / VHT80 吞吐与链路攻关记录](docs/EHT80-VHT80-PLAN.md)：吞吐演进、多信道共存实测与硬件 TX A-MPDU 验收记录。
- [全场景无线共存架构与实施计划](docs/COEXISTENCE-MASTER-PLAN.md)：休眠零干扰、5G 蜂窝 MWS Coex 治理、2.4G SAP/双 WLAN/双通道加速并发及 5G 热点双向系统级高斯模糊仲裁方案。
- [WCN7861 原厂固件硬件 A-MPDU 逆向全记录](docs/WCN7861-HW-AMPDU-REVERSE-ENGINEERING.md)：零修改原厂 `amss20.bin` 突破双向硬件 A-MPDU（初期 45–65 MB/s，现役 HE80 256 帧 BA 已达 L3 86–100.5 MB/s）的完整逆向、证伪路线与参数归档。
- [许可证](LICENSE)：GPL-2.0 全文。

## 项目标识

| 用途 | 标识 |
| --- | --- |
| 应用名称 | `OPAirDrop` |
| 包名 | `com.oshare.airdrop` |
| 分享面板条目 | 隔空投送 |
| 控制中心磁贴 | 隔空投送 |
| 原生库 | `libopairdrop_ffi.so` |
| 守护进程 | `awdld` |
| 接收端口 | 8770 |
| 无线接口 | `wonder0`（AWDL）/ `awdltun0`（数据面） |
| 设置文件 | `files/settings.conf` |
| 驱动落点 | `/data/user/0/com.oshare.airdrop/files/kernel` |

## 开源许可

项目采用 **GPL-2.0-only**：允许使用、修改与再分发；分发代码或修改版时保留版权与许可声明，并按协议提供对应源码。全文见 [LICENSE](LICENSE)。

随包的四个内核模块与 `wonder-ven` 来自 Qualcomm、Oplus 原厂固件与社区补丁，版权归各自作者，不在本项目的 GPL 覆盖范围内；分发这些二进制前请自行确认来源与授权。

## 参考

设计路线参考 [t4t5/owly](https://github.com/t4t5/owly) 的 Rust 化实现；端点行为（尤其是拒绝时的应答码）与 [OpenDrop](https://github.com/seemoo-lab/opendrop) 对齐。各项目的贡献归原作者所有。

## 独立项目说明

OPAirDrop 是独立项目，与 **Apple、Google、Oplus（OPPO、一加、realme）不存在隶属、官方合作或背书关系**。

文中涉及的品牌、产品名称与商标归各自权利人所有，仅用于说明兼容对象与运行环境。AirDrop、iPhone、Mac 是 Apple Inc. 的商标；ColorOS、OPPO、一加属 Oplus。项目代码的开源许可与这些品牌、产品及商标的权属分别适用。
