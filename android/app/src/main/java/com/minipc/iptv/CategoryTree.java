package com.minipc.iptv;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Providers that ship a taxonomy (parent_id) get their children listed right
 * after the parent and named "Parent · Child". Flat catalogs come back untouched,
 * which is what most Xtream providers send.
 */
public final class CategoryTree {

    private CategoryTree() {
    }

    public static List<Category> organise(List<Category> in) {
        if (in == null || in.isEmpty()) return in;
        Map<String, Category> byId = new HashMap<>();
        for (Category c : in) if (c.id != null) byId.put(c.id, c);

        boolean anyParent = false;
        for (Category c : in) {
            if (c.parent != null && !c.parent.isEmpty() && !"0".equals(c.parent)
                    && byId.containsKey(c.parent)) {
                anyParent = true;
                break;
            }
        }
        if (!anyParent) return in;

        List<Category> out = new ArrayList<>();
        Set<String> placed = new HashSet<>();
        for (Category c : in) {
            boolean root = c.parent == null || c.parent.isEmpty() || "0".equals(c.parent)
                    || !byId.containsKey(c.parent);
            if (!root || placed.contains(c.id)) continue;
            out.add(c);
            placed.add(c.id);
            for (Category kid : in) {
                if (placed.contains(kid.id)) continue;
                if (c.id != null && c.id.equals(kid.parent)) {
                    out.add(new Category(kid.id, c.name + " · " + kid.name, kid.parent));
                    placed.add(kid.id);
                }
            }
        }
        for (Category c : in) if (!placed.contains(c.id)) out.add(c);
        return out;
    }
}
