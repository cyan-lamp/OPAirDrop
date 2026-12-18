# OPAirDrop 驱动层共存架构全景、对比分析与可行方案

更新日期：2026-12-18  
基线提交：`main @ 2f172ad`（OnePlus 13 / SM8750 / WCN7851 `peach_v2`）  
参照基准：官方原版 SM8850（`4c03af1d`）  

> 核心结论：`2f172ad` 已彻底修复驱动数据面丢包与 256-BA 聚合（独占 ch149 实测峰值 **107.0 MB/s**，4.79 GB 累计 **0 `oor_drop`**、**0 `why=lin_len`**）。共存场景下掉速与中途跌破的根源不在数据面，而在 **STA 同频 SCC 空口争抢** 与 **`OPAIRSHARECOEXSCAN` 漏放行 `1~4` 信道漫游扫描**。

---

## 一、五层驱动共存架构一览

SM8750 上 `qca_cld3_peach_v2.ko` 的 AWDL（`wonder0` / `PM_PASSTHRU_MODE`）与日常 Wi-Fi（`wlan0` / `PM_STA_MODE`）、热点（`PM_SAP_MODE`）及蜂窝 Modem 的共存由五层串联机制共同决定：

```text
[L1 · 用户态调度层] tools/awdl-stack.sh
    KEEP_WIFI (exclusive/share) · STA_COEXIST=5 · STA_149_WIDE=1 · COEX_MODEM_MODE=2
            │
            ▼
[L2 · 并发策略裁决] kernel/source/driver/wlan_policy_mgr_opairshare_sta_coexist.h
    passthru_sta_coexist=5：放行 2.4G DBS · ch149 SCC · 5G MCC · 6G SBS · 3口 MLO
    状态健康：禁止 3 信道同 MAC MCC 与无 SBS 的异频 SAP
            │
            ▼
[L3 · 扫描与连接门控] wlan_hdd_scan.c + target_if_vdev_mgr_tx_ops.c   ◀ 实测痛点层
    • 痛点 1：OPAIRSHARECOEXSCAN 仅拦截 before > 4，漏放行 1~4 ch 漫游扫描（526 ms 离道）
    • 痛点 2：OPAIRSHARESTA149WIDE 强扩 20MHz AP 至 80MHz 不断网，但同 mac=0 空口对半争抢
            │
            ▼
[L4 · 数据面与监测环] dp_mon_filter.c + wlan_hdd_opairshare_aux_rx.h + rx_ring_switch.h
    OPAIRSHARECOEXLMAC 双 MAC 绑定 · HOST_BUF 幂等激活 · 300ms DBS 去重重调
    • 隐患：sta_freq 重关联抖动时，opairshare_aux_dbs_resync 仍可能在传输中重调 mon_vdev
            │
            ▼
[L5 · 蜂窝 MWS & MCC] wma_opairshare_pas_mgmt.h + wma_coex.c + target_if_p2p_mcc_quota.c
    coex_modem_mode=2 (WCI-2 + 禁 4G FTDM) · passthru_mcc_quota / passthru_mcc_rtscts
    • 状态：LTE ch_avoid 全部无感跳过；缺口在于 5G MCC 下尚未默认开启传输期动态配额倾斜
```

传输活跃信号由两路联动：
- `wlan_dp_bus_bandwidth.c`：`opairshare_passthru_bulk_active()`（维持 `bus_bw_vote=7` + 1 s holdoff）
- `wma_opairshare_pas_mgmt.h`：`opairshare_coex_transfer_active()`（绑定 `passthru_coex_modem_active` 传输周期）

---

## 二、五大共存拓扑实测与能力对比

WCN7851 具备双物理 MAC（支持 2.4G+5G **DBS** 与部分高低 5G/6G **SBS**），但同频段多虚拟接口共享同一颗 MAC。吞吐天花板取决于 `wlan0` 是否与 `wonder0`（5745 MHz / ch149）竞争同一颗硬件 MAC：

| 共存拓扑 | 射频 / MAC 路径 | 实测或预期吞吐 | Wi-Fi 体验 | 核心瓶颈与代价 |
| :--- | :--- | :--- | :--- | :--- |
| **ch149 独占（Wi-Fi 关）** | 单 MAC 100% 归 `wonder0` | **80–107 MB/s**（实测） | 传输期断 Wi-Fi（切蜂窝） | 零空口争抢，仅需防 Android 定位后台扫描 |
| **2.4G DBS / 6G SBS** | 双 MAC 物理隔离（`mac=0` + `mac=1`） | **80–95 MB/s**（预期） | 全程不断网，零切道 | 需避免 `aux_dbs_resync` 传输期误重调；受限路由器频段 |
| **ch149 同频 SCC（稳态）** | `wlan0` 与 `wonder0` 共享 `mac=0` | **55–58 MB/s**（实测） | 不断网，延迟微增 | 20MHz AP 强扩 80MHz 存在 BSS 竞争、重关联与漫游扫描打断 |
| **ch149 同频 SCC + 漏扫** | 共享 `mac=0` + 1~4 ch 漫游扫描 | **36–38 MB/s**（实测跌破） | 不断网 | `scan id 40967/40969/40971` 离道 51–526 ms 直接打断 TCP |
| **5G 异频 MCC（如 ch44）** | 单 MAC 时分切道（5220 ↔ 5745） | **20–35 MB/s**（历史基线） | 不断网，高抖动 | 切道丢包 45%–72%，无动态配额倾斜时 AWDL 窗口大量错失 |

