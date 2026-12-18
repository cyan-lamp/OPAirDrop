# OPAirDrop 全场景共存、空口自适应与调试参数统一总方案（SM8750 / WCN7851）

更新日期：2026-12-18  
适用平台：OnePlus 13（`PJZ110`，SM8750 / WCN7851 `peach_v2`，GKI 6.6，原厂固件零修改）  
整合范围：整合原 `COEXISTENCE-MASTER-PLAN.md`、`COEXISTENCE-STRATEGY-ANALYSIS.md`、`EHT80-VHT80-PLAN.md` 与 `WCN7851-HW-AMPDU-REVERSE-ENGINEERING.md` 的共存与空口策略，作为 `main` 分支唯一权威总览。

---

## 一、全局架构与设计原则

1. **先排干外部与驱动内部干扰，稳住 VHT80 基线，再冲刺 HE80**：
   - 空口 RX 采用 **80 MHz / 2SS 宽带基带常驻自适应接收**（`chanmode=26, 11BE_EHT80`），硬件物理层原生向下全兼容解码 **HE80 / VHT80 / HT40 / HT20 / Legacy OFDM**；
   - 空口 TX 通过 `opairshare_awdl_sniff_peer_he()` 解析对端 Apple TLV 12 `ext_flags` bit 8，自动区分 `peer_he=0`（11ac 设备，严格 VHT80 2SS + 64-BA）与 `peer_he=1`（Wi-Fi 6+ 设备，HE80 2SS + 256-BA），统一走 `TID 0`（BE）。
2. **Debug 阶段参数全开放（`0644` 运行时可写）**：
   - 所有共存策略、射频开关、SG 缓冲下限、WMI 队头过滤、DBS 延迟等关键旋钮统一以 `0644` 暴露在 `/sys/module/qca_cld3_peach_v2/parameters/`，无需重编 `.ko` 即可现场 A/B 验证。
3. **Apple 区域社交信道铁律（严禁按 STA 频点盲切社交信道）**：
   - Apple AWDL 发现阶段（PSF/MIF）的 5 GHz 社交信道由**国家/监管域**决定：**中国（CN）/ 美国（US）/ 加拿大 / 澳洲** 为 **ch149（5745 MHz）**；**欧洲（EU）/ 日本（JP）/ 英国（UK）/ 韩国** 为 **ch44（5220 MHz）**。
   - **重要约束**：在中美等 ch149 区域，即使手机 `wlan0` 连在 ch44 路由器上，也**绝不能强行把 AWDL 社交信道改成 ch44**，否则会与只监听 ch149（和 ch6）的国行/美版 iPhone **完全互盲**！
   - 正确做法：
     - 驱动层、脚本与 `awdld` 对 **ch149（5745）与 ch44（5220）完全对称一等支持**（包括 `passthru_sta_149_wide` 同时覆盖 `5745 -> 5775` 与 `5220 -> 5210` 80 MHz 超集 SCC、`policy_mgr` 不再硬编码 `5745`）；
     - 社交信道按**国家/用户显式选择**决定（CN/US 默认 5745，EU/JP 可选 5220）；
     - 当 CN/US 区域 STA 位于 ch44、AWDL 位于 ch149 时，维持 AWDL=5745 保证 100% 发现互通，传输期由 **5G MCC 动态配额（`passthru_mcc_quota=80` + `passthru_mcc_rtscts=Y`）** 或独占模式兜底。

---

## 二、全场景共存拓扑与策略矩阵

