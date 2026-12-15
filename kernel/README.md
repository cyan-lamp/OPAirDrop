# kernel：SM8850（canoe / Linux 6.12）随包内核载荷

## 本目录的职责

OPAirDrop `sm8850` 分支专用于第五代骁龙 8 至尊版（`SM8850` / `canoe`）+ 高通 WCN7851（`qca_cld3_peach_v2`）+ Android 16 GKI 6.12 设备运行 Apple AWDL 链路。标准 Android Wi‑Fi 驱动不提供 passthru / monitor 混杂收帧、NDI vdev 身份与 AWDL 目标过滤能力。本目录提供打过补丁的 SM8850 专属 WLAN 驱动，由 APK 在设备上用 `insmod` 顶掉原厂同门模块，从而得到可控的 AWDL 数据面。

- **载荷（与 `main` 分支完全一致的扁平结构）**：下表 5 个文件（4 个 `.ko.gz` + `wonder-ven`）直接位于 `kernel/` 根目录，Gradle 的 `stageKernelAssets` 任务从本目录读取并 gunzip 进 APK 的 `assets/kernel/`。
- **源码参考**：SM8850（Linux 6.12 / `canoe_perf_qca_cld_peach-v2`）在独立 `sm8850` 内核树上同步移植全部 passthru / HE80 / 共存 / 稳定性补丁并构建产物入库；`source/` 目录保留 `SM8750`（Linux 6.6）覆盖层与补丁用于跨版本 diff 对照，详见 [`source/README.md`](source/README.md)。
- **回滚保证**：`/vendor/lib/modules` 与 `/vendor_dlkm/lib/modules` 下的原厂模块分毫未动，`insmod` 顶替、重启即回原厂；链路起不来时 `tools/awdl-stack.sh stop` 也能恢复。

## 载荷（`SM8850` / `canoe` / Linux 6.12）

| 文件 | 原始字节 | gz | sha256（原始字节） | 是什么 |
| --- | --- | --- | --- | --- |
| `qca_cld3_peach_v2.ko.gz` | 21 565 536 | 5 657 067 | `1aa18d7fe57de042226383095f43a2d3609a5db4c134912e4b5b039be4d61766` | `canoe_perf_qca_cld_peach-v2`（Linux 6.12，**2026-12-16 `beta16`**）：完整移植双向硬件 A-MPDU、HE80 256 帧 TX BA、零拷贝批量 DP TX、全场景共存与稳定性修复；对齐 `vermagic`（`6.12.69-android16-6-o-ge45e65e309c0-4k`）并同步修补 `__versions` 与 `__version_ext_crcs`（`cfg80211_inform_bss_frame_data` `0xa8c56d7b -> 0xbc699095`）；含 `PASSTHRU+STA` 预建 fake BSS peer（修 `WMI_VDEV_START status=8`）、`dp_rx_sg_create()` 空指针解引用崩溃防护、移除非必要 `WQ_MEM_RECLAIM`、`dp_rx_oor_handle()`/`dp_2k_jump_handle()` RAW 投递与 `dp_be_rx` scatter-len peek、`opairshare_dp_rx_stats`（含分散 A-MSDU 尾分片 `MSDU_END` 读取修复与 `OPAIRSHAREOORNOP` 静默丢包诊断、`OPAIRSHAREBA` `req` 窗口日志）与 `dp_tx` `bulk_bw` 统计、`passthru_sta_149_wide`（149 窄频超集 80 MHz SCC）、`passthru_coex_mws_query` 五态 MWS 诊断与 `passthru_coex_modem_mode=0..4`（默认 `2`）、`passthru_mcc_quota` 异频 5G MCC 动态配额、`opairshare_aux_stop()` `rtnl_lock` 死锁修复与 PASSTHRU `STA kickout` 误报屏蔽。gz sha256 `a516e2a31524461bc39f567915625a6c231ea03c205c31323488a77394a33390` |
| `mac80211.ko.gz` | 1 759 720 | 498 312 | `bb6768c2b71ebb665527cc96c3bf68814f932dd00057f0c7e2c7381bac8a86e5` | Linux 6.12 `mac80211`，编入 `minstrel_ht` 与 `kvcalloc` `local->cvars` 防内存碎片化补丁（消除长开机 order-8 `-ENOMEM` 失败），已 `llvm-strip --strip-debug`。gz sha256 `4f67f8a3d9c4c0e20be48af70fadc3040bce67336afc0d1ce000437842b98eba` |
| `wonder.ko.gz` | 89 944 | 23 693 | `8a256c43ff35b946394bedff56a07a2f83e384bdcd1c316daf062887f075ba0d` | Linux 6.12 `wonder0` 驱动（mac80211，含 `wonder_configure_filter` 掩码收敛修复）。gz sha256 `de866914d223013065656fdde9064ba82fbb145cc24164584dc22cc40e73b806` |
| `opairshare_wonder_provider.ko.gz` | 15 816 | 3 246 | `440ead33a400a0f74e74ef185122666d2f8e5030a5ac69b2060b05aa92fa3b98` | Linux 6.12 `qca_cld3_peach_v2` ↔ `wonder` 绑定 provider。gz sha256 `079c999a55cd64ecfb85a521d46b737776af10c437111bfdec6ebb89a1cd849a` |
| `wonder-ven` | 12 072 | — | `05addc366703d8885ac2ddfeec9a2cb576bee622edb215bdfb7f35b17f53d677` | vendor 命令小工具，用法 `wonder-ven <if> feed <freq> <bssid>` |

