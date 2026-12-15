# 驱动包 `canoe`：一加 15T（PLZ110，SM8850）

驱动包的整体设计见 [`docs/DRIVER-PACKS.md`](../../../docs/DRIVER-PACKS.md)。

## 目标设备

| 项目 | 值 |
| --- | --- |
| 机型 | 一加 15T `PLZ110`（`OP64DDL1`），ColorOS `16.0.10.500(CN01)` |
| SoC | `SM8850` / `canoe` |
| Wi-Fi | WCN7851（`17cb:110e`），原厂 `qca_cld3_peach_v2.ko` `5.2.1.144V`，固件 `WLAN.GNG.2.0-01536` |
| 内核 | `6.12.38-android16-5`；原厂 vendor 模块 vermagic `6.12.38-android16-5-o-g1127b872f565-4k` |
| 模块目录 | `/vendor_dlkm/lib/modules` |

## 载荷

| 文件 | APK 内文件名 | 原始字节 sha256 | 说明 |
| --- | --- | --- | --- |
| `qca_cld3_peach_v2.ko.gz` | `qca_cld3_peach_v2.canoe.ko` | `3aa2b1697471612423b0a1f59de8ce2029bccda22872802fa851249c804bedd2` | qcacld `5.2.1.144V` + `source/0001`，`llvm-strip --strip-debug` |
| `wonder.ko.gz` | `wonder.canoe.ko` | `e1251e2a0026a3cb6618aa18dd5e889dc280ec959e85b9b1dfd382b9feb78333` | 原厂 Google Wonder + `source/0002` |

gz 字节已登记在 `kernel/PAYLOAD.sha256`。

这个包没有 provider，也没有 mac80211：cnss2 已经从 DT 建好 `qcom,cnss-vendor-wlan-wonder`，原厂 mac80211 也自带 `minstrel_ht`。

## 与 SM8750 的差异

**原厂已带 Wonder**（`factory_wonder: replace`）：

- `wonder.ko` 开机即加载（`physical_name=wondertap0`），注册名为 `wonder` 的 wiphy；
- qcacld 原生带 `DRIVER_PASSTHRU_MODE`、`wlan_hdd_wondertap.c` 和 `dp_tx_send_passthru()`。

因此 `awdl-stack.sh` 的步骤是：先卸掉原厂 wonder，再换 qca，最后加载我们的 wonder（`virtual_name=wonder0`）。`stop` 时，在装回原厂 qca 之后再装回原厂 wonder。两者靠 `/sys/module/wonder/parameters/virtual_name` 区分：只有我们的 wonder 有这个参数。

**GNG2.0 固件行为差异**（已在 `source/0001` 里处理）：

- PASSTHRU/STA vdev（`passthru_fwtype=2`）start 时若没有 BSS peer，固件回 `WMI_VDEV_START_RESPONSE_BSS_PEER_NOT_FOUND`(8)。修法：在 `wma_pre_chan_switch_setup()` 里，于 VDEV_START **之前**调用 `opairshare_sta_prestart_bss()`，建立假 AWDL BSS peer（`00:25:00:ff:94:73`，`WMI_PEER_TYPE_BSS`）。`PEER_ASSOC` 仍在 vdev UP 时发送。
- 第 7 个 TDLS peer 会触发固件断言 `cmnos_assert_patched.c:604`，与 ADDBA 无关。新参数 `passthru_awdl_target_max`（默认 4，0644）限制 target 槽位数与 LRU 范围。
- 原地 SSR 后，旧 bridge 未释放，之后的会话会报 `-22`。现在 `opairshare_pas_mgmt_abandon()` 会停放 workqueue、作废 `bridge_id`、复位信道与 rx_filter 状态。

**ColorOS 的 `wifiDriverReload`**：tap 初始化连续失败后，ColorOS 会置 `sys.oplus.wifi.driver.reload=1`，init 随即执行 `/odm/bin/wlan_ko_insmod.sh` 换回原厂 qca。之后的 `ip link up` 会在原厂驱动上"成功"。现在 `link_up` 一旦发现 `our_qca_loaded` 为假，立即中止，`status` 打印 `qca=ours|factory`。

**接收路径加固**（HE80 RAW A-MSDU）：

- `dp_rx_sg_create()`：链在 `chfrag_end` 之前断开时，原代码在 `qdf_assert_always` 告警后，继续解引用 `nbuf->next == NULL`，触发内核 panic。现在改为丢弃并计入 `msdu_continuation_err`。
- `dp_be_rx.c`：散列链在 ring 暂空时，最多等 100 µs 让硬件补齐，然后才收尾。实测 `Invalid packet length` 从每 271 MB 7 次降到 0。

