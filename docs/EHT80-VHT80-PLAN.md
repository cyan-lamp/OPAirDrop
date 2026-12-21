# EHT80 / VHT80 吞吐演进、共存实测与硬件 A-MPDU TX 攻关计划

更新日期：2026-12-17（基于 OnePlus 13 / WCN7861 / ColorOS 17 + Apple Wi-Fi 6 / 11ac 设备实机验证；硬件 TX A-MPDU 与 HE80 突破详见 [`WCN7861-HW-AMPDU-REVERSE-ENGINEERING.md`](WCN7861-HW-AMPDU-REVERSE-ENGINEERING.md)）。

## 一、实测基线演进（2026-12-01 → 2026-12-08）

| 方向 / 场景 | 早期基线 (12-01) | 现役实测 (12-08) | 关键机制 |
| --- | --- | --- | --- |
| **接收**（iPhone → OnePlus 13） | 0.61 MB/s | **44–50+ MB/s** | 接收拆线程解 `app_limited` + AWDL TLV 12 HE80 能力通告 + `dp_rx` BE RAW A-MSDU 散列修复 + 硬件 RX Block Ack (`tid=0/1, win=64`) |
| **发送 — 2.4 GHz AP（DBS 真双频）** | 3.24 MB/s | **21.54 MB/s 稳态**（247.87 MB / 11.59 s） | 静默 AP RAW 8-subframe A-MSDU DP TX (`2 2 1 2 9` VHT80 2SS MCS9) + 跨信道 slot 8 护栏 + `opairsharerx0` 跟随 `pas_mac` 动态 LMAC 迁移（`6d58f80` 修复 2.4G DBS 双向不可见） |
| **发送 — 5 GHz ch149 同频 AP（SCC）** | — | **8–11.5 MB/s** | 与 20 MHz/80 MHz AP 共享 5 GHz 射频与主信道，`cwnd` 已放开、Smart RC 自适应降重传，受同频空口竞争与固件单射频并发调度制约 |
| **发送 — 5 GHz 异频（非 149）/ DFS** | — | **实机证伪 ch 44 / ch 6**；采用传输期按需独占兜底 | 详见§五实测定论：固件不自动对 `PM_PASSTHRU_MODE` + 5G STA 拆双 5G SBS，国内 iPhone 槽位无 ch 44，2.4G ch 6 触发固件崩溃；采用应用层「传输阶段临时断开冲突 5G AP、传完自动回连」方案 |

## 二、已解决的核心问题

1. **接收端提速（0.61 → 44–50+ MB/s）**：已全部闭环，接收端已跑出接近硬件理论极限的稳定速率。
2. **发送端“一簇一簇”与 6 秒卡顿修复（4.5 → 21.54 MB/s）**：
   - **根因 1（slot 7→8 尾护栏不足）**：iPhone 活跃传输槽位图为 15×149 + 1×6（slot 8），`awdld` 时钟偏差 `err` 摆动可达 ±10 TU，旧 8 TU 尾护栏被击穿导致每 256 ms 丢 1 个 A-MSDU，把 `cubic` 的 `cwnd` 死锁在 55–58（~4.5 MB/s）。改为仅对真实跨信道边界生效的 `OFF_CHAN_LAST_TU = 48`（提前 16 TU 停发）与 `OFF_CHAN_START_TU = 6`（回信道 6 TU 恢复），连续 149 槽保持零护栏。
   - **根因 2（`live_override` 跨槽泄漏）**：`PEER_LIVE_US = 25 ms` 会让 slot 7 末收到的 TCP ACK 在进入 slot 8（ch 6）前 9 ms 重新开门，把数据包灌进 ch 6 黑洞。现已限制非归属槽仅在**当前槽内**实际收到对端数据帧时才允许 `live_override` 开门。
3. **发送面板传输中 iPhone 短暂消失**：
   - `Peers.setTransferring(true)` 在传输期间暂停超时清理、BLE 重敲与 `/Discover` 探测，且仅对真实 `ECONNREFUSED` 触发端口失效；
   - `SendActivity.java` 新增 `liveSendAddress`（抗 60 s mDNS 实例名轮换）与 `liveSendSnapshot` 保底锁（参考 `nekodrop` 的 `if (gone.Busy) break`），实机确认全程不闪烁消失。
4. **Wi-Fi 关闭态快速唤醒**：`tools/awdl-stack.sh` 的 `link_up()` 仅在 `wifi_on=1 && wlan0=up` 时等待 STA（上限 2 s），消除 17 秒冷唤醒延迟。
5. **AP 模式 CABQ 组播丢包与发现/撤回慢修复（2026-12-07，`f431892`）**：
   - **根因**：`passthru_fwtype=1` 静默 AP RAW 模式下开启 `WMI_VDEV_PARAM_DISABLE_CABQ` 后，固件会将所有 802.11 组播帧（如 `33:33:00:00:00:fb` 的 `ff02::fb` mDNS 与 `33:33:ff:xx:xx:xx` 的 NDP）直接以 `status1=1196` 硬件丢弃，导致发送面板开启接收后对端迟迟无法发现，以及关闭接收后 `TTL=0` 撤回包根本发不出去（对端只能等 8 s 超时消失）。
   - **解法**：`awdld` 在 L2 发送层实现标准 Wi-Fi DMS（Directed Multicast Service）组播转单播，检测到 `ff02::fb` mDNS 与 NDP 等组播帧时，**保留原始 IPv6 组播目的地址不变**，将外层 802.11 Addr1（RA/DA）封装为每个活跃 AWDL 对端的单播 MAC，并经带硬件 ACK 的 `dp_tx` 逐对端投递；配合 `DriverSetup.wake()` 自动同步最新 `awdld` / `awdl-stack.sh`、`AwdlPower` 统一 1.2 s 延迟休眠与接收关闭先发 3 轮 `TTL=0` 撤回包，实现开接收快速互见、关接收快速消失。

