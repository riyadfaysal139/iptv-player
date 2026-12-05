package com.minipc.iptv;

import org.json.JSONObject;

import java.util.List;

/** A catalog source: Xtream Codes or an M3U playlist. */
public interface Source {
    List<Category> categories(String kind) throws Exception;

    List<Channel> streams(String kind, String categoryId) throws Exception;

    String liveUrl(String streamId);

    String movieUrl(String streamId, String ext);

    String firstEpisodeUrl(String seriesId) throws Exception;

    JSONObject seriesInfo(String seriesId) throws Exception;

    String episodeUrl(String episodeId, String ext);

    org.json.JSONArray shortEpg(String streamId) throws Exception;
}