**目标对端槽位**（`wma_opairshare_awdl_target.h`）：

- 上限 `passthru_awdl_target_max` 默认 5。固件在建第 7 个 TDLS 对端时断言，6 个以内实测无问题；5 留一个余量。
- 表满时有两级淘汰：
  - 第一级沿用原规则，淘汰空闲 ≥ 30 s 的槽位；
  - 第一级找不到可淘汰的槽位、而申请者要发 TCP（或定向 ADDBA）时，可以挤掉 3 s 内没有任何 TCP 的槽位，从没发过 TCP、只因单播 mDNS 而登记的槽位优先。
- 新登记或复用的槽位会记下 TCP 时间，刚开始传输的设备 3 s 内不会被下一个 TCP 申请者挤掉。
- 改动原因（2026-12-15 实测）：
  - 附近几台苹果设备的 AWDL 管理帧和我们发出的单播 mDNS，一直在刷新它们槽位的"使用"时间，30 s 规则永远腾不出位置。MacBook 传完后，iPhone Air 拿不到槽位，`full` 计数达到 61922。
  - 没有槽位的对端走慢路径：ACK 晚到约 1 s（iPhone 回显的 TSecr 落后我方 TSval 0.5–1.4 s），接收只有 15–150 KB/s。
  - 没有固件对端条目，对端也无法和我们建立接收方向的 BlockAck，只能单帧发送：抓包中 4676 帧全是 1.5 KB 的单个 MSDU，没有 A-MSDU，几乎没有连续的 A-MPDU。
  - 拿到槽位后，iPhone 立即达到 7–18 MB/s。

**接收 ring 边缘**（`dp_be_rx.c`）：RAW 散列链在 ring 暂空时，最多等 100 µs 让硬件补齐再收尾。实测 `Invalid packet length` 从每 271 MB 7 次降到 0。

`source/0001` 还包含上游 `kernel/source` 至 `origin/main` 的全部改动：kickout 屏蔽、`coex_modem_mode=2` 与 FTDM 极性修正。bridge workqueue 去掉了 `WQ_MEM_RECLAIM`，因为它会冲刷非 reclaim 的 `mhi_offload_wq`，6.12 的 `check_flush_dependency` 会对此告警。

## 源码

- **`source/0001-opairdrop-passthru-sm8850.patch`**：基于 `android_kernel_modules_and_devicetree_oneplus_sm8850` `d447f713`（PLZ110 16.0.8.300）的 `vendor/`。这是三方合并，不是照搬 overlay：
  - base：SM8750 原始树 + `0003`/`0005`/`0006`（只取 wlan 路径）；
  - theirs：base + `0007`/`0008`/`0010`/`0011` + 完整 `source-map.json` overlay；
  - ours：15T 树。

  冲突共 23 个文件、57 处，均手工解决。原厂已有同样的 Google passthru 代码时，保留原厂版本。除以下三个文件外，所有 `opairshare_*` 头文件都与 `kernel/source/driver/` 逐字节一致：`qdf_wondertap.h`（与原厂合并）、`wma_opairshare_awdl_target.h`（槽位上限）、`wma_opairshare_pas_mgmt.h`（bridge 释放与 workqueue）。
- **`source/0002-wonder-opairdrop-sm8850.patch`**：基于原厂 `vendor/oplus/kernel/wifi/wonder`（Google Wonder 1.5.1，与 SM8750 移植的起点相同），带上了 OPAirDrop 的改动：
  - RX 校验与 AF_PACKET unclone；
  - filter flag 收敛与 `virtual_name`；
  - ops rwsem；
  - 不盲目重试 init；
  - 无 DT provider 路径。

  此外，若 DT 里已有 `google,wonder-drv-v1` 节点，`wonder_init()` 不再自建 `wonder` 平台设备，否则两个 master 会争同一个 provider。

## 构建

