# WCN7861 原厂固件零修改实现 AWDL 双向 45–65 MB/s 硬件 A-MPDU 逆向与攻关全记录

> **适用平台**：Qualcomm SM8750（骁龙 8 Elite / `sun`）+ WCN7861（Peach v2，PCI `17cb:110e`）+ 100% 原厂商用固件 `amss20.bin`（`WLAN.GNG.1.0-03342`）+ `qcacld-3.0` / `qca-wifi-host-cmn`（GKI 6.6）  
> **实机验证环境**：OnePlus 13（PJZ110，ColorOS 17 / Android 17）↔ iPhone（AirDrop over AWDL ch149 / 80 MHz）  
> **最终成果（2026-12-09）**：在不修改固件、不改 `/vendor` 分区的前提下，实现 **硬件 RX A-MPDU（峰值 64.8 MB/s）与硬件 TX A-MPDU（持续 47.6–50.9 MB/s，单 PPDU 最大聚合 139 帧，硬件 ACK 率 99.0%）双通**，且完整保留 2.4 GHz Wi-Fi 真双频 DBS 共存。

本文档将我们在 2026-11 至 2026-12 期间对高通 WCN7861 数据面与控制面的逆向过程、排除的死路、关键突破点与最终参数完整归档，供后续开发者研究 Qualcomm `qcacld-3.0` / AWDL / TDLS / 硬件聚合参考。

---

## 一、核心难题：为什么接收能跑 50+ MB/s，发送却长期卡在 8–21 MB/s？

AWDL（Apple Wireless Direct Link）的数据帧使用 **IBSS/无基础设施风格**的 802.11 QoS Data 帧：
- `Frame Control`：`ToDS=0, FromDS=0`（`0x0088`）
- `Addr1` = 对端 MAC，`Addr2` = 本机 MAC，`Addr3 (BSSID)` = `00:25:00:ff:94:73`
- LLC/SNAP 携带 Apple OUI `00:17:f2` + 8 字节 AWDL Data Header + IPv6 负载

在早期实现中：
1. **阶段 1（WMI 管理帧桥接，~3 MB/s）**：通过 `WMI_MGMT_TX` 逐帧下发原始 802.11 帧，每帧都要走宿主↔固件 WMI 命令往返，且完全没有数据面聚合。
2. **阶段 2（AP RAW 模式 + DP TX + 8 子帧软件 A-MSDU，15–21.5 MB/s）**：
   - 将 passthru vdev 设为 `WMI_VDEV_TYPE_AP (1)` + `TX_ENCAP_TYPE=RAW (0)`，绕过 WMI 改走 TCL 数据面（`dp_tx`），并在主机侧将最多 8 个 TCP 段拼成 1 个 11,454 B 的软件 A-MSDU。
   - **天花板原因**：经 `opairshare_dp_tx_stats` 硬件完成环计数器实测证实，WCN7861 商用 `amss20.bin` 在 `RAW (0)` 封装模式下**禁用了 TQM 硬件 A-MPDU 聚合**，即使向固件下发 `WMI_PEER_TID_ADDBA_CMDID` 返回 `status=0` 且 iPhone 回复 `ADDBA_RESP(status=0, win=64)`，5,590 个发出的帧仍严格对应 5,590 个单 MPDU PPDU（`aggr_ppdus=0`）。每个 11.4 KB MPDU 仍需单独支付 PHY 前导码 + SIFS/ACK + 退避开销，物理上限被锁死在 ~21 MB/s。

---

## 二、逐一排查并证伪的 4 条路线

为了在 WCN7861 上打开硬件 TQM A-MPDU 聚合，我们借助 PC 端 Intel AX201（`nekodrop-radio.exe` DMA 环抓空口原始 802.11 帧）和手机侧 `opairshare_dp_tx_stats` 硬件计数器，逐条测试了固件支持的全部 vdev 类型与封装组合：