## 三、速率档位策略（硬件原生 Smart RC 自适应）

- **已解锁 WCN7861 硬件原生自适应速率（`passthru_awdl_auto_rate=Y` / `WMI_FIXED_RATE_NONE=0xff`）**：此前通过 `wonder-ven rate` 锁死固定 MCS9 会关闭固件速率控制，在同频干扰环境下撞满 20 次重传导致收发双卡；驱动放开 `0xff` 后，固件基于 `WMI_PEER_ASSOC` 能力表按帧毫秒级在 VHT80 2SS MCS5–MCS9 间自主调节，同时禁用 ColorOS 17 默认 `tcp_mtu_probing=1`（防止 RTO 触发 PLPMTUD 将 MSS 压至 48 B）。
- **两阶段带宽切换**：空闲发现期保持 20 MHz + `auto_rate`（叠加 `awdld` 二层 DMS 组播转单播确保 `ff02::fb` mDNS 帧获硬件 ACK 稳定送达 iPhone 发现槽），传输开始后由 `awdld` 内置 RateController（原 `ratewatch` 脚本循环）切至 80 MHz 2SS + `auto_rate`。
- **多设备并发锚点对齐**：`awdld` 在检测到与某一对端持续收发单播数据时，自动将时隙调度锚点切换至该对端，避免多台 Apple 设备同时在线时锚点错位引发高重传。
- **HE80 TX 升级已落地（2026-12-12）**：驱动 `opairshare_awdl_sniff_peer_he()` 按 AWDL TLV 12 `flags` 位图动态偏移嗅探对端 `ext_flags` bit 8 并按 MAC 缓存，`passthru_awdl_tx_he=3` 默认为 Wi-Fi 6+ 机型启用HE80（实测 54.1–56.9 MB/s、峰值 67.8–81 MB/s），对 11ac 老机型自动回退 VHT80（实测配合 `TID 0` 达 36.3–45 MB/s）。

## 四、硬件 A-MPDU TX（冲击 40+ MB/s）的瓶颈与攻关路线

### 1. 为什么无硬件 A-MPDU 停在 ~21.5 MB/s
在仅用 8-subframe A-MSDU（~11.4 KB / MPDU）的情况下，每个 MPDU 仍需单独支付 PHY 前导码 + SIFS/ACK + DIFS/退避与软件提交开销。在 VHT80 2SS MCS9（866.7 Mbps PHY）下，**21–25 MB/s 已接近单 MPDU A-MSDU 的物理上限**。要达到与接收同级的 **40+ MB/s**，必须开启 **硬件 A-MPDU TX（最多 64 MPDU / Block Ack 突发）**。

### 2. 高通 WCN7861 / `peach/amss20.bin` 固件瓶颈现状
- **驱动控制面已通**：实机验证 `WMI_PEER_ASSOC` + `OPAIRSHARETXAGGR(ampdu_size=64)` + `WMI_PEER_TID_ADDBA_CMDID(tid=0, init=1, win=64)` 均返回 `status=0`，无崩溃或挂死。
- **固件开关限制**：高通 WCN7861 商用 `peach/amss20.bin` 对 PASSTHRU/RAW TX 路径的硬件 TQM A-MPDU 聚合存在固件侧开关限制；已排查同款骁龙 8 Elite 平台的公开 `amss20.bin`，暂未找到开启该开关的版本，直接绕过 `amss20.bin` 的尝试目前也尚无突破。
- **协议时序踩坑记录**：实测开启无条件 `awdld --tx-addba` + `passthru_awdl_tid=0` 时，`awdld` 抢在第一个 TCP SYN（8770 端口）前发 ADDBA Request，导致主机序号（`passthru_awdl_host_seq=Y`）与对端 BA 记分板错位、TCP 建连 15 秒超时。

### 3. 实机硬件计数器验证结论（2026-12-05 已固定）
已完成借鉴 `nekodrop` 的 **按需批量触发 ADDBA（≥6 个 ≥800 B 数据帧 / 100 ms）+ 空闲 2.5 s 主动 `DELBA(reason=39)`**（`crates/awdl/src/{frame.rs,link.rs}`，默认关闭 `--tx-addba`），并在 OnePlus 13 + iPhone XS Max 上实测两条路径：
1. **AP RAW（`passthru_tx_encap=0`, `dp_tx=1`, `tid=0`, `host_seq=N`）**：
   - iPhone 一次接受 `TX_ADDBA_RESP status=0 win=64 imm=true`，VHT80 MCS9 确认率 **99.93%**（5,586 / 5,590 帧）；
   - 安装 `WMI_PEER_TID_ADDBA_CMDID(tid=0, init=1, win=64)` 返回 `status=0`，但随后发出的 **5,590 帧** 对应整整 **5,590 个单 MPDU PPDU**，`opairshare_dp_tx_stats` 的 `u_aggr_ppdus` 未增加（`30 → 30`，**+0**），确认商用 `peach/amss20.bin` 在 RAW 路径禁用了 TQM 硬件 A-MPDU 聚合。
