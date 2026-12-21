# OPAirDrop 全场景无线共存架构与实施计划（OnePlus 13 / WCN7861）

更新日期：2026-12-18  
目标平台：OnePlus 13（`PJZ110`，SM8750 / `sun`，高通 WCN7861 / `peach_v2`，Android 17 / ColorOS 17，内核驱动 `qca_cld3_peach_v2.ko`）  
定位：面向 **Wi-Fi 6 / Wi-Fi 7（MLO）、STA+SAP、蜂窝+SAP、双通道网络加速（WLAN+蜂窝）、双 WLAN 加速、5G 自动/NSA/SA 蜂窝数据** 等全量日常网络形态的驱动层 + 协议栈 + 应用层综合共存方案。

---

## 一、硬件射频拓扑与现役内核源码瓶颈总览

### 1.1 WCN7861（Peach v2）物理能力边界
- **双物理 MAC（`mac0` / `mac1`）**：
  - **SMM（Single MAC Mode）**：单 MAC 聚合资源，支持 5 GHz 160 MHz / 6 GHz 320 MHz 单链吞吐。
  - **DBS（Dual Band Simultaneous）**：`2.4 GHz` + `5 GHz / 6 GHz` 独立双 MAC 真并发（已实测 2.4G AP + 5745 MHz AWDL 满速零干扰）。
  - **SBS（Single Band Simultaneous）**：低 5 GHz（`≤ sbs_lower_band_end_freq`，通常为 UNII-1/2A `5180–5320 MHz`）+ 高 5 GHz / 6 GHz（`5500–7115 MHz`）独立双 MAC 并发。
  - **Wi-Fi 7 MLO / EMLSR**：单 STA 逻辑接口底层对应 2 条 `PM_STA_MODE` 物理链路 vdev（如 2.4G+5G、5G+6G、低5G+高5G）。
- **AWDL 现役工作信道**：
  - 固定主信道 **5 GHz ch 149（`5745 MHz`）**，发现期 20 MHz、传输期自适应切换 80 MHz（VHT80/HE80/EHT80）。
  - 历史实机已证伪：**5 GHz ch 44**（国内 iPhone 槽位图全程 `15×149 + 1×6`，无 ch 44）与 **2.4 GHz ch 6**（商用 `amss20.bin` 在 2.4G PASSTHRU+monitor 路径直接 FW 崩溃）。因此全盘方案均以 **AWDL 驻留 5745 MHz（ch 149）** 为前提设计。

### 1.2 现役内核源码中的 6 处核心共存瓶颈（源码级定位）

| # | 源码位置 | 现状逻辑 | 导致的实际故障 / 限制 |
| --- | --- | --- | --- |
| **B1** | `kernel/source/driver/wlan_policy_mgr_opairshare_sta_coexist.h:45-82` (`opairshare_sta_counterpart`) | 强校验 `mode ∈ {PM_STA_MODE, PM_PASSTHRU_MODE}` 且 `opposite == 1, own <= 1, !unexpected` | **统一拦截多接口**：遇到 `PM_SAP_MODE`（热点）、第 2 条 `PM_STA_MODE`（双 WLAN 加速）、Wi-Fi 7 MLO 双链路时全部判 `unexpected = true` 回退原厂表被拒绝。 |
| **B2** | `kernel/source/driver/wlan_policy_mgr_opairshare_sta_coexist.h:96-128` (`policy_mgr_opairshare_sta_freq_allowed`) | 仅放行 `5745`、`2412–2484`、非 DFS 5G（`coex=3`）或全 5G（`coex=4`） | **完全漏掉 6 GHz（5955–7115 MHz）**；`coex=3` 默认拦截 5G DFS（ch 52–144）。 |
| **B3** | `wlan_policy_mgr_get_set_utils.c:10633-10651` + `wlan_policy_mgr_core.c:4360` (`policy_mgr_allow_new_home_channel`) + `tools/awdl-stack.sh:2440-2455` (`cmd_sleep`) | 1. 5G **ch 36 @ 160 MHz** 绑定 ch 36–64（跨 UNII-2A DFS 信道 52–64），`wlan_reg_get_5g_bonded_channel_state_for_pwrmode()` 判定 `is_dfs_ch = true`；<br>2. `cmd_sleep()` 只删了 `wonder0`，未拆除 `opairsharerx0`（`QDF_MONITOR_MODE`）及清除 `opairshare_aux_flags_owned` | **解释了为何“AWDL 休眠仍连不上 5G ch 36 160 MHz”**：160 MHz 触发 DFS 并发/带宽审查，而休眠态残留的 `opairsharerx0` monitor 会话或未恢复的 SMM/160 MHz 硬件模式阻塞了 160 MHz 建链；活跃态则直接被 DFS+MCC 策略拒绝。 |
| **B4** | `kernel/source/driver/wlan_policy_mgr_action.c:1140-1146` + `wlan_hdd_wondertap.c:209-251` | 仅对 `PM_PASSTHRU_5 + 2.4G` 显式下发 `PM_DBS` | 未对 **低 5G + ch149** 或 **6G + ch149** 显式请求 `PM_SBS` / `PM_DBS`，导致固件默认把 5G 非 149 STA 与 AWDL 挤在同一个 `mac0` 上跑 MCC 掉速。 |
| **B5** | `kernel/source/driver/wlan_hdd_scan.c:518-541` | `PM_PASSTHRU_MODE` 在线时仅允许 `QDF_STA_MODE` 扫描且过滤掉非白名单信道 | 6 GHz 与 DFS 信道在扫描阶段即被裁掉，系统根本搜不到 6G/DFS 路由器；SAP/第二 STA 扫描直接返回 `-EINVAL`。 |
| **B6** | 5G NR / LTE 蜂窝 MWS Coex（`qca-wifi-host-cmn/umac/regulatory/core/src/reg_lte.c:189` + WCN7861 FW WCI-2 UART） | 本机双卡电信/联通驻留 **5G NR SA Band n78（3.41–3.51 GHz）**；关 Wi-Fi 时 `rmnet_data3` 成为默认路由，后台心跳每数快速唤醒基带，经硬件 WCI-2 向 WCN7861 发 MWS Coex 事件 | Host 侧虽已跳过不安全信道切换（`skipping LTE Coex unsafe channel change`），但 WCN7861 FW 执行 **MWS TDM / DPWB SINR 测量间隙**，每 5–6 秒短暂打断 1 个 TCP 分片，触发对端 CUBIC 减窗形成 6–18 MB/s 锯齿（实测关闭移动数据或开飞行模式立即稳跑 **80–85.7 MB/s, OFO=+0**）。 |