| 路线 | vdev 类型 & 封装 | 实测现象 | 证伪/排除结论 |
| :--- | :--- | :--- | :--- |
| **1. AP + RAW** | `FWTYPE=1 (AP)` + `TX_ENCAP=0 (RAW)` | 尝试 TID `{0, 5, 6}` 与 `WMI_ADDBA_SEND`，2 秒发出 2,230 帧对应 2,235 个 PPDU，仅 `1.58 MB/s`（不开 SW A-MSDU） | 原厂固件在 `RAW` 路径禁用硬件 A-MPDU |
| **2. 原生 `WIFI_PASSTHRU` + 新固件** | `FWTYPE=9 (WIFI_PASSTHRU)` + `WLAN.GNG.2.0.c1`（开放 `wire_506_passthru_ampdu=1`） | 直发 `+97,369` 帧仍为 `aggr_ppdus=0, max_mpdu=0`；切 `NATIVE_WIFI` 改写帧头导致互不可见 | 即便换支持 service bit 506 的固件，RAW 下仍无 TQM 聚合 |
| **3. AP + `NATIVE_WIFI`** | `FWTYPE=1 (AP)` + `TX_ENCAP=1 (NATIVE_WIFI)` | 硬件 TQM 确实触发了 A-MPDU 并收到 iPhone L2 ACK；但 PC AX201 空口抓包发现 TCL 硬件把 `FC` 改写为 `88 02`（`FromDS=1`）、`Addr3=OP13 MAC` | AP 模式硬件封装破坏了 AWDL 要求的 `ToDS=0, FromDS=0` 与 `BSSID=00:25:00:ff:94:73`，iPhone AWDL 层全部丢弃 |
| **4. NDI / IBSS / OCB + `NATIVE_WIFI`** | `FWTYPE=7 (NDI)` / `3 (IBSS)` / `6 (OCB)` | `NDI` 成功在 TQM 聚出 `max_mpdu=35`，但无 NAN NDP 调度全部 `status=4 (AGED)` 无法上空口；`IBSS` 在 `WMI_VDEV_UP` 崩溃；`OCB` `set-channel -14` 重启 | `NDI` 缺空口调度，`IBSS`/`OCB` 原厂固件不支持 |

---

## 三、决定性突破：`STA (2) + TDLS (2) + NATIVE_WIFI (1)`

### 1. 为什么 `STA + TDLS + NATIVE_WIFI` 天然契合 AWDL？

在 802.11z（TDLS，Tunneled Direct-Link Setup）规范中，两个 STA 之间的直连数据帧在空口上就是：
- **`ToDS=0, FromDS=0`**（`FC=0x0088`）
- **`Addr1` = 对端 TDLS Peer MAC**
- **`Addr2` = 本机 MAC**
- **`Addr3` = STA vdev 的 BSSID**（将虚拟 STA vdev 的 BSSID 设为 `00:25:00:ff:94:73` 后，空口帧头与苹果 AWDL **逐比特完全一致**！）

更重要的是：在高通 WCN7861 原厂固件中，**STA vdev 下的 TDLS Peer 是完整支持硬件 TQM A-MPDU + 固件自主 Block Ack 协商（ADDBA/BA）+ Smart RC 速率控制的一等公民**，完全不需要修改任何一行固件代码。

### 2. 落地过程中攻克的 3 个核心卡点

#### 卡点 A：`ADDBA_RESP` 被主机监控环抢走（导致 `aggr_ppdus=0`、`0.8 MB/s`）
- **现象**：切到 `STA (2) + TDLS (2) + NATIVE_WIFI (1)` 后，固件通过 `WMI_ADDBA_SEND` 主动发出了 `ADDBA_REQ`，iPhone 也回复了 `ADDBA_RESP`，但固件收不到回复，反复重发 `ADDBA_REQ` 且永远不触发 `WMI_TX_ADDBA_COMPLETE_EVENTID`，吞吐卡死在 0.8 MB/s。
- **根因**：`dp_mon_filter.c` 在 `passthru_sta_action_rx=1` 时，给 Peach v2 共享的 `RXDMA_BUF (HOST_BUF)` 配置了 `fp_mgmt_filter = FILTER_MGMT_ACTION | FILTER_MGMT_ACT_NO_ACK`。硬件 RX filter 直接把所有 802.11 Action 帧（包括 Block Ack 类别的 `ADDBA_RESP`）劫持到了主机环，固件的 `FW_BUF` 根本收不到 `ADDBA_RESP`！
- **解法**：将 `passthru_sta_action_rx=0`（即 `fp_mgmt=0`），把 Action 帧处理权还给固件。修改后，固件毫秒级收到 `ADDBA_RESP` 并触发 `WMI_TX_ADDBA_COMPLETE_EVENTID(status=0)`，TQM 硬件 A-MPDU 立即起飞（聚合率 93.5%，单 PPDU 最大 67–139 帧）。

#### 卡点 B：`fp_mgmt=0` 后 AWDL 发现帧（PSF/MIF）收不到
- **现象**：关闭 `fp_mgmt` 后固件拿到了 `ADDBA_RESP`，但主机侧监控环也不再直接收到 AWDL Vendor Specific Action 帧（`Category=127, OUI=00:17:f2`），导致无法发现对端。
- **根因**：高通固件在 `fp_mgmt=0` 时会消费自己认识的 Action 帧（如 `ADDBA_RESP`），而将未匹配的 Vendor Specific Action 帧通过控制面 **`WMI_MGMT_RX_EVENTID`** 上送给主机驱动。
- **解法**：在 `wma_mgmt.c` 与 `wlan_hdd_opairshare_aux_rx.h` 中新增 `opairshare_aux_inject_mgmt()`，在 `WMI_MGMT_RX` 回调中拦截 `Category=127, OUI=00:17:f2` 的 AWDL Action 帧，补上标准 16 字节 radiotap 头直接注入 `wondertap0`。由此实现 **固件控制面处理 BA 协商 + 主机用户态 `awdld` 接收 AWDL 发现/同步帧** 两者完美共存。