2. **AP + `NATIVE_WIFI`（`passthru_tx_encap=1`）**：
   - 空口帧虽获 L2 ACK，但 AP 模式 TCL 硬件封装会改写 `FromDS=1`，破坏苹果 AWDL 要求的 `ToDS=0, FromDS=0` 帧头，导致 iPhone 在 AWDL 层全部丢弃。
3. **结论**：在商用 `peach/amss20.bin` 上，现役 **AP RAW 8-subframe A-MSDU（2.4G DBS 实测 21.54 MB/s）** 已是 RAW 路径的硬件上限；理论上仅剩的未证伪缝隙为 **NDI vdev（天然 `ToDS=0, FromDS=0`）+ `NATIVE_WIFI`**，留待后续专项评估。

## 五、多信道共存实机定论与后续路线图（2026-12-08）

### 1. 2026-12-08 实机定论（已全部闭环）
1. **2.4 GHz DBS 双向不可见修复（`6d58f80`）**：此前进入 2.4G DBS 时 `wlan0` 占 `mac=0`、`wondertap0` 占 `mac=1`，但 `wlan_policy_mgr_core.c` 与 `wlan_hdd_opairshare_aux_rx.h` 传给 `opairshare_coexist_sync_lmac()` 的 `target_lmac = 0xff` 回退到了 monitor 自身的 `old_lmac=0`，导致 `opairsharerx0` 错绑在 2.4 GHz 环上收不到 5745 MHz 帧（`rx=0p / other=0`）。新增 `policy_mgr_opairshare_pas_mac()` 后，实机确认 `OPAIRSHARECOEXLMAC` 将 `opairsharerx0` 准确迁至 `lmac=1`，2.4G DBS 双向发现与高速传输恢复正常。
2. **5 GHz ch 44（`5220 MHz`）实验证伪**：放开驱动 4 处 `5745` 限制后，`wonder0` 在 `5220 MHz 80 MHz (center1: 5210)` 下可正常拉起且正常发包（`OPAIRSHAREBRIDGECOMP: status=0`），但实机抓包确认两点：①高通固件对 `PM_PASSTHRU_MODE` + 5G STA 不会自动拆成双 5G SBS（`wlan0=5745` 与 `pas=5220` 仍共落 `mac=0`）；②国内/常规环境 iPhone 的 16 个 AWDL 槽位全程为 `15×149 + 1×6`，不含 `44`，停留在 ch 44 期间收不到对端帧、互不可见。
3. **2.4 GHz ch 6（`2437 MHz`）实验证伪**：以 `WIDE=0`（HT20）+ `2437 MHz` 拉起 `wonder0` 后，WCN7861 商用 `amss20.bin` 固件在 2.4 GHz PASSTHRU/RAW + 辅助 monitor 路径下直接触发固件崩溃与整机重启，确认 2.4 GHz 不可用于 `wondertap0`。
4. **最终共存策略**：2.4 GHz AP 走真 DBS（满速），6 GHz AP 驱动走 SBS 放行，5 GHz ch 149（不限带宽）走 SCC 同频不断网；仅 5 GHz 异频（非 149）/ DFS 信道采用**应用层传输期按需独占方案**（发现期保持 Wi-Fi 不断开；功能页「无线共存 → 异频 5G Wi-Fi 传输期独占」开启后，在 ≥50 MB 大文件收发期间临时断开异频 5G Wi-Fi 独占射频，传完自动重连）。

### 2. 后续路线图
1. **5 GHz 异频 / DFS 传输期按需独占开关**：在功能页提供开关并与 `RadioSession` + 收发传输生命周期联动，覆盖任意大小文件的收发传输。
2. **NDI vdev + `NATIVE_WIFI` 硬件 A-MPDU 评估**：验证 NDI 天然 `ToDS=0, FromDS=0` 帧头下是否可在商用固件上解锁硬件 TX A-MPDU。
3. **老款 iOS 实况低采样率音轨兼容**：针对 16 kHz 单声道 AAC 在老机型上的兼容边角，按需引入轻量音频升采样至 44.1 kHz AAC-LC（视频轨保持无损直通）。

## 六、2026-12-08 补充实测定论（`PASSTHRU_FWTYPE=9` 证伪与 `1.0.2` DBS 退出重调谐修复）

1. **原生 `PASSTHRU_FWTYPE=9` 硬件 TX A-MPDU 实验分支证伪**：
   - 在独立实验分支 `exp/native-passthru` 上完整验证了 `WMI_VDEV_TYPE_WIFI_PASSTHRU (9)` + 开放 `wire_506_passthru_ampdu=1` 的 `WLAN.GNG.2.0.c1` 固件 + `opairshare_mhi_fw.ko`：对齐了 `WMI_VDEV_SET_CUSTOM_AGGR_SIZE_CMDID(AMPDU=64, AMSDU=1)`、跳过 `sw_retry=0`、`LDPC=3`、`single_ring`、`qdf_nbuf_reset_ctxt()`、`peer_assoc -> AUTH` 顺序与 `TX_ADDBA_RESP (status=0, win=64, imm=true)`，并修复 `opairshare_dp_tx_stats` 增加 `ts->valid` 过滤排除 `ppdu_id=0` 假阳性。
   - 实机直发 `+97,369` 帧（`bw=2, mcs=9, sgi=1, tid=0, dp_tx=1, amsdu=0`），`aggr_ppdus=0 / max_mpdu=0`；而 `TX_ENCAP_TYPE=NATIVE_WIFI (1)` 虽获硬件 ACK 但改写 802.11/LLC 帧头导致 AWDL 互不可见。结论：主线继续保持无外部固件依赖的 `PASSTHRU_FWTYPE=1`（50+ MB/s RX + 21.5 MB/s TX）。
