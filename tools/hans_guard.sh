#!/system/bin/sh
# OPAirDrop 的 hans 豁免守护
#
# 背景（2026-11-23 实测钉死）：
#   OPPO netd 把本应用的 uid 写进 app_hans_limit_map 之后，
#   IPv6 filter 表 oplus_fw_OUTPUT / oplus_fw_INPUT 上挂的
#   skfilter_egress_hans / skfilter_ingress_hans 这两个 BPF 程序
#   就会 DROP 我们的 AWDL 组播包，nf_hook_slow 返回 -1，
#   内核把它翻译成 -EPERM，应用侧表现为 "sendto failed: EPERM"，
#   iPhone 因此发现不了本机，流体云迟迟不弹。
#
#   删掉 map 里本应用那一个条目即可双向放行（egress/ingress 共用这张 map），
#   且 vending(10121) / gms(10339) 等其它条目的限制原样保留，副作用为零。
#
#   但 netd 会在熄屏等时机把它重写回来（2026-11-23 persist2.sh 实测），
#   所以需要这个看门狗：平时只做一次 lookup，出现才删，成本极低。
#
#   2026-11-25 根因修正（P0）：key 原来写死 10409。**uid 在卸载重装后会漂移**
#   （2026-11-25 实测 10409 → 10448 → 10449），写死的 key 守护着空气，
#   新 uid 的限网条目出现时无人删除——这就是「后台限网反复回归」的根源。
#   现在每 10 秒从 /data/data/<pkg> 的属主动态取 uid，key 跟着 uid 走，
#   任何一次重装都不再需要改脚本。

MAP=/sys/fs/bpf/map_oplus-netd_app_hans_limit_map
# 2026-11-29：**第二个 map**，这才是这几天断流的真凶。
#
# `skfilter_egress_hans` / `skfilter_ingress_hans` 这两个 socket_filter 程序挂的是
# **两张** map（`bpftool prog show` 的 `map_ids 157,132`）：
#
#   157  app_hans_limit_map      限网名单——之前一直在清的就是它
#   132  app_tcp_fin_drop        丢 TCP FIN 名单——**从 11-25 起从没清过**
#
# 132 里 value=1 的意思是「这个 uid 发出的 TCP FIN 包丢掉」。后果不是发不出包，而是
# **连接关不干净**：数据传完了、FIN 发不出去，对端等到超时或 RST，应用侧看到的是
# `Software caused connection abort`。2026-11-29 03:23 那次「接受后传到 60% 断流」、
# 以及之后反复出现的 `receive ... failed: Software caused connection abort`，都是它。
#
# 判据：`bpftool map dump id 132 | grep "d1 28"` 有输出就是被丢 FIN 的对象。
# **不写死 id**：BPF map 的 id 每次开机重新分配（132 只是 2026-11-29 这一次的值）。
# 按名字查，名字是程序里编译进去的，跨重启不变。
FIN_NAME=app_tcp_fin_dro
BPFTOOL=/system/bin/bpftool
PKG=com.oshare.airdrop
TAG=OPAirDropGuard
LOCK=/data/local/tmp/.opairdrop_hans_guard.pid

# 2026-11-29：`log` 在这台设备上**静默失败**（`logcat -d | grep OPAirDropGuard` 一条都没有），
# 于是「守护到底在看守哪个 uid」这件事一直无从查起。加一份文件日志：/data/local/tmp 不需要
# 任何权限就能写，而且能翻历史。两路都写，能进 logcat 就当加分。
LOGFILE=/data/local/tmp/opairdrop-hans.log
logi() {
  log -t $TAG -p i "$*" 2>/dev/null
  printf '%s %s\n' "$(date '+%m-%d %H:%M:%S')" "$*" >> "$LOGFILE" 2>/dev/null
}

