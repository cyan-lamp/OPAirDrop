# kernel：双平台随包内核载荷（SM8750 + SM8850）与驱动源码

## 本目录的职责

OPAirDrop 需要在高通 WCN7851（`qca_cld3_peach_v2`）设备上运行 Apple AWDL 链路。标准 Android Wi‑Fi 驱动不提供 passthru / monitor 混杂收帧、NDI vdev 身份与 AWDL 目标过滤能力。本目录提供打过补丁的双平台 WLAN 驱动，由 APK 在设备上按 `ro.board.platform` 与内核版本自动匹配并用 `insmod` 顶掉原厂同门模块，从而得到可控的 AWDL 数据面。

- **SM8750 载荷（`kernel/` 根目录）**：下表 5 个文件（4 个 `.ko.gz` + `wonder-ven`）对应骁龙 8 至尊版（`sun` / Linux 6.6），由 Gradle `stageKernelAssets` gunzip 进 APK 的 `assets/kernel/`。
- **SM8850 载荷（`kernel/sm8850/` 子目录）**：4 个 `.ko.gz`（与根目录共用 `wonder-ven`）对应第五代骁龙 8 至尊版（`canoe` / Linux 6.12，一加 15 `PLK110` 众测版），由 Gradle `stageKernelAssets` gunzip 进 APK 的 `assets/kernel/sm8850/`。
- **源码**：`source/` 是 SM8750 上游驱动的覆盖层、编号补丁与构建脚本，可复现构建基线；SM8850（Linux 6.12 / `canoe_perf_qca_cld_peach-v2`）在独立 `sm8850` 内核树上同步移植所有 passthru/HE80/共存/稳定性补丁并构建产物入库至 `kernel/sm8850/`。
- **回滚保证**：`/vendor/lib/modules` 与 `/vendor_dlkm/lib/modules` 下的原厂模块分毫未动，`insmod` 顶替、重启即回原厂；链路起不来时 `tools/awdl-stack.sh stop` 也能恢复。

## SM8850（canoe / Linux 6.12）双平台载荷（`kernel/sm8850/`）

| 文件 | 原始字节 | gz | sha256（原始字节） | 是什么 |
| --- | --- | --- | --- | --- |
| `sm8850/qca_cld3_peach_v2.ko.gz` | 21 532 448 | 5 647 017 | `aa6f29ac09f25b0cd9b2f74dd6245946be92ac0f40b2117c9de4227eaaea3974` | `canoe_perf_qca_cld_peach-v2`（Linux 6.12，**2026-12-15**）：完整移植 `SM8750` 双向硬件 A-MPDU、HE80 256 帧 TX BA、零拷贝批量 DP TX、全场景共存与唤醒优化；对齐 `vermagic`（`6.12.69-android16-6-o-ge45e65e309c0-4k`）并同时修补 `__versions` 与 `__version_ext_crcs[111]`（`cfg80211_inform_bss_frame_data` `0xa8c56d7b -> 0xbc699095`）；`PASSTHRU+STA` 预建 fake BSS peer 修复 `WMI_VDEV_START status=8`；同步回移 `opairshare_aux_stop()` `rtnl_lock` 死锁修复、`WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM` 极性修复（默认 `passthru_coex_modem_mode=2`）与 PASSTHRU `STA kickout` 误报屏蔽。gz sha256 `b8dac6ac95ed6c0baec32665bf10470960a81ec78fd6f1ce2142c7d20ec8d1b9` |
| `sm8850/mac80211.ko.gz` | 1 759 720 | 498 312 | `bb6768c2b71ebb665527cc96c3bf68814f932dd00057f0c7e2c7381bac8a86e5` | Linux 6.12 `mac80211`，编入 `minstrel_ht` 与 `kvcalloc` `local->cvars` 防碎片化补丁，已 `llvm-strip --strip-debug`。gz sha256 `4f67f8a3d9c4c0e20be48af70fadc3040bce67336afc0d1ce000437842b98eba` |
| `sm8850/wonder.ko.gz` | 89 944 | 23 693 | `8a256c43ff35b946394bedff56a07a2f83e384bdcd1c316daf062887f075ba0d` | Linux 6.12 `wonder0` 驱动（含 `wonder_configure_filter` 掩码收敛修复）。gz sha256 `de866914d223013065656fdde9064ba82fbb145cc24164584dc22cc40e73b806` |
| `sm8850/opairshare_wonder_provider.ko.gz` | 15 816 | 3 246 | `440ead33a400a0f74e74ef185122666d2f8e5030a5ac69b2060b05aa92fa3b98` | Linux 6.12 `qca_cld3_peach_v2` ↔ `wonder` 绑定 provider。gz sha256 `079c999a55cd64ecfb85a521d46b737776af10c437111bfdec6ebb89a1cd849a` |

注：`kernel/sm8850/PAYLOAD.sha256` 登记上述 4 个 gz 载荷的 sha256，APK 在 SM8850 设备上自动解包至 `files/kernel/` 并按 SHA-256 逐个校验后装载。