2. **`1.0.2` 修复退出 2.4 GHz DBS 后 `opairsharerx0` 失明与 `mac=0` vs `mac=1` 差速定位**：
   - **修复**：`wlan_policy_mgr_core.c` 在 `policy_mgr_update_hw_mode_conn_info()` 触发 `opairshare_coexist_sync_lmac()` 时同步调用 `opairshare_aux_schedule_dbs_resync(hw_mode.dbs_cap ? 2437 : 0)`，确保退出 2.4 GHz DBS 切回单 MAC（关闭 Wi-Fi / 5 GHz SCC）时也自动将 `opairsharerx0`（`mon_vdev=1`）重调谐至 5745 MHz，消除 `peer_map=none` 与 slot 8 盲发丢包。
   - **4 秒同空口对照**：2.4G DBS（`wonder0` 独占 `mac=1`）在 `VHT80 MCS9 SGI 2SS` 下 **8,549 帧 0 丢包（0.00%）**、`p7=73.3%`、稳态 **18.88–21.5 MB/s**；5G SCC / 关 Wi-Fi（`wonder0` 落在 `mac=0`）虽空口速率与 `peer_map` 完全一致，但受 `mac=0` 蓝牙共存/同频竞争影响产生 **0.32% 偶发丢包（16 / 5,045 帧，约每 250 ms 丢 1 个 7 子帧大包）**，频繁触发 TCP Cubic 减窗导致稳态在 **~10.3 MB/s**。

## 七、2026-12-09 原厂 `amss20.bin` 硬件 TX A-MPDU 多路线实测与下步攻关

在实验分支 `exp/tx-ampdu-native-wifi` 上，结合 PC 端 Intel AX201（`nekodrop-radio.exe` DMA 环）空口抓包与一加 13 `opairshare_dp_tx_stats` 实时计数器，对原厂 `amss20.bin`（`WLAN.GNG.1.0-03342`）完成全路径实机排查：

| 实验路径 | 封装模式 | TQM 硬件 A-MPDU | 空口实测结果 | 结论 |
| --- | --- | --- | --- | --- |
| `AP (1)` + `RAW (0)` + `dp_tx=1` + TID `{0,5,6}` `WMI_ADDBA_SEND` | RAW | 无（1:1 单 MPDU） | 2 秒差分 `+2,230 u_ack` / `+2,235 u_ppdus`，实测 **1.58 MB/s**；`aggr_mpdus` 少量增长实为 `u_drop` 帧共享 `ppdu_id=0` 假阳性 | 确认原厂固件在 RAW 路径禁用硬件 A-MPDU |
| `AP (1)` + `RAW (0)` + `dp_tx=2`（11,454 B SW A-MSDU） | RAW | 无 | 一加 13 → iPhone **~8 MB/s**（同环境 iPhone → 一加 13 峰值 **60 MB/s**）；`amsdu_bytes=11454` 已拉满 | 单 MPDU A-MSDU 现役稳态上限 |
| `AP (1)` + `NATIVE_WIFI (1)` | NATIVE_WIFI | 有（真实 MAC BA） | PC DMA 实抓 `FC=88 02`（`FromDS=1`）、`Addr3=OP13 MAC`，与 iPhone 正常帧 `FC=88 00`、`Addr3=00:25:00:ff:94:73` 不符 | MAC 层通，上层 AWDL 丢包 |
| `NDI (7)` + `NATIVE_WIFI (1)` + `NO_UP=1` | NATIVE_WIFI | 有（**max_mpdu=35**，`aggr_ppdus=445`） | `acked=0, drop=6236, tx_cnt=0, status=4 (AGED)`，未上空口 | TQM 聚合已成立，缺 NDI/NDP 空口调度 |
| `IBSS (3)` / `OCB (6)` + `WMI_VDEV_UP` | NATIVE_WIFI | — | `IBSS` `vdev=0` 可 `START(0)`，但 `WMI_VDEV_UP` 触发固件崩溃；`OCB` `set-channel -14` 并触发重启 | 原厂固件不支持 `IBSS`/`OCB`，已排除 |
| **`STA (2)` + `TDLS (2)` + `NATIVE_WIFI (1)` + `passthru_sta_action_rx=0` + `WMI_MGMT_RX` AWDL 转发** | **NATIVE_WIFI** | **有（93.5% 聚合率，均值 28.3，峰值 `max_mpdu=67`）** | 一加 13 → iPhone 实测 523,270 帧 **99.4% ACK**，**`delivery_rate 334.6 Mbps`（~41.8 MB/s）**，`opairshare_wmi_action_fwd=4,317`，双向互见且 `wlan0` Wi-Fi 共存正常 | **已跑通：零固件依赖跑通硬件 TX A-MPDU** |