#### 卡点 C：`dp_tx=1` 导致接收掉速（50 MB/s → 2.5 MB/s，ACK 丢包率 29.6%）
- **现象**：硬件 TX A-MPDU 跑通后，实测从 iPhone 接收文件时速度剧烈波动甚至掉到 2.5 MB/s。
- **根因**：
  1. `awdld` 历史参数 `--burst 4` 会把小于 496 B 的小包（主要是接收方向回传的纯 TCP ACK）连续发送 4 份副本；
  2. `passthru_awdl_dp_tx=1` 走直通路径，**绕过了 `wma_opairshare_pas_mgmt.h` 的 `passthru_awdl_ackfilter=1` 去重逻辑**，导致 4 倍冗余 TCP ACK 灌爆 TQM TID 队列，硬件 TX 丢包率飙升至 **29.6%**（`+20,533 / +69,312`），进而导致 iPhone 端 TCP 拥塞窗口雪崩；
  3. 接收期间 `Peers` 后台 `browse: knock` / BLE 探测仍在运行，偶发抢占空口。
- **解法**：
  1. 将 `passthru_awdl_dp_tx` 切回 **`2`**，并配合 **`passthru_awdl_collect_us=0`** 与 **`passthru_awdl_ackfilter=1`**。在 `wma_opairshare_pas_mgmt.h` 中，`dp_tx=2` + `tx_encap=1 (NATIVE_WIFI)` 的组合会：**① 完整执行 `ackfilter` 过滤掉重复 TCP ACK；② 自动跳过软件 A-MSDU 打包（避免与硬件 A-MPDU 叠加）；③ 将单个原生 802.11 MSDU 零等待（`collect_us=0`）直接送入 `dp_tx_send_passthru()` 交由硬件 TQM 做 A-MPDU 聚合**。
  2. 在 `RadioSession` 中暴露 `isTransferring()` 并由 `Peers` 统一联动，接收与发送期间同步暂停后台探活。

---

## 四、最终定版参数与实测成绩（2026-12-09）

### 1. 关键内核模块参数（已固化于 `tools/awdl-stack.sh`）

| 参数 | 值 | 作用 |
| :--- | :--- | :--- |
| `passthru_fwtype` | `2` | `WMI_VDEV_TYPE_STA`，配合虚拟 BSSID `00:25:00:ff:94:73` 与 TDLS Peer |
| `passthru_sta_action_rx` | `0` | 关闭主机 `fp_mgmt` 劫持，把 `ADDBA_RESP` 还给固件完成硬件 BA 协商 |
| `passthru_tx_encap` | `1` | `NATIVE_WIFI` 封装，激活 WCN7861 硬件 TQM A-MPDU 聚合 |
| `passthru_awdl_dp_tx` | `2` | 经 `ackfilter` 去重后跳过 SW A-MSDU，直交 `dp_tx_send_passthru()` |
| `passthru_awdl_collect_us` | `0` | 零攒包延迟，立即提交给硬件 TQM 队列聚合 |
| `passthru_awdl_ackfilter` | `1` | 过滤 `awdld --burst 4` 产生的冗余 TCP ACK，消除 RX 回程拥塞 |
| `passthru_awdl_fw_addba` | `1` | 建好 TDLS Peer 后由固件发起硬件 TX ADDBA 协商 |
| `passthru_awdl_target_assoc` | `1` | 下发完整 `WMI_PEER_ASSOC_CMDID`（按对端 TLV 12 动态启用 HE80 或 VHT80 2SS + A-MPDU 能力，最多 16 并发对端） |
| `passthru_awdl_tx_he` | `3` | 默认启用全速 `11AX_HE80`（16 µs PE + `1x LTF 0.8µs GI` + `32BITBA=1` + `fake_bss` 对齐）；11ac 老机型由驱动按 TLV 12 自动回退 VHT80 |
| `passthru_awdl_tid` | `0` | 统一使用 `TID 0`（BE）发送并触发 ADDBA，解决 11ac 老机型（如 iPhone XS Max）忽略 `TID 5` TX BA 的问题 |
| `passthru_awdl_ba_auto_reneg` | `Y` | 仅对 `>= 1024 B` 数据载荷帧统计连续未聚合 PPDU，连续 ≥64 帧无聚合时自动执行 `DELBA + ADDBA` 自愈（10 s 冷却） |
| `passthru_awdl_auto_rate` | `Y` | 启用 WCN7861 硬件原生 Smart RC 速率自适应 |
| `passthru_sta_coexist` | `5`（原基准为 `3`） | 全频段自动 STA 共存：2.4 GHz 真双频 DBS、5 GHz 160 MHz 已实测可共存；6 GHz 与 Wi-Fi 7 MLO 驱动路径已合入，**未实测** |

### 2. 实机 5 轮连续验证成绩（OnePlus 13 ↔ iPhone）