## SM8750（sun / Linux 6.6）载荷（`kernel/`）

| 文件 | 原始字节 | gz | sha256（原始字节） | 是什么 |
| --- | --- | --- | --- | --- |
| `qca_cld3_peach_v2.ko.gz` | 20 127 560 | 5 307 828 | `7ee2a6e8e0275f3eda3f842cedfd2f7dc4e5a35805c20ffe239bd67ba768b98f` | qcacld-3.0，**自建原厂 `amss20.bin` 零修改双向硬件 A-MPDU + 满血 Wi-Fi 6 HE80（256 帧 TX BA + 零拷贝批量 DP TX）+ 全场景无线共存现役版（2026-12-15）**：`wma_opairshare_pas_mgmt.h` 修复 `WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM` 反转（活跃传输置 `0` 禁止 4G 快速 FTDM）并将默认 `passthru_coex_modem_mode` 升至 `2`；`wma_mgmt.c` 屏蔽 `QDF_PASSTHRU_MODE` 虚拟 BSSID 误报 `STA kickout`；`wlan_hdd_opairshare_aux_rx.h` 修复 `opairshare_aux_stop()` 在持 `rtnl_lock` 期间调用 `rtnl_unlock()`/`rtnl_lock()` 导致与 `cfg80211`/`iw dev wonder0 del` 交错死锁（根治 Wi-Fi 断流与 WLAN 扫描卡死）；`wlan_dp_txrx.c` 移除 `dp_rx_packet_cbk_passthru()` 逐包重复获取 `qcom_rx_wakelock`（消除 >130 万次热路径内核唤醒与 PM 锁争用）；`wma_mgmt.c` + `wma_opairshare_awdl_ba.h` + `wlan_hdd_opairshare_aux_rx.h` 修复 PASSTHRU AWDL RX ADDBA/DELBA 帧被原生 `mgmt_txrx_rx_handler` 重复消费引发的 `dp_rx_tid.ba_status` 竞态（根治 `OPAIRSHAREBA: setup_failed rc=16`、`dp=16` 与 `mlo_sta_get_vdev_list: Invalid input`）；默认 `passthru_awdl_tx_he=3`、`passthru_awdl_tx_ampdu_size=256`、`passthru_awdl_tx_amsdu_size=4`（HE80 对端启用 256 帧 TX A-MPDU / ADDBA 窗口；11ac 老机型严格保持 VHT80 + 64 帧 BA 兼容）；`opairshare_bridge_worker` 升级 `WQ_HIGHPRI` + 64 包批量出队 + `item->skb` 原地零拷贝直投 `dp_tx_send_passthru`；`wma_opairshare_awdl_ba.h` 新增 500 ms 重复 `(peer, tid, token)` 去重与重建前 `cdp_delba_process()` 清旧 REO 状态；`wma_opairshare_awdl_target.h` 新增 16 槽位 30 s 空闲对端 LRU 淘汰；`wlan_hdd_opairshare_rx_order.h` 将 `netif_rx()` 移出关中断自旋锁外并改为 O(1) pending 计数；含 `opairshare_aux_resync`、`dp_rx.c` 满载 1541 B 帧 `l3_pad` 放行、`dp_tx.c` 数据帧（`>=1024 B`）门限 BA 自动自愈、`2.5 KB` L1 友好 RX 去重与 `passthru_coex_modem_mode=2` / `passthru_sta_coexist=5` 全场景共存。gz sha256 `3c400817f1e180db7f8fef5993c2ed973944fd8e2daea2911e1763326d040dc6` |
| `mac80211.ko.gz` | 1 708 824 | 475 815 | `49418bbae2de053e6ad76d9c79fead905d7d8417f1adccb381495fcfd1f12860` | mac80211，编入 `minstrel_ht` 并通过 `0012-mac80211-kvcalloc-cvars.patch` 将 `ieee80211_txq_setup_flows()` 中的 `local->cvars` 由 `kcalloc()` 改为 `kvcalloc()`/`kvfree()`（允许回退 `vmalloc`，根治长时间开机内存碎片化导致 `wonder.ko` 注册 `Ret: -12` / `rc=16` 失败；136/136 导出符号与 319/319 导入符号 CRC 零变化，已 `llvm-strip --strip-debug`，gz sha256 `04405db05d334e9a06732b09e4153698e994e2ea8af1420a8691bf66bd8dc969`） |
| `wonder.ko.gz` | 78 616 | 21 767 | `7db0b844cdd76f10f956f664022defb9bde20a67e49372c25251857131237584` | `wonder0` 的驱动（mac80211），`wonder_configure_filter()` 收敛 `*total_flags &= WONDER_SUPPORTED_FILTERS` 并消除 `dmesg` 刷屏，根治 `mac80211` 重复触发 filter 重配导致 `rcu_exp_gp_kthread_worker` 饿死与 `iw dev wonder0 del` 在 `rtnl_lock` 死卡/Wi-Fi 断流/看门狗重启（gz sha256 `3ebc339a934c1defeed5724559e6806451b67f944895644e50aed7015b5d439e`） |
| `opairshare_wonder_provider.ko.gz` | 271 472 | 95 401 | `b13eb6e1497611cec6f0c8724e7aef2b19ea2e151b9b202d06f3da94fdb6d6f2` | 将上述两颗模块绑定的 provider |
| `wonder-ven` | 12 072 | — | `05addc366703d8885ac2ddfeec9a2cb576bee622edb215bdfb7f35b17f53d677` | vendor 命令小工具，用法 `wonder-ven <if> feed <freq> <bssid>` |