---

## 二、全场景无线共存总矩阵（5 大类 / 18 个细分场景）

> 状态说明：`已验证` = 已在 OnePlus 13 实机跑通；`可驱动解锁` = 硬件支持，需按本文 Phase 0–3 补齐驱动/协议栈逻辑；`物理上限需策略协调` = 超过双 MAC 物理上限或存在频谱强冲突，需按规则自动降宽/切链路/按需让位。

### A 类：关闭 Wi-Fi + 蜂窝数据网络 + AWDL

| 场景 ID | 场景描述 | 物理/固件冲突机制 | 当前状态 | 目标共存方案 | 预期速率与体验 |
| --- | --- | --- | --- | --- | --- |
| **A1** | 关 Wi-Fi + 飞行模式 | 无蜂窝射频活动，无 WCI-2 事件 | 已验证（**83–85.7 MB/s, OFO=0**） | 保持现状作为基准线 | 80–85+ MB/s 稳态 |
| **A2** | 关 Wi-Fi + 5G 自动模式（含智能 5G/4G 切换） | 默认路由在 `rmnet_data*`，后台流量唤醒 5G n78/n41，WCI-2 触发 FW MWS TDM/DPWB 间隙 | 已验证（与 A4 同链路，`WMI_MODEM_STATE_OFF` 生效） | **Phase 1（方案 2）**：AWDL 活跃传输期由驱动按需下发 `WMI_MODEM_POWER_STATE_CMDID(OFF)` 暂停 WCI-2 退让（传完即恢复 `ON`）+ 可选 `WMI_PDEV_PARAM_MWSCOEX_SET_5GNR_PWR_LIMIT`；保留通话/数据不断网 | 65–85 MB/s 无周期锯齿 |
| **A3** | 关 Wi-Fi + 5G NSA 模式（LTE 锚点 B1/B3/B41 + NR n78/n41 EN-DC） | EN-DC 双连接同时占 LTE+NR 射频，MWS Coex 触发频次更高，4G Quick FTDM + 5G DPWB 叠加 | 驱动已实现，待 NSA 基站实测 | **Phase 1**：同 A2 + 同步配置 `WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM=0`；若 EN-DC 硬件天线硬切仍致丢包，自动触发降级策略（提示或按开关暂停后台移动数据） | 目标 60–80 MB/s |
| **A4** | 关 Wi-Fi + 5G SA / NSA+SA 混合模式 | 当前电信/联通主用 5G NR SA n78（3.41–3.51 GHz），与 5 GHz WLAN 存在 WCI-2 协同 | 已实机验证（**64.0 MB/s 峰值，708 MB / 18s 无锯齿**） | **Phase 1**：同 A2，已在 5G NR SA n78 实测消除 5–6s 锯齿且通话/5G 驻网正常 | 64–85 MB/s 稳态 |
| **A5** | 关 Wi-Fi + 仅 4G LTE（B1/B3/B8/B40/B41） | B40/B41（2.3–2.6 GHz）主要干扰 2.4G，对 5GHz ch149 影响较小；但 B3/B7 谐波与 WCI-2 仍可能触发 4G FTDM | 驱动已实现，待 4G 环境实测 | **Phase 1**：`WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM=0` + 同 A2 统一管理 | 目标 75–85 MB/s |

### B 类：单 Wi-Fi（Wi-Fi 5 / Wi-Fi 6 / Wi-Fi 7）+ AWDL