### 关键根因与修复要点（已合入 `main`）
1. **`ADDBA_RESP` 被主机监控环抢走（导致 `aggr_ppdus=0` / `0.8 MB/s`）**：`dp_mon_filter.c` 在 `passthru_sta_action_rx=1` 时将 Peach 共享 `RXDMA_BUF (HOST_BUF)` 的 `fp_mgmt_filter` 置为 `FILTER_MGMT_ACTION | FILTER_MGMT_ACT_NO_ACK`，把 iPhone 回传的 `ADDBA_RESP` 从固件 `FW_BUF` 抢走，固件持续重发 `ADDBA_REQ` 且永远不触发 `WMI_TX_ADDBA_COMPLETE_EVENTID`。置 `passthru_sta_action_rx=0`（`fp_mgmt=0`）后硬件立即完成 BA 协商并进入 64–139 MPDU 聚合。
2. **`WMI_MGMT_RX` 转发 AWDL Vendor Action 恢复发现**：`fp_mgmt=0` 后固件消费 `ADDBA_RESP`，同时将未匹配的 Vendor Specific Action（`Category=127, OUI 00:17:f2`）通过 `WMI_MGMT_RX` 上送主机；在 `wma_mgmt.c` 与 `wlan_hdd_opairshare_aux_rx.h` 中新增 `opairshare_aux_inject_mgmt()` 将其补 16 B radiotap 头转发至 `wondertap0`，实现 AWDL 发现与固件 BA 协商双通。
3. **修复 `dp_tx=1` 绕过 `ackfilter` 导致的 RX 掉速（50 MB/s → 2.5 MB/s）**：切至 **`passthru_awdl_dp_tx=2` + `passthru_awdl_collect_us=0` + `passthru_awdl_ackfilter=1`**，在 `NATIVE_WIFI` 下完整过滤 `awdld --burst 4` 冗余 TCP ACK（单轮 5 次测试过滤 `2,876` 个冗余 ACK），同时跳过软件 A-MSDU 零延迟直交 `dp_tx_send_passthru()`；叠加 `RadioSession.isTransferring()` 联动 `Peers` 暂停接收期后台探活。

### 双向满速实机验收结果（2026-12-09，OnePlus 13 ↔ iPhone）
- **RX（iPhone → 一加 13，671.7 MiB / 15 视频）**：2.4G Wi-Fi DBS 峰值 **64.8 MB/s**（5s 持续 **57.4 MB/s**），关 Wi-Fi 峰值 **50.0 MB/s**（5s 持续 **45.8 MB/s**）。
- **TX（一加 13 → iPhone，20 文件 / 线上 991 MB）**：2.4G Wi-Fi DBS **20.8 s 均速 47.6 MB/s**（5s 持续 **49.5 MB/s**）；关 Wi-Fi **21.4 s 均速 46.4 MB/s**（5s 持续 **50.9 MB/s**）。
- **底层硬件计数**：5 轮传输增量 `+1,443,310` 帧、**99.0% 硬件 ACK 率**、`max_mpdu=139`、`opairshare_wmi_action_fwd=85,340`。
- 完整逆向与架构存档见 [WCN7861 原厂固件硬件 A-MPDU 逆向全记录](WCN7861-HW-AMPDU-REVERSE-ENGINEERING.md)。

## 八、2026-12-13 HE80 256 帧 BA 调优与窄频 5G Wi-Fi 接收降速修复

1. **HE80 TX 256 帧 BA + 零拷贝批量 DP TX 调优（稳态 L3 ~70 MB/s / TCP goodput 66.3 MB/s）**：
   - 驱动侧 HE80 对端启用 `passthru_awdl_tx_ampdu_size=256`、`opairshare_bridge_worker` 升级 `WQ_HIGHPRI` + 64 包批量原地零拷贝直投（11ac 老机型按 `he_active=false` 严格维持 VHT80 + 64 帧 BA 兼容）；`crates/awdl` 调优 HE80 虚拟 airtime 与批量上限（`WINDOW_FRAMES=512`、`SEND_BATCH_MAX=128`、`SO_SNDBUFFORCE=8 MiB`，保留安全护栏 `OFF_CHAN_START_TU=6` / `OFF_CHAN_LAST_TU=48`），`tools/awdl-stack.sh` 配合 `tcp_cubic beta=870`。
   - **5s A/B 实测（`TID 0` vs `TID 5`）**：`TID 0` L3 `69.77 MB/s` / TCP `66.26 MB/s`（平均 `131.8 MPDU/PPDU`，`367.8 PPDUs/s`，`drop=+0`、`retrans=+0`）；`TID 5` L3 `69.92 MB/s` / TCP `66.17 MB/s`（平均 `56.9 MPDU/PPDU`，`856 PPDUs/s`，峰值 `delivery_rate 88.2 MB/s`）。两者触及 `HAL_TX_ENCAP_TYPE_NWIFI` 每 MPDU 仅 1 MSDU 的同等物理上限，但 `TID 5` 发包频次翻倍，故保持默认 `TID 0`。
2. **窄频 5G Wi-Fi（20 MHz / ch 149）接收降速修复**：
   - `RadioSession` 恢复窄频 5G（`widthMhz > 0 && widthMhz < 80`）冲突检测并默认开启大文件临时断网，`Listener` 在 `POST /Ask`（`bytes >= 50 MiB`）提前断网并在 `bringDown()` 后经驱动新参数 `opairshare_aux_resync` 强制重同步 AUX 信道。实机 8.7 GiB 接收稳态 **68.1–71.6 MB/s**（`TCPOFOQueue delta=0`，关 Wi-Fi 基准 **74.7–78.0 MB/s**），传完 200 ms 自动回连。

## 九、2026-12-15 纯驱动蜂窝共存（`passthru_coex_modem_mode=2`）双向满速实测