| 方向与共存场景 | 传输载荷 | 耗时 | 平均速度 | 峰值速度 |
| :--- | :--- | :--- | :--- | :--- |
| **RX（2.4G Wi-Fi DBS）#1** | 15 个视频（671.7 MiB / 线上 742.5 MB） | ~22 s | ~34 MB/s | **57.4 MB/s**（5s 持续） |
| **RX（2.4G Wi-Fi DBS）#2** | 15 个视频（671.7 MiB / 线上 742.5 MB） | ~22 s | ~34 MB/s | **64.8 MB/s**（应用瞬时） |
| **RX（关 Wi-Fi）#3** | 15 个视频（671.7 MiB / 线上 742.4 MB） | 22.4 s | ~33 MB/s | **50.0 MB/s**（应用瞬时） |
| **TX（2.4G Wi-Fi DBS）#1** | 20 个文件（线上 991.1 MB） | **20.8 s** | **47.6 MB/s** | **49.5 MB/s**（5s 持续） |
| **TX（关 Wi-Fi）#2** | 20 个文件（线上 991.6 MB） | **21.4 s** | **46.4 MB/s** | **50.9 MB/s**（5s 持续） |

**硬件统计计数器读数（5 轮传输增量）**：
- `opairshare_dp_tx_stats`：增量 `enq=+1,443,310`、`acked=+1,428,497`、`drop=+14,844`（**硬件 ACK 成功率 99.0%**），累计 `aggr_ppdus=87,993`、`aggr_mpdus=2,004,591`、**`max_mpdu=139`**、`nwifi=2,079,840`。
- `opairshare_agg_stats`：`aggregates=0, msdus=0`（确认跳过 SW A-MSDU）、`ackf_dropped=2,876`（确认 `ackfilter` 生效）。
- `opairshare_wmi_action_fwd`：`85,340`（`WMI_MGMT_RX` AWDL Action 转发稳定无丢）。

---

## 五、涉及的核心内核改动文件清单

相对未修改的原厂 `qcacld-3.0` / `qca-wifi-host-cmn`，本次硬件 TX A-MPDU 突破涉及以下 9 个核心文件（均已同步至 `kernel/source/driver/` 并通过 `kernel/check-map.py` 校验）：
1. `dp_tx.c` / `dp_be_tx.c`：`NATIVE_WIFI` 直通 DP TX 路径与硬件聚合统计（`ts->valid` 防假阳性）。
2. `wma_opairshare_awdl_target.h`：`STA (2) + TDLS (2)` Peer 动态建表（最多 16 个并发对端，含 30 s 空闲 LRU 淘汰）、`WMI_PEER_ASSOC` 能力注入与 `WMI_ADDBA_SEND` 触发。
3. `wma_opairshare_pas_mgmt.h`：`dp_tx=2 + tx_encap=1` 下保留 `ackfilter` 同时跳过 SW A-MSDU 直交硬件聚合。
4. `wma_mgmt.c` & `wlan_hdd_opairshare_aux_rx.h`：`WMI_MGMT_RX` 拦截 `Category=127, OUI=00:17:f2` 并通过 `opairshare_aux_inject_mgmt()` 补 radiotap 转发至 `wondertap0`。
5. `wma_dev_if.c` / `wma_utils.c` / `wlan_hdd_wondertap.c`：STA 虚拟 vdev 生命周期、`BSSID=00:25:00:ff:94:73` 绑定与 TDLS 状态协同。
6. `kernel/source/wonder/mac80211.c`（`wonder.ko`）：在 `wonder_rx_adhoc_handler()` 与 `wonder_rx_80211_frame()` 送入 `ieee80211_rx_ni()` 前，对 `skb_cloned(skb) && ieee80211_is_data()` 执行 `skb_unclone(skb, GFP_ATOMIC)`，消除 mac80211 原地 802.11→802.3 转换覆写共享线性缓冲区中 `Address 2 (SA)` 的缺陷。

---

## 六、延伸逆向：PC `nekodrop` Non-QoS Data 帧全丢（`rx_echo` 1:1 污染）根因与修复