| 场景 ID | 场景描述 | 物理/固件并发模式 | 当前状态 | 目标共存方案 | 预期速率与体验 |
| --- | --- | --- | --- | --- | --- |
| **B1** | 连接 2.4 GHz Wi-Fi（20/40 MHz）+ AWDL | **真 DBS**（`mac0`=2.4G STA，`mac1`=5G ch149 AWDL） | 已验证（双网零干扰，高速稳态） | 保持现状；确保 `opairshare_coexist_sync_lmac` 与 `opairsharerx0` 跟随 `pas_mac` | 满速并发，Wi-Fi 不断 |
| **B2** | 连接 5 GHz ch 149 Wi-Fi（20/40/80 MHz）+ AWDL | **SCC 同频**（`passthru_sta_149_wide=1` 将 20/40 MHz 窄频 STA vdev 容器升格为 80 MHz 超集，保持 AP 侧协商频宽不变） | 已实机验证（20 MHz ch 149 + 5G 移动数据双在线，9.36 GB 全程落盘均速 **79.19 MB/s**，空口 **85–88 MB/s**，**0 乱序**） | 80 MHz 与 20/40 MHz 窄频 ch 149 均直接同频不断网满速真 SCC（`RadioSession` 同步识别放行不再临时断网）；仅非 149 / DFS 5G 在 ≥50 MB 大文件 `POST /Ask` 按需临时断开并触发 `opairshare_aux_resync` 重同步 AUX 信道，传完 200 ms 自动重连 | 全带宽 149 信道不断网满速共存 |
| **B3** | 连接 5 GHz 非 149 非 DFS（ch 36–48 / 153–165，20/40/80 MHz）+ AWDL | 低 5G（ch 36–48）优先尝试 **SBS 双 MAC**；高 5G（ch 153–165）走 **5G MCC** | 已验证 5220 MHz 20MHz 可共存 | **Phase 2**：<br>1. `wlan_policy_mgr_action.c` 对 ch 36–48 + ch149 尝试触发 `PM_SBS`（若 FW 广告支持 `PASSTHRU` SBS 则直接零损耗双 MAC）；<br>2. 若 FW 仍落同 MAC MCC，发现期正常共存，高速传输期提供可选“按需独占/MCC 稳态”策略 | 发现正常；SBS 若通则满速，MCC 则中高速共存 |
| **B4** | 连接 5 GHz **ch 36–48 160 MHz**（跨 UNII-2A DFS ch 52–64）+ AWDL | 160 MHz 覆盖 5170–5330 MHz，被内核判 `is_dfs_ch = true`，且需 160 MHz 硬件模式 | 休眠态已修复通过；活跃态已有用户实测可共存 | **Phase 0 + Phase 2**：<br>1. **Phase 0（休眠零干扰）**：修复 `cmd_sleep()`，休眠时拆除 `opairsharerx0` 并释放 `PM_PASSTHRU_MODE`/`QDF_MONITOR_MODE` 全部状态，确保休眠态 160 MHz 100% 原生正常连接；<br>2. **Phase 2（活跃共存）**：允许主信道为非 DFS 的 160 MHz AP 在 AWDL 活跃时通过 SBS 或动态降宽至 80 MHz（UNII-1 非 DFS）建链，不直接拒绝连接 | 休眠态原生 160 MHz 全速；活跃态不断网/可建链 |
| **B5** | 连接 5 GHz 纯 DFS 信道（ch 52–144，20/40/80/160 MHz）+ AWDL | 含雷达检测限制，高通策略禁止单 MAC DFS MCC | 驱动已放开（待 DFS AP 实测） | **Phase 0 + Phase 2**：休眠态 100% 原生放行；活跃态若位于低 DFS（ch 52–64）且硬件支持 SBS 则走 SBS，否则在扫描/连接阶段放行并在高速传输期采用按需独占或提示 | 休眠态无影响；活跃态可连 Wi-Fi |
| **B6** | 连接 **6 GHz Wi-Fi（Wi-Fi 6E / Wi-Fi 7，80/160/320 MHz）**+ AWDL | 6 GHz（5955–7115 MHz）与 5 GHz ch149（5745 MHz）在 WCN7861 上可走 **SBS / 异频双 MAC**（320 MHz 需检查是否占满双 MAC） | 驱动已放开 6G 扫描与白名单（待 6G AP 实测） | **Phase 2**：<br>1. `policy_mgr_opairshare_sta_freq_allowed()` 与 `wlan_policy_mgr_pcl.c` 放开 `WLAN_REG_IS_6GHZ_CHAN_FREQ(sta)`；<br>2. `wlan_hdd_scan.c` 放开 6G 信道扫描；<br>3. `wlan_policy_mgr_action.c` 引导 6G STA 与 ch149 PAS 分落不同 MAC（若 6G 320 MHz 需独占双 MAC，则休眠态320 MHz，活跃期降 160/80 MHz SBS 并发） | 6G 80/160 MHz 真双 MAC 满速并发 |
| **B7** | 连接 **Wi-Fi 7 MLO（2.4G+5G / 5G+6G / 2.4G+6G 多链路）**+ AWDL | 1 个逻辑 STA 对应 **2 条 `PM_STA_MODE` 链路 vdev**，触发现役 `own > 1` 拒绝 | 驱动已合入 MLO 链路归并（待 MLO AP 实测） | **Phase 2**：<br>1. `opairshare_sta_counterpart()` 识别 `wlan_vdev_mlme_is_mlo_link_vdev(vdev)`，允许同一 MLO STA 的多条链路进入白名单判定；<br>2. 优先保留与 ch149 无冲突的链路（如 2.4G 或 6G 链路走 DBS/SBS，或 5G ch149 走 SCC）；若另一条链路为 5G 非 149/DFS，利用驱动已有 `policy_mgr_mlo_sta_set_link()` 在 AWDL 传输期临时停用冲突链路（单链路保活不断网），传完调用 `policy_mgr_clear_ml_links_settings_in_fw()` 恢复 MLO 双链路 | **Wi-Fi 7 MLO 不断网 + AWDL 满速**（较稳妥） |

### C 类：个人热点（SAP）并发 + AWDL

| 场景 ID | 场景描述 | 物理/固件并发模式 | 当前状态 | 目标共存方案 | 预期速率与体验 |
| --- | --- | --- | --- | --- | --- |
| **C1** | 蜂窝数据 + **2.4 GHz SAP** + AWDL | **真 DBS**（`mac0`=2.4G SAP，`mac1`=5G ch149 AWDL）+ 蜂窝 MWS Coex | 已实机验证（2.4G 热点不弹让位窗，可发现并传输） | **Phase 3 + Phase 1**：驱动放开 `1×SAP(2.4G) + 1×PASSTHRU(5745)` 的 DBS 并发，同步 `opairsharerx0` LMAC；叠加 Phase 1 蜂窝 MWS 抑制；应用层解除 2.4G 热点互斥 | **热点不关 + AWDL 满速共存** |
| **C2** | 蜂窝数据 + **5 GHz / 6 GHz SAP** + AWDL | 实测 6 GHz 与 5 GHz 热点均无法与 AWDL 稳定共存（高带宽/高频 MAC 竞争） | 已统一走双向系统级让位弹窗（5 GHz / 6 GHz 均按频段精准提示） | **Phase 3**：对所有 5 GHz / 6 GHz SAP 与 AWDL 统一走系统级居中毛玻璃弹窗双向让位（正向开启隔空投送 / 发送面板，反向重开 5G/6G 热点；仅纯 2.4 GHz 热点免弹窗共存） | 双向可控、零卡死 |
| **C3** | 蜂窝数据 + **5 GHz 非 149 SAP** + AWDL | 需 SBS（低 5G SAP + ch149）或 5G MCC（SAP 必须定时发 Beacon，MCC 抖动大） | 已实机验证（`CoexDialogHook` 双向系统级弹窗通过） | **Phase 3**：<br>1. 通过 `CoexArbiter` + `CoexDialogHook`（SystemUI `TYPE_SYSTEM_ERROR` iOS 风格实时高斯模糊弹窗）在磁贴、首页开关、发送面板与热点失败回调四处统一双向仲裁；<br>2. 用户确认后自动切换并拉起对应服务，点取消保持原状态不动 | 安全让位，操作顺畅 |
| **C4** | **Wi-Fi AP（STA）+ SAP（热点中继）** + AWDL | **3-port 并发**（STA + SAP + PASSTHRU） | 2.4G SAP + 5G STA 已验证共存；5G SAP 走系统弹窗让位 | **Phase 3**：按双 MAC 拓扑分流：<br>- **可 3-port 共存**：`2.4G SAP + 5G STA + 5745 AWDL` 实机满速共存；<br>- **5 GHz / 6 GHz SAP**：统一走系统级高斯模糊弹窗安全让位 | 合法拓扑三方共存；超限零崩溃让位 |