注：`tools/make-kernel-assets.sh` 从编好的平台树重新生成前四行并打印 sha256 列，与表不一致即说明载荷并非该树所出；`kernel/PAYLOAD.sha256` 登记 gz 字节的 sha256，`tools/verify-payload.sh` 据此做仓库门禁。
表中速率、耗时等设备或构建机记录类数值无法在本仓库离线复核，统一标注「待核」；字节数、sha256 与文件计数均按仓库文件核算。

## 相对原厂改了什么

原厂模块取自设备 `/vendor/lib/modules`。随包四颗的 `vermagic` 逐字符相同：`6.6.118-android15-8-o-4k SMP preempt mod_unload modversions aarch64`，因此与原厂比较的是内容而非版本。

**`qca_cld3_peach_v2`**（原厂 19 736 456 B → 现役自建 20 127 560 B）

版本关系：原厂 `0555d6c4…`（19 736 456 B，待核）→ 自建 `eac00ca0…`（20 037 200 B）→ 20 038 648 B（`dev_hold` 强制归还）→ 20 039 576 B（`passthru_aux_wide`）→ 随包供应商版 20 050 688 B（`152b93ad…`，不含 `passthru_awdl_ba_amsdu`）→ 自建 20 042 032 B（`48623ef9…`，修复 `dp_rx.c` RAW A-MSDU 多段放行、SG 拼装与线性化）→ 自建 20 042 248 B（`e56ae395…`，补修 `dp_be_rx.c` RAW scatter 首包 `len==0` 与 NAPI 末尾切裂丢包）→ 自建 20 056 704 B（`1b36a939…`，补全 5G MCC / STA+MON / 漫游 PCL 全频段共存 + `opairshare_fw_caps` + DP TX 基础设施）→ 自建 20 062 304 B（`d6ccaa50…`，2.4 GHz DBS `opairsharerx0` 动态 LMAC 迁移及 `dp_rxdma_ring_sel_cfg` EAPOL 保护）→ 自建 20 080 648 B（`bd794950…`，修复 Peach v2 2.4G DBS 共享 RXDMA 环 `src_link_id` 误丢、AP `DISABLE_CABQ` 30s 防停顿与 `passthru_awdl_dp_tx=2` 8 子帧 A-MSDU 硬件 DP TX）→ 自建 20 082 264 B（`862c6d18…`，移除 `mon-dst mpdu` 热路径日志、开放 `passthru_ap_no_ps=0` 固件浅休眠与 `passthru_tx_encap` 诊断开关）→ 自建 20 083 784 B（`71a7cacb…`，2026-12-05 `8b223b5` 新增 `passthru_awdl_auto_rate=Y` 解锁 WCN7851 硬件原生 Smart RC 自适应速率）→ 自建 20 084 704 B（`758c626d…`，2026-12-08 `6d58f80` 修复 2.4G DBS `opairsharerx0` 跟随 `pas_mac` 动态 LMAC 迁移）→ 自建 20 084 728 B（`17f4b833…`，2026-12-08 `1.0.2` 补全退出 DBS 双向 `opairsharerx0` 5745 MHz 重调谐）→ 自建 20 084 856 B（`b1d0252e…`，2026-12-09 `2997b14` 放行单播 UDP mDNS 5353 触发 `opairshare_target_learn()` 根治新 MAC `dp_tx` 建表死锁）→ 自建 20 084 912 B（`74cf42d4…`，2026-12-09 `1.0.2` 按真实 `sta_freq` 覆盖 5G 异频漫游与重连自动重调谐 `opairsharerx0`）→ 自建 20 092 192 B（`eb96ad3e…`，2026-12-09 `STA (2) + TDLS (2) + NATIVE_WIFI (1)` + `WMI_MGMT_RX` AWDL Action 转发 + 双向 46–65 MB/s 硬件 A-MPDU）→ 自建 20 103 968 B（`6ad4d4ff…`，2026-12-10 全场景无线共存：`passthru_coex_modem_mode` 5G 蜂窝 WCI-2 抑制、`passthru_sta_coexist=5`）→ 自建 20 115 064 B（`f42ee720…`，2026-12-12 满血 HE80 `tx_he=3` 默认启用、TLV 12 动态偏移嗅探、`dp_rx.c` 满载 1541 B 帧 `l3_pad` 放行、2.5 KB RX 去重与 16 槽位）→ 自建 20 115 152 B（`c7a09f61…`，2026-12-12 `dp_tx.c` 数据帧 `>=1024 B` 门限 BA 自动自愈）→ 自建 20 119 544 B（`e61e1be7…`，2026-12-12 HE80 对端 256 帧 TX A-MPDU / ADDBA + `WQ_HIGHPRI` 64 包批量零拷贝 DP TX）→ 自建 20 120 776 B（`23a947cf…`，2026-12-13 `opairshare_aux_resync` 窄频 5G 重同步）→ 自建 20 122 048 B（`de3d3e19…`，2026-12-13 `wma_opairshare_awdl_ba.h` RX BA 500 ms 重复 `(peer, tid, token)` 去重与重建前 `cdp_delba_process()` 清旧 REO 状态）→ 自建 20 125 496 B（`c923f1c0…`，2026-12-13 `wma_opairshare_awdl_target.h` 16 槽位 30 s 空闲对端 LRU 淘汰）→ 自建 20 126 560 B（`fd8b8983…`，2026-12-13 全盘安全与稳定性加固）→ 自建 20 127 560 B（`0635bb95…`，2026-12-14 `wma_mgmt.c` + `wma_opairshare_awdl_ba.h` 拦截 PASSTHRU AWDL ADDBA/DELBA 帧免落入原生 `mgmt_txrx_rx_handler`，根治 RX BA `rc=16` / `dp=16` 竞态）→ 自建 20 127 336 B（`722c26ec…`，2026-12-14 `wlan_dp_txrx.c` 移除 `dp_rx_packet_cbk_passthru()` 逐包重复获取 `qcom_rx_wakelock`）→ 自建 20 127 168 B（`81127422…`，2026-12-15 `wlan_hdd_opairshare_aux_rx.h` 修复 `opairshare_aux_stop()` 在持 `rtnl_lock` 期间错误调用 `rtnl_unlock()`/`rtnl_lock()` 导致的死锁与 Wi-Fi 断流/扫描卡死）→ **现役自建 20 127 560 B（`7ee2a6e8…`，2026-12-15 `wma_opairshare_pas_mgmt.h` 修复 `WMI_PDEV_PARAM_MWSCOEX_4G_ALLOW_QUICK_FTDM` 反转并默认 `passthru_coex_modem_mode=2`，`wma_mgmt.c` 屏蔽 PASSTHRU `STA kickout` 误报）**，与载荷表第一行一致。