在验证 OnePlus 13 ↔ PC `nekodrop`（Intel AX201 注入）互见时，发现 iPhone 与两台设备均可互见，唯独 OnePlus 13 与 PC `nekodrop` 互相不可见：
- **抓包对比**：`tcpdump -i wondertap0` 可见 PC `nekodrop` 的 mDNS 与 TCP SYN/SYN-ACK 以 `-34 dBm` 完整送达 `wondertap0`，但 `awdld` 统计显示 10 秒内 `opairshare_native_raw_delivered`、`wondertap0/rx_packets` 与 `awdld` 的 `echo` 计数呈现 **`+32 == +32 == +32`** 的精确 1:1 对应，而有效 `rx` 为 `0`。
- **帧头差异与内核竞态**：iPhone 发送 **QoS Data（`FC=0x0088`，26 字节头）**，而 PC `nekodrop` 发送 **Non-QoS Data（`FC=0x0008`，24 字节头）**。在 `__netif_receive_skb_core()` 中，`ptype_all` 先向 `awdld` 的 `AF_PACKET` 套接字投递一份**共享底层线性缓冲区**的 `skb_clone()`；紧接着 `wonder_rx_handler()` 仅调用了 `skb_share_check()`（未解克隆线性缓冲区）就把 `skb` 交给了 `ieee80211_rx_ni()`。mac80211 的 `ieee80211_data_to_8023_exthdr()` 对 24 字节 Non-QoS 头在 `o + 10..o + 16` 原地写入 14 字节 802.3 头中的目的 MAC（本机 MAC），正好把共享缓冲区里 `Address 2 (SA)` 覆写成本机 MAC，`awdld` 随后 `recv()` 时因 `src == self.mac` 全部当作 `rx_echo` 丢弃（`tcpdump` 因 `TPACKET_V3` 同步拷贝未受影响）。
- **修复与实机验证**：在 `kernel/source/wonder/mac80211.c` 对 `skb_cloned(skb) && ieee80211_is_data()` 调用 `skb_unclone(skb, GFP_ATOMIC)`（置于 `wonder_fill_rx_status(radhdr, rx_status)` 之后，避免 `radhdr` 悬垂）。热替换 `wonder.ko.gz` 后，OnePlus 13 立即发现 PC `nekodrop`（`DESKTOP-0OSMHUV`），`awdld` `rx` 跃升至 `43,194` 帧（`echo` 仅 `3` 帧），实测向 PC 发送 **939.1 MB** 文件一次完成，峰值速率 **41.8 MB/s**。


## 七、2026-12-12–12-17 后续演进：Wi-Fi 6 HE80（256 帧 BA）、零拷贝批量 DP TX、内核唤醒修复、SG REO OOR 救回与纯驱动满速共存

在 12-09 硬件 TX A-MPDU 突破的基础上，2026-12-12 至 12-17 完成以下关键演进（`v1.0.7` 现役 `qca_cld3_peach_v2.ko` 裸 sha `c0c09320…`，gz sha `7e3f51cb…`）：
1. **Wi-Fi 6 HE80 + 256 帧 TX BA + 零拷贝批量 DP TX**：补齐 `16 µs` PE padding（`DEFPE=4` / `peer_ppet=0x38e38`）、`1x LTF + 0.8µs GI`、`32BITBA=1` 与 `fake_bss` 对齐；HE80 对端启用 `passthru_awdl_tx_ampdu_size=256`，`opairshare_bridge_worker` 升级 `WQ_HIGHPRI` + 64 包批量原地零拷贝直投 `dp_tx_send_passthru`；配合 `crates/awdl` 调优（`WINDOW_FRAMES=512`、`SEND_BATCH_MAX=128`、`SO_SNDBUFFORCE=8 MiB`）与 `awdl-stack.sh`（`wmem_max=16 MiB`、`tcp_cubic beta=870`、`awdltun0 txqueuelen 1000`）。实机稳态 **L3 69.77 MB/s / 纯 TCP goodput 66.26 MB/s**（平均 **131.8 MPDU/PPDU**，`DP_TX drop=+0`、`TCP retrans=+0`，峰值 `delivery_rate 88.2 MB/s`）；A/B 实测确认 `TID 5` 触及 `NATIVE_WIFI` 每 MPDU 1 MSDU 的同等物理上限但 PPDU 频次翻倍（856 vs 368/s），故保持默认 `TID 0`。
2. **按对端 MAC 动态偏移嗅探 TLV 12**：`opairshare_awdl_sniff_peer_he()` 按 Apple 47 B TLV 12 `flags` 位图动态推进偏移读取 `ext_flags` bit 8（真机 `OPAIRSHAREHECAP`：`11ax` `0x117d` → `he=1`，`11ac` iPhone XS Max `0x107d` → `he=0`），Wi-Fi 6+ 机型启用 HE80 + 256 帧 BA，11ac 老机型严格回退 VHT80 + 64 帧 BA。
3. **TX 默认切至 `TID 0`（BE）**：实测 iPhone XS Max 忽略 `TID 5` 上的 TX BA（21.8 万帧 `aggr_ppdus=0`、仅 ~1 MB/s），切至 `TID 0` 后 3 秒内即聚出 **38.6 MPDU/PPDU**（峰值 57，≈ 45 MB/s）。`tools/awdl-stack.sh` 与 `awdld` 均已统一至 `TID 0`。
4. **RX 满载帧、BA 自愈与窄频 5G `opairshare_aux_resync`**：`dp_rx.c` 改为读取真实 `l3_pad` 修复 1541 B 满载帧 `OPAIRSHARERAWDROP: why=lin_len` 误丢；`dp_tx.c` 的 `opairshare_dp_u_unaggr_streak` 仅对 `tx_len >= 1024` 载荷帧累加，避免接收期回传 ~100 B 稀疏 TCP ACK 每 10 秒误触发 `OPAIRSHAREBARENEG`；`wlan_hdd_opairshare_aux_rx.h` 新增 `opairshare_aux_resync` 供窄频 5G Wi-Fi（20 MHz ch 149）在 `/Ask` 阶段断开后强制重同步 AUX 信道，实测 8.7 GiB 接收稳态 **68.1–71.6 MB/s**（关 Wi-Fi **74.7–78.0 MB/s**，`TCPOFOQueue delta=0`、`OPAIRSHARERAWDROP=0`）。
5. **RX 锯齿与 `rc=16` BA 竞态修复（2026-12-13–12-14）**：`SendActivity` 2 秒 `bleRefresh` 与 `onPortRefused()` 接入 `!RadioSession.isTransferring()` 闸门，`BleRadio` 随活跃传输自动降档至 `LOW_POWER + ULTRA_LOW`（`radio| transfer-quiet`），消除 WCN7861 BT/Wi-Fi 共存每 2 秒触发的空口突发丢包；`wma_mgmt.c` + `wma_opairshare_awdl_ba.h` + `wlan_hdd_opairshare_aux_rx.h` 拦截 PASSTHRU AWDL RX ADDBA/DELBA 帧防原生 `mgmt_txrx_rx_handler`（`scheduler_thread`）重复消费，配合 500 ms 同 `(peer, tid, token)` 去重与重建前 `cdp_delba_process()` 清旧 REO 状态，消除 `OPAIRSHAREBA: setup_failed rc=16`、`dp=16` 与 `mlo_sta_get_vdev_list: Invalid input`。
6. **移除逐包 `qcom_rx_wakelock` 异常唤醒与后台多核提速（2026-12-14）**：
   - `wlan_dp_txrx.c` 的 `dp_rx_packet_cbk_passthru()` 原先对每个 RX 包调用 `cds_host_diag_log_work()` + `qdf_wake_lock_timeout_acquire(qcom_rx_wakelock)`，实测高负载接收产生 **1,315,108 次 / 114.6 s** PM 唤醒锁争用。由于 `wlan_passthrough` 已在 `wonder0` 存活期全程持锁，移除热路径逐包持锁后，实机接收 >4.6 GiB / >155 万包期间 `qcom_rx_wakelock` 降至 **`cnt=0, tot=0, act=0`**。
   - 同步在 `crates/awdl/src/bin/awdld.rs` 新增 `RX_DRAIN=48`、立即排空 `awdltun0` ACK、传输期 `RateCtl::boost_app_cgroups()`（将接收进程提权至 `top-app` CPU 0–7 与根 `blkio`）以及 `bring_up_tun()` 唤醒后重设 `rps_cpus=fe`，`tools/awdl-stack.sh` 将 `awdld` `taskset` / `rps_cpus` 扩至 CPU 1–7；实机切后台接收仍能迅速稳住 **65.0–67.5 MB/s**。
