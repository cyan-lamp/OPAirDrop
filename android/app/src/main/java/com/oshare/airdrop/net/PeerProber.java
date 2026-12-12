package com.oshare.airdrop.net;

import com.oshare.airdrop.AppExecutors;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 对端主动探测与存活确认器：从 {@link Peers} 拆出的敲门（knock）、BLE reknock 快速复核
 * （verify）、冷启动历史名单并行复核（recall）、每秒端口守望（watch）以及墓碑复活
 * （resurrect / revive）逻辑。
 *
 * <p>{@link Peers} 专注 mDNS 浏览、收包与记录表维护；本类专注基于 8770 TCP 端口的主动
 * 存活验证，共享 {@link Peers#peers} 锁与执行器。
 */
final class PeerProber {
    private static final long WARM_EVERY_MS = 20_000;
    private static final long WATCH_EVERY_MS = 1_000;
    private static final long WATCH_ASK_EVERY_MS = 3_000;
    private static final long RECALL_COOLDOWN_MS = 10_000;
    private static final int RECALL_TIMEOUT_MS = 600;
    private static final int KNOCK_FAILS = 2;

    private final Peers host;
    private final Map<String, Long> warmed = new java.util.HashMap<>();
    private long lastRecallAt;

    PeerProber(Peers host) {
        this.host = host;
    }

    /** 趁人还在挑文件，先让内核把对端的 IPv6 邻居解析做掉。 */
    void warm(Peers.Peer peer, long now) {
        if (peer.address.isEmpty() || peer.port == 0) {
            return;
        }
        String key = Addresses.bare(peer.address);
        Long last = warmed.get(key);
        if (last != null && now - last < WARM_EVERY_MS) {
            return;
        }
        if (warmed.size() > 64) {
            warmed.clear();
        }
        warmed.put(key, now);
        host.submit(host.knocker, () -> PortProbe.warm(peer, Peers::trace));
    }

    void knockIfDue(Peers.Peer peer, long silence, long now) {
        if (host.isBusy() || !LivenessState.knockDue(peer, silence, now)) {
            return;
        }
        peer.knocking = true;
        peer.knockedAt = now;
        host.submit(host.knocker, () -> knock(peer));
    }

    void knockNow(Peers.Peer peer, long now) {
        synchronized (host.peers) {
            if (host.isBusy() || !LivenessState.knockOverdue(peer, now)) {
                return;
            }
            peer.knockedAt = now;
            peer.knocking = true;
        }
        host.submit(host.knocker, () -> knock(peer));
    }

    /**
     * 收到 TTL=0 goodbye 或首次端口拒连后，启动「BLE reknock + 1.15 s 快速 8770 复核」。
     */
    void beginVerify(Peers.Peer peer, String trigger) {
        if (host.isBusy() || !host.running) {
            return;
        }
        long started;
        synchronized (host.peers) {
            if (host.peers.get(peer.name) != peer || !peer.connectable()
                    || peer.unproven || peer.gone) {
                return;
            }
            if (peer.reknockAt > 0) {
                return;
            }
            started = System.currentTimeMillis();
            peer.reknockAt = started;
            peer.knocks = 0;
            peer.knocking = true;
            peer.knockedAt = started;
        }
        Peers.trace("verify: " + peer.name + " triggered by " + trigger
                + " — pulsing BLE reknock & verifying port " + peer.port + " for "
                + LivenessState.VERIFY_WINDOW_MS + " ms");
        host.watcher.onPortRefused();
        // 独立 480ms 定时补敲：跨过 iOS 20s 换班时约 450ms 的旧监听清理冷却期，不再等慢探测返回才补敲。
        host.schedule(host.knocker, () -> {
            if (!host.running || host.isBusy()) {
                return;
            }
            boolean stillVerifying;
            synchronized (host.peers) {
                stillVerifying = host.peers.get(peer.name) == peer
                        && peer.reknockAt == started && !peer.gone;
            }
            if (stillVerifying) {
                Peers.trace("verify: " + peer.name + " repulsing BLE at "
                        + (System.currentTimeMillis() - started) + " ms");
                host.watcher.onPortRefused();
            }
        }, LivenessState.VERIFY_REPULSE_AFTER_MS);
        host.schedule(host.knocker, () -> verifyStep(peer, started, 0),
                LivenessState.REKNOCK_GRACE_MS);
    }

    private void verifyStep(Peers.Peer peer, long started, int unreachableFails) {
        if (!host.running) {
            return;
        }
        if (host.isBusy()) {
            synchronized (host.peers) {
                if (peer.reknockAt == started) {
                    peer.reknockAt = 0;
                    peer.knocking = false;
                }
            }
            return;
        }
        synchronized (host.peers) {
            if (host.peers.get(peer.name) != peer || peer.reknockAt != started || peer.gone) {
                if (peer.reknockAt == started) {
                    peer.reknockAt = 0;
                    peer.knocking = false;
                }
                return;
            }
            peer.knockedAt = System.currentTimeMillis();
        }
        long before = System.currentTimeMillis();
        String why = PortProbe.probe(peer, PortProbe.VERIFY_TIMEOUT_MS);
        long now = System.currentTimeMillis();
        long took = now - before;
        long nextDelay = -1;
        boolean markedGone = false;
        boolean needRouteRepair = false;
        int nextUnreachableFails = unreachableFails;
        synchronized (host.peers) {
            if (host.peers.get(peer.name) != peer || peer.reknockAt != started) {
                if (peer.reknockAt == started) {
                    peer.reknockAt = 0;
                    peer.knocking = false;
                }
                return;
            }
            if (why != null && host.isBusy()) {
                peer.reknockAt = 0;
                peer.knocking = false;
                return;
            }
            if (why == null) {
                int priorFails = peer.knocks;
                long elapsed = now - started;
                peer.reknockAt = 0;
                peer.knocking = false;
                peer.knocks = 0;
                peer.gone = false;
                peer.unproven = false;
                peer.heardFrom = now;
                peer.seenAt = now;
                peer.portAt = now;
                if (peer.readyAt == 0) {
                    peer.readyAt = now;
                }
                if (!peer.address.isEmpty()) {
                    host.buried.remove(Addresses.bare(peer.address));
                }
                Peers.trace("verify: " + peer.name + " woke up at port " + peer.port + " in " + took
                        + " ms (" + elapsed + " ms after BLE reknock, after " + priorFails
                        + " misses) — stayed visible with zero flicker");
                return;
            }
            if (PortProbe.ourFault(why)) {
                peer.reknockAt = 0;
                peer.knocking = false;
                if (MdnsLink.AWDL_TUN.equals(host.channel.bound())) {
                    needRouteRepair = true;
                }
                Peers.trace("verify: " + peer.name + " routing error (" + why
                        + ") — cancelling verify");
            } else {
                boolean refused = PortProbe.refused(why);
                if (refused) {
                    peer.linkAt = now;
                    nextUnreachableFails = 0;
                } else {
                    nextUnreachableFails = unreachableFails + 1;
                }
                peer.knocks++;
                long elapsed = now - started;
                if (nextUnreachableFails >= LivenessState.VERIFY_UNREACHABLE_FAILS) {
                    nextDelay = -1;
                } else {
                    nextDelay = LivenessState.verifyNextDelayMs(started, peer.knocks, now);
                }
                if (nextDelay < 0) {
                    peer.reknockAt = 0;
                    peer.knocking = false;
                    if (!peer.gone) {
                        peer.gone = true;
                        markedGone = true;
                    }
                    Peers.trace("verify: " + peer.name + " still closed at port " + peer.port
                            + " after " + peer.knocks + " probes over " + elapsed + " ms (" + why
                            + (nextUnreachableFails >= LivenessState.VERIFY_UNREACHABLE_FAILS
                                    ? ", unreachable fast-drop" : "")
                            + ") — hiding now");
                } else {
                    Peers.trace("verify: " + peer.name + " port " + peer.port + " closed in " + took
                            + " ms (" + elapsed + " ms elapsed, miss " + peer.knocks
                            + ") — rechecking in " + nextDelay + " ms");
                }
            }
        }
        if (needRouteRepair) {
            AwdlPower.repairLink(host.context);
            return;
        }
        if (markedGone) {
            host.feed.publish(host.snapshot(), null);
            return;
        }
        if (nextDelay >= 0) {
            final int finalUnreachable = nextUnreachableFails;
            host.schedule(host.knocker,
                    () -> verifyStep(peer, started, finalUnreachable), nextDelay);
        }
    }

    private void knock(Peers.Peer peer) {
        if (host.isBusy()) {
            synchronized (host.peers) {
                peer.knocking = false;
            }
            return;
        }
        long before = System.currentTimeMillis();
        String why = PortProbe.probe(peer);
        long took = System.currentTimeMillis() - before;
        boolean startVerify = false;
        boolean markedGone = false;
        boolean revived = false;
        boolean needRouteRepair = false;
        synchronized (host.peers) {
            peer.knocking = false;
            if (why == null) {
                boolean doubt = peer.unproven;
                revived = doubt || peer.gone;
                peer.unproven = false;
                if (!peer.address.isEmpty()) {
                    host.buried.remove(Addresses.bare(peer.address));
                }
                long now = System.currentTimeMillis();
                if (doubt) {
                    peer.reported = true;
                    peer.readyAt = now;
                    Peers.trace("knock: " + peer.name + " answered at port " + peer.port + " in "
                            + took + " ms — that was only cached records, it is really here");
                }
                if (peer.knocks > 0) {
                    Peers.trace("knock: " + peer.name + " answered at port " + peer.port + " in "
                            + took + " ms after " + peer.knocks
                            + " misses — still here, just quiet");
                }
                if (peer.readyAt == 0) {
                    peer.readyAt = now;
                }
                peer.knocks = 0;
                peer.reknockAt = 0;
                peer.gone = false;
                peer.heardFrom = now;
                peer.seenAt = now;
                peer.portAt = now;
            } else if (PortProbe.ourFault(why)) {
                boolean doubt = peer.unproven;
                if (doubt) {
                    peer.unproven = false;
                    if (!peer.address.isEmpty()) {
                        host.buried.remove(Addresses.bare(peer.address));
                    }
                    revived = true;
                }
                if (MdnsLink.AWDL_TUN.equals(host.channel.bound())) {
                    needRouteRepair = true;
                }
                Peers.trace("knock: " + peer.name + " at port " + peer.port + " did not even leave"
                        + " — " + why + " after " + took + " ms; that is our routing, not"
                        + " their answer, so it does not count as a miss"
                        + (doubt ? " (showing it anyway)" : ""));
            } else if (!peer.unproven && !peer.gone && PortProbe.refused(why)) {
                peer.linkAt = System.currentTimeMillis();
                Peers.trace("knock: " + peer.name + " refused at port " + peer.port + " in " + took
                        + " ms — handing off to BLE reknock + fast verify");
                startVerify = true;
            } else {
                peer.knocks++;
                Peers.trace("knock: " + peer.name + " no answer at port " + peer.port + " in "
                        + took + " ms (" + why + ") — miss " + peer.knocks + " of " + KNOCK_FAILS);
                if (peer.knocks >= KNOCK_FAILS) {
                    if (!peer.gone) {
                        markedGone = true;
                    }
                    peer.gone = true;
                    Peers.trace("knock: " + peer.name + " did not answer at port " + peer.port + " "
                            + peer.knocks + " times in a row — marking it gone");
                }
            }
        }
        if (needRouteRepair) {
            AwdlPower.repairLink(host.context);
        }
        if (startVerify) {
            beginVerify(peer, "knock refused port " + peer.port);
            return;
        }
        if (revived || markedGone) {
            host.feed.publish(host.snapshot(), null);
        }
    }

    /** AWDL 刚唤醒后清除 recall 冷却，允许立即及 600ms 同步后各试连一次历史对端。 */
    void resetRecallCooldown() {
        lastRecallAt = 0;
    }

    /** 冷启动名单并行复核：最多 6 条历史记录同时短超时试连，连上即刻上屏。 */
    void launchRecall() {
        long now = System.currentTimeMillis();
        if (now - lastRecallAt < RECALL_COOLDOWN_MS) {
            return;
        }
        lastRecallAt = now;
        final boolean onAwdl = MdnsLink.AWDL_TUN.equals(host.channel.bound());
        final int nicIndex = host.channel.nicIndex();
        List<String[]> entries = PeerMemory.load(host.context);
        for (String[] field : entries) {
            String name = field[0];
            String address = field[1];
            int port = PeerMemory.parsePort(field[2]);
            if (name.isEmpty() || address.isEmpty() || port <= 0
                    || host.own.contains(Addresses.bare(address))) {
                continue;
            }
            if (!onAwdl && address.toLowerCase(java.util.Locale.ROOT).startsWith("fe80:")) {
                continue;
            }
            AppExecutors.net().execute(() -> recallOne(name, address, port, nicIndex, onAwdl));
        }
    }

    private void recallOne(String name, String address, int port, int nicIndex, boolean onAwdl) {
        if (!host.running) {
            return;
        }
        Peers.Peer probe = new Peers.Peer(name);
        probe.address = address;
        probe.port = port;
        probe.scope = nicIndex;
        PortProbe.warm(probe, Peers::trace);
        long before = System.currentTimeMillis();
        String why = PortProbe.probe(probe, RECALL_TIMEOUT_MS);
        long took = System.currentTimeMillis() - before;
        if (!host.running) {
            return;
        }
        boolean busyRefused = false;
        if (why != null) {
            if (onAwdl && PortProbe.ourFault(why)) {
                AwdlPower.repairLink(host.context);
            }
            if (host.isBusy() && PortProbe.refused(why)) {
                busyRefused = true;
            } else {
                Peers.trace("recall: " + name + "@" + address + ":" + port + " did not answer in "
                        + took + " ms (" + why + ") — leaving it to mDNS");
                return;
            }
        }
        synchronized (host.peers) {
            Peers.Peer peer = host.peers.get(name);
            if (peer == null) {
                peer = new Peers.Peer(name);
                peer.scope = host.channel.nicIndex();
                host.peers.put(name, peer);
            }
            if (peer.address.isEmpty()) {
                peer.address = address;
            }
            if (peer.port <= 0) {
                peer.port = port;
            }
            long now = System.currentTimeMillis();
            peer.unproven = false;
            peer.gone = false;
            peer.knocks = 0;
            peer.reknockAt = 0;
            peer.reported = true;
            peer.readyAt = now;
            peer.seenAt = now;
            peer.heardFrom = now;
            if (busyRefused) {
                peer.linkAt = now;
                Peers.trace("recall: " + name + "@" + address + ":" + port
                        + " refused port during active transfer (" + took
                        + " ms) — showing while busy");
            } else {
                peer.portAt = now;
                Peers.trace("recall: " + name + "@" + address + ":" + port + " answered in " + took
                        + " ms — showing it after " + (now - host.startedAt)
                        + " ms of browsing, before mDNS says anything");
            }
        }
        host.feed.publish(host.snapshot(), null);
    }

    /** 端口守望：不等 mDNS 开口，每秒直接问一次 8770 开不开。 */
    void watch() {
        long next = System.currentTimeMillis();
        long lastAskAt = 0;
        while (host.running) {
            next += WATCH_EVERY_MS;
            long wait = next - System.currentTimeMillis();
            if (wait > 0) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException stopped) {
                    return;
                }
            } else {
                next = System.currentTimeMillis();
            }
            if (!host.running) {
                return;
            }
            if (host.isBusy()) {
                continue;
            }
            long now = System.currentTimeMillis();
            boolean shouldAsk = now - lastAskAt >= WATCH_ASK_EVERY_MS;
            if (shouldAsk) {
                lastAskAt = now;
            }
            List<String> addresses = new ArrayList<>();
            List<Peers.Grave> graves = new ArrayList<>();
            synchronized (host.peers) {
                for (Map.Entry<String, Peers.Grave> entry : host.buried.entrySet()) {
                    addresses.add(entry.getKey());
                    graves.add(entry.getValue());
                }
            }
            for (int i = 0; i < graves.size(); i++) {
                Peers.Grave grave = graves.get(i);
                String address = addresses.get(i);
                if (grave.answered) {
                    continue;
                }
                if (host.channel.nicIndex() != 0) {
                    grave.peer.scope = host.channel.nicIndex();
                }
                String graveWhy = PortProbe.probe(grave.peer, PortProbe.WATCH_TIMEOUT_MS);
                if (graveWhy != null) {
                    if (MdnsLink.AWDL_TUN.equals(host.channel.bound())
                            && PortProbe.ourFault(graveWhy)) {
                        AwdlPower.repairLink(host.context);
                    }
                    continue;
                }
                synchronized (host.peers) {
                    if (host.buried.get(address) == grave) {
                        grave.answered = true;
                    }
                }
            }
            boolean deaf = LivenessState.deaf(host.lastForeign, now);
            List<Peers.Peer> watching;
            synchronized (host.peers) {
                watching = new ArrayList<>(host.peers.values());
            }
            for (Peers.Peer peer : watching) {
                if (shouldAsk && peer.connectable()) {
                    host.ask(peer);
                }
                if (!peer.connectable() || peer.unproven || peer.knocking || peer.reknockAt > 0) {
                    continue;
                }
                if (!peer.gone && now - peer.knockedAt < LivenessState.KNOCK_EVERY_MS) {
                    continue;
                }
                String why = PortProbe.probe(peer, PortProbe.WATCH_TIMEOUT_MS);
                if (why == null) {
                    long okAt = System.currentTimeMillis();
                    boolean wasGone;
                    synchronized (host.peers) {
                        wasGone = peer.gone;
                        peer.portAt = okAt;
                        peer.seenAt = okAt;
                        peer.heardFrom = okAt;
                        peer.reknockAt = 0;
                        if (peer.knocks > 0 || peer.gone) {
                            peer.knocks = 0;
                            peer.gone = false;
                        }
                    }
                    if (wasGone) {
                        Peers.trace("watch: " + peer.name + " port " + peer.port
                                + " reopened — showing immediately");
                        host.feed.publish(host.snapshot(), null);
                        host.ask(peer);
                    }
                    continue;
                }
                if (PortProbe.ourFault(why)) {
                    if (MdnsLink.AWDL_TUN.equals(host.channel.bound())) {
                        AwdlPower.repairLink(host.context);
                    }
                    continue;
                }
                if (PortProbe.refused(why)) {
                    peer.linkAt = System.currentTimeMillis();
                    if (!peer.gone && !peer.knocking && peer.reknockAt == 0) {
                        beginVerify(peer, "watch refused port " + peer.port);
                    }
                    continue;
                }
                if (peer.gone || deaf) {
                    continue;
                }
                knockNow(peer, System.currentTimeMillis());
            }
        }
    }

    /** 把守望已经量到「端口通了」的墓碑放回列表（在浏览线程上调用）。 */
    void resurrect() {
        List<String> ready = new ArrayList<>();
        for (Map.Entry<String, Peers.Grave> entry : host.buried.entrySet()) {
            if (entry.getValue().answered) {
                ready.add(entry.getKey());
            }
        }
        for (String address : ready) {
            Peers.Grave grave = host.buried.get(address);
            if (grave != null) {
                revive(address, grave);
            }
        }
    }

    private void revive(String address, Peers.Grave grave) {
        long now = System.currentTimeMillis();
        Peers.Peer back;
        synchronized (host.peers) {
            if (host.buried.get(address) != grave) {
                return;
            }
            host.buried.remove(address);
            Peers.Peer known = host.peers.get(grave.peer.name);
            back = known == null ? grave.peer : known;
            if (known == null) {
                host.peers.put(back.name, back);
            }
            if (back.port <= 0) {
                back.port = grave.peer.port;
            }
            if (host.channel.nicIndex() != 0) {
                back.scope = host.channel.nicIndex();
            }
            back.unproven = false;
            back.gone = false;
            back.knocks = 0;
            back.reknockAt = 0;
            back.knocking = false;
            back.reported = true;
            back.readyAt = now;
            back.seenAt = now;
            back.heardFrom = now;
            back.portAt = now;
            host.dirty = true;
        }
        Peers.trace("revived " + back.name + "@" + address + ":" + back.port
                + " — its port answered " + ((now - grave.when) / 1000)
                + " s after the tombstone, so it is here; the records can catch up on their own");
        host.ask(back);
    }
}