---

## 三、现网短板对比：SM8750 (`2f172ad`) vs 官方 SM8850 / 目标态

| 共存维度 | 当前 SM8750 (`2f172ad`) | 官方 SM8850 / 目标态 | 根因判定与影响 |
| :--- | :--- | :--- | :--- |
| **传输期扫描门控** | `wlan_hdd_scan.c:540` 仅拦截 `before > 4`，放行 1~4 ch 扫描 | 活跃传输期对已关联 STA 的所有漫游/背景扫描（`before >= 1`）返回 `-EBUSY` | **实锤 Bug**：直接造成 `1201s`/`1240s`（526ms）/`1255s` 三次跌破 |
| **同频 20MHz AP 容器** | `STA_149_WIDE=1` 强扩 80MHz，不断网但共享 `mac=0` | 保留强扩保底，同时提供传输期按需策略选择 | **物理上限**：共享 `mac=0` 必然损失 ~40% 空口，无法靠调参突破 |
| **DBS / 漫游监测环重调** | `aux_rx.h:186` 仅按 `prev_freq == sta_freq` 去重，未检查传输活跃态 | 传输活跃期延后 `mon_vdev` stop/start 重调至传输静默后执行 | **中度隐患**：`1239.7s` 重关联叠加扫描会加剧 TCP 断流与重传 |
| **5G 异频 MCC 配额** | `passthru_mcc_quota` / `mcc_rtscts` 默认为 `0` / `false` | 传输期自动倾斜为 `80/20` 配额并开启 RTS/CTS 保护（仅 5G MCC 生效） | **待补全**：不开启时异频 5G STA 下吞吐腰斩且易超时 |
| **蜂窝 MWS / 5G NR** | `coex_modem_mode=2`（WCI-2 + 禁 4G FTDM），跳过 `ch_avoid` | 保持 `mode=2` 为默认安全基线，不盲目启用 `mode=4` | **已对齐最优**：6 次 `ch_avoid` 全部无感跳过，零掉速 |

---

## 四、总的可行方案（P0 / P1 / P2 三阶段路线图）

### P0 · 立即止血（零副作用，彻底消除中途跌破）
1. **收紧 `OPAIRSHARECOEXSCAN`（`kernel/source/driver/wlan_hdd_scan.c`）**：
   - 活跃传输期（`opairshare_coex_transfer_active() || opairshare_passthru_bulk_active()`）内：
     - 继续拦截所有 `before > 4` 的宽信道后台扫描（含 Wi-Fi 关闭时的 Android 定位扫描）；
     - 新增拦截已关联 STA（`adapter->device_mode == QDF_STA_MODE && hdd_cm_is_vdev_associated(link_info)`）发起的 `1~4 ch` 漫游/定向扫描，返回 `-EBUSY` 延迟至传输结束后执行；未关联 STA 的首次建链扫描仍正常放行。
2. **保护 `opairshare_aux_dbs_resync_fn`（`kernel/source/driver/wlan_hdd_opairshare_aux_rx.h`）**：
   - 当 `opairshare_coex_transfer_active() || opairshare_passthru_bulk_active()` 为真时，推迟 500 ms 重试 `mon_vdev` stop/start 重调，绝不在传输峰值期动接收环。

### P1 · 智能提速（兼顾 5G MCC 可用性与高吞吐）
1. **默认开启传输期 5G MCC 自动配额倾斜（`wma_opairshare_pas_mgmt.h` + `tools/awdl-stack.sh`）**：
   - 将 `passthru_mcc_quota` 默认设为 `80`（仅在 `pas_freq != sta_freq` 且同为 5G MCC 时生效，独占/DBS/同频 SCC 自动跳过），同时启用 `passthru_mcc_rtscts=1`，传完自动恢复固件自适应调度。
2. **保留 `KEEP_WIFI` 独占 / 共享双策略**：
   - 极速传输需求走独占（85–107 MB/s）；日常不断网走共享（ch149 SCC 稳守 55–62 MB/s 无跌破，2.4G DBS / 6G SBS 跑 80–95 MB/s）。

### P2 · 双 MAC 物理满血（长期演进）
- 利用 WCN7851 双 MAC 硬件优势，在 2.4G DBS / 6G SBS 场景下实现「不断网 + 近百兆」；后续可进一步评估动态社会信道避让（避开拥堵 20MHz AP）。

---

## 五、改动与验证清单

| 阶段 | 涉及文件 | 预期效果 | 风险与回退 |
| :--- | :--- | :--- | :--- |
| **P0** | `kernel/source/driver/wlan_hdd_scan.c`<br>`kernel/source/driver/wlan_hdd_opairshare_aux_rx.h` | 消除 ch149 SCC 下 `36–38 MB/s` 中途跌破，稳守 `55–62 MB/s` | 极低：仅延后已连 STA 的漫游扫描，传完立即恢复 |
| **P1** | `kernel/source/driver/wma_opairshare_pas_mgmt.h`<br>`tools/awdl-stack.sh` | 5G 异频 MCC 传输期自动 `80/20` 配额 + RTS/CTS 保护 | 低：全由 sysfs 控制，随时可写 `0` 回退 |
| **P2** | `kernel/source/driver/wlan_policy_mgr_opairshare_sta_coexist.h` | 2.4G DBS / 6G SBS 不断网且稳跑 `80–95 MB/s` | 极低：视路由器频段条件而定 |