### D 类：ColorOS 系统网络加速特性 + AWDL

| 场景 ID | 场景描述 | 物理/固件与路由机制 | 当前状态 | 目标共存方案 | 预期速率与体验 |
| --- | --- | --- | --- | --- | --- |
| **D1** | **双通道网络加速（WLAN + 蜂窝数据并发）** + AWDL | 1. 无线层 = **B 类（WLAN 并发）+ A 类（5G 蜂窝活跃流量 MWS Coex）叠加**；<br>2. 路由层 = ColorOS `netd` 动态切换/叠加多路策略路由，极易冲刷 `awdltun0` 的 `pref 100 -> table 1087` IPv6 规则 | 已实机验证（接收正常） | **Phase 1 + Phase 2 + 路由加固**：<br>1. WLAN 侧遵循 B1–B7 并发策略；<br>2. 蜂窝侧在 AWDL 传输期同步启用 Phase 1 的 MWS Coex 抑制（防止双通道加速把 5G 基带保持在 RRC Connected 导致 5–6s 锯齿）；<br>3. `awdl-stack.sh` 保持 `pref 100 -> table 1087` 路由隔离 | 双通道加速不掉速、不触发 `ENETUNREACH` |
| **D2** | **双 WLAN 网络加速（Dual-STA：`wlan0` + `wlan1`）** + AWDL | ColorOS 双 WLAN 固定为 **5 GHz + 2.4 GHz** 两条 `PM_STA_MODE`（不会双 5G） | 已实机验证（接收正常） | **Phase 3**：<br>1. 休眠态（Phase 0）100% 放行双 WLAN；<br>2. 活跃态驱动放行 `1×5G STA + 1×2.4G STA + PASSTHRU(5745)` 并发，主/副 STA 均不断网 | 5G+2.4G 双 WLAN 正常并发 |

### E 类：AWDL 休眠 / 关闭态（绝对零干扰红线）

| 场景 ID | 场景描述 | 当前问题 | 目标标准 |
| --- | --- | --- | --- |
| **E1** | AWDL 休眠（息屏 / 关闭接收且未开发送页）或未开启 | 已修复并通过验证（`cmd_sleep()` 与内核 `opairshare_aux_flags_owned` / `opairsharerx0` 均已完整清理） | **Phase 0 红线**：休眠态 `pm_conc_connection_list` 中 `PM_PASSTHRU_MODE == 0` 且 `QDF_MONITOR_MODE == 0`、`opairshare_aux_flags_owned == false`、硬件模式完全交还原生 `policy_mgr`，**所有 Wi-Fi 6/7（含 160/320 MHz、DFS、MLO、SAP、双 WLAN）与原厂驱动 100% 一致**。 |

---

## 三、分阶段技术实施方案（Phase 0 → Phase 3）

### Phase 0：休眠态零干扰修复（最高优先级，先止血）
**目标**：解决“AWDL 休眠后仍无法连接 5G ch 36 160 MHz Wi-Fi”的问题，建立所有后续共存改造的安全底线。

1. **排查并清理 `cmd_sleep()` 残留接口与驱动状态**：
   - 检查 `tools/awdl-stack.sh` 的 `cmd_sleep()`：当前仅执行了 `ip link set opairsharerx0 down`，**没有删除 `opairsharerx0`**，也没有确认 `wondertap0` 是否已触发 `policy_mgr_decr_session_set_pcl(QDF_PASSTHRU_MODE)`。
   - 修改 `cmd_sleep()`：删除 `wonder0` 后，同步执行 `iw dev opairsharerx0 del`（或由 `wlan_hdd_wondertap.c` 在 `wondertap` stop 时自动 teardown 辅助 monitor 并复位 `opairshare_aux_flags_owned = false`、恢复原生 `regular_rx` flags）。
2. **验证休眠态硬件模式回归**：
   - 在 `wlan_hdd_wondertap.c` 停止 `wondertap` 后，确认 `policy_mgr_get_connection_count(psoc)` 不再包含任何 PASSTHRU/MONITOR 会话，触发一次 `policy_mgr_check_n_start_opportunistic_timer` / 原生 PCL 刷新，使 `wlan0` 可自由切回 **SMM 160 MHz / 320 MHz**。
3. **验收**：AWDL 休眠状态下，直接连接 **5G ch 36 160 MHz**、**5G DFS**、**Wi-Fi 7 MLO**、**双 WLAN**、**STA+SAP**，确认 100% 正常连接无报错。

---

### Phase 1：5G / LTE 蜂窝 MWS Coex 驱动级治理（方案 2 核心）
**目标**：在**不断开移动数据、不影响通话短信**的前提下，消除关 Wi-Fi + 5G（自动 / NSA / SA / NSA+SA）及双通道加速下的 5–6 秒周期丢包锯齿，将接收速率从 6–18 MB/s 恢复至 **70–85 MB/s**。