| 共存场景 | 硬件射频 / MAC 拓扑 | 核心驱动与用户态机制 | 目标稳态吞吐 | 当前状态 |
| :--- | :--- | :--- | :--- | :--- |
| **1. 社交信道独占（Wi-Fi 关/断连）** | 单 MAC 100% 归 `wonder0` | `OPAIRSHARECOEXSCAN` 拦截后台定位全扫；BLE `transfer-quiet`；`coex_modem_mode=2` | VHT80: **65–75 MB/s**<br>HE80: **85–107 MB/s** | ✅ 已实现并加固 |
| **2. 2.4G Wi-Fi 真双频 DBS** | `mac0` (5G AWDL) + `mac1` (2.4G STA) 物理隔离 | `passthru_sta_force_dbs=1` 主动进 `PM_DBS`；修复 `2437` 假频点震荡；`aux_dbs_resync` 仅延后同 MAC 抖动、跨 MAC 迁移立即重调 | VHT80: **60–72 MB/s**<br>HE80: **80–95 MB/s** | ✅ 本轮已修复三大 DBS 缺陷 |
| **3. 6G Wi-Fi 真双频 SBS / MLO** | 高低频段双 MAC 物理隔离 | `passthru_sta_coexist=5` + `passthru_sta_force_dbs=1` 主动请求 `PM_SBS` | 预期 **80–95 MB/s** | ⚠️ 策略已合入，待 6G 路由实测 |
| **4. ch149 / ch44 同频 SCC（含 20MHz AP）** | `wlan0` 与 `wonder0` 共享同 MAC | `passthru_sta_149_wide=1` 将 20/40MHz 5745/5220 STA 升格 80MHz 超集；传输期拦截已连 STA `1~4 ch` 漫游扫；同 MAC `aux_dbs_resync` 延后 | VHT80: **50–62 MB/s**<br>HE80: **75–85 MB/s** | ✅ 已实现 |
| **5. 5G 异频 MCC（如 CN/US STA=ch44, AWDL=ch149）** | 单 MAC 时分切道（5220 ↔ 5745） | 保持社交信道 5745 不互盲；传输期自动施加 `passthru_mcc_quota=80` + `passthru_mcc_rtscts=1` + `mcc_latency=100`，传完自动恢复 | **35–55 MB/s**（不超时断流） | ✅ 已开启默认配置 |
| **6. 4G/5G 蜂窝 MWS 共存** | WCI-2 硬件共存接口 | `passthru_coex_modem_mode=2`（禁 4G quick FTDM + 跳过 `ch_avoid`）；寄存器实证 `rx_nss=2` 无降流 | 零掉速影响 | ✅ 已验证最优 |
| **7. 蓝牙 BLE 唤醒共存** | WCN7851 BT/Wi-Fi 共享前端 | 传输期 `RadioSession.isTransferring()` 暂停 `bleRefresh` 并切 `LOW_POWER + ULTRA_LOW` | 消除 2 s 周期锯齿 | ✅ 已实现 |

---

## 三、已实现 vs 待深挖清单（含本轮落地修复）

### 已实现与本轮落地（Stage 1 + Stage 2）
1. **射频与聚合默认参数回正（`wma_opairshare_awdl_target.h`）**：
   - 将退回 `-1` 的 4 个关键参数恢复为实测最优基线：`passthru_awdl_amsdu_opt=0`、`passthru_awdl_tx_ldpc=1`、`passthru_awdl_autorate_misc=0`、`passthru_awdl_txbf=0`。
2. **根治 `WMI_MGMT_TX` 队头阻塞（`wma_opairshare_pas_mgmt.h`）**：
   - 新增 `passthru_bridge_drop_preassoc_data=Y`（`0644`）：在完成 `opairshare_target_learn/ensure` 后，阻止 pre-assoc 单播 `fc=0088` QoS Data 帧进入 `WMI_MGMT_TX`，彻底消除 1.50 s 固件超时（`status=1`）堵死 `ADDBA Response` 及引发对端降速至 `mcs=4 nss=1` 的根因。
3. **根治 2.4G DBS 三连坑（`wlan_hdd_wondertap.c` + `wlan_policy_mgr_core.c` + `wlan_hdd_opairshare_aux_rx.h`）**：
   - `passthru_sta_force_dbs` 默认改为 `Y` 并放开为 `0644`；
   - `wlan_policy_mgr_core.c` 改为读取 `pm_conc_connection_list` 真实 `sta_freq`，消除 `2412 <-> 2437` 假频点震荡；
   - `opairshare_aux_dbs_resync_fn` 跟踪 `opairshare_aux_last_pas_mac`：仅在同 MAC 抖动时延后 `passthru_aux_dbs_defer_ms=500`，若发生跨 MAC 迁移（`mac0 <-> mac1`）立即重调 `opairsharerx0`。
