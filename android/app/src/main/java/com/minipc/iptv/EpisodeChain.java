package com.minipc.iptv;

import java.util.List;

/** Pick the next episode across a flat list that spans seasons. */
public final class EpisodeChain {
    private EpisodeChain() {
    }

    /** Index of the episode after {@code current}, or -1 at the end / if unknown. */
    public static int nextIndex(List<String> labels, String current) {
        if (labels == null || current == null) return -1;
        int at = labels.indexOf(current);
        if (at < 0) return -1;
        return at + 1 < labels.size() ? at + 1 : -1;
    }
}
