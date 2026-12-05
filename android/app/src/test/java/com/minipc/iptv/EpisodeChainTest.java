package com.minipc.iptv;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class EpisodeChainTest {

    private final List<String> flat = Arrays.asList(
            "S1E10 · one", "S2E1 · two", "S2E25 · three", "S3E1 · four");

    @Test
    public void crossesFromSeasonTwoIntoSeasonThree() {
        assertEquals("S3E1 · four", flat.get(
                EpisodeChain.nextIndex(flat, "S2E25 · three")));
    }

    @Test
    public void crossesBetweenFirstAndSecondSeason() {
        assertEquals("S2E1 · two", flat.get(
                EpisodeChain.nextIndex(flat, "S1E10 · one")));
    }

    @Test
    public void lastEpisodeHasNoNext() {
        assertEquals(-1, EpisodeChain.nextIndex(flat, "S3E1 · four"));
    }

    @Test
    public void unknownEpisodeHasNoNext() {
        assertEquals(-1, EpisodeChain.nextIndex(flat, "S9E9 · nope"));
    }
}
