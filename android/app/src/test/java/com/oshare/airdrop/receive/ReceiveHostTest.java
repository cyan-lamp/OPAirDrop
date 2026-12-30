package com.oshare.airdrop.receive;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ReceiveHostTest {
    @Test
    public void endingAnotherConnectionCannotClearAnAcceptedTransfer() {
        try {
            ReceiveHost.transferStarted("first");
            ReceiveHost.forget("probe");
            assertTrue(ReceiveHost.transferring());
            ReceiveHost.transferStarted("second");
            ReceiveHost.forget("first");
            ReceiveHost.forget("first");
            assertTrue(ReceiveHost.transferring());
        } finally {
            ReceiveHost.forget("first");
            ReceiveHost.forget("second");
        }
        assertFalse(ReceiveHost.transferring());
    }
}