# uid -> map key。map 的 key 是 4 字节小端整数：10449 = 0x000028F1
# 在字节流里是 f1 28 00 00，bpftool 的 key 参数按「低字节在前」给。
# Android 的 uid 恒小于 65536（appid + 10000），高两字节恒为 0。
uid_to_key() {
  hex=$(printf '%08x' "$1" 2>/dev/null)
  low=${hex#??????}          # 最后两个字符 = 低字节，如 "f1"
  rest=${hex#????}           # 去掉前四个 = "28f1"
  high=${rest%??}            # 再去尾 = 次低字节 "28"
  echo "0x$low 0x$high 0x00 0x00"
}

# 动态取 uid：目录的属主就是它。重装后目录跟着新 uid 走。
#
# 2026-11-29 修：原来只试 `/data/data/<pkg>`，而在这台机上那个路径 **stat 会失败**
# （实测 `stat: cannot stat '/data/data/com.oshare.airdrop': No such file or directory`，
# 而 `/data/user/0/com.oshare.airdrop` 好端端地在、uid=10449）。`/data/data` 是
# `/data/user/0` 的符号链接，应用没在跑的时候那条链接解不开。
#
# 后果是 `UID_NOW=0` → key 算成 `0x0000` → 守护每 10 秒勤勤恳恳地删一个不存在的条目，
# 而真正限我们网的 key 从来没被碰过。表现就是「守护在跑、日志说在看守 uid=0、
# 而 mDNS 广播照样 sendto EPERM」——2026-11-29 03:23 那次断流就是这么来的。
#
# 所以三个路径依次试：user/0 是最终落点，data/data 是常见别名，再兜一个 `pm` 的直答。
current_uid() {
  for p in "/data/user/0/$PKG" "/data/data/$PKG"; do
    u=$(stat -c %u "$p" 2>/dev/null)
    [ -n "$u" ] && { echo "$u"; return; }
  done
  # 目录都没了（被卸载）时还有一路：问包管理器。这条最慢，只在前两条都失败时才走。
  pm list packages -U 2>/dev/null | sed -n "s/^package:$PKG uid://([0-9]*//)$///1/p"
}

logi "守护启动 pid=$$（按 uid 动态看守 $PKG）"

# 单实例：手动跑过一份、开机又起一份的话只留先到的那个。
# 2026-11-24 实测的坑：pidfile 里的 pid 是旧的（守护死后残留），而 PID 会被复用
# ——当晚 3191 变成了 /vendor/bin/lowi-server，kill -0 照样成功，新实例以为
# 「已有守护在跑」直接退出。之后每次开机自启都这样退出，守护从此永久失效，
# netd 写回的 key 无人删除，EPERM 间歇性掐断 AWDL（发送速度不稳的真凶）。
# 所以「pid 活着」还不够，cmdline 必须还是本脚本才承认。
if [ -f "$LOCK" ]; then
  old=$(cat "$LOCK" 2>/dev/null)
  if [ -n "$old" ] && [ "$old" != "$$" ] && kill -0 "$old" 2>/dev/null; then
    case "$(tr '\0' ' ' < "/proc/$old/cmdline" 2>/dev/null)" in
      *99-opairdrop-hans*)
        logi "已有守护在跑 pid=$old，本次退出"
        exit 0
        ;;
    esac
    logi "pidfile 里的 $old 已是别的进程（PID 复用），接管"
  fi
fi
echo $$ > "$LOCK"

# 开机早期 netd 还没建出 BPF 对象、data 目录也可能没解密，都等
n=0
while [ ! -e "$MAP" ] || ! [ -d "/data/user/0/$PKG" ]; do
  n=$((n + 1))
  [ $((n % 60)) -eq 0 ] && logi "等待 map/$PKG 就绪，已等 $((n / 2)) 秒"
  sleep 0.5
done

UID_NOW=$(current_uid)
[ -n "$UID_NOW" ] || UID_NOW=0
KEY=$(uid_to_key "$UID_NOW")
logi "hans map 就绪，看守 uid=$UID_NOW key=[$KEY]"

deleted=0
last_log=0
fail=0
FIN_ID=

# 2026-11-29 自检：这个脚本连续四天「在跑但没用」，所以启动时必须自己说清楚在干什么。
#
# 四天的失效史，每一次都是**静默**的：
#   1. key 写死 10409，uid 早变成 10449 —— 守护着不存在的条目
#   2. 改动态取 uid，但只试 /data/data/<pkg>，那条符号链接在应用没跑时解不开
#      → uid=0 → key 算成 0x0000 → 还是守着空气
#   3. `log` 在这台机上静默失败 → 以上两条谁都不知道
#   4. 只清了 157（hans_limit），真正丢 TCP FIN 的 132（app_tcp_fin_dro）从没碰过
#      → 「接受后传到 60% 断流」的真凶
#
# 所以体检输出必须能回答三件事：uid 是多少、两张 map 在不在、删不删得动。
# 每 20 轮（10 秒）刷新一次 uid；uid 变了立刻换 key 并留一条日志
tick=0

# 体检：打印一次「我看到了什么」。每 5 分钟重复一次，这样日志滚过之后也能看到现状。
self_check() {
  [ -z "$FIN_ID" ] && FIN_ID=$("$BPFTOOL" map show 2>/dev/null \
    | sed -n 's/^\([0-9]*\):.*name app_tcp_fin.*/\1/p' | head -1)
  hans="有"; [ -e "$MAP" ] || hans="**没有**"
  fin="有(id=$FIN_ID)"; [ -n "$FIN_ID" ] || fin="**没有——升级后 map 可能改名了**"
  # `bpftool` 能不能用，直接决定这个守护有没有意义。先问一句 --version。
  tool="可用"; "$BPFTOOL" map show >/dev/null 2>&1 || tool="**不可用（找不到或没权限）**"
  logi "自检: bpftool=$tool hans_map=$hans fin_map=$fin uid=$UID_NOW key=[$KEY]"
  [ "$UID_NOW" = "0" ] && logi "自检: **uid 是 0，说明取 uid 失败了**——守护此刻保护的不是本应用"
}

self_check
last_check=0

while true; do
  tick=$((tick + 1))
  # 每 600 轮（5 分钟）重打一次体检，日志被冲掉之后仍能看到现状
  if [ $((tick - last_check)) -ge 600 ]; then
    last_check=$tick
    self_check
  fi
  if [ $((tick % 20)) -eq 0 ]; then
    fresh=$(current_uid)
    if [ -n "$fresh" ] && [ "$fresh" != "$UID_NOW" ]; then
      UID_NOW=$fresh
      KEY=$(uid_to_key "$UID_NOW")
      logi "uid 漂移 → $UID_NOW，改守 key=[$KEY]"
    fi
  fi
  # 2026-11-29：**两张 map 都要看**。只用 pinned 路径找 132 会失败（它没有独立的
  # pin 名，只能按 id 访问），所以 132 一律用 `map delete id`。
  # FIN 丢弃名单：每轮重新解析 id（开机后第一次见到时才解析，之后复用）。
  # `bpftool map show` 的输出形如 `132: hash  name app_tcp_fin_dro  flags 0x1`。
  # `name` 里那个截断是 bpftool 自己打的（只印 15 字符），所以按前缀匹配 `app_tcp_fin`。
  [ -z "$FIN_ID" ] && FIN_ID=$("$BPFTOOL" map show 2>/dev/null \
    | sed -n 's/^\([0-9]*\):.*name app_tcp_fin.*/\1/p' | head -1)
  if [ -n "$KEY" ] && [ -n "$FIN_ID" ] \
     && "$BPFTOOL" map lookup id "$FIN_ID" key $KEY >/dev/null 2>&1; then
    if "$BPFTOOL" map delete id "$FIN_ID" key $KEY >/dev/null 2>&1; then
      deleted=$((deleted + 1))
      now=$(date +%s)
      if [ $((now - last_log)) -ge 10 ]; then
        logi "第 $deleted 次摘除 uid $UID_NOW 的 FIN 丢弃标记（map $FIN_ID）"
        last_log=$now
      fi
    fi
  fi
  if [ -n "$KEY" ] && "$BPFTOOL" map lookup pinned "$MAP" key $KEY >/dev/null 2>&1; then
    if "$BPFTOOL" map delete pinned "$MAP" key $KEY >/dev/null 2>&1; then
      deleted=$((deleted + 1))
      now=$(date +%s)
      # netd 若反复抢写，别把日志刷爆：10 秒最多一条
      if [ $((now - last_log)) -ge 10 ]; then
        logi "第 $deleted 次摘除 uid $UID_NOW（netd 又写回来了）"
        last_log=$now
      fi
      fail=0
    else
      fail=$((fail + 1))
      [ $fail -eq 5 ] && logi "删除失败 5 次，可能 SELinux 拦了 bpftool"
    fi
  fi
  sleep 0.5
done