- **测试条件**：OnePlus 13（WCN7861 / `qca_cld3_peach_v2.ko` / `v1.0.6`）↔ Apple Wi-Fi 6 设备，移动数据开启，`passthru_coex_modem_mode=2`（`tools/awdl-stack.sh` 默认值已由 `1` 修正为 `${COEX_MODEM_MODE:-2}`），对端时隙表 `15×149 + 1×6`，单次载荷为 50 个 MP4 视频共 **`2,347,666,200 B`（`2.35 GB` / `2.19 GiB`）**。
- **双向吞吐与稳定性**：

| 方向 | 载荷与耗时 | 5s L3 稳态区间（20s） | 5s L3 均速 / 峰值 | 应用层端到端均速 | 硬件/隧道错误 |
| --- | --- | --- | --- | --- | --- |
| **发送**（OnePlus 13 → Apple） | 50 视频 / `2.35 GB` / `29.57 s` | `86.04 / 91.77 / 88.20 / 89.92 MB/s` | **89.0 MB/s** / **91.8 MB/s** | **79.5 MB/s** | `txerr=0 / drop=0 / rxerr=0` |
| **接收**（Apple → OnePlus 13） | 50 视频 / `2.35 GB` / `25.68 s` | `97.17 / 99.88 / 99.62 / 100.46 MB/s` | **99.3 MB/s** / **100.5 MB/s** | **91.4 MB/s** | `txerr=0 / drop=0 / rxerr=0` |

- **接收落盘零拷贝验收**：50 个大视频（每个 `46.95 MB`）全部命中 `Publish.tryFastMove()` 原子重命名（0 字节搬运），单文件落盘均耗约 **102 ms**，50 个文件合计约 **7.1 s**，100% 末尾卡顿消除。
- **`v1.0.7` 149 窄频超集 SCC 与稳定性加固（2026-12-15）**：新增 `passthru_sta_149_wide=1` 将 20/40 MHz ch 149 STA 容器升格为 `80 MHz / center1=5775` 超集而保持 AP 协商频宽不变，一加 13 在 20 MHz 149 Wi-Fi 与 5G 移动数据双在线下，9.36 GB 大文件不断网全程落盘均速 **79.19 MB/s**（空口 **85–88 MB/s**、**0 乱序**）；同步将 `awdld` `AF_PACKET` `RX_SLOT_CAP` 提至 `12288`，内核合入 `dp_rx_sg_create()` 空指针崩溃防护与 `opairshare_dp_rx_stats` / `dp_tx` `bulk_bw` 遥测。

## 十、2026-12-17 SG REO OOR 上游缺陷修复、传输期多信道扫描避让与 HE80 稳态复测

- **根因定位与修复**：
  1. **SG REO OOR `peer_id=0` 丢包修复**：`dp_rx_err.c` 在 2-buffer SG RAW A-MSDU（`3006 B`）拼包路径中误传 `tail_nbuf` 给 `dp_rx_err_populate_mpdu_desc_info()` 导致 `peer_id=0`、全部多缓冲 OOR 帧静默丢弃；改传 `head_nbuf`（保留 `orig_peer_id`）并合入 `dp_rx.c` `opairshare_pas_deliver_rx_err_frame()`（`passthru_rx_err_deliver=1`，SG 分片由 `dp_rx_sg_create()` 已剥离 TLV 不再二次 `pull_head`，屏蔽 PASSTHRU `DELBA`）。
  2. **选择性传输期后台扫描避让**：`wlan_dp_bus_bandwidth.c` 导出 `opairshare_passthru_bulk_active()`，`wlan_hdd_scan.c` 仅在高速传输期对多信道（`>4` 信道）后台扫描返回 `-EBUSY`，消除 Android 定位每 ~52s 触发的 26 信道全扫离频跌速，同时不拦截空闲扫描与 `<=4` 信道连网/漫游扫描。
  3. **脚本与 `awdld` 负优化清理**：`tools/awdl-stack.sh` 用 `dd | tr` 替换 3 处 `tr < /proc/$pid/cmdline` 消除 toybox 98% CPU 死循环，移除 `fq nopacing` 恢复 `fq flow_limit 4000 pacing`，`awdld` 恢复 `taskset fe` 与 `RX_DRAIN=48`。
- **一加 13 实机复测（连 20 MHz 149 信道 Wi-Fi 共存，对端 2 帧 `3006 B` A-MSDU iPhone，9.36 GB 单文件）**：
  - **接收（RX）**：L3 稳态 **84.8–85.3 MB/s**（`awdld` 5s 均速 **84.64 MB/s**），应用层解密落盘正文 **80.3–82.2 MB/s**；SG OOR **`oor_stk=330`**（10s 内 `+195` 帧 100% 救回，AWDL `oor_drop=+0`、`bad=0 / txerr=0 / drop=0 / rxerr=0`），全程 0 次后台 26 信道扫描打断。
  - **发送（TX）**：`TID=0` + 真 `fq pacing` + `taskset fe` 由回退基线 `60.15 MB/s` 升至 **`awdld` L3 71.24 MB/s**（`wait` 延迟由 `5300 → 2800 µs`，TCP `delivery_rate` 峰值 **90.1 MB/s**，`drop=0`）；运行时切 `TID=5` 可达 **72.80 MB/s**（重传率 `36.6% → 19.2%`，RTT `22.2 → 12.7 ms`）。默认保持 `tx_he=3 / amsdu=4 / tid=0` 兼顾支持 4 帧 A-MSDU 对端的 90+ MB/s 峰值。

## 十一、2026-12-17 Rust 发送管线零压缩 / TLS 对齐与 `awdld` 双向稳态调优