```bash
repo init -u https://github.com/OnePlusOSS/kernel_manifest -b oneplus/sm8850 -m oneplus_15t.xml --depth=1
# local manifest 去掉 kernel_platform/prebuilts/asuite 与 kernel_platform/tools/tradefederation/prebuilts（上游缺失且用不到）
repo sync -c --no-tags
ln -s ../soc-repo/kleaf-scripts/msm_kernel_extensions.bzl kernel_platform/build/msm_kernel_extensions.bzl
# 两个补丁都在源码树根目录以 -p1 应用（0001 改 vendor/qcom/opensource/wlan，0002 改 vendor/oplus/kernel/wifi/wonder）
patch -p1 < <OPAirDrop>/kernel/packs/canoe/source/0001-opairdrop-passthru-sm8850.patch
patch -p1 < <OPAirDrop>/kernel/packs/canoe/source/0002-wonder-opairdrop-sm8850.patch

cd kernel_platform
./tools/bazel --host_jvm_args=-Xmx6g run --jobs=12 --local_resources=memory=20000 --ignore_missing_projects \
    //vendor/qcom/opensource/wlan/qcacld-3.0:canoe_perf_peach-v2_modules_dist -- --dist_dir=OUT/wlan
./tools/bazel --host_jvm_args=-Xmx6g run --jobs=12 --local_resources=memory=20000 --ignore_missing_projects \
    //vendor/oplus/kernel/wifi:canoe_perf_oplus_wifi_dist -- --dist_dir=OUT/wifi
prebuilts/clang/host/linux-x86/clang-r547379/bin/llvm-strip --strip-debug <ko> -o <out>
gzip -9 -n -c <out> > kernel/packs/canoe/<name>.ko.gz
```

在 20 核机器上，冷编译（GKI + vendor 内核 + 模块）约 15 分钟，只重编模块快得多。

## ABI 核对（对比从手机拉下的原厂模块）

| 项目 | 结果 |
| --- | --- |
| vermagic | `6.12.38-android16-5-o-g150cab866c66-4k SMP preempt mod_unload modversions aarch64`，与原厂只差 scmversion 哈希，`MODVERSIONS` 不看这一段 |
| qca `__versions` | 与原厂共有的 602 个符号 CRC 全部一致。新增 13 个 GKI 导入：11 个与原厂其他模块导入的 CRC 一致，`cancel_work`、`param_get_bool` 与 `common/gki/aarch64/abi.stg` 冻结的 KMI CRC 一致 |
| wonder `__versions` | 共有 73 个全部一致；新增 24 个导入都能在原厂模块里找到相同 CRC |
| 参数 | `awdl-stack.sh` 引用的、SM8750 载荷里存在的参数名，这里全部都有 |

上述核对通过，不能证明结构体布局、KCFI 和固件行为都没问题，以实机为准。

## 实机记录（PLZ110 16.0.10.500 ↔ iPhone HE80，2026-12-14）

- **驱动拉起**：`wonder0` 为 IBSS，ch149，80 MHz，center1 5775。STA（Wi-Fi 7 MLO，5180 MHz）可以共存。`stop` 后原厂 qca 与 wonder 恢复，Wi-Fi 重连。
- **发送**（15T → iPhone）：20–25 MB/s，硬件 A-MPDU 最高 256。
- **接收**（iPhone → 15T，2026-12-14）：
  - 最初 0.1–0.4 MB/s：`awdld` 的 RX 槽 4096 B 截断了 4 子帧 A-MSDU，已在本 PR 之前的修复里解决；
  - 现在平均约 7 MB/s，峰值 15 MB/s，`Invalid packet length` 为 0。

  这次的瓶颈在对端：iPhone 同时连着 36 信道的 5 GHz AP，16 个时隙里只有 7 个在 149 上（`pm=149×7,0×8,6×1`）。上游 SM8750 测试时，对端 16 个时隙里有 15 个在 149 上，接收约 100 MB/s。
- **稳定性**：
  - 加固前，`dp_rx_sg_create+0x2bc` 的 NULL 解引用导致整机重启，已修；
  - 第 7 个对端触发的固件断言已由槽位上限规避；
  - 这次收发 271 MB 加上一次完整传输，无 `BUG`、`Oops` 或 KCFI 报错。

## 实机记录（2026-12-15，驱动 `3aa2b169`）

对端设备都连在 36 信道的家用 AP 上，16 个时隙里只有 7 个（有时 5 个）在 149 上。15T 在大文件传输期间会断开自己的 5G Wi-Fi。

| 方向 | 结果 |
| --- | --- |
| MacBook → 15T | 271 MB / 10.4 s，平均 26.0 MB/s（`awdld` 零窗口 ACK 驻留，见对应 PR；之前约 7 MB/s） |
| iPhone Air → 15T，目标槽位被占满时 | 15–150 KB/s（旧的 4 槽 + 30 s 淘汰规则） |
| iPhone Air → 15T，现行规则 | 284 MB / 62 s，平均 4.6 MB/s，拿到槽位后 4–13 MB/s。开头约 16 s 在等槽位，当时淘汰规则里还有一个已修复的 bug |
| 15T → iPhone | 20–25 MB/s，硬件 A-MPDU（`FWADDBA buf=256 he=1`） |

接收速度的上限主要受对端时间表限制（7/16）。把家用 AP 的 5G 设在 149 信道，对端就能一直留在 149 上。