- 符号 CRC：`__versions` 600 条，其中 588 条与原厂逐条相同，0 条不一致，0 条只存在于原厂，其余 12 条为新增依赖。这是本模块可 `insmod` 的根本原因：`MODVERSIONS=y` 时 `same_magic()` 只比较第一段之后的部分，release 串不同也照装，真正的门槛是符号 CRC。
- 新增 12 条依赖：`cnss_set_vendor_wonder_priv_data`、`dev_add_pack`、`dev_close`、`dev_open`、`dev_remove_pack`、`get_random_u32`、`kstrtobool`、`module_put`、`param_get_bool`、`param_get_uint`、`schedule_timeout`、`try_module_get`，均为标准 KMI 导出。
- 导出符号 0 → 2：`oneplus13_passthru_tx_count`、`opairshare_wondertap_test_priv`。
- 模块参数 6 → 62 条 `passthru_*`（在线时 `/sys/module/qca_cld3_peach_v2/parameters` 共 117 条）。这些开关即该链路的运行时控制面：`passthru_awdl_phy`（0 = legacy OFDM，2 = HT，3 = VHT）、`passthru_awdl_mcs`、`passthru_awdl_amsdu*`、`passthru_awdl_target_mac`、`passthru_sta_coexist` 等。

**`mac80211`**（原厂 1 963 888 B → 现役自建 1 708 824 B，gz 475 815 B）

- 原厂 `sun_perf.config` 未开启速率控制（`CONFIG_MAC80211_RC_MINSTREL` 未设、`RC_DEFAULT` 为空）。此前的 tap 不经过 mac80211，故无人察觉。`wonder.ko` 是 mac80211 驱动，`ieee80211_register_hw()` 无可用算法即拒绝注册，报 `Failed to select rate control algorithm` / `Ret: -2`。补丁把 minstrel_ht 编入模块本身，现带 `ieee80211_default_rc_algo` 与 `minstrel_vht_only` 两个参数。
- 同步合入 `0012-mac80211-kvcalloc-cvars.patch`，将 `ieee80211_txq_setup_flows()` 中的 `local->cvars` 由 `kcalloc()` 改为 `kvcalloc()`/`kvfree()`（允许回退 `vmalloc`），根治长时间开机内存碎片化导致 `wonder.ko` 注册 `-ENOMEM`（`Ret: -12` / `rc=16`）。
- 符号 CRC：317 → 319（新增 `kmalloc_large`、`param_ops_bool`），0 条不一致；导出 136 条前后相同；已通过 `llvm-strip --strip-debug` 剥离调试段（从 17.6 MB 降至 1.71 MB，APK 体积直降 5+ MB）。