- **关键改动（纯用户态 Rust，8 文件）**：
  1. **DVZip / ZIP64 零压缩直通与 256 KiB 管线对齐**：`crates/cpio/src/dvzip.rs` 新增 `Encoder::new_stored()`（`128 KiB` 零拷贝直写 stored 帧）并由 `crates/ffi/src/send.rs` 启用，消除 `< 8 GiB` 可压缩镜像/文件发送时的单线程 `miniz_oxide` `APP_LIM` 瓶颈；`crates/cpio/src/zip.rs` 直写 RFC 1951 stored-block 替代无压缩 `DeflateEncoder`；`crates/cpio/src/lib.rs` 读块扩至 `256 KiB`；`crates/http/src/lib.rs` 将 `UPLOAD_CHUNK` 对齐为 `262,135 B`（每 chunked 帧精确 `256 KiB = 16 × 16 KiB` TLS 1.3 记录），`crates/ffi/src/jni.rs` 同步 `WRITE_CHUNK = 256 KiB`，消除 `TCP_NODELAY` 下 9 B 尾记录小包。
  2. **`awdld` 离频护栏分层与出站专用 ADDBA 触发**：`crates/awdl/src/link.rs` 收紧 `OFF_CHAN_LAST_TU = 40` 并仅限制 `has_map && bulk_data`（纯 TCP ACK 与控制帧维持 `WINDOW_LAST_TU = 56`），同时在批量 TCP 上传稳态将小数据尾包降为 `copies = 1`；`crates/awdl/src/bin/awdld.rs` `RateController` 区分 `rx/tx`，仅在出站 `tx_delta >= 512 KiB/s && tx_delta >= rx_delta` 时下发 `passthru_awdl_fw_addba_trigger`，修复纯 RX 中途误发 `FWDELBA`。
- **一加 13 实机验收（连 20 MHz 149 信道 Wi-Fi SCC 共存，载荷 `2.70 GB` 可压缩镜像）**：
  - **↔ Wi-Fi 6 HE80 iPhone（`he=1`）**：TX 由 ~20 MB/s 升至 **`31.96 s`（应用端到端 `84.37 MB/s`，5s L3 `89.5–95.3 MB/s`，`app_limited=0`）**；RX 正文峰值 **`97.2–100.63 MB/s`（L3 `104.0–104.63 MB/s`，0 `FWDELBA`、0 `wait>16ms` ACK 尖峰、0 `oor_drop`）**。
  - **↔ Wi-Fi 5 802.11ac VHT80 iPhone（`he=0`，`b_pt=3 bw=2 mcs=9 sgi=1`）**：TX L3 **`64.6–68.9 MB/s`**（`delivery_rate 68.8 MB/s`，重传 1.29%）；RX 正文 **`66.3–70.4 MB/s`（L3 `72.1 MB/s`，`44.5 s` 完成、零拷贝落盘 `102 ms`）**。

## 十二、2026-12-17 `beta16`/`beta17` 复测与接收落盘收尾提速（`899426a` / `1685263`）

- **驱动加固与 SG 尾分片 RX 遥测验收**：一加 13 实机接收 50 个视频（`2.35 GB`）稳态 **68.2–71.4 MB/s**（`awdld` `txerr=0 / drop=0 / rxerr=0 / bad=0`）；`opairshare_dp_rx_stats` 准确上报 2-buffer SG（`raw_pkts=1,541,741`、`nl=1,451,545`、`max_len=3006`、`type=3 bw=2 mcs=9 nss=2 sgi=1 rssi=-35`、`fcs_err=0 / oor_stk=36 / oor_drop=0 / j2k_delba=0 / rxdma_err=0`）；`OPAIRSHAREBA: response ... req=64` 确认 `setup_failed=0 / tx_failed=0`；传后热挂起 `124 ms`、`tun_kept=1`。
- **接收 100% 收尾卡顿消除**：`Publish.tryBatchFastMove()` 将 50 份文件的权限/SELinux 恢复合并为每目录 1 次（`450 → 54` 次 fork），`prepare`（4 线程并发）与 `Listener` `keepStaged`/`discard` 异步化，同 50 个同名视频落盘耗时由 **`4,790 ms` → `1,436 ms`（3.3×，`prepare=82ms, move=506ms, commit=848ms`）**。

## 十三、2026-12-18 多设备 TX 满速锁定、5G MWS 证伪与 RX 双根因定位

针对 iPhone 15 Pro（（iPhone 15 Pro））与 iPhone 13（（iPhone 13））双机交叉测试出现的“TX 封顶 60 MB/s”与“RX 先冲后降 / 抖动”问题，在 上完成多轮受控 A/B 实验与源码审计，分清因果如下：

1. **TX 满速天花板锁定（80–91 MB/s 已可稳定复现）**：
   - 源码确认 `wma_opairshare_awdl_target.h:817-818` 在 `passthru_awdl_tx_he=5/6` 时会将 TX BA 窗口硬限为 `64`，导致 `一加 13 → iPhone 15 Pro` 封顶 `60–64 MB/s`。
   - 切换回 `tx_he=3 + tx_ampdu=256 + cubic(hystart=0, beta=870) + tcp_rmem/wmem="524288 2097152 16777216"` 后，`一加 13 → iPhone 15 Pro` 稳定跑出 **L3 `80.8–86.9 MiB/s`（十进制峰值 `91.1 MB/s`）**。
