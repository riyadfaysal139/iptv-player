package com.minipc.iptv;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class VlsubNameTest {

    @Test
    public void stripsQualityTagsAndCountryPrefix() {
        assertEquals("BBC One", VlsubClient.clean("UK-BBC One FHD"));
        assertEquals("Avatar Fire and Ash", VlsubClient.clean("Avatar: Fire and Ash 4K"));
        assertEquals("Some Movie", VlsubClient.clean("Some Movie 1080p WEB x265"));
    }

    @Test
    public void collapsesSeparators() {
        assertEquals("Avatar The Last Airbender",
                VlsubClient.clean("Avatar | The Last Airbender"));
    }

    @Test
    public void handlesNullAndEmpty() {
        assertEquals("", VlsubClient.clean(null));
        assertEquals("", VlsubClient.clean(""));
    }
}