1. **驱动侧新增运行时动态控制接口（`qca_cld3_peach_v2.ko`）**：
   - 新增可写模块参数 `/sys/module/qca_cld3_peach_v2/parameters/passthru_coex_modem_mode`（`0` = 原生行为；`1` = 传输期抑制 WCI-2；`2`（现役默认）= 抑制 WCI-2 + 限 5G NR 功率 + 修复 `WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM` 极性并在活跃期置 `0` 禁 4G Quick FTDM，实现纯驱动层蜂窝共存，无需应用层断移动数据即可满速接收；`3`/`4` = 叠加 `WMI_COEX_SET_TRAFFIC_SHAPING_MODE` / `WMI_CHAN_AVOID_RPT_ALLOW` / `MWSCOEX_PCC/SCC_CHAVD_DELAY` 深度压制），配合 `passthru_coex_mws_query` 实时采集五态 MWS 固件状态。
   - 同步新增 `passthru_sta_149_wide`（`awdl-stack.sh` 默认置 `1`，将 `5745 MHz` 窄频 20/40 MHz STA vdev 启动容器升格为 `80 MHz / center1=5775` 超集而保持 AP 侧协商频宽不变，149 窄频 Wi-Fi 不断网满速真 SCC）与 `passthru_mcc_quota`（`20..80`）/ `passthru_mcc_rtscts` 异频 5G MCC 动态配额控制。
   - 核心调用路径（均基于 `qcacld-3.0` 现有 WMI 封装，无需逆向私有结构）：
     - **控制 1（WCI-2 开关）**：调用 `wma_unified_modem_power_state(wma->wmi_handle, WMI_MODEM_STATE_OFF)`（定义于 `qcacld-3.0/core/wma/src/wma_power.c:65`）指示 WCN7861 FW 在 AWDL 高速传输期间临时关闭 WCI-2 UART 协商，停止 FW 侧主动插入 DPWB SINR 测量与 TDM 空白期；传输结束或空闲 3 秒后立即发送 `WMI_MODEM_STATE_ON` 恢复原厂共存。
     - **控制 2（4G/5G 参数微调）**：通过 `wmi_unified_pdev_set_param` 下发：
       - `WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM` (`0xA4`) = `0`（禁止 4G 快速 FTDM 抢占）
       - `WMI_PDEV_PARAM_MWSCOEX_SET_5GNR_PWR_LIMIT` (`0xA5`)（按需在 3–21 dBm 间微调，测试对 5G n78 邻频阻塞的缓解效果，传输结束写 `0` 恢复默认）。
   - **安全护栏**：
     - 仅在 `awdld` 检测到高速批量数据流（与 `awdld` 内置 RateController 切 80 MHz 同一触发点，原 `ratewatch`）时开启，**不在空闲/常驻期关闭 WCI-2**；
     - 在 `opairshare_pas_mgmt_abandon()` / `wondertap` 退出 / 驱动卸载路径强制恢复 `WMI_MODEM_STATE_ON`，防止异常退出后遗留状态。
2. **A/B 实测验证矩阵**：
   - 在 **5G 自动、5G NSA、5G SA、4G LTE** 四种模式下分别对比 `passthru_coex_modem_mode=0` vs `1` vs `2` 的 15 秒 `awdltun0` 吞吐、`TCPOFOQueue` 增量、5G 驻网/VoNR 通话状态。
   - **若实测发现部分频段存在纯物理天线硬切（WCI-2 关闭无法阻挡 Modem 侧硬切）**：在应用层补充“传输期暂停后台移动数据（仅当检测到关 Wi-Fi 且高 `OFO` 抖动时自动提示或由用户开关启用）”作为无缝兜底。

---

### Phase 2：单 STA 全频段 + 160 MHz + 6 GHz + Wi-Fi 7 MLO 并发升级
**目标**：打破现役 `opairshare_sta_coexist.h` 仅支持“单非 MLO STA + 2.4G / 非 DFS 5G”的局限。

1. **重构并发策略核心（`wlan_policy_mgr_opairshare_sta_coexist.h`）**：
   - 新增精细化共存等级 `passthru_sta_coexist=5`（全频段智能模式，向后兼容旧 `0..4`）：
     - **6 GHz 全面放开**：允许 `WLAN_REG_IS_6GHZ_CHAN_FREQ(freq)`（`5955–7115 MHz`）进入 PCL 白名单与 `wlan_hdd_scan.c` 扫描白名单；
     - **5G 160 MHz（如 ch 36–48）与 DFS 分类处理**：
       - 在 `policy_mgr_is_concurrency_allowed()` 中识别 `PM_PASSTHRU_MODE` 共存场景：当 STA 主信道在 UNII-1（ch 36–48）但请求 160 MHz（跨 UNII-2A DFS）时，不再直接返回 `false` 导致连接彻底失败，而是优先检查 **SBS 能力**（低 5G vs 高 5G ch149 分落双 MAC）；若固件不支持 `PASSTHRU` 的 SBS，则允许 STA **自动降宽至 80 MHz（UNII-1 非 DFS）** 建立连接，确保不断网。
       - 纯 DFS 信道（ch 52–144）：扫描阶段放行；连接阶段优先 SBS，无法 SBS 时通过应用层按需让位/传输期独占策略协同。
2. **解锁 SBS 硬件模式切换（`wlan_policy_mgr_action.c` & `wlan_hdd_wondertap.c`）**：
   - 在 `wlan_policy_mgr_action.c:1140` 除现有的 `PM_PASSTHRU_5 + 2.4G -> PM_DBS` 外，新增对 `PM_PASSTHRU_5(5745) + 低5G(5180–5320)` 和 `PM_PASSTHRU_5(5745) + 6G(5955–7115)` 的 `policy_mgr_are_sbs_chan(psoc, sta_freq, 5745)` 判定，主动请求 `PM_SBS` / `PM_DBS`，并用实机 `OPAIRSHARECOEXHW` 日志验证固件是否将 `sta_mac` 与 `pas_mac` 分落至不同 MAC。
