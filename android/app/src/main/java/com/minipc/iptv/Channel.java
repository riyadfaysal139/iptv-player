package com.minipc.iptv;

public class Channel {
    public final String id;
    public final String name;
    public final String logo;
    public final String rating;
    public final String ext;
    public final String kind;

    public Channel(String id, String name, String logo, String rating, String ext, String kind) {
        this.id = id;
        this.name = name;
        this.logo = logo;
        this.rating = rating == null ? "" : rating;
        this.ext = ext == null ? "" : ext;
        this.kind = kind == null ? XtreamClient.KIND_LIVE : kind;
    }
}
