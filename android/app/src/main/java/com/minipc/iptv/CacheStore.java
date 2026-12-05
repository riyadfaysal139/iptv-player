package com.minipc.iptv;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * Tiny disk snapshot store: one JSON file per artefact, wrapped with a
 * timestamp, written atomically (tmp + fsync + rename) so a crash can never
 * leave a half-written cache behind.
 */
public final class CacheStore {

    private final File dir;

    public CacheStore(Context c) {
        dir = new File(c.getFilesDir(), "cache");
        if (!dir.exists()) dir.mkdirs();
    }

    private File file(String name) {
        return new File(dir, name);
    }

    public static void clear(Context c) {
        File dir = new File(c.getFilesDir(), "cache");
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) f.delete();
    }

    public synchronized void put(String name, JSONArray data) {
        JSONObject wrapper = new JSONObject();
        try {
            wrapper.put("t", System.currentTimeMillis());
            wrapper.put("d", data);
        } catch (Exception ignored) {
        }
        File tmp = new File(dir, name + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(wrapper.toString().getBytes("UTF-8"));
            out.getFD().sync();
        } catch (Exception ignored) {
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(file(name));
    }

    public synchronized JSONArray get(String name, long maxAgeMs) {
        File f = file(name);
        if (!f.exists() || f.length() == 0) return null;
        try {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            try (FileInputStream in = new FileInputStream(f)) {
                int n;
                while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
            }
            JSONObject o = new JSONObject(new String(buf, 0, off, "UTF-8"));
            if (maxAgeMs > 0 && System.currentTimeMillis() - o.optLong("t") > maxAgeMs) return null;
            return o.optJSONArray("d");
        } catch (Exception e) {
            return null;
        }
    }
}
