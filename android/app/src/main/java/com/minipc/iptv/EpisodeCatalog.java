package com.minipc.iptv;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Walks a provider episode map (season -> episodes, in the order the API
 * returns them) and finds the episode after a given label, crossing seasons.
 */
public final class EpisodeCatalog {

    private EpisodeCatalog() {
    }

    public static String label(String season, JSONObject ep) {
        return "S" + season + "E" + ep.optString("episode_num") + " · "
                + ep.optString("title");
    }

    /** {label, id, container_extension} of the next episode, or null. */
    public static String[] nextAfter(JSONObject episodes, String currentLabel) {
        if (episodes == null || currentLabel == null) return null;
        JSONArray names = episodes.names();
        if (names == null) return null;
        boolean seen = false;
        for (int i = 0; i < names.length(); i++) {
            String season = names.optString(i);
            JSONArray list = episodes.optJSONArray(season);
            if (list == null) continue;
            for (int j = 0; j < list.length(); j++) {
                JSONObject ep = list.optJSONObject(j);
                if (ep == null) continue;
                String label = label(season, ep);
                if (seen) {
                    return new String[]{label, ep.optString("id"),
                            ep.optString("container_extension", "mkv")};
                }
                if (label.equals(currentLabel)) seen = true;
            }
        }
        return null;
    }
}