2. **已证伪与踩坑排除项**：
   - 将 `txbf / amsdu_opt / tx_ldpc / autorate_misc` 置为 `-1` 会导致 `TCPOFOQueue` 升至 `68,480`、`oor_drop=30`、RX 崩溃至 `4–15 MB/s`；恢复 `0/0/1/0` 后乱序立刻归零。
   - 轮换 `awdl-mac`（排除 iOS XNU `rt_metrics` 缓存污染）无效；温控排除（`shell_front=35.1°C`、`battery=34.3°C`）。
   - **证伪“5G MWS 天线共享锁死 1SS”**：传输期实时 `OPAIRSHAREMWS` 寄存器确认 `active_conf=0, tdm_run=0, rx_nss=2, mrc=0`，且同 5G 在线同轮 `iPhone 13 → 一加 13` 稳定跑出 **`72.6–74.2 MiB/s`**；`opairshare_dp_rx_stats` 的 `nss=1`（1-indexed）系对端发包 PHY 回退结果。
3. **RX 抖动/先冲后降双根因确认与 A/B 数据**：
   - **根因 A（3-buffer SG A-MSDU `3863 B` REO OOR 增多）**：`iPhone 15 Pro` 发 3-buffer SG A-MSDU（`max_len=3863 B`），在 `ba_amsdu=1` 下单轮触发 `reo_err +746 ~ +1,192`（`last_reo=10` OOR）与 `TCPOFOQueue +3,218 ~ +6,011`；同批文件设 `passthru_awdl_ba_amsdu=0` 后，`reo_err` 降至 **`+1`**、`TCPOFOQueue` 降至 **`+0`**，第 1 轮达到单帧上限 **`64.50 MiB/s`（`67.6 MB/s`）**。源码审计确认 `dp_rx_sg_create()` 已支持通用 N-buffer（1,349 万帧仅 `incomplete=1`），但 `dp_be_rx.c:629-630` 在 `sg_len==0` 时将 `bufs_needed` 硬编码为 `2`。
   - **根因 B（`WMI_MGMT_TX` 1.50s 队头阻塞引发 `ADDBA Response` 风暴）**：Peer 建链前经 `OPAIRSHAREBRIDGESEND` 下发的 `fc=0088` QoS Data 帧在 FW 卡住 `1.50 s` 直至 `status=1` 超时，堵死后续 7 帧 `ADDBA Response` 并触发 6 次 `(superseded)` 与 `tid=1 status=3` 丢弃，导致对端在无丢包/0 乱序下仍掉至 `mcs=4 nss=1`（`14.45 MiB/s`）。

| 轮次 | 条件 / 方向与设备 | 5s L3 吞吐曲线（MiB/s） | 稳态 / 峰值（十进制 MB/s） | 底层状态 |
| --- | --- | --- | --- | --- |
| 1 | 飞行模式 `一加 13 → iPhone 15 Pro` | `34.3 → 53.9 → 82.3 → 86.9 → 72.3` | 峰值 **91.1 MB/s** | `max_mpdu=256`, `b_mcs=11` |
| 2 | 飞行模式 `iPhone 13 → 一加 13` | `44.6 → 77.0 → 73.4 → 75.7 → ... → 73.9` | 稳 **72–81 MB/s**（连传 60s） | `oor_drop=+0` |
| 3 | 飞行模式 `iPhone 15 Pro → 一加 13` | `40.9 → 83.5 → 8.6` | 峰值 **87.5 MB/s** | `nss=2`, `mcs=10`, `TCPOFOQueue +1,521` |
| 4 | 5G 在线 `iPhone 13 → 一加 13` | `72.6 → 74.2` | 稳 **76–78 MB/s** | `active_conf=0, rx_nss=2`, `rx/tx_ack=22.5:1` |
| 5 | 5G 在线 `iPhone 15 Pro → 一加 13` (`ba_amsdu=1`) | `16–23 → 53.1 → 10–37` | 抖动 **10–55 MB/s** | `reo_err +746~+1,192`, `TCPOFOQueue +3,218~+6,011` |
| 6 | 5G 在线 `iPhone 15 Pro → 一加 13` (`ba_amsdu=0`) | R1 `64.5`；R2 `30.4 → 14.5` | R1 **67.6 MB/s**；R2 因 `tid=1 status=3` 跌至 **15 MB/s** | R1 `reo_err=+1, TCPOFOQueue=+0`; R2 `mcs=4 nss=1` |
| 7 | 飞行模式 `一加 13 → iPhone 13` | `51.2 → 56.1 → 57.4 → 61.5 → 58.9 → 44.5` | 峰值 **64.4 MB/s** | 待排查与iPhone 15 Pro 25 MB/s 差距 |

4. **下步攻关（达标 90–100 MB/s 双向峰值前暂不固化配置）**：
   - 修复 `WMI_MGMT_TX` 队头阻塞（阻止未建链 `fc=0088` 堵死 `ADDBA Response`）及 `wma_opairshare_awdl_ba.h:375` 重复拆毁 REO BA；
   - 修复 `dp_be_rx.c:629-630` 通用 N-buffer SG 等待逻辑，并进一步定位 `ba_amsdu=1` 下 `iPhone 15 Pro` `3863 B` 触发 `HAL_REO_ERR_REGULAR_FRAME_OOR` 的根因；
   - RX 稳态回到 90–100 MB/s 后，再排查 `一加 13 → iPhone 13` 稳态 `61.5 MiB/s`（对比 `一加 13 → iPhone 15 Pro` `86.9 MiB/s`）的差异并统一持久化。