3. **Wi-Fi 7 MLO（Multi-Link Operation）原生适配**：
   - 在 `opairshare_sta_counterpart()` 中遍历 `pm_conc_connection_list` 时，通过 `wlan_vdev_mlme_is_mlo_vdev(vdev)` / `wlan_vdev_mlme_is_mlo_link_vdev(vdev)` 将同一 MLO STA 的两条链路归并计为“1 个逻辑 STA”，不再因 `own > 1` 误拒。
   - **链路调度策略**：
     - 发现期：若 MLO 为 `2.4G + 5G ch149` 或 `2.4G + 6G`，双链路直接全速共存；
     - 传输期：若 MLO 含一条 5G 非 149 / DFS 冲突链路且另一条为无冲突链路（2.4G / 6G / ch149），利用 `policy_mgr_mlo_sta_set_link()` 临时将冲突链路置为 inactive（**Wi-Fi 不断连、业务无缝走另一条链路**），AWDL 传输结束后调用 `policy_mgr_clear_ml_links_settings_in_fw()` 快速恢复 MLO 双链路！

---

### Phase 3：SAP 热点 + 双 WLAN 加速 + 双通道加速全并发
**目标**：从“全局互斥”进化为“拓扑感知并发 + 超限安全让位”。

1. **驱动层通用多接口并发判定（升级 `opairshare_sta_counterpart` 为 `opairshare_conc_topology_check`）**：
   - 统计当前活跃连接（STA / MLO-STA / SAP / PASSTHRU）实际占用的**独立频段与独立信道数**，依据 WCN7861 双 MAC 硬件拓扑裁决：
     - **Rule 1（2-port 蜂窝 + SAP + AWDL）**：
       - 2.4G SAP + 5745 AWDL → 走 **DBS**（放行，更新 `opairshare_coexist_sync_lmac`）；
       - 5G ch149 SAP + 5745 AWDL → 走 **SCC**（放行）；
       - 5G 非 149 SAP + 5745 AWDL → 优先通过 PCL 引导 SAP 选 2.4G 或 ch149；若已固定非 149 且无 SBS，则拒绝并发并通知应用层让位。
     - **Rule 2（3-port：STA + SAP + AWDL / 双 WLAN + AWDL）**：
       - 计算所有活跃接口所需的 **唯一信道集合大小 `unique_chans`** 及 **同 MAC 信道冲突**：
       - 若 `unique_chans <= 2` 且满足双 MAC 分配（例如：`2.4G STA + 2.4G SAP + 5745 AWDL`、`2.4G STA + 5745 SAP + 5745 AWDL`、`2.4G 主STA + 5745 副STA + 5745 AWDL`）→ **允许 3-port 共存**！
       - 若 `unique_chans >= 3`（超过双 MAC 物理并发极限，强行 MCC 会引发严重丢包甚至 FW SSR）→ **安全拒绝或触发降级**（休眠 AWDL，优先保障用户 Wi-Fi 与热点稳定）。
2. **应用层 `HotspotState.java` 频段感知 + 系统级冲突仲裁弹窗（LSPosed Hook）**：
   - 不再只要检测到 `WIFI_AP_STATE_ENABLED` 就无条件隐藏隔空投送；改为读取 SAP 工作频段/信道与当前 Wi-Fi 拓扑（或内核导出的并发能力状态）：
     - 热点在 **2.4 GHz** 或 **5 GHz ch 149** 且满足双 MAC 拓扑时，允许隔空投送正常运行并显示当前并发模式；
     - **硬冲突场景（需要“让位”的所有场景）统一走系统级居中弹窗仲裁**：
       - **触发场景**：用户处于硬冲突拓扑（例如 `5G 非149 Wi-Fi + SAP`、`双 WLAN 加速`、`纯 DFS 5G 且无 SBS`、`6G/5G 三信道超限`）并主动触发隔空投送（点击快捷磁贴、打开隔空投送主界面、或系统分享面板点击隔空投送发送）时，不再仅仅在应用内静默隐藏。
       - **系统级居中弹窗实现（LSPosed Hook `com.android.systemui`）**：复用已有 `FluidModule`（作用域已包含 `com.android.systemui` 和 `system`），在 SystemUI 进程内注册受控的本地广播/IPC 仲裁入口，以 **`TYPE_APPLICATION_OVERLAY` / 系统对话框主题（居中圆角模态 `AlertDialog`，屏幕正中弹出、不依赖应用自身 Activity 窗口）** 展示冲突原因与一键决策：
         - 例如：`个人热点（5 GHz）与隔空投送存在射频信道冲突，是否关闭个人热点以开启隔空投送？`
         - 按钮：`[取消]` / `[关闭个人热点并开启]`（点击后直接通过特权接口关闭冲突功能并拉起隔空投送；针对双 WLAN 加速则提示关闭副 WLAN；针对 5G 非 149/DFS 冲突则提示临时切换/休眠冲突链路）。
       - **安全降级**：若设备未启用 LSPosed 或 SystemUI 作用域未勾选，自动回退到应用内居中 Dialog / 提示条，不崩溃或阻塞。
3. **双通道加速（WLAN + 蜂窝）路由与并发联动**：
   - `awdl-stack.sh` 保持 `table 1087` IPv6 策略路由防冲刷，同时驱动侧在 `awdld` 传输活跃时无论 `wifi_on` 为 0 还是 1，只要检测到 5G/LTE `rmnet_data*` 存在并发流量，均可按 Phase 1 策略启用 MWS Coex 保护。

---

## 四、实施顺序与验证验收计划