7. **纯驱动蜂窝/149 窄频超集共存与 `v1.0.7` 稳定性加固（2026-12-15）**：
   - 修复 `WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM` 极性并默认启用 `passthru_coex_modem_mode=2`（移动数据开启下，50 视频 2.35 GB 实测**发送 L3 86.0–91.8 MB/s / 应用层 79.5 MB/s、接收 L3 97.2–100.5 MB/s / 应用层 91.4 MB/s**，`txerr=0 / drop=0 / rxerr=0`）；
   - 新增 `passthru_sta_149_wide=1` 将 20/40 MHz ch 149 STA 容器升格为 80 MHz 超集真 SCC（20 MHz 149 Wi-Fi + 5G 移动数据双在线，9.36 GB 不断网落盘均速 **79.19 MB/s**、空口 **85–88 MB/s**）；
   - 合入 `dp_rx_sg_create()` 空指针崩溃防护、`opairshare_dp_rx_stats` / `dp_tx` `bulk_bw` 遥测、移除冗余 `WQ_MEM_RECLAIM`，并将 `awdld` `AF_PACKET` `RX_SLOT_CAP` 提升至 `12288`。
8. **直通 DP TX 快路径、无锁热路径与全盘共存/漫游加固（2026-12-16）**：
   - `passthru_awdl_dp_tx=2` + `NATIVE_WIFI` 稳态单播直通 `hdd_hard_start_xmit_passthru -> dp_start_xmit_passthru -> dp_tx_send_passthru`（零分配/零 kworker 跳变并补齐 `dp_intf->stats` 激活 PCIe/DDR 总线投票与 PM QoS）；`dp_tx.c` / `dp_rx.c` 改无锁 per-ring/per-CPU 统计、新增 4 槽 AST 缓存与批量 `osif_rx` 投递；同步加固单队列 WMM/流控、256 槽 O(1) RX 去重、16-peer 序列号隔离、对端 DELBA 自愈、传输期后台扫描 `-EBUSY` 延后、`passthru_mcc_latency` + MAS 同步及 `crates/awdl` 6 GHz 过滤 / 16-bit 掩码去抖 / 漫游即时相位对齐。一加 13（5745 MHz Wi-Fi + 5G 移动数据双在线）实测 **8.64 GB 接收稳态 83.1–83.9 MB/s（0 `RAW_INCOMP`）**、**发送稳态 65.0–65.7 MB/s（100% HE80 MCS11、ACK 确认率 99.96%）**。
