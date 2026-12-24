#!/usr/bin/env bash
# Baseline build for OnePlus Ace 6 (PLQ110, sun + kiwi_v2).
set -eo pipefail
ROOT=${OPAIRSHARE_BUILD_ROOT:-/mnt/opairshare-build}
[[ $EUID != 0 ]] || { echo 'Build as the normal user.' >&2; exit 1; }
[[ $(findmnt -n -o FSTYPE --mountpoint "$ROOT") == ext4 ]] || { echo 'Build image is not mounted.' >&2; exit 1; }
[[ -s $ROOT/logs/source-lock-ace6.xml ]] || { echo 'Ace 6 source sync has not completed.' >&2; exit 1; }
[[ -s $ROOT/logs/checkout-ready-ace6 ]] || { echo 'Actual checkout has not passed integrity checks.' >&2; exit 1; }
cd "$ROOT/opairshare"
TOOLS=${OPAIRSHARE_TOOLS_DIR:-$(CDPATH= cd -- "$(dirname "$0")" && pwd)}
mkdir -p "$TOOLS/bin"
if [[ ! -e $TOOLS/bin/python ]]; then
    ln -s "$ROOT/opairshare/kernel_platform/prebuilts/build-tools/path/linux-x86/python3" "$TOOLS/bin/python"
fi
export PATH="$TOOLS/bin:$PATH"
if [[ ! -e kernel_platform/.bazelrc ]]; then
    printf '%s\n' '# OPAirShare task: keep the build JVM within this host RAM budget.' \
        'startup --host_jvm_args=-Xmx3g' > kernel_platform/.bazelrc
fi
[[ $(git rev-parse HEAD) == b8d60e4ca773ae7ffcfa62fe9611f2454561b556 ]] || { echo 'Unexpected modules baseline.' >&2; exit 1; }
[[ $(git -C kernel_platform/common rev-parse HEAD) == 65b954a773b183a9999b06bb1b2f921f12eaaf11 ]] || { echo 'Unexpected common baseline.' >&2; exit 1; }
[[ $(git -C kernel_platform/msm-kernel rev-parse HEAD) == affd9c73e846c6a0e4c8d564f5baedd448a65570 ]] || { echo 'Unexpected msm-kernel baseline.' >&2; exit 1; }

source kernel_platform/oplus/build/oplus_setup.sh sun perf
init_build_environment
mkdir -p "$ANDROID_PRODUCT_OUT"
export EXTRA_KBUILD_ARGS="$EXTRA_KBUILD_ARGS --jobs=2 --make_jobs=2 --local_ram_resources=6144"
export KLEAF_MAKE_JOBS=2
echo 'BASELINE_BEGIN (sun perf 4K only, Ace 6 kiwi_v2; jobs=2, make_jobs=2, Bazel local RAM=6144 MB, JVM heap=3 GiB)'
bash kernel_platform/build/android/prepare_vendor.sh "$variants_platform" "$variants_type"
echo 'BASELINE_BUILD_COMMAND_COMPLETE; inspect artifacts and CRC before declaring compatibility.'
