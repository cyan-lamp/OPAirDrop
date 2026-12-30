package com.oshare.airdrop.hook;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** Unit tests for {@link KeepAlive#matchAthenaSoftKillArgs(Object...)}. */
public final class KeepAliveTest {

    @Test
    public void matchesExactSwipeKillAndRemoveTask() {
        assertEquals("o-kill(40)", KeepAlive.matchAthenaSoftKillArgs("o-kill(40)", 13, 2040));
        assertEquals("O-Kill(40) recents", KeepAlive.matchAthenaSoftKillArgs("O-Kill(40) recents"));
        assertEquals("remove task", KeepAlive.matchAthenaSoftKillArgs("remove task", 13, 0));
        assertEquals("subReason=2040", KeepAlive.matchAthenaSoftKillArgs("other", 13, 2040));
    }

    @Test
    public void ignoresNonSwipeAthenaKillCodes() {
        assertNull(KeepAlive.matchAthenaSoftKillArgs("o-kill(4010)", 13, 6010));
        assertNull(KeepAlive.matchAthenaSoftKillArgs("o-kill(2006)", 13, 4006));
        assertNull(KeepAlive.matchAthenaSoftKillArgs("o-kill(2009)", 13, 4009));
        assertNull(KeepAlive.matchAthenaSoftKillArgs("o-kill(400)", 13, 2400));
        assertNull(KeepAlive.matchAthenaSoftKillArgs("o-kill(401)", 13, 2401));
    }

    @Test
    public void neverBlocksSafetyExclusions() {
        assertNull(KeepAlive.matchAthenaSoftKillArgs("crash", "o-kill(40)", 2040));
        assertNull(KeepAlive.matchAthenaSoftKillArgs("anr in com.oshare.airdrop", 2040));
        assertNull(KeepAlive.matchAthenaSoftKillArgs("install package", 2040));
        assertNull(KeepAlive.matchAthenaSoftKillArgs("uninstall", "remove task"));
        assertNull(KeepAlive.matchAthenaSoftKillArgs("user request", "o-kill(40)"));
        assertNull(KeepAlive.matchAthenaSoftKillArgs("stop com.oshare.airdrop due to update", 2040));
    }
}