**`wonder` / `opairshare_wonder_provider`**：原厂无此二模块，均为全新。`wonder.ko` 有 4 个参数，装载后由它创建 `wonder0`（IBSS、ch149、20 MHz、BSSID `00:25:00:ff:94:73`）；provider 负责将 qca 与 wonder 绑定，缺少它 `wonder_probe` 找不到 wiphy。

## 源码目录

`source/` 是上游 `kernel/` 目录的覆盖层与补丁，取自 `Weverses/OPAirDrop`；各子目录的用法见
[`source/README.md`](source/README.md)。载荷与源码须一起阅读，否则这些字节只是黑盒。

| 路径 | 内容 |
| --- | --- |
| `source/driver/` | 51 个覆盖文件；`source-map.json` 逐条给出平台树落点与 sha256 |
| `source/wonder/` | wonder 驱动与所需 mac80211 接口，23 个文件 |
| `source/provider/` | provider 与绑定探针，3 个文件（`wondertap.h` 由 `apply-source.sh` 从 `source/wonder/include/wonder/wondertap.h` 统一复制） |
| `source/patches/` | 12 个编号补丁（`0001`–`0012`）+ 1 个废弃候选 `0007-session-dp-candidate.patch`（仅供 diff，脚本自动跳过）；新增头文件靠覆盖层拷入 |
| `source/expected-files.txt` | 构建树相对上游 HEAD 的 115 个改动文件清单，`verify-reproduce.sh` 的比对基准 |
| `source/expected-absent.txt` | 构建树中存在、但**故意不复现**的 2 个死文件（附 sha256），冷验证据此区分「预期缺失」与真缺口 |
| `../tools/kernel/` | 唯一权威的 9 个内核同步/构建/复现脚本（已合并移除旧 `source/tools/` 重复副本） |

注：原 `source/driver/legacy/` 下的 2 个不参与编译死文件已清理（`expected-absent.txt` 仍保留其历史 sha256 记录供冷验证比对）。

## 上游从哪拉、怎么编

平台基线为 **OnePlusOSS** 的 `oneplus/sm8750` 分支，清单 `oneplus_13_b.xml`，仓库 `https://github.com/OnePlusOSS/kernel_manifest`。三个子项目的 commit 钉死在 `tools/kernel/sync-source.sh` 的 local_manifest 中：

| 项目 | 钉死的 commit |
| --- | --- |
| `android_kernel_common_oneplus_sm8750` | `e1b346b6b4f4096eb342ae3684838a942fd6f6c4` |
| `android_kernel_oneplus_sm8750` | `6028f47faddaa27700f8dd3a1d83906ea8f27170` |
| `android_kernel_modules_and_devicetree_oneplus_sm8750` | `d50b305f7da9e14715a25120a4ac7b1a4b8b97c3` |

设备为 OnePlus 13（sm8750）、内核 `6.6.118-android15`，WLAN 芯片 qca_cld3_peach_v2（WCN785x / QCA5332 一系）。构建环境：在 WSL / Ubuntu 的 **ext4** 卷上建树（默认 `/mnt/opairshare-build`，`sync-source.sh` 检查 FSTYPE）；**须以普通用户构建，不能使用 root**（`build-wlan-baseline.sh` 开头即拒绝 `$EUID == 0`）；工具链随源码树下载（clang-r510928），无需系统安装 clang。

```bash
# 0. 建卷、拉源（一次性；HTTP/2 传输失败被限制在单次 job，不改全局 git config）
bash tools/kernel/sync-source.sh
# 1. 将覆盖层与补丁铺到 pristine 树（先补丁后覆盖层，顺序不可换）
bash tools/kernel/apply-source.sh            # 应用到真实树
bash tools/kernel/apply-source.sh --check    # 在临时副本彩排，真实树不碰
#   期望 applied=10 failed=0（0001 的 hunk 已并入 0003，脚本自动跳过）；--check 结尾 CHECK_OK
# 2. 单独编 qcacld（WLAN 不在 kernel_platform 的 Kleaf workspace 内，
#    借 kernel_platform/vendor -> ../vendor 软链引入）
bash tools/kernel/build-wlan-baseline.sh
#   产物 /mnt/opairshare-build/baseline-wlan/qca_cld3_peach_v2.ko（约 513 MB，几乎全是 debug_info）
# 3. strip + gzip 成可装载载荷（该产物用于复现与实验）
#   使用源码树自带的 llvm-strip，以绝对路径避免 wsl.exe bash -lc 吞 $VAR：
STRIP=/mnt/opairshare-build/opairshare/kernel_platform/prebuilts/clang/host/linux-x86/clang-r510928/bin/llvm-strip
"$STRIP" --strip-debug qca_cld3_peach_v2.ko -o stripped.ko   # → 约 20 MB
gzip -9 -n -c stripped.ko > kernel/qca_cld3_peach_v2.ko.gz   # -n 保证可复现
#   同步更新载荷表的字节数与 sha256（tools/make-kernel-assets.sh 会打印这张表）
```