9. **高通上游 SG REO OOR `peer_id=0` 丢包修复、选择性后台扫描避让与 HE80 稳态恢复（2026-12-17）**：
   - **修复高通 `dp_rx_err.c` SG 拼包 `peer_id=0` 上游缺陷与防二次 `pull_head`**：在 2-buffer scatter-gather（`3006 B` 2 帧 RAW A-MSDU）OOR 路径中，`dp_rx_err.c` 对首段（`HAL_MSDU_F_MSDU_CONTINUATION`）`continue` 后误将 `tail_nbuf` 传给 `dp_rx_err_populate_mpdu_desc_info()`，而 `HAL_RX_MPDU_START`（含 `peer_meta_data`）仅位于 `head_nbuf`，导致 `peer_id=0`、全部多缓冲 OOR 帧被丢弃；改传 `head_nbuf`（并保留 `orig_peer_id`），同时移植并修正 `dp_rx.c` `opairshare_pas_deliver_rx_err_frame()`（`passthru_rx_err_deliver=1`、SG 分片因 `dp_rx_sg_create()` 已剥离 TLV 不再二次 `pull_head`，且屏蔽 PASSTHRU `DELBA`）。
   - **传输期多信道后台扫描精准避让**：`wlan_dp_bus_bandwidth.c` 导出 `opairshare_passthru_bulk_active()`，`wlan_hdd_scan.c` 仅在高速传输期对多信道后台扫描（`>4` 信道，如关 Wi-Fi 仍周期触发的 Android 定位 26 信道全扫）返回 `-EBUSY`，空闲扫描及 `<=4` 信道连网/漫游扫描永不拦截。
   - **脚本与守护进程回退清理**：修复 `tools/awdl-stack.sh` 3 处 `tr < /proc/$pid/cmdline` 死循环隐患（改 `dd | tr`），移除 `fq nopacing` 恢复 `fq flow_limit 4000 pacing`，`awdld` 恢复 `taskset fe` 与 `RX_DRAIN=48`。一加 13（连 20 MHz 149 信道 Wi-Fi 共存）实测：**接收 L3 84.8–85.3 MB/s（应用层正文 80.3–82.2 MB/s，330/330 SG OOR 帧 100% 救回、`bad=0`）**；**发送 `awdld` L3 由 60.15 MB/s 升至 71.2–72.8 MB/s（`wait` 减半、TCP `delivery_rate` 峰值 90.1 MB/s）**。
10. **`beta16`/`beta17` 跨平台加固移植与遥测闭环（2026-12-17，`899426a`）**：
   - 从 `sm8850` 移植 `wonder.ko` SSR/卸载 RTNL AB-BA 死锁修复（`beta17`，仅新增 `synchronize_net`）、`qca_cld3_peach_v2.ko` SG 尾分片 `HAL_RX_MSDU_END` RX 遥测修复（`beta16`）以及 `OPAIRSHAREBA: response ... req=%u` 诊断日志。
   - 一加 13 实机 50 视频（`2.35 GB`）接收稳态 **68.2–71.4 MB/s**，`raw_pkts=1,541,741`（`nl=1,451,545`、`max_len=3006`）正确解析 `type=3 bw=2 mcs=9 nss=2 sgi=1 rssi=-35`、`fcs_err=0 / oor_stk=36 / oor_drop=0 / j2k_delba=0 / rxdma_err=0`、`setup_failed=0 / tx_failed=0`；`wonder/` 23/23 与 `driver/` 52/52 源码均与 WSL 构建树一致。
