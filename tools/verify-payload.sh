#!/usr/bin/env bash
# 评审 P1-22/P1-23：随包内核载荷与登记哈希的一致性，做成 CI 门禁。
# 哈希登记在 kernel/PAYLOAD.sha256（sha256sum 标准格式）；README 的表是给人读的
# 叙述，机器校验以这份为准——两者不一致时先改表再改文件，顺序相反就是漂移。
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
cd "$here/../kernel"
sha256sum -c PAYLOAD.sha256
(cd sm8850 && sha256sum -c PAYLOAD.sha256)

# 权威内核构建脚本统一收归 tools/kernel/（不再维护 kernel/source/tools/ 重复副本）。
for f in build-baseline.sh build-route-b-provider.sh build-wlan-baseline.sh build-wlan-feature-check.sh module_abi.py module_exports.py sync-source.sh apply-source.sh verify-reproduce.sh; do
    if [ ! -f "../tools/kernel/$f" ]; then
        echo "MISSING: tools/kernel/$f 不存在" >&2
        exit 1
    fi
done
echo "kernel tools: single source verified in tools/kernel/"
