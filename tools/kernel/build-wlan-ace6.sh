#!/usr/bin/env bash
# Build the patched kiwi-v2 WLAN module for OnePlus Ace 6 (PLQ110).
set -eo pipefail
ROOT=${OPAIRSHARE_BUILD_ROOT:-/mnt/opairshare-build}
[[ $EUID != 0 ]] || { echo 'Build as the normal user.' >&2; exit 1; }
[[ -s $ROOT/logs/checkout-ready-ace6 ]] || { echo 'Ace 6 source checkout is not ready.' >&2; exit 1; }
cd "$ROOT/opairshare/kernel_platform"
JOBS=${OPAIRSHARE_BUILD_JOBS:-8}
export KLEAF_MAKE_JOBS="$JOBS"
mkdir -p "$ROOT/baseline-wlan-ace6"
./tools/bazel --output_user_root="$ROOT/opairshare/bazel-cache" run \
    --jobs="$JOBS" --make_jobs="$JOBS" --local_ram_resources=20480 \
    --//msm-kernel:skip_abi=true --//msm-kernel:skip_abl=true \
    --user_kmi_symbol_lists=//msm-kernel:android/abi_gki_aarch64_qcom \
    --incompatible_sandbox_hermetic_tmp=false --nozstd_dwarf_compression \
    //vendor/qcom/opensource/wlan/qcacld-3.0:sun_perf_kiwi-v2_modules_dist \
    -- --dist_dir="$ROOT/baseline-wlan-ace6"
echo 'WLAN_ACE6_BUILD_COMPLETE; audit imports and provider CRCs before loading.'
