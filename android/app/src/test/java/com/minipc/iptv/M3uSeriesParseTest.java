package com.minipc.iptv;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class M3uSeriesParseTest {

    @Test
    public void dottedNameWithSeasonEpisode() {
        assertArrayEquals(new String[]{"The Thundermans", "2", "25"},
                M3uSource.parseSeriesTitle("The Thundermans S02E25"));
    }

    @Test
    public void dottedSeparators() {
        assertArrayEquals(new String[]{"Breaking Bad", "5", "16"},
                M3uSource.parseSeriesTitle("Breaking.Bad.S05E16"));
    }

    @Test
    public void plainTitleIsNotAnEpisode() {
        assertNull(M3uSource.parseSeriesTitle("Stand (2016)"));
    }
}
