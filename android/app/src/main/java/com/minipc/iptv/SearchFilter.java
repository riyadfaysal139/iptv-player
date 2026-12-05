package com.minipc.iptv;

/** Pure filtering logic, kept free of Android types so it can be unit-tested. */
public final class SearchFilter {

    private SearchFilter() {
    }

    public static boolean matches(String name, String query) {
        if (query == null) return false;
        String q = query.trim().toLowerCase(java.util.Locale.ROOT);
        if (q.isEmpty()) return false;
        if (name == null) return false;
        return name.toLowerCase(java.util.Locale.ROOT).contains(q);
    }
}
