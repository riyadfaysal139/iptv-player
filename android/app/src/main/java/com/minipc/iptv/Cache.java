package com.minipc.iptv;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * In-memory warm cache: first categories and their first WARM_LIMIT items for
 * each tab, so switching tabs and returning is instant instead of re-fetching.
 */
public final class Cache {

    public static final int WARM_LIMIT = 100;

    private static final Map<String, List<Category>> CATEGORIES = new HashMap<>();
    private static final Map<String, List<Channel>> STREAMS = new HashMap<>();
    private static volatile boolean warming = false;

    private Cache() {
    }

    private static String key(String kind, String categoryId) {
        return kind + "|" + (categoryId == null ? "" : categoryId);
    }

    public static synchronized void clear() {
        CATEGORIES.clear();
        STREAMS.clear();
    }

    public static List<Category> categories(String kind) {
        List<Category> c = CATEGORIES.get(kind);
        return c == null ? null : new ArrayList<>(c);
    }

    public static void putCategories(String kind, List<Category> list) {
        CATEGORIES.put(kind, new ArrayList<>(list));
    }

    public static List<Channel> streams(String kind, String categoryId) {
        List<Channel> c = STREAMS.get(key(kind, categoryId));
        return c == null ? null : new ArrayList<>(c);
    }

    public static void putStreams(String kind, String categoryId, List<Channel> list) {
        STREAMS.put(key(kind, categoryId), new ArrayList<>(list));
    }

    /** Warms live/vod/series first category in the background, once per process. */
    public static void warm(final Source client) {
        if (warming) return;
        warming = true;
        new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            for (String kind : new String[]{XtreamClient.KIND_LIVE,
                    XtreamClient.KIND_VOD, XtreamClient.KIND_SERIES}) {
                try {
                    if (categories(kind) == null) {
                        List<Category> cats = client.categories(kind);
                        putCategories(kind, cats);
                        if (!cats.isEmpty()) {
                            List<Channel> items = client.streams(kind, cats.get(0).id);
                            if (items.size() > WARM_LIMIT) {
                                items = new ArrayList<>(items.subList(0, WARM_LIMIT));
                            }
                            putStreams(kind, cats.get(0).id, items);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }, "cache-warm").start();
    }
}
