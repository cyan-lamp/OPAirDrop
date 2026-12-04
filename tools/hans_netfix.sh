#!/system/bin/sh
# 隔空投送（OPAirDrop）后台联网放行 —— 开机执行一次，不常驻。
#
# 部署名：/data/adb/service.d/99-opairdrop-netfix.sh（chmod 755）
# 日志：  /data/local/tmp/opairdrop-netfix.log
#
# # 为什么需要这个
#
# 这台 ColorOS 的 hans 限网服务会在屏幕熄灭、应用退到后台时，把「被认为是后台
# 应用」的 uid 写进两张 BPF map，两个 socket filter 程序据此丢包：
#
#   157  app_hans_limit_map     限网名单 —— 丢所有包（sendto 返回 EPERM）
#   132  app_tcp_fin_drop_map   丢 TCP FIN —— 连接关不干净（connection abort）
#
# 我们的隔空投送要能在锁屏时接收 iPhone 的投递，所以必须绕开它。
#
# # 为什么不用「删 map key」而用 iptables
#
# 见同目录的 hans_guard.sh：那是每 0.5 秒轮询删 key 的旧办法，netd 写完我们再删，
# 永远慢一步，中间那个窗口就是丢包窗口（实测摘除 1955 次仍在断流），而且轮询本身耗电。
# 现在改成在 hans 判定之前 RETURN，包根本不进那两个 BPF 程序：
#
#   · 不需要跟 netd 抢 map，也就不需要常驻进程、不需要轮询；
#   · 只匹配我们的 uid / 只匹配 awdltun0，其他应用的后台限网完全不受影响；
#   · 不碰 oplus_fw 那两条 DROP 规则，不会像「删规则」那样把 8 个应用一起放开。
#
# # 两条规则，方向不同、匹配方式也不同（都在第 1 位）
#
#   出站  oplus_fw_OUTPUT  -m owner --uid-owner <uid> -j RETURN
#         hans 的 egress filter 挂在 oplus_fw_OUTPUT 里，按 uid 匹配。
#
#   入站  oplus_fw_INPUT   -i awdltun0 -j RETURN
#         **`-m owner` 对入站包无效**（owner 是 socket 的属性，入站包还没归属），
#         只能按接口放行。awdltun0 是 AWDL 隧道，只承载隔空投送流量。
#         2026-12-02 23:2x 实测：这条命中 515K 包 / 500 MB，而下面是同链的
#         ingress DROP 只吃到其他应用的 5 个包。
#
#         这条不要省：2026-12-02 之前它只由应用自己（HansGuard.ensure）在每次收发前
#         补写，写过就一直在；开机后到第一次收发之间是空的，靠 han 脚本这条补上。
#
# # uid 不写死
#
# 重装应用会让 uid 漂移（这台机现在 10449，以前是 10409）。这里每次开机重新查，
# 不缓存。三路兜底，原因见 hans_guard.sh 的同名函数：`/data/data/<pkg>` 那条
# 符号链接在应用没跑时解不开。
#
# # 判据
#
# 跑完看日志最后一行，应当形如
#
#   自检: uid=10449 chain=oplus_fw_OUTPUT rule_out=1 rule_in=1 hans_drop_out=11 hans_drop_in=5
#
# rule_out / rule_in 是两条规则是否真在链上；hans_drop_* 是两条 hans DROP 的包计数，
# 只在传数据时涨——它涨说明规则没抢在前面。

set -u

PKG=com.oshare.airdrop
LOG=/data/local/tmp/opairdrop-netfix.log

logi() {
    printf '%s %s\n' "$(date '+%m-%d %H:%M:%S')" "$*" >> "$LOG"
}

# 这台机上 `log` 命令静默失败（见 hans_guard.sh 的注释），所以只写文件。
logi "启动（开机放行 $PKG）"

# ---- uid：三路兜底 -------------------------------------------------------

uid_of() {
    u=$(stat -c %u "/data/user/0/$PKG" 2>/dev/null)
    [ -n "${u:-}" ] && [ "$u" != 0 ] && { echo "$u"; return; }
    u=$(stat -c %u "/data/data/$PKG" 2>/dev/null)
    [ -n "${u:-}" ] && [ "$u" != 0 ] && { echo "$u"; return; }
    u=$(pm list packages -U 2>/dev/null | sed -n "s/^package:$PKG uid:\([0-9]*\).*/\1/p")
    [ -n "${u:-}" ] && echo "$u"
}

