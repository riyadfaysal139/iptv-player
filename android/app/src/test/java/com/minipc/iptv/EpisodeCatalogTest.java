package com.minipc.iptv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.json.JSONObject;
import org.junit.Test;

public class EpisodeCatalogTest {

    private JSONObject episodes() throws Exception {
        JSONObject seasons = new JSONObject();
        seasons.put("1", new org.json.JSONArray()
                .put(new JSONObject().put("episode_num", 9).put("title", "S01E09").put("id", "101"))
                .put(new JSONObject().put("episode_num", 10).put("title", "S01E10").put("id", "102")));
        seasons.put("2", new org.json.JSONArray()
                .put(new JSONObject().put("episode_num", 1).put("title", "S02E01").put("id", "201"))
                .put(new JSONObject().put("episode_num", 25).put("title", "S02E25").put("id", "225")));
        seasons.put("3", new org.json.JSONArray()
                .put(new JSONObject().put("episode_num", 1).put("title", "S03E01").put("id", "301")));
        return seasons;
    }

    @Test
    public void crossesSeasonBoundary() throws Exception {
        String[] next = EpisodeCatalog.nextAfter(episodes(),
                "S2E25 · S02E25");
        assertEquals("S3E1 · S03E01", next[0]);
        assertEquals("301", next[1]);
    }

    @Test
    public void staysInsideSeason() throws Exception {
        String[] next = EpisodeCatalog.nextAfter(episodes(),
                "S1E9 · S01E09");
        assertEquals("S1E10 · S01E10", next[0]);
        assertEquals("102", next[1]);
    }

    @Test
    public void lastEpisodeOfSeriesHasNone() throws Exception {
        assertNull(EpisodeCatalog.nextAfter(episodes(), "S3E1 · S03E01"));
    }

    @Test
    public void unknownLabelHasNone() throws Exception {
        assertNull(EpisodeCatalog.nextAfter(episodes(), "S9E9 · nope"));
    }
}