| 阶段 | 核心交付物 | 关键真机测试用例 | 验收硬指标 |
| --- | --- | --- | --- |
| **Phase 0** | `awdl-stack.sh` `cmd_sleep` 清理 + `wlan_hdd_wondertap.c` 休眠状态完全释放 | AWDL 休眠后连接 **5G ch 36 160 MHz**、5G DFS、Wi-Fi 7 MLO、双 WLAN、STA+SAP | 100% 原生正常连接，无驱动拒绝日志，无 SSR |
| **Phase 1** | 驱动 `passthru_coex_modem_mode=2`（`WMI_MODEM_POWER_STATE_CMDID` + MWS 5G NR 限功 + 修复 4G Quick FTDM 极性）+ `awdld` RateController 联动 | 移动数据开启 + **5G / 4G** 双向传输 2.35 GB（50 视频） | 实测达标：接收稳态 L3 **97.2–100.5 MB/s**（端到端 **91.4 MB/s**），发送稳态 L3 **86.0–91.8 MB/s**（端到端 **79.5 MB/s**），`txerr=0 / drop=0 / rxerr=0`，移动数据与通话不断 |
| **Phase 2** | `wlan_policy_mgr_opairshare_sta_coexist.h` / `pcl.c` / `action.c` / `scan.c` 全频段与 MLO 升级 | **5G ch 36 160 MHz**、**5G ch 44 80 MHz**、**6 GHz Wi-Fi 6E/7**、**Wi-Fi 7 MLO** 在 AWDL 活跃期连接与收发 | 不断网、可建链；6G/低5G 验证 SBS 实际分 MAC 情况；MLO 传输期无缝单链保活、传完恢复双链 |
| **Phase 3** | 驱动 2-port/3-port 拓扑裁决 + `HotspotState.java` 频段感知 + 双通道/双 WLAN 联调 | **蜂窝+2.4G SAP**、**蜂窝+5G SAP**、**STA+SAP**、**双 WLAN 加速**、**双通道加速** | 合法双 MAC 拓扑全部共存；超 3 信道拓扑零崩溃安全让位 |

---

## 五、安全红线（约束）
1. **不引发 FW Crash / 内核 Panic**：任何新放开的并发组合必须先通过 `OPAIRSHARECOEXHW` / `dmesg` 确认 `mac_id` 与 `vdev` 生命周期干净释放（已修复 SSR peer 泄漏 panic 作为基线）。
2. **休眠态零侵入**：AWDL 未工作时必须 100% 归还射频与 `policy_mgr` 控制权，不得影响用户日常 Wi-Fi 7 160/320 MHz、热点或双 WLAN 体验。
3. **WCI-2 抑制严格绑定传输生命周期**：`WMI_MODEM_STATE_OFF` 仅在高速传输期间短时生效，空闲超时、链路退出、SSR 或卸载必须无条件恢复 `WMI_MODEM_STATE_ON`。
4. **所有新特性默认提供模块参数运行时开关**：保留 `0=legacy` 回退路径，出现异常无需重刷驱动即可热切换排查。

---

## 六、2026-12-17 进展同步（SM8750 `main`）
- **三层 AWDL 电源模型已落地（`099e8dd` / `502dfb6`）**：内核热挂起 `passthru_hot_suspend`（传后实测 `124 ms`、`tun_kept=1`、休眠期唤醒锁零增长）、发现态稀疏 MCC 配额 `passthru_mcc_idle_quota`（默认异频 5G 切 `20%/80%`）、`awdld` 4/16 槽稀疏发现与两阶段活动租约，并修复旁观 Apple 设备（`peer_map=none`）无限延长 `+20s` 空中租约问题。
- **跨平台内核加固与开机载荷自动同步（`899426a` / `1685263`）**：移植 `wonder.ko` SSR/卸载 RTNL AB-BA 死锁修复（`beta17`）与 `qca_cld3_peach_v2.ko` SG 尾分片 `HAL_RX_MSDU_END` RX 遥测修复 + BA `req=` 日志（`beta16`）；驱动更新后开机模块载荷自动同步并校验 `SHA256SUMS`（实机 `7/7 OK`）。
- **44 信道（`5220 MHz`）实测状态**：仍按计划跳过真机联测，全盘现役方案继续以 149 信道（`5745 MHz`）为基线。

---

## 七、2026-12-18 5G MWS 寄存器核实、双根因定位与运行时 `0644` 参数表

在 SM8750 `main`（OnePlus 13）上对 iPhone 15 Pro（HE80）与 iPhone 13 进行了受控 A/B 测试和传输期 MWS 寄存器抓包：

1. **排除“5G/LTE MWS 天线共享导致 1SS 降流”猜测**：
   - 在 `wifi=0, airplane=0, mobile=1`（5G Band n78 `RSRP=-109 dBm`）活跃接收期间触发 `passthru_coex_mws_query=1`，固件 MWS 状态回报：
     `STATE active_conf=0 pot_conf=4 chavd=0x0/0xff/0x0/0x0`、`DPWB state=0 tdm_run=0`、`TDM policy=0x0`、`ANT flags=0x21 cfg=0x12 rx_nss=2 mrc=0 grant=0`。
   - **同 5G 在线同轮测试**：iPhone 13 → 一加 13 稳定在 `72.6–74.2 MiB/s`（`76–78 MB/s`、`rx/tx_ack = 22.5:1`），仅 iPhone 15 Pro → 一加 13（同批文件）在 `16–53 MiB/s` 波动并降到 `nss=1`。`nss=1` 是对端在 BA/乱序异常后主动回退至 1SS，不是 WCN7861 被 5G 抢占天线。
   - 同时确认 `6961s` 轮次的 `oor_drop +40` 来自断 Wi-Fi 前的 `vdev=2` STA（`OPAIRSHAREOORNOP: why=disabled peer=15 vdev=2`），不是 `wonder0` 丢包。