注：`kernel/PAYLOAD.sha256` 登记上述 5 份载荷的 sha256，`bash tools/verify-payload.sh` 据此做仓库门禁；APK 在设备上解包至 `files/kernel/` 并按 SHA-256 逐个校验后装载。

## SM8850（Linux 6.12）核心移植与修复要点

1. **双段 CRC 对齐（Linux 6.12 `EXTENDED_MODVERSIONS`）**：Linux 6.12 启用扩展符号表，需同步修补 `__versions` 与 `__version_ext_crcs`（`cfg80211_inform_bss_frame_data`：`0xa8c56d7b -> 0xbc699095`），确保在原厂内核上 `insmod` 零 `disagrees about version` 报错且导出符号相对基线 `+0/-0`。
2. **`PASSTHRU+STA` 预建 fake BSS peer**：补齐虚拟 BSSID `00:25:00:ff:94:73` 的预建 peer，修复 SM8850 固件 `WMI_VDEV_START status=8`。
3. **RX 数据面、遥测与稳定性加固（2026-12-15–12-16）**：
   - `dp_rx_sg_create()` 增加 `head_msdu` / `tail_msdu` 空指针防护，消除碎片化 RAW 帧触发内核崩溃；
   - `dp_rx_oor_handle()` 与 `dp_2k_jump_handle()` 补齐 PASSTHRU RAW 帧投递路径并跳过误发 `DELBA`，防止 REO 乱序/2K 跳窗吞帧；
   - `dp_be_rx` 补齐 scatter-len peek，避免首包长度为 0 的多段 RAW 帧误丢；
   - 移除 `opairshare` 工作队列上非必要的 `WQ_MEM_RECLAIM` 标志；
   - `beta16` 修复 `dp_rx_deliver_raw_passthru()` 在分散多段 RAW A-MSDU 上从尾分片读取 `HAL_RX_MSDU_END`（恢复 `opairshare_dp_rx_stats` 调制/RSSI 遥测），并新增 `OPAIRSHAREOORNOP`（`no_peer`/`disabled`）限流诊断与 `OPAIRSHAREBA: response` `req` 窗口日志；
   - **真机实测（`beta15`，OPPO `PMA120`，`1,896.77 MB` 单文件）**：TX 端到端 **90.15 MB/s**（L3 5s 稳态 **95.1–100.1 MB/s**，`107.9 MPDU/PPDU`，`max_mpdu=256`，HE80 MCS11），RX 端到端 **70.93 MB/s**（峰值 **96.36 MB/s**，L3 峰值 **98.21 MB/s**）。
4. **全场景无线共存对齐（2026-12-15）**：
   - 合入 `passthru_sta_149_wide`（`awdl-stack.sh` 默认置 `1`），将 149 窄频 20/40 MHz STA 容器升格 80 MHz 超集实现不断网真 SCC；
   - 合入 `passthru_coex_mws_query` 五态 MWS 固件查询与 `passthru_coex_modem_mode=0..4`（默认 `2`，含 4G Quick FTDM 极性修复）；
   - 合入 `passthru_mcc_quota`（`20..80`）/ `passthru_mcc_rtscts` 异频 5G MCC 动态配额控制；
   - 保留 `opairshare_aux_stop()` `rtnl_lock` 死锁修复、`dp_rx_packet_cbk_passthru()` 去冗余 `qcom_rx_wakelock`、RX BA 竞态修复与 PASSTHRU `STA kickout` 误报屏蔽。

## 校验清单

装载前先比对，不以「看起来能跑」为准：

1. **是否同一批字节**：设备侧 `su -c sha256sum /data/user/0/com.oshare.airdrop/files/kernel/*.ko`，与载荷表对照；APK 在装载前亦按 SHA-256 逐个核对，核不过即不装。仓库侧可运行 `bash tools/verify-payload.sh`，按 `kernel/PAYLOAD.sha256` 核五份载荷。
2. **符号与 `vermagic`**：四颗 `.ko` 均须对齐 `6.12.69-android16-6-o-ge45e65e309c0-4k SMP preempt mod_unload modversions aarch64`，且 `qca_cld3_peach_v2.ko` 导出符号相对基线 `+0/-0`。
3. **装载后**：`dmesg` 不应出现 `disagrees about version`、`Unknown symbol`、`invalid module format`、`KCFI`、`BUG:`、`Oops` 中任一条；`lsmod` 四行俱在；`iw dev wonder0 info` 报 `channel 149 (5745 MHz), width: 80 MHz, center1: 5775 MHz`。
4. **回滚**：`/vendor` 与 `/vendor_dlkm` 全程未动；`rmmod` 四个自建模块，或直接重启，即回原厂。