4. **3-buffer SG REO 估长保护与 OOR 重复帧过滤（`dp_be_rx.c` + `dp_rx.c` + `dp_rx_err.c`）**：
   - `passthru_sg_min_bufs` 默认回正为 **`2`**（`0644`，范围 `2..6`），避免 2-buffer VHT80 A-MSDU（`3006 B`）在 REO 环被 `bufs_needed=3` 卡死；3-buffer HE80 设备可现场切 `3`。
   - 新增 **`passthru_rx_oor_deliver=N`**（`0644`）独立门控 `dp_rx_oor_handle()`，默认关闭：90s 零丢包抓包（`2,808,069` 包）已 100% 实锤 `HAL_REO_ERR_REGULAR_FRAME_OOR (10)` 下送入的帧几乎全为 `2.32ms` MAC 层重复重传（`TSval` 完全相同、`DUP_SAME_TS=2,803`），此前强送进 TCP 栈会引发 `4,617` 次 DUPACK+DSACK 风暴；保留 `passthru_rx_err_deliver=Y` 仅服务 `2K-jump` 恢复。
5. **传输期动态暂停 STA 固件 RSO 漫游（`wma_opairshare_pas_mgmt.h`）**：
   - 新增 **`passthru_coex_pause_rso=Y`**（`0644`）：进入活跃传输时通过 `wlan_cm_disable_rso` 暂停当前 STA 固件自主漫游扫描，传完自动 `wlan_cm_enable_rso` 恢复，根治 2.4G DBS 传输期每 12~16s 漫游跌速。
6. **ch44 / ch149 对称化（`wlan_policy_mgr_action.c` + `target_if_vdev_mgr_tx_ops.c`）**：
   - `policy_mgr` 扫描并发连接表查找真实 `PM_PASSTHRU_MODE` 频点，不再假设仅 `index 0` 或写死 `5745`；`passthru_sta_149_wide` 同时对 `5745 -> 5775` 与 `5220 -> 5210` 生效。
7. **Rust `awdld` 实时 STA 频点巡检与反向 TCP ACK 零憋包修复（`crates/awdl/src/{bin/awdld.rs,schedule.rs,link.rs}`）**：
   - `Radio::tick()` 在 `Phase::Settled` + `Want::Share` 下每 3 秒轻量刷新 `sta_mhz()`，频点变化时立即输出 `RADIO_STA_CHANGE` 并更新回执文件，消除 `sta=5745` 冻死现象。
   - **消除 20s 线性爬坡根因**：`schedule.rs` `offer_map()` 对从稀疏发现表扩窗至活跃传输（`>=8` 槽且含新增槽位）的 map 绕过 `SEQ_HOLD_US=1.05s` 扣押；`link.rs` `peer_live()` 区分 `ch=0` 空闲槽与 `ch=6` 显式异频槽，不再在旧稀疏 `0` 槽截断慢启动 ACK；`flush()` 遇队首多播/大包关窗改为 `rotate_left(1)` 跳过，消除对纯 TCP ACK 的队头阻塞。
8. **全量 Debug 参数 `0644` 化**：
   - 批量将原本 `0444` 只读的关键 `passthru_*` 开关开放为 `0644`。

### 后续待深挖（Stage 3 / 长期演进）
1. **HE80 真机冲刺（待拿到 Wi-Fi 6+ iPhone 后零编译压测）**：基于 `0644` 参数做 `tx_he=3/4/5`、`tx_ampdu_size=256`、`ba_amsdu=0/1`、`sg_min_bufs=2/3/4` 矩阵验证。
2. **启动级固定派生 MAC（借鉴 `nekodrop` Issue #142）**：在 `awdl-stack.sh` / `awdld` 引入同次开机固定 MAC，减少热重启后对端邻居表与旧 BA 会话残留。
3. **PC `nekodrop` 互传稳定性深挖**：针对 PC 端大 TSF 漂移（`err=-1859..+459tu`）在 `awdld` 增加平滑滤波与发送窗口保护，消除 `Broken pipe` 与 `txerr` 抖动。
4. **6G Wi-Fi SBS & 3 口 MLO 实机验证**：验证 `PM_SBS` 与三并发 MLO 下的 LMAC 隔离和吞吐。