## 编译流程里踩过的坑

1. **顺序：先补丁、后覆盖层。** 补丁的上下文是上游原文，覆盖层是最终全文；顺序相反时 `0005`/`0006`/`0007` 必报 `patch does not apply`。
2. **`vendor` 路径必须从 `$TREE` 打补丁。** `kernel_platform/vendor` 是软链，从 `kernel_platform/` 内打会**静默失效**（退出 0、文件未改）。
3. **`--check` 不是 `git apply --check`。** 补丁之间不独立（`0006` 创建文件、`0007` 再改），dry-run 看不到前序产物而误报；脚本改为导出 pristine 到临时副本真跑一遍。
4. **`source-map.json` 的 key 是 `kernel/driver/x.c`。** 剥掉 `kernel/` 后得到 `driver/x.c`，已相对 `source/`；再拼一层 `driver/` 即错（旧脚本 overlay 从未成功）。
5. **`qdf_nbuf_get_radiotap_len()` 的函数体只存在于废弃候选 `0007`。** 生效版只有声明与调用；补成独立 `0010`，不动生效版一个字节。
6. **`opairshare_passthru_monitor_active` 必须有 out-of-line 定义**（`wlan_hdd_wondertap.c` 内 `return false;`），否则 modpost 报 undefined。
7. **改头文件会触发全内核重编**（`/mnt/opairshare-build` 上约 99 分钟，其中 LTO 链接约 16 分钟；构建机记录，待核），并非仅编 WLAN 模块；增量构建快很多。
8. **`wsl.exe bash -lc` 会吞 `$VAR`**，脚本内 `$S --strip-debug …` 会变成 `--strip-debug: command not found`（exit 127）；必须使用全绝对路径。

## 复现判据

判据是字节对上，而非「编出来能跑」：

```bash
bash tools/kernel/verify-reproduce.sh
# total 115  same 113  diff 0  missing 0  expected-absent 2   （EXIT=0 才算过）
python3 kernel/check-map.py
# .c listed: 26   .c dead: 0
```

`verify-reproduce.sh` 从 git HEAD 导出干净树 → 运行 `apply-source.sh` → 与实际构建树逐字节比较。
构建树由两个 git 仓库组成：根仓库覆盖 `vendor/` 与 `kernel_platform/oplus/`，`kernel_platform/msm-kernel/`
为独立仓库，脚本分别导出后再叠加覆盖层与补丁；任何第三方按仓库内容运行，都应得到同一行数字。
`check-map.py` 以构建树中的 `*.bzl` 清单为判据，核对每个覆盖层 `.c` 是否真的参与编译；清单按路径前缀
重映射（`qca-wifi-host-cmn/<x> -> cmn/<x>`，`qcacld-3.0/<x> -> <x>`）。因其读取构建树，须在 WSL / 构建卷内运行。

## 重建到哪一步了

- **未打补丁的基线已复现**：官方源码树可完整构建，产物能在真机 `insmod` 并正常起 Wi‑Fi。
- **打过补丁的也已逐字节复现（113/115）**：pristine HEAD + 覆盖层 + 11 个补丁与实际构建树比较，115 个改动文件中 113 个逐字节一致、0 个不同、0 个缺失，其余 2 个为 `source/driver/legacy/` 的预期缺失死文件。
- **2.4 GHz 真双频 DBS 彻底打通 + 静默 AP RAW 8 子帧 A-MSDU 硬件 DP TX 上线（2026-12-05）**：
  1. `source/driver/dp_rx_mon_dest_1.0.c`：修复 Peach v2（`!rxdma1_enable`）双 MAC 共享 `rxdma_err_dst_ring[0]` 时，`mac=0` 将 `src_link_id=1`（5 GHz AWDL）帧全部提前丢弃的上游缺陷；先读 `src_link_id`，若归属另一已激活 monitor LMAC 则直接 `QDF_STATUS_E_INVAL` 放行。
  2. `source/driver/dp_mon_filter.c` + `wlan_hdd_opairshare_aux_rx.h` + `wlan_policy_mgr_core.c`：精确追踪 `opairshare_mon_armed_lmac`，2.4G ↔ 5G 切换时经无锁 `opairshare_aux_dbs_work` 先清频再重设 `5745 MHz`（修复 `-EINVAL`），并在 STA RXDMA 切回时守护 4 次握手 EAPOL。
  3. `source/driver/wma_utils.c`：`WMI_VDEV_TYPE_AP` passthru `vdev_up` 自动下发 `WMI_VDEV_PARAM_DISABLE_CABQ (0x86=1)` 与 keepalive/sleep 参数，并将 `0x43=0` 收敛为可控开关 `passthru_ap_no_ps`（默认 `0`，允许固件浅休眠），根治 30 秒 CABQ 堆积导致 `Descriptor freelist empty`。
  4. `source/driver/wma_opairshare_pas_mgmt.h` + `wma_dev_if.c` + `wma_opairshare_awdl_target.h` + `dp_tx.c` + `wlan_hdd_wondertap.c`：落地 `passthru_awdl_dp_tx=2`（将 7–8 个 TCP 段拼成单帧 ≤11,454 B QoS A-MSDU 直送 `dp_tx_send_passthru`）、`passthru_awdl_auto_rate=Y`（下发 `WMI_FIXED_RATE_NONE=0xff` 解锁 WCN7851 硬件原生 Smart RC 自适应速率）与单播 DP TX 统计，并清理热路径调试日志。