11. **2026-12-18 多设备 TX 256-BA 约束、5G MWS 证伪与 RX 双根因（3-buffer SG REO OOR + WMI 管理帧队头阻塞）定位**：
   - **TX BA 窗口与射频参数边界**：确认 `wma_opairshare_awdl_target.h:817-818` 在 `tx_he=5/6` 下硬限 TX BA 窗口为 `64`（TX 封顶 `60–64 MB/s`），切回 `tx_he=3 + tx_ampdu=256` 搭配 `cubic(hystart=0, beta=870) + 16 MiB` 缓冲可稳定解锁 `80.8–86.9 MiB/s`（十进制 `91.1 MB/s`）；证伪 `txbf/amsdu_opt/tx_ldpc/autorate_misc` 置 `-1`（会引发 `TCPOFOQueue=+68,480` 与 RX 跌至 `4–15 MB/s`，必须维持 `0/0/1/0`）。
   - **证伪 5G MWS 1SS 假说**：活跃传输期 `OPAIRSHAREMWS` 寄存器确认 `active_conf=0, tdm_run=0, rx_nss=2, mrc=0`，同 5G 在线同轮 `iPhone 13 → 一加 13` 稳定 `72.6–74.2 MiB/s`（`rx/tx_ack=22.5:1`）；`opairshare_dp_rx_stats` 的 `nss=1`（1-indexed）系对端发包降速所致。
   - **RX 抖动双根因确认**：(a) `dp_rx_sg_create()` 已支持通用 N-buffer SG（1,349 万帧仅 `incomplete=1`），但 `dp_be_rx.c:629-630` 在 `sg_len==0` 时将 `bufs_needed` 硬编码估为 `2`，且 `iPhone 15 Pro` 3-buffer SG A-MSDU（`3863 B`）在 `ba_amsdu=1` 下单轮触发 `reo_err +746~+1,192`（`HAL_REO_ERR_REGULAR_FRAME_OOR`）与 `TCPOFOQueue +3,218~+6,011`（`ba_amsdu=0` 时骤降至 `reo_err=+1 / TCPOFOQueue=+0`、首轮 `64.50 MiB/s`）；(b) Peer 建链前经 `OPAIRSHAREBRIDGESEND` 下发的 `fc=0088` QoS Data 帧在 FW 卡住 `1.50 s` 直至 `status=1` 超时，队头阻塞后续 `ADDBA Response` 并触发 6 次 `(superseded)` 与 `tid=1 status=3` 丢弃，导致对端在 0 乱序下仍掉至 `mcs=4 nss=1`（`14.45 MiB/s`）。下一步修复 WMI 队头阻塞与通用 N-buffer SG/OOR 路径。
12. **2026-12-18 稀疏 Map ACK 防憋包、取消传输 MAC/IPv6 轮换、BA 死锁升级自愈与卸载假 BSS 清理**：
    - **稀疏 Map 反向 ACK 防憋包（`crates/awdl/src/schedule.rs` + `link.rs`）**：`offer_map()` 在对端从稀疏 map 扩窗至活跃传输（`>=8` 槽且含新增槽位）时绕过 `SEQ_HOLD_US`（1.05 s）扣押；`peer_live()` 仅对显式异频非零槽做跨槽限制，不再对稀疏 `ch=0` 空闲槽截断反向 ACK；`flush()` 遇队首关窗改 `rotate_left(1)` 跳过，消除多播/大包对纯 TCP ACK 的队头阻塞（实测 `awdld` 排队均时降至 `~47–56 µs`）。
    - **取消传输后 AWDL MAC/IPv6 自动轮换（`AwdlPower.java` + `Listener.java`）**：确认频繁手动取消传输会令 iPhone XNU 路由缓存写入 `rmx_ssthresh=12 MSS`（16.6 KB）并导致后续接收 20 s 线性慢爬坡；新增 `rotateIdentityAfterAbort()`，在任意大文件 RX 异常中止/取消 `1.6 s` 后删除 `files/awdl-mac` 并重建 AWDL 身份（轮换 MAC/EUI-64 `fe80::`），避开受污染的对端路由缓存（正常完成传输保持热缓存不轮换）。
    - **TX BA 僵死升级 Peer 重建（`wma_opairshare_awdl_target.h` + `wma_opairshare_pas_mgmt.h`）**：`struct opairshare_target_peer` 新增连续失败计数 `ba_reneg_consec`（>30 s 自动清零），当 `opairshare_awdl_ba_reneg_kick()` 连续 2 次 `DELBA+ADDBA` 仍未解除单包聚合退化、第 3 次触发时置位 `opairshare_ba_rebuild_req`，由 `opairshare_bridge_worker()` 调用 `opairshare_target_rebuild_wedged_peer()` 拆建僵死 peer，并在 `opairshare_awdl_target_state` 暴露 `ba_rebuild` 计数。
    - **驱动卸载假 BSS Peer 清理（`wma_utils.c`）**：`opairshare_sta_bss_abandon()` 在清空 `opairshare_sta_bss_vdev_id` 前主动调用 `wma_remove_peer(wma, opairshare_awdl_bssid, vid, true)` 卸载 `STA_VDEV` 残留的假 BSS peer，消除 `wonder0` 卸载/重启链路时的内核崩溃风险。
    - **实机验收（20 MHz 149 信道 Wi-Fi SCC 在线）**：VHT80 对端实测 **TX 58.1 MB/s**（2.70 GB / 46.42 s、`37.7 MPDU/PPDU`、`ba_reneg=+0`）、**RX 66.6 MB/s**（峰值 `70.1 MB/s`、`oor_drop=+1`）；HE80 对端实测 **TX 75.9–88.2 MB/s**、**RX 104.7 MB/s**（2.61 GB / 25 s 零掉速）。新 `qca_cld3_peach_v2.ko`（裸 SHA256 `d6ca2a82…`，`.ko.gz` SHA256 `367d10a0…`）通过 KMI `__versions` `604/604` 0 mismatch 与 4 导出 0 diff 门禁。
