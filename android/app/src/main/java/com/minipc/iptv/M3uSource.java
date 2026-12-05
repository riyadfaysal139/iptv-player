package com.minipc.iptv;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * M3U playlist source. Streaming parse, live section only, capped: provider
 * playlists can run to a million+ lines and this box has 2 GB of RAM.
 */
public class M3uSource implements Source {

    private static final int MAX_LIVE = 3000;
    private static final int MAX_VOD = 3000;
    private static final int MAX_SERIES = 1500;

    private final String url;
    private boolean loaded;
    private final Map<String, List<Channel>> byKind = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> groupsByKind = new LinkedHashMap<>();

    private final XtreamClient xtream;

    public M3uSource(String url) {
        this.url = url;
        this.xtream = xtreamFrom(url);
    }

    private boolean isLocal() {
        return url != null && (url.startsWith("/") || url.startsWith("file://"));
    }

    private java.io.InputStream open() throws Exception {
        if (isLocal()) {
            String path = url.startsWith("file://") ? url.substring(7) : url;
            return new java.io.FileInputStream(path);
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("User-Agent", "IPTVPlayer/1.0");
        return conn.getInputStream();
    }

    /**
     * Xtream-served M3U URLs carry the account in the query string. When that is
     * the case the provider's JSON API is still reachable, which is the only
     * practical way to get the series tree (the playlist puts it past 100k lines).
     */
    private static XtreamClient xtreamFrom(String playlistUrl) {
        try {
            android.net.Uri u = android.net.Uri.parse(playlistUrl);
            String user = u.getQueryParameter("username");
            String pass = u.getQueryParameter("password");
            if (user == null || pass == null || user.isEmpty() || pass.isEmpty()) return null;
            String base = u.getScheme() + "://" + u.getHost();
            if (u.getPort() > 0) base += ":" + u.getPort();
            return new XtreamClient(base, user, pass);
        } catch (Exception ignored) {
            return null;
        }
    }

    private synchronized void ensureLoaded() throws Exception {
        if (loaded) return;
        try {
            load();
        } catch (Exception e) {
            android.util.Log.e("M3U", "load failed for " + url, e);
            throw e;
        }
    }

    private void load() throws Exception {
        List<Channel> liveList = new ArrayList<>();
        List<Channel> vodList = new ArrayList<>();
        List<Channel> seriesList = new ArrayList<>();
        final java.util.Map<String, java.util.LinkedHashMap<String, List<String[]>>> shows =
                new java.util.LinkedHashMap<>();
        final java.util.Map<String, String> showGroups = new LinkedHashMap<>();
        final Map<String, String> urls = this.urls;
        Map<String, String> liveGroups = new LinkedHashMap<>();
        Map<String, String> vodGroups = new LinkedHashMap<>();
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(open()), 64 * 1024)) {
            String line;
            String pendingName = null;
            String pendingLogo = "";
            String pendingGroup = "M3U";
            while ((line = in.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                if (line.startsWith("#EXTINF")) {
                    int comma = line.lastIndexOf(',');
                    pendingName = comma >= 0 ? line.substring(comma + 1).trim() : "Channel";
                    pendingLogo = attr(line, "tvg-logo");
                    String g = attr(line, "group-title");
                    pendingGroup = (g == null || g.isEmpty()) ? "M3U" : g;
                } else if (line.startsWith("#")) {
                    // EXTGRP and other directives are ignored
                } else if (pendingName != null) {
                    if (line.contains("/series/")) {
                        // "Show Name S01E02" -> a series tree
                        String[] parsed = parseSeriesTitle(pendingName);
                        if (parsed != null) {
                            String show = parsed[0];
                            String season = parsed[1];
                            String epNum = parsed[2];
                            String epId = "m3uep|" + show + "|" + season + "|" + epNum;
                            urls.put(epId, line);
                            shows.computeIfAbsent(show, k -> new java.util.LinkedHashMap<>())
                                    .computeIfAbsent(season, k -> new ArrayList<>())
                                    .add(new String[]{epNum, pendingName, epId});
                            showGroups.put(show, pendingGroup);
                            seriesList.add(new Channel("m3useries|" + show, show, pendingLogo,
                                    "", "", XtreamClient.KIND_SERIES));
                            pendingName = null;
                            if (seriesList.size() >= MAX_SERIES) break;
                            continue;
                        }
                    }
                    String kind = (line.contains("/movie/") || line.contains("/series/"))
                            ? XtreamClient.KIND_VOD : XtreamClient.KIND_LIVE;
                    List<Channel> target = XtreamClient.KIND_VOD.equals(kind) ? vodList : liveList;
                    Map<String, String> targetGroups =
                            XtreamClient.KIND_VOD.equals(kind) ? vodGroups : liveGroups;
                    String id = kind + "\u0001" + pendingGroup + "\u0001" + target.size();
                    target.add(new Channel(id, pendingName, pendingLogo, "", "", kind));
                    urls.put(id, line);
                    targetGroups.put(pendingGroup, pendingGroup);
                    pendingName = null;
                    if (liveList.size() >= MAX_LIVE && vodList.size() >= MAX_VOD) break;
                }
            }
        } finally {
        }
        byKind.put(XtreamClient.KIND_LIVE, liveList);
        byKind.put(XtreamClient.KIND_VOD, vodList);
        byKind.put(XtreamClient.KIND_SERIES, seriesList);
        this.shows = shows;
        this.showGroups = showGroups;
        groupsByKind.put(XtreamClient.KIND_LIVE, liveGroups);
        groupsByKind.put(XtreamClient.KIND_VOD, vodGroups);
        loaded = true;
    }