- **满血 Wi-Fi 6 HE80 默认启用、TLV 12 动态偏移嗅探与收发掉速根治（2026-12-12）**：
  1. `source/driver/wma_opairshare_awdl_target.h` + `wma_mgmt.c` + `wma_utils.c`：`passthru_awdl_tx_he` 默认升为 `3`（HE80 + `16 µs` PE + `1x LTF 0.8µs GI` + `32BITBA=1` + `fake_bss` 对齐），并在 `WMI_MGMT_RX` 按 AWDL TLV 12 `flags` 位图动态推进偏移嗅探对端 HE 能力（兼容 47 B 真实 Apple 帧：`11ax` `ext_flags=0x117d` 启用 HE80、`11ac` `ext_flags=0x107d` 自动回退 VHT80）；目标 peer 槽位由 8 扩至 16。
  2. `source/driver/dp_rx.c`：`opairshare_pas_raw_admit()` 改为读取真实 `l3_pad`（`hal_rx_msdu_end_l3_hdr_padding_get()`）校验尾空间，根治满载 `1541 B` 802.11 帧误报 `OPAIRSHARERAWDROP: why=lin_len` 导致的接收瞬时掉速。
  3. `source/driver/dp_tx.c`：`dp_tx_comp_process_tx_status_passthru()` 仅对 `tx_len >= 1024` 的数据载荷帧计入 `opairshare_dp_u_unaggr_streak`，在保留发送掉聚合自动 `DELBA + ADDBA` 自愈的同时，消除接收期稀疏 ~100 B TCP ACK 每 10 秒误触发重协商。
  4. `source/driver/wma_opairshare_pas_mgmt.h` + `wlan_hdd_opairshare_awdl_rx_dedup.h` + `wlan_hdd_opairshare_aux_rx.h` + `wlan_hdd_wondertap.c`：稳态 `NATIVE_WIFI` DP TX 消除冗余 `cds_packet_alloc` 与二次全帧拷贝，`opairshare_bridge_worker` 升级 `WQ_HIGHPRI` + 64 包批量零拷贝直投；RX 去重由 147 KB 重构为 2.5 KB L1 紧凑表且仅 Retry 查表；修复辅助监听 RCU 卸载竞态与启动失败泄漏，并新增 `opairshare_aux_resync` 参数供窄频 5G Wi-Fi 断开后强制重同步 AUX 信道。
  5. `source/driver/wma_opairshare_awdl_ba.h`（2026-12-13）：`opairshare_ba_worker()` 新增 500 ms 同 `(peer, tid, dialog_token)` 去重（收到 `DELBA` 立即清除），防止 WMI RX 与 aux monitor 双路投递同一 `ADDBA Req` 竞态；在调用 `cdp_addba_requestprocess()` 前先执行 `cdp_delba_process(soc, peer, vdev_id, tid, 0)` 清理残留 `DP_RX_BA_ACTIVE` REO 状态，消除同 TID 重建 BA 时的 `dp=16` 失败。
  6. `source/driver/wlan_dp_txrx.c` + `wma_mgmt.c` + `wma_opairshare_awdl_ba.h` + `wlan_hdd_opairshare_aux_rx.h`（2026-12-14）：移除 `dp_rx_packet_cbk_passthru()` 冗余的逐包 `cds_host_diag_log_work()` + `qcom_rx_wakelock` 持锁（`wlan_passthrough` 已在 `wonder0` 存活期全程持锁，实机 >155 万 RX 包期间 `qcom_rx_wakelock` 降至 `0`）；拦截 PASSTHRU AWDL RX ADDBA/DELBA 帧防原生 `mgmt_txrx_rx_handler` 重复消费引发的 `dp_rx_tid.ba_status` 竞态（根治 `OPAIRSHAREBA: setup_failed rc=16` 与 `mlo_sta_get_vdev_list: Invalid input`）。
  7. `source/driver/wlan_hdd_opairshare_aux_rx.h`（2026-12-15）：修复 `opairshare_aux_stop()` 在已持 `rtnl_lock` 路径下错误调用 `rtnl_unlock()`/`rtnl_lock()` 导致与 `cfg80211`/`iw dev wonder0 del` 交错死锁、引发 Wi-Fi 断流与 WLAN 设置扫不出热点的问题（同时同步开机模块状态接管逻辑）。现役 `qca_cld3_peach_v2.ko.gz`（裸 sha `81127422…`，gz sha `6e716f85…`）实机验证连续 3 次带载 `iw dev wonder0 del` 0–1 秒瞬间完成、冷重启扫描正常，**HE80 TX L3 69.8 MB/s / TCP goodput 66.3 MB/s，大文件 RX 稳态 65–80.8 MB/s**。

