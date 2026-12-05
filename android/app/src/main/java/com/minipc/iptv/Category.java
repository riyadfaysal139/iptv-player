package com.minipc.iptv;

public class Category {
    public final String id;
    public final String name;
    /** Parent category id when the provider ships a taxonomy; null for roots. */
    public final String parent;

    public Category(String id, String name) {
        this(id, name, null);
    }

    public Category(String id, String name, String parent) {
        this.id = id;
        this.name = name;
        this.parent = parent;
    }
}
