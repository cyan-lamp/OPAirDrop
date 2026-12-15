# 驱动包（driver packs）：一个 APK 适配多种机型

## 为什么要有驱动包

以前 APK 只带一套 SM8750 模块，"这台手机能不能用、该装哪几颗"写死在三处：

- `tools/awdl-stack.sh`：预检只认 `sun`，模块文件名固定；
- `BootModuleManager`：开启开机自动加载前，按 `SM8750` + `6.6.x-android15` 校验；
- 开机模块的 `service.sh`：守卫逻辑与上一条相同。

可是同一颗 WCN7851 也出现在别的 SoC 上，例如一加 15T：SM8850、`6.12-android16` GKI、`WLAN.GNG.2.0` 固件。这些机型需要：

- **按自己的 vendor 源码编出的模块。** vermagic、KMI 和导入符号的 CRC 都不同，SM8750 的 `.ko` 根本 `insmod` 不进去。
- **不同的加载步骤。** 例如 SM8850 原厂已经自带 Google Wonder 栈：开机时 `wonder.ko` 已经加载，cnss2 从 DT 建好了 provider，mac80211 自带 minstrel。所以这类机型只换 qca 和 wonder 两颗，还要先卸掉原厂 wonder，退出时再装回。

驱动包把"一种平台 + 一套模块 + 加载方式"做成一个目录，要达到三个目标：

1. 一个 APK 同时带多套模块，每台手机只解压、只加载自己那套；
2. 加机型只需加一个目录，不改 Java 和脚本；
3. 挑包规则只有一份。App、脚本、开机模块三处读的是同一份 `pack.json` 生成的描述。

## 目录布局

```
kernel/packs/<id>/
├── pack.json              # 描述：匹配规则、模块、加载方式
├── qca_cld3_peach_v2.ko.gz
├── wonder.ko.gz
├── source/                # 可复现构建用的补丁（相对该机型官方源码）
└── README.md              # 目标设备、构建命令、ABI 核对结果、实机记录
```

现有两个包：

| id | 平台 | 内核 | 模块 | 说明 |
| --- | --- | --- | --- | --- |
| `sun` | SM8750 / `sun` | `6.6.*-android15*` | provider、qca、mac80211、wonder | 模块仍放在 `kernel/` 根目录（`payload_dir: "../.."`），APK 里的文件名不变，已装用户覆盖升级不受影响 |
| `canoe` | SM8850 / `canoe` | `6.12.*-android16*` | qca、wonder | 一加 15T（PLZ110）。原厂 wonder 会被替换，见 [`kernel/packs/canoe/README.md`](../kernel/packs/canoe/README.md) |

## `pack.json`

```json
{
  "schema": 1,
  "id": "canoe",
  "title": "Snapdragon 8 Elite Gen 5 (SM8850 / canoe) + WCN7851",
  "match": {
    "board": ["canoe"],
    "soc_model": ["SM8850"],
    "kernel": "6.12.*-android16*",
    "wifi_pci": "17cb:110e"
  },
  "devices": { "verified": ["PLZ110"] },
  "payload_dir": ".",
  "staged_names": "suffixed",
  "modules": { "qca": "qca_cld3_peach_v2.ko.gz", "wonder": "wonder.ko.gz" },
  "factory_wonder": "replace",
  "qca_params": ""
}
```

| 字段 | 含义 |
| --- | --- |
| `id` | `[a-z0-9][a-z0-9_-]*`，全局唯一。多个包同时命中时按 id 排序取第一个 |
| `match.board` | 与 `ro.board.platform` 比较（也接受 `ro.vendor.qti.soc_name`）；与下一项命中其一即可 |
| `match.soc_model` | `ro.soc.model` 以它开头即算命中（不区分大小写） |
| `match.kernel` | `uname -r` 的 shell glob（只支持 `*` 与 `?`）。平台命中但内核不符时不加载，这样 OTA 换了 GKI 也不会去 `insmod` 不兼容的模块 |
| `match.wifi_pci` | 说明性字段。目前所有包都是 WCN7851，芯片校验仍由预检统一完成 |
| `modules` | 按角色列出模块：`qca`、`wonder` 必填，`provider`、`mac80211` 选填，缺省表示用原厂的或不需要 |
| `payload_dir` | 模块所在目录，相对 `pack.json`，默认 `.` |
| `staged_names` | `suffixed`（默认）时，模块在 APK 里叫 `<模块>.<id>.ko`，几个包可以并存；`plain` 时保留原名，只给 `sun` 用于兼容 |
| `factory_wonder` | `none`：原厂没有 wonder；`replace`：加载前先 `rmmod` 原厂 wonder，`stop` 和恢复原厂时再装回 |
| `qca_params` | 追加到 qca `insmod` 的参数（空格分隔），用于该平台固件需要的不同默认值 |

`insmod` 按 `.modinfo` 里的模块名加载，与文件名无关。所以 `wonder.canoe.ko` 加载后仍然是 `wonder`，脚本里的 `/sys/module/...` 路径不用改。

## 运行时流程