---

## 四、运行时可写（`0644`）核心调试参数速查表

路径前缀：`/sys/module/qca_cld3_peach_v2/parameters/`

| 参数名 | 默认值 | 权限 | 作用与调优说明 |
| :--- | :--- | :--- | :--- |
| `passthru_awdl_tx_ldpc` | `1` | `0644` | 开启 VDEV LDPC 编码（`-1` 跳过会引发严重掉速，保持 `1`） |
| `passthru_awdl_txbf` | `0` | `0644` | 关闭无探测 TX Beamforming（保持 `0`） |
| `passthru_awdl_amsdu_opt` | `0` | `0644` | 关闭固件 A-MSDU 尺寸优化（保持 `0`） |
| `passthru_awdl_autorate_misc` | `0` | `0644` | 锁定 Smart RC 杂项配置（保持 `0`） |
| `passthru_bridge_drop_preassoc_data` | `Y` | `0644` | 丢弃 pre-assoc 单播 `fc=0088`，防止 1.5 s 堵死 `WMI_MGMT_TX` / `ADDBA_RESP` |
| `passthru_sg_min_bufs` | `2` | `0644` | `sg_len==0` 时 SG 最小等待缓冲数（`2..6`，VHT80 2-buf 默认 `2`，HE80 3-buf 可切 `3`） |
| `passthru_rx_oor_deliver` | `N` | `0644` | 是否把 REO OOR 错误环帧强送 TCP 栈（默认 `N` 以恢复硬件重复帧过滤，消除 DUPACK 风暴） |
| `passthru_coex_pause_rso` | `Y` | `0644` | 活跃传输期暂停 STA 固件 RSO 漫游扫描，传完自动恢复 |
| `passthru_sta_force_dbs` | `Y` | `0644` | 主动请求 `PM_DBS` / `PM_SBS`（2.4G DBS / 6G SBS 物理双 MAC） |
| `passthru_aux_dbs_defer_ms` | `500` | `0644` | 传输期同 MAC `mon_vdev` 重调延后毫秒数（`0`=不延后；跨 MAC 迁移始终立即执行） |
| `passthru_sta_coexist` | `5` | `0644` | 共存等级（`5`=全频段 DBS/SCC/MCC/SBS/MLO） |
| `passthru_sta_149_wide` | `Y` | `0644` | 20/40 MHz ch149 (`5745`) 与 ch44 (`5220`) STA 升格 80 MHz 超集 SCC |
| `passthru_mcc_quota` | `80` | `0644` | 5G 异频 MCC 传输期 AWDL 配额百分比（`0`=关闭，`20..80`） |
| `passthru_mcc_rtscts` | `Y` | `0644` | 5G 异频 MCC 传输期开启 RTS/CTS 保护 |
| `passthru_coex_modem_mode` | `2` | `0644` | 蜂窝 MWS 共存模式（`2`=WCI-2 + 禁 4G quick FTDM，安全基线） |
| `passthru_awdl_tx_he` | `3` | `0644` | TX PHY 模式（`0`=纯 VHT80，`3`=自动 HE80+256BA / 11ac 自动回退 VHT80） |
| `passthru_awdl_tx_ampdu_size` | `256` | `0644` | HE80 TX A-MPDU 聚合上限（VHT80 对端自动保持 64） |
| `passthru_awdl_ba_amsdu` | `1` | `0644` | ADDBA Response 是否声明支持 RX A-MSDU（`0`/`1` 现场 A/B） |
| `passthru_awdl_ba_window` | `256` | `0644` | RX Block Ack 窗口上限（VHT80 对端按对端请求取 `min(256, 64)=64`） |
| `passthru_awdl_tid` | `0` | `0644` | TX/ADDBA TID（保持 `0`，兼容全系 11ac/11ax Apple 设备） |
| `passthru_sta_regular_rx` / `passthru_sta_action_rx` | `Y` / `N` | `0644` | 共享 RX 环控制与 Action 帧归还固件开关 |