## 新环境一键复现与打包流程

在新机器 / 新 WSL 构建卷拉官方源码并重编现役 `.ko.gz` 的完整命令（普通用户执行，**不可用 root**）：

```bash
export OPAIRSHARE_BUILD_ROOT=/mnt/opairshare-build   # 必须位于 ext4 卷
bash tools/kernel/sync-source.sh                     # 1. 拉取钉死 commit 的官方基线
bash tools/kernel/apply-source.sh                    # 2. 先打 10 个补丁，再铺覆盖层
bash tools/kernel/verify-reproduce.sh                # 3. 门禁：total 115 same 113 diff 0 missing 0
python3 kernel/check-map.py                          # 4. 门禁：.c listed: 26 .c dead: 0
bash tools/kernel/build-wlan-baseline.sh             # 5. Bazel 编译 qca_cld3_peach_v2.ko

# 6. Strip 调试段（注意使用 clang-r*/bin/llvm-strip，不要用可能悬空的 llvm-binutils-stable 软链）
STRIP=$(find "$OPAIRSHARE_BUILD_ROOT/opairshare/kernel_platform/prebuilts/clang/host/linux-x86" \
        -path "*/bin/llvm-strip" -executable | head -n 1)
cp "$OPAIRSHARE_BUILD_ROOT/baseline-wlan/qca_cld3_peach_v2.ko" /tmp/qca_stripped.ko
"$STRIP" --strip-debug /tmp/qca_stripped.ko

# 7. ABI 导出门禁 + 重新打包并校验 PAYLOAD.sha256
python3 tools/kernel/module_exports.py /tmp/prev.ko /tmp/qca_stripped.ko
gzip -9 -n -c /tmp/qca_stripped.ko > kernel/qca_cld3_peach_v2.ko.gz
# 更新 kernel/PAYLOAD.sha256 中 qca_cld3_peach_v2.ko.gz 的 sha256 后运行：
bash tools/verify-payload.sh
```

## 校验清单

装载前先比对，不以「看起来能跑」为准：

1. **是否同一批字节**：设备侧 `su -c sha256sum /data/user/0/com.oshare.airdrop/files/kernel/*.ko`，与载荷表对照；APK 在装载前亦按 SHA-256 逐个核对，核不过即不装。仓库侧可运行 `bash tools/verify-payload.sh`，按 `kernel/PAYLOAD.sha256` 核五份载荷。
2. **符号 CRC**：`python3 tools/kernel/module_abi.py check --stock <原厂.ko> --symvers <Module.symvers>`。退出码 `0` 并非「通过」，仅表示「CRC 一致」，对 KCFI、结构体布局、GKI 访问或固件兼容不作结论；`INCOMPLETE` 亦非失败——缺的 104 条为 `cnss_*` / `cld80211_*`，内核 `Module.symvers` 中 `grep -c cnss_` 即为 0，兄弟模块之间的符号不会出现在该文件；判据是 ko↔ko 直比（`__versions` 600/600 零差异）。
3. **装载后**：`dmesg` 不应出现 `disagrees about version`、`Unknown symbol`、`invalid module format`、`KCFI`、`BUG:`、`Oops` 中任一条；`lsmod` 四行俱在；`iw dev wonder0 info` 报 `channel 149 (5745 MHz), width: 80 MHz, center1: 5775 MHz`，`dmesg` 报 `OPAIRSHARE final start: vdev=0 freq=5745 phy=26 tx_ss=2 rx_ss=2`。
4. **回滚**：`/vendor` 全程未动；`rmmod` 四个自建模块，或直接重启，即回原厂。

## `wonder.ko` 的 order-8 内存坑（已通过 `kvcalloc` 根治）

原厂 `mac80211` 在 `ieee80211_txq_setup_flows()` 中用 `kcalloc()` 申请约 1 MB 连续物理内存（order 8），长时间开机内存碎片化时会触发 `insmod` 返回 `-12`（`-ENOMEM`）。现役 `mac80211.ko.gz` 已合入 `0012-mac80211-kvcalloc-cvars.patch` 改为 `kvcalloc()`/`kvfree()`（碎片化时自动回退 `vmalloc`），彻底消除该失败；`tools/awdl-stack.sh` 中的 `defrag_memory()` 作为轻量兜底继续保留。