2. **定位出 iPhone 15 Pro → 一加 13 抖动/降速的两处根因**：
   - **根因 A（`ba_amsdu=1` 下 3-buffer SG A-MSDU `3863 B` 触发 REO OOR `last_reo=10`）**：
     - 全量统计显示 `dp_rx_sg_create()` 支持通用 N-buffer SG 拼包（1,349 万帧中 `nl=1,173 万`、`incomplete=1`、`bad_headroom=1`、`fcs_err=0`），但 `dp_be_rx.c:629-630` 在首片 `sg_len==0` 时将 `bufs_needed` 固定估为 `2`（仅匹配 2-buffer `3006 B`）。在 `ba_amsdu=1` 下，iPhone 15 Pro → 一加 13 单轮触发 `reo_err +746 ~ +1,192`、`TCPOFOQueue +3,218 ~ +6,011`、`TCPDSACKOldSent +1,479`。
     - 将 `passthru_awdl_ba_amsdu` 设为 `0` 后，第 1 轮（707 MB）`reo_err` 降至 `+1`、`TCPOFOQueue` 降至 `+0`、`oor_stk=+0`、`TCPDSACKOldSent=+8`，速度达到单帧上限 `64.50 MiB/s`（`67.6 MB/s`）。
   - **根因 B（`WMI_MGMT_TX` 队头被建链前的 `fc=0088` QoS Data 阻塞 `1.50 s`）**：
     - `dmesg`（`7512.773s–7514.399s`）显示：Peer 建链前经 `OPAIRSHAREBRIDGESEND` 下发的 4 帧 `fc=0088` 在固件中卡住 `1.50 s` 直至 `status=1` 超时；期间 7 帧 `ADDBA Response` 被堵在队尾导致 6 次 `(superseded)`（`wma_opairshare_awdl_ba.h:375` 反复调用 `cdp_delba_process()`），此前一轮还出现 `tid=1 status=3` 丢弃，使对端在 `ba_amsdu=0` 且无乱序时仍降级至 `mcs=4 nss=1`（`14.45 MiB/s`）。
3. **补充现象（`wifi=1` 后台流量争用 `mac0`）**：
   - 当 `wlan0` 连在 20 MHz ch 149 Wi-Fi 且存在约 `600 KB/s`（`~400 pps`）后台上传时，与 `wonder0` 共享 `mac0` 会将 `awdld` TX `wait` 从 `~50 µs` 抬高到 `3,794 µs`（`max 131 ms`）。
4. **Apple 区域社交信道约束**：
   - 中国（CN）/ 美国（US）/ 加拿大 / 澳洲 AWDL 5 GHz 社交信道为 ch149（`5745 MHz`）；欧洲（EU）/ 日本（JP）/ 英国（UK）/ 韩国为 ch44（`5220 MHz`）。
   - 在 ch149 区域即使 `wlan0` 连在 ch44 路由器上，也不能把 AWDL 社交信道改成 ch44，否则会与仅监听 ch149 的设备无法互见；此时保持 AWDL=5745，传输期依靠 5G MCC 动态配额（`passthru_mcc_quota=80` + `passthru_mcc_rtscts=1`）或独占模式兜底。
5. **运行时可写（`0644`）核心调试参数速查表**（路径 `/sys/module/qca_cld3_peach_v2/parameters/`）：

| 参数名 | 默认值 | 说明 |
| --- | --- | --- |
| `passthru_awdl_tx_ldpc` | `1` | 开启 VDEV LDPC 编码（置 `-1` 会导致严重掉速） |
| `passthru_awdl_txbf` | `0` | 关闭无探测 TX Beamforming |
| `passthru_awdl_amsdu_opt` | `0` | 关闭固件 A-MSDU 尺寸优化 |
| `passthru_awdl_autorate_misc` | `0` | 锁定 Smart RC 杂项配置 |
| `passthru_sta_coexist` | `5` | 共存等级（`5`=全频段 DBS/SCC/MCC/SBS/MLO） |
| `passthru_sta_149_wide` | `Y` | 将 20/40 MHz ch149 (`5745`) 与 ch44 (`5220`) STA 升格为 80 MHz 超集 SCC |
| `passthru_mcc_quota` | `80` | 5G 异频 MCC 传输期 AWDL 配额百分比（`0`=关闭，`20..80`） |
| `passthru_mcc_rtscts` | `Y` | 5G 异频 MCC 传输期启用 RTS/CTS 保护 |
| `passthru_coex_modem_mode` | `2` | 蜂窝 MWS 共存模式（`2`=WCI-2 + 禁 4G quick FTDM） |
| `passthru_awdl_tx_he` | `3` | TX PHY 模式（`0`=纯 VHT80，`3`=自动 HE80+256BA / 11ac 回退 VHT80） |
| `passthru_awdl_tx_ampdu_size` | `256` | HE80 TX A-MPDU 聚合上限（VHT80 对端自动保持 64） |
| `passthru_awdl_ba_amsdu` | `1` | ADDBA Response 是否声明支持 RX A-MSDU |
| `passthru_awdl_ba_window` | `256` | RX Block Ack 窗口上限（VHT80 对端按请求取 `64`） |
| `passthru_awdl_tid` | `0` | TX/ADDBA TID（默认 `0`） |
| `passthru_sta_regular_rx` / `passthru_sta_action_rx` | `Y` / `N` | 共享 RX 环控制与 Action 帧归还固件开关 |

6. **2026-12-18 后续收敛与验证**：
   - `crates/awdl/src/schedule.rs` 与 `link.rs` 修复稀疏 map 下反向 TCP ACK 阻塞（`awdld` 排队均时降至 `~47–56 µs`）。
   - `AwdlPower.java` + `Listener.java` 在大文件接收异常中止/取消 `1.6 s` 后轮换 AWDL MAC 与 EUI-64 `fe80::` 地址，避免对端 XNU 缓存残留的 `rmx_ssthresh` 拖慢后续起速；正常完成的传输保持原身份不轮换。
   - `qca_cld3_peach_v2.ko` 补齐两项加固：连续 2 次 `DELBA+ADDBA` 自愈无效后第 3 次升级为 `opairshare_target_rebuild_wedged_peer()` 重建僵死 peer；`opairshare_sta_bss_abandon()` 在清空 `vdev_id` 前调用 `wma_remove_peer()` 清理残留假 BSS peer。
   - 20 MHz ch 149 Wi-Fi SCC 在线实测：VHT80 对端发送 `58.1 MB/s`（`2.70 GB / 46.42 s`）、接收 `66.6 MB/s`（峰值 `70.1 MB/s`）；HE80 对端发送 `75.9–88.2 MB/s`、接收 `104.7 MB/s`（`2.61 GB / 25 s`）。
