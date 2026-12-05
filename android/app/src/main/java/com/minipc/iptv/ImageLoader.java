package com.minipc.iptv;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Async logo/poster loader. Follows redirects manually (the provider's image
 * host 301s http -> https, which HttpURLConnection will not cross on its own)
 * and downsamples to keep TV memory flat.
 */
public class ImageLoader {

    private static final int TARGET_PX = 320;

    private final LruCache<String, Bitmap> cache;
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final Handler main = new Handler(Looper.getMainLooper());

    public ImageLoader() {
        int maxKb = (int) (Runtime.getRuntime().maxMemory() / 1024 / 8);
        cache = new LruCache<String, Bitmap>(Math.max(4096, maxKb)) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };
    }

    public void load(final String url, final ImageView view) {
        load(url, view, null);
    }

    /** Loads into a view and runs onDone on the main thread once painted. */
    public void load(final String url, final ImageView view, final Runnable onDone) {
        if (url == null || url.trim().isEmpty()) return;

        Bitmap cached = cache.get(url);
        if (cached != null) {
            view.setImageBitmap(cached);
            if (onDone != null) onDone.run();
            return;
        }

        pool.execute(() -> {
            Bitmap bmp = fetch(url);
            if (bmp != null) {
                cache.put(url, bmp);
                main.post(() -> {
                    view.setImageBitmap(bmp);
                    if (onDone != null) onDone.run();
                });
            }
        });
    }

    /** Decodes images into the cache without a view, so first paint is instant. */
    public void prefetch(final java.util.List<String> urls) {
        if (urls == null || urls.isEmpty()) return;
        pool.execute(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            int n = 0;
            for (String url : urls) {
                if (n++ >= 60) break;
                if (url == null || url.trim().isEmpty()) continue;
                if (cache.get(url) != null) continue;
                Bitmap bmp = fetch(url);
                if (bmp != null) cache.put(url, bmp);
            }
        });
    }

    private Bitmap fetch(String address) {
        String current = address;
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(current).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Linux; Android 9) IPTVPlayer/1.0");

                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String location = c.getHeaderField("Location");
                    if (location == null) return null;
                    current = new URL(new URL(current), location).toString();
                    continue;
                }
                if (code != 200) return null;

                try (InputStream in = c.getInputStream()) {
                    return decodeSampled(in);
                }
            } catch (Exception e) {
                return null;
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return null;
    }

    private Bitmap decodeSampled(InputStream in) {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        try {
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        } catch (Exception e) {
            return null;
        }
        byte[] data = bos.toByteArray();

        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        int sample = 1;
        int longest = Math.max(bounds.outWidth, bounds.outHeight);
        while (longest / sample > TARGET_PX) sample *= 2;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
    }
}
