package com.oshare.airdrop.receive;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public final class PublishColumnFallbackTest {

    @Test
    public void extractsInvalidColumnNameFromMediaProviderMessage() {
        assertEquals("o_video_width", Publish.invalidColumn("Invalid column o_video_width"));
        assertEquals("o_is_live_photo",
                Publish.invalidColumn("java.lang.IllegalArgumentException: Invalid column o_is_live_photo"));
        assertEquals("o_video_height",
                Publish.invalidColumn("Invalid column o_video_height in table files"));
    }

    @Test
    public void returnsNullWhenMessageDoesNotContainInvalidColumn() {
        assertNull(Publish.invalidColumn(null));
        assertNull(Publish.invalidColumn(""));
        assertNull(Publish.invalidColumn("Failed to build unique file"));
    }
}