UID_NOW=""
n=0
while [ $n -lt 60 ]; do
    UID_NOW=$(uid_of)
    [ -n "$UID_NOW" ] && break
    n=$((n + 1))
    sleep 2
done
if [ -z "$UID_NOW" ]; then
    logi "取不到 $PKG 的 uid，放弃（应用可能还没装）"
    exit 0
fi
logi "uid=$UID_NOW"

# ---- 等链建好 ------------------------------------------------------------
#
# oplus_fw_* 是 netd 建出来的。开机这一秒它可能还没出现，这时写进 OUTPUT/INPUT
# 也能生效（应用会把 OUTPUT 那条迁进 oplus_fw_OUTPUT），但没必要赌：等一会儿，
# 等不到再退回顶层链。

wait_chain() {
    i=0
    while [ $i -lt 30 ]; do
        ip6tables -w 5 -t filter -S "$1" >/dev/null 2>&1 && return 0
        i=$((i + 1))
        sleep 2
    done
    return 1
}

if wait_chain oplus_fw_OUTPUT; then CHAIN=oplus_fw_OUTPUT; else CHAIN=OUTPUT; fi
if wait_chain oplus_fw_INPUT; then IN_CHAIN=oplus_fw_INPUT; else IN_CHAIN=INPUT; fi

# ---- 装规则 --------------------------------------------------------------
#
# 先删同一条再插：开机时通常没有，但手动重跑这个脚本时会有，不删就会堆一串
# 一模一样的第一条。两个链都清，免得旧版本留在顶层链里。

while ip6tables -w 5 -t filter -D OUTPUT -m owner --uid-owner "$UID_NOW" -j RETURN 2>/dev/null; do :; done
while ip6tables -w 5 -t filter -D oplus_fw_OUTPUT -m owner --uid-owner "$UID_NOW" -j RETURN 2>/dev/null; do :; done
if ip6tables -w 5 -t filter -I "$CHAIN" 1 -m owner --uid-owner "$UID_NOW" -j RETURN 2>>"$LOG"; then
    logi "已插入 $CHAIN 第 1 条：owner uid $UID_NOW → RETURN"
else
    logi "插入失败（$CHAIN）—— 见上面 ip6tables 的错误"
fi

while ip6tables -w 5 -t filter -D INPUT -i awdltun0 -j RETURN 2>/dev/null; do :; done
while ip6tables -w 5 -t filter -D oplus_fw_INPUT -i awdltun0 -j RETURN 2>/dev/null; do :; done
if ip6tables -w 5 -t filter -I "$IN_CHAIN" 1 -i awdltun0 -j RETURN 2>>"$LOG"; then
    logi "已插入 $IN_CHAIN 第 1 条：-i awdltun0 → RETURN"
else
    logi "插入失败（$IN_CHAIN）—— 见上面 ip6tables 的错误"
fi

# ---- 自检 ----------------------------------------------------------------
#
# 只报告，不改行为。人看这一行就知道这次开机有没有真的生效。

rule_out=0
ip6tables -t filter -S "$CHAIN" 2>/dev/null | grep -q -- "--uid-owner $UID_NOW " && rule_out=1

rule_in=0
ip6tables -t filter -S "$IN_CHAIN" 2>/dev/null | grep -q -- "-i awdltun0 " && rule_in=1

hans_drop_out=$(ip6tables -t filter -L oplus_fw_OUTPUT -n -v 2>/dev/null \
    | sed -n '/skfilter_egress_hans/s/^ *\([0-9]*\).*/\1/p' | head -1)
[ -n "${hans_drop_out:-}" ] || hans_drop_out=?

hans_drop_in=$(ip6tables -t filter -L oplus_fw_INPUT -n -v 2>/dev/null \
    | sed -n '/skfilter_ingress_hans/s/^ *\([0-9]*\).*/\1/p' | head -1)
[ -n "${hans_drop_in:-}" ] || hans_drop_in=?

logi "自检: uid=$UID_NOW chain=$CHAIN in=$IN_CHAIN rule_out=$rule_out rule_in=$rule_in hans_drop_out=$hans_drop_out hans_drop_in=$hans_drop_in"
