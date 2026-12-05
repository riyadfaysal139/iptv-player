package com.minipc.iptv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/** Desktop parity: sources you can add, switch between and remove. */
public class SettingsActivity extends Activity {

    private LinearLayout list;
    private TextView syncInfo;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().getDecorView().setBackgroundColor(Theme.bg(this));

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(56), dp(40), dp(56), dp(40));
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("Settings");
        title.setTextColor(Theme.ink(this));
        title.setTextSize(30);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(title);

        TextView sources = new TextView(this);
        sources.setText("PLAYLISTS");
        sources.setTextColor(0xFF9C8C7C);
        sources.setTextSize(13);
        sources.setPadding(0, dp(28), 0, dp(10));
        root.addView(sources);

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list);

        syncInfo = new TextView(this);
        syncInfo.setTextColor(Theme.dim(this));
        syncInfo.setTextSize(13);
        syncInfo.setPadding(0, dp(22), 0, dp(4));
        root.addView(syncInfo);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, dp(24), 0, 0);
        root.addView(actions);
        actions.addView(button("Share screen", this::startScreenShare));
        actions.addView(button("Check for updates", this::checkUpdates));
        actions.addView(button("Add playlist", this::showAddDialog));
        actions.addView(button("Delete active", this::deleteActive));
        actions.addView(button("Clear cache", () -> {
            Cache.clear();
            CacheStore.clear(this);
            toast("Cache cleared");
        }));
        actions.addView(button("Refresh catalog", () -> {
            Cache.clear();
            CacheStore.clear(this);
            // Hand the reload to MainActivity: clearing the cache alone left
            // its in-memory lists and the visible grid untouched, so the
            // button appeared to do nothing.
            getSharedPreferences("iptv", MODE_PRIVATE).edit()
                    .putLong("last_daily_sync", System.currentTimeMillis())
                    .putLong("refresh_requested_at", System.currentTimeMillis())
                    .apply();
            renderSyncInfo();
            toast("Refreshing catalog…");
            finish();
        }));
        actions.addView(button(Theme.light(this) ? "Theme: Light" : "Theme: Dark", () -> {
            Theme.setLight(this, !Theme.light(this));
            toast(Theme.light(this) ? "Light theme" : "Dark theme");
            recreate();
        }));
        actions.addView(button("Add M3U", this::showAddM3uDialog));
        actions.addView(button("Add M3U file", this::showAddM3uFileDialog));
        actions.addView(button("Downloads", () ->
                startActivity(new Intent(this, DownloadsActivity.class))));
        actions.addView(button("System settings", () ->
                startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS))));
        actions.addView(button("Back", this::finish));

        if (android.os.Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    android.Manifest.permission.READ_EXTERNAL_STORAGE}, 7);
        }
        setContentView(scroll);
        renderSyncInfo();
        render();
    }

    /** Desktop's daily sync shows its age; here the cache itself is the record. */
    private void renderSyncInfo() {
        java.io.File dir = new java.io.File(getFilesDir(), "cache");
        java.io.File[] files = dir.listFiles();
        int n = files == null ? 0 : files.length;
        long newest = 0;
        if (files != null) {
            for (java.io.File f : files) newest = Math.max(newest, f.lastModified());
        }
        String when = newest == 0 ? "never"
                : android.text.format.DateFormat.format("HH:mm", newest).toString();
        long daily = getSharedPreferences("iptv", MODE_PRIVATE)
                .getLong("last_daily_sync", 0);
        String dailyText = daily == 0 ? "scheduled daily"
                : "last daily refresh "
                + android.text.format.DateFormat.format("dd MMM HH:mm", daily);
        syncInfo.setText("Catalog cache: " + n + " items · last sync " + when
                + "\nDaily refresh: " + dailyText);
    }

    private void render() {
        list.removeAllViews();
        List<PlaylistStore.Playlist> all = PlaylistStore.all(this);
        int active = PlaylistStore.activeIndex(this);
        for (int i = 0; i < all.size(); i++) {
            PlaylistStore.Playlist p = all.get(i);
            TextView row = new TextView(this);
            row.setText((i == active ? "● " : "○ ") + p.label() + "   " + p.host);
            row.setTextColor(i == active ? Theme.ink(this) : Theme.dim(this));
            row.setTextSize(17);
            row.setPadding(dp(16), dp(14), dp(16), dp(14));
            row.setBackgroundResource(android.R.drawable.list_selector_background);
            row.setFocusable(true);
            row.setClickable(true);
            final int index = i;
            row.setOnClickListener(v -> {
                PlaylistStore.setActive(this, index, true);
                toast("Switched to " + p.label());
                render();
                restartApp();
            });
            list.addView(row);
        }
    }

    private void restartApp() {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(i);
        finish();
    }

    private void showAddDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(16), dp(24), 0);
        EditText name = field("Name (e.g. Home, Backup)", false);
        EditText host = field("http://host:port", false);
        EditText user = field("Username", false);
        EditText pass = field("Password", true);
        box.addView(name);
        box.addView(host);
        box.addView(user);
        box.addView(pass);

        new AlertDialog.Builder(this)
                .setTitle("Add playlist")
                .setView(box)
                .setPositiveButton("Save", (d, w) -> {
                    String h = host.getText().toString().trim();
                    if (h.isEmpty()) {
                        toast("Host is required");
                        return;
                    }
                    PlaylistStore.add(this, new PlaylistStore.Playlist(
                            name.getText().toString().trim(), h,
                            user.getText().toString().trim(),
                            pass.getText().toString()));
                    render();
                    toast("Playlist added");
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Desktop parity: check a JSON release manifest and offer the download. */
    private static final int REQ_CAPTURE = 11;

    /** MediaProjection consent, then the MJPEG server on :8100. */
    private void startScreenShare() {
        if (ScreenShareService.isRunning()) {
            toast("Already sharing — open the URL in Safari");
            showShareUrl();
            return;
        }
        android.media.projection.MediaProjectionManager mpm =
                (android.media.projection.MediaProjectionManager)
                        getSystemService(MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    private void showShareUrl() {
        String ip = null;
        try {
            for (java.net.NetworkInterface ni : java.util.Collections.list(
                    java.net.NetworkInterface.getNetworkInterfaces())) {
                for (java.net.InetAddress a : java.util.Collections.list(ni.getInetAddresses())) {
                    if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address) {
                        ip = a.getHostAddress();
                        break;
                    }
                }
                if (ip != null) break;
            }
        } catch (Exception ignored) {
        }
        new AlertDialog.Builder(this)
                .setTitle("Screen sharing")
                .setMessage("Open in Safari:\n\nhttp://" + ip + ":8100/\n\n"
                        + "Single snapshot: http://" + ip + ":8100/snap.jpg\n\n"
                        + "Reachable from the TV LAN and over the WireGuard tunnel.")
                .setPositiveButton("OK", null)
                .show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            ScreenShareService.start(this, resultCode, data);
            toast("Sharing screen on :8100");
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed(this::showShareUrl, 800);
        } else if (requestCode == REQ_CAPTURE) {
            toast("Screen sharing cancelled");
        }
    }

    private void checkUpdates() {
        final String url = getSharedPreferences("iptv", MODE_PRIVATE)
                .getString("update_url",
                        "http://192.168.3.4:8765/update.json");
        toast("Checking " + url);
        new Thread(() -> {
            try {
                final Updates.Result r = Updates.check(this, url);
                runOnUiThread(() -> {
                    if (!r.available) {
                        toast("Up to date (" + Updates.currentVersion(this) + ")");
                        return;
                    }
                    new AlertDialog.Builder(this)
                            .setTitle("Update available · " + r.version)
                            .setMessage(r.notes.isEmpty() ? "A newer build is available."
                                    : r.notes)
                            .setPositiveButton("Download", (d, w) -> {
                                if (r.url.isEmpty()) {
                                    toast("Manifest has no download URL");
                                    return;
                                }
                                startActivity(new Intent(Intent.ACTION_VIEW,
                                        android.net.Uri.parse(r.url)));
                            })
                            .setNegativeButton("Later", null)
                            .show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> toast("Update check failed: " + e.getMessage()));
            }
        }, "update-check").start();
    }

    private void showAddM3uFileDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(16), dp(24), 0);
        EditText name = field("Name", false);
        EditText path = field("/sdcard/Download/list.m3u", false);
        box.addView(name);
        box.addView(path);
        new AlertDialog.Builder(this)
                .setTitle("Add local M3U file")
                .setView(box)
                .setPositiveButton("Save", (d, w) -> {
                    String file = path.getText().toString().trim();
                    if (file.isEmpty()) {
                        toast("Path is required");
                        return;
                    }
                    PlaylistStore.Playlist p = new PlaylistStore.Playlist(
                            name.getText().toString().trim(), file, "", "");
                    p.type = "m3ufile";
                    PlaylistStore.add(this, p);
                    render();
                    toast("Local playlist added");
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showAddM3uDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(16), dp(24), 0);
        EditText name = field("Name (e.g. Backup M3U)", false);
        EditText link = field("http://host/get.php?...&type=m3u_plus", false);
        box.addView(name);
        box.addView(link);
        new AlertDialog.Builder(this)
                .setTitle("Add M3U playlist")
                .setView(box)
                .setPositiveButton("Save", (d, w) -> {
                    String u = link.getText().toString().trim();
                    if (!u.startsWith("http")) {
                        toast("Playlist URL is required");
                        return;
                    }
                    PlaylistStore.Playlist p = new PlaylistStore.Playlist(
                            name.getText().toString().trim(), u, "", "");
                    p.type = "m3u";
                    PlaylistStore.add(this, p);
                    render();
                    toast("M3U playlist added");
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private EditText field(String hint, boolean password) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setTextColor(Color.WHITE);
        e.setHintTextColor(0xFF9C8C7C);
        e.setSingleLine(true);
        e.setInputType(password
                ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_CLASS_TEXT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        e.setLayoutParams(lp);
        return e;
    }

    private void deleteActive() {
        if (PlaylistStore.all(this).size() <= 1) {
            toast("Keep at least one playlist");
            return;
        }
        PlaylistStore.removeActive(this);
        render();
        restartApp();
    }

    private Button button(String text, Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(12);
        lp.topMargin = dp(8);
        b.setLayoutParams(lp);
        b.setGravity(Gravity.CENTER);
        return b;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
