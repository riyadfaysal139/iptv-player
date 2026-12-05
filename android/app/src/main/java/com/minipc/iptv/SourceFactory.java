package com.minipc.iptv;

import android.content.Context;

public final class SourceFactory {
    private SourceFactory() {
    }

    public static Source create(Context c) {
        PlaylistStore.Playlist p = PlaylistStore.active(c);
        if ("m3u".equalsIgnoreCase(p.type) || "m3ufile".equalsIgnoreCase(p.type)) {
            return new M3uSource(p.host);
        }
        return new XtreamClient(p.host, p.user, p.pass);
    }
}