    private final Map<String, String> urls = new LinkedHashMap<>();
    private java.util.Map<String, java.util.LinkedHashMap<String, List<String[]>>> shows =
            new java.util.LinkedHashMap<>();
    private java.util.Map<String, String> showGroups = new LinkedHashMap<>();

    /** "Show.Name.S01E02" -> {show, season, episode}; null when it isn't an episode. */
    public static String[] parseSeriesTitle(String title) {
        if (title == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "(?i)^(.*?)\\s*[._-]?\\s*S(\\d+)\\s*E(\\d+)").matcher(title.trim());
        if (!m.find()) return null;
        String show = m.group(1).replaceAll("[._]+", " ").trim();
        if (show.isEmpty()) return null;
        return new String[]{show, String.valueOf(Integer.parseInt(m.group(2))),
                String.valueOf(Integer.parseInt(m.group(3)))};
    }

    private static String attr(String line, String key) {
        String k = key + "=\"";
        int i = line.indexOf(k);
        if (i < 0) return "";
        int start = i + k.length();
        int end = line.indexOf('"', start);
        return end < 0 ? "" : line.substring(start, end);
    }

    @Override
    public List<Category> categories(String kind) throws Exception {
        List<Category> out = new ArrayList<>();
        ensureLoaded();
        if (XtreamClient.KIND_SERIES.equals(kind) && xtream != null) {
            return xtream.categories(kind);
        }
        if (XtreamClient.KIND_SERIES.equals(kind)) {
            java.util.LinkedHashSet<String> groups = new java.util.LinkedHashSet<>();
            for (String g : shows.keySet()) {
                String grp = showGroups.get(g);
                groups.add(grp == null ? "M3U Series" : grp);
            }
            for (String g : groups) out.add(new Category(g, g));
            return out;
        }
        Map<String, String> groups = groupsByKind.get(kind);
        if (groups == null) return out;
        for (String g : groups.keySet()) out.add(new Category(g, g));
        return out;
    }

    @Override
    public List<Channel> streams(String kind, String categoryId) throws Exception {
        List<Channel> out = new ArrayList<>();
        ensureLoaded();
        if (XtreamClient.KIND_SERIES.equals(kind) && xtream != null) {
            return xtream.streams(kind, categoryId);
        }
        if (XtreamClient.KIND_SERIES.equals(kind)) {
            for (Map.Entry<String, String> e : showGroups.entrySet()) {
                String grp = e.getValue() == null ? "M3U Series" : e.getValue();
                if (categoryId == null || categoryId.equals(grp)) {
                    out.add(new Channel("m3useries|" + e.getKey(), e.getKey(), "", "", "",
                            XtreamClient.KIND_SERIES));
                }
            }
            return out;
        }
        List<Channel> list = byKind.get(kind);
        if (list == null) return out;
        for (Channel c : list) {
            String[] parts = c.id.split("\u0001", -1);
            String g = parts.length > 1 ? parts[1] : "";
            if (categoryId == null || categoryId.equals(g)) out.add(c);
        }
        return out;
    }

    @Override
    public String liveUrl(String streamId) {
        return urls.get(streamId);
    }

    @Override
    public String movieUrl(String streamId, String ext) {
        return urls.get(streamId);
    }

    @Override
    public String firstEpisodeUrl(String seriesId) throws Exception {
        if (xtream != null) return xtream.firstEpisodeUrl(seriesId);
        try {
            ensureLoaded();
        } catch (Exception ignored) {
            return null;
        }
        String show = seriesId.substring(seriesId.indexOf('|') + 1);
        java.util.LinkedHashMap<String, List<String[]>> seasons = shows.get(show);
        if (seasons == null || seasons.isEmpty()) return null;
        List<String[]> first = seasons.values().iterator().next();
        return first.isEmpty() ? null : urls.get(first.get(0)[2]);
    }

    @Override
    public JSONObject seriesInfo(String seriesId) throws Exception {
        if (xtream != null) return xtream.seriesInfo(seriesId);
        try {
            ensureLoaded();
        } catch (Exception ignored) {
            return null;
        }
        String show = seriesId.substring(seriesId.indexOf('|') + 1);
        java.util.LinkedHashMap<String, List<String[]>> seasons = shows.get(show);
        if (seasons == null) return null;
        JSONObject episodes = new JSONObject();
        try {
            for (Map.Entry<String, List<String[]>> e : seasons.entrySet()) {
                org.json.JSONArray list = new org.json.JSONArray();
                for (String[] ep : e.getValue()) {
                    list.put(new JSONObject()
                            .put("episode_num", Integer.parseInt(ep[0]))
                            .put("title", ep[1])
                            .put("id", ep[2])
                            .put("container_extension", "mp4"));
                }
                episodes.put(e.getKey(), list);
            }
            return new JSONObject().put("episodes", episodes);
        } catch (Exception ignored) {
            return null;
        }
    }

    @Override
    public String episodeUrl(String episodeId, String ext) {
        if (xtream != null && episodeId != null && !episodeId.startsWith("m3uep|")) {
            return xtream.episodeUrl(episodeId, ext);
        }
        return urls.get(episodeId);
    }

    @Override
    public org.json.JSONArray shortEpg(String streamId) {
        return null;
    }
}