1. **构建时**，由 `android/app/build.gradle` 的 `stageKernelAssets` 完成：
   1. 读每个 `kernel/packs/*/pack.json`，校验字段；
   2. 把模块解压为 APK 里的文件名；
   3. 为每个包生成 `assets/kernel/pack-<id>.env`（给脚本）和一行 `assets/kernel/packs.tsv`（给 App），再统一写进 `SHA256SUMS`。

   文件名冲突、缺模块、id 重复、字段里有引号或换行时，构建直接失败。
2. **App 侧**，由 `KernelPayload.forDevice()` 读 `packs.tsv`，按上面的规则挑出本机的包，不需要 root：
   - `DriverSetup.unpack()` 只解压这个包的 `.ko`，别的包的模块不落盘，以前留下的也会清掉；
   - "有新驱动"的指纹按本包的 qca + wonder 计算；
   - 开机自动加载前的校验、以及开机模块 `service.sh` 的守卫，都由全部包生成。没有命中任何包时，模块自行禁用。
3. **脚本侧**，`awdl-stack.sh` 遍历 `$BASE/pack-*.env`，用同一规则挑包，然后设置 `KO_QCA`、`KO_WONDER`、`KO_PROVIDER`、`KO_MAC`：
   - `PACK=<id>` 可以强制指定；
   - 目录里一个 env 都没有（手动 push 模块调试）时，按旧的 SM8750 文件名处理；
   - 有 env 但没有一个命中时，预检失败，并列出平台、SoC、内核和现有包，例如 `PREFLIGHT_FAILED rc=22 no driver pack for this phone: ...`。

## 加一个新机型

前提：Wi-Fi 是 **WCN7851**（PCI `17cb:110e`，原厂驱动 `qca_cld3_peach_v2.ko`）。

1. 拉该机型的官方内核与模块源码（一加/OPPO/真我在 OnePlusOSS 的 `kernel_manifest` 下），确认原厂 qcacld 版本与手机上 `/vendor_dlkm`（或 `/vendor/lib/modules`）里的模块一致。
2. 把 `kernel/source/` 的改动三方合并进去。base 是 SM8750 原始树，theirs 是 SM8750 + overlay，ours 是新机型的树。原厂已有同样的 Google passthru 代码时，保留原厂版本。合并时要留意：
   - 固件差异，例如 GNG2.0 要求 vdev start 前已有 BSS peer、第 7 个 TDLS peer 会触发固件断言；
   - 原厂是否已带 wonder、provider、minstrel。
3. 编出 `qca_cld3_peach_v2.ko` 和 `wonder.ko`，然后做 ABI 核对：用 `tools/kernel/module_abi.py` 对比手机上原厂模块的 `__versions`。共有符号的 CRC 必须全部一致；新增的导入，要在原厂其他模块或 `abi.stg` 里找到相同的 CRC。
4. 处理并登记模块：
   1. `llvm-strip --strip-debug`；
   2. `gzip -9 -n`，放进 `kernel/packs/<id>/`；
   3. 把 gz 的 sha256 登记进 `kernel/PAYLOAD.sha256`。`tools/verify-payload.sh` 会拒绝未登记的包模块。
5. 写 `pack.json` 和 `README.md`。README 要包含：设备与固件、源码基线、构建命令、ABI 核对结果、实机记录。
6. 实机验证以下各项：
   - 安装驱动；
   - 与 iPhone 互相发现；
   - 双向收发；
   - `stop` 后原厂 Wi-Fi 恢复；
   - 重启后开机自动加载。

## 包放在哪里：主仓库、独立仓库，还是运行时下载

这些 `.ko` 会以 root 身份进入内核。谁能替换它们，谁就拥有内核级的任意代码执行能力，所以分发方式优先考虑可审计：

- **默认：放在主仓库。** 每个包随 PR 审阅：
  - 字节登记在 `PAYLOAD.sha256`，有 CI 门禁；
  - 源码补丁和构建命令都在包目录里，可以复现；
  - APK 签名覆盖全部载荷。

  每个包约增加 6 MB（qca 占绝大部分），几个包以内不成问题。
- **社区或私有包：独立仓库，构建时合入。** 布局与 `kernel/packs` 相同，构建时用 `./gradlew -PextraDriverPacks=/path/to/packs[:/another]` 合进 APK。这样出的是自己签名的 APK，由构建者负责。包成熟后，以 PR 合入主仓库。
- **运行时按需下载（暂不做）。** 等包多到明显影响 APK 体积时再做：APK 只登记每个包的 sha256 和下载地址，下载后校验 hash，与 APK 里的登记不一致就拒绝加载。这样信任链仍然落在 APK 签名上，不需要额外的签名基础设施。

## 限制

- 驱动包解决的是"同一颗 WCN7851、不同 SoC 或内核"的问题。WCN7850（`kiwi_v2`，`17cb:1107`）等其他芯片，要先把 passthru/AWDL 改动移植到对应驱动，这不是加一个包能解决的。
- 匹配粒度是平台加内核 glob。如果以后同平台、同内核号的两个厂商分支模块 CRC 不同，需要在 `match` 里再加 `ro.product.device` 之类的字段（目前未实现）。
