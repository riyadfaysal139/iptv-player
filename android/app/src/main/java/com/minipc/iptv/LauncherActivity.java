package com.minipc.iptv;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.common.BitMatrix;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Calendar;
import java.util.Locale;

/**
 * Minimal TV launcher: wallpaper, greeting, clock/date/weather, three frosted
 * pills, dock of tiles, and a status line with RAM, disk and Wi-Fi signal.
 * Also auto-plays the last channel when the screen comes on.
 */
public class LauncherActivity extends Activity {

    private static final String WEATHER_KEY = "weather_text";
    private static final String WEATHER_AT = "weather_at";
    private static final long WEATHER_TTL = 30 * 60 * 1000L;
    private static final int REQ_LOCATION = 42;

    private TextView appName;
    private TextView status;
    private TextView weather;
    private LinearLayout dockView;
    private ImageView remoteTileImage;
    private final Handler main = new Handler(Looper.getMainLooper());
    private WifiManager wifi;
    private ConnectivityManager cm;
    private SharedPreferences prefs;
    private long lastResumeAt;
    private long lastPauseElapsed;

    private final BroadcastReceiver netChange = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            updateStatus();
            refreshRemoteTile();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_launcher);

        prefs = getSharedPreferences("iptv", MODE_PRIVATE);
        appName = findViewById(R.id.appName);
        status = findViewById(R.id.vpnStatus);
        weather = findViewById(R.id.weather);
        dockView = findViewById(R.id.dock);
        wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);

        ((TextView) findViewById(R.id.greeting)).setText(greeting());
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION},
                    REQ_LOCATION);
        }

        findViewById(R.id.btnInputs).setOnClickListener(v ->
                toast(getString(R.string.not_available)));
        findViewById(R.id.btnNetwork).setOnClickListener(v -> showWifiEditor());
        findViewById(R.id.btnSettings).setOnClickListener(v ->
                startSafely(new Intent(Settings.ACTION_SETTINGS)));
        findViewById(R.id.btnAdd).setOnClickListener(v -> openAllApps());

        addTile("IPTV", "com.minipc.iptv", "com.minipc.iptv.MainActivity");
        addTile("YouTube", "org.smarttube.stable",
                "com.liskovsoft.smartyoutubetv2.tv.ui.main.SplashActivity");
        addRemoteTile();

        View all = LayoutInflater.from(this).inflate(R.layout.tile, dockView, false);
        ((ImageView) all.findViewById(R.id.image)).setImageResource(R.drawable.ic_apps);
        ((TextView) all.findViewById(R.id.label)).setText(R.string.all_apps);
        bindTile(all, getString(R.string.all_apps), this::openAllApps);
        dockView.addView(all);
    }

    @Override
    protected void onResume() {
        super.onResume();
        RemoteServer.track(this);
        RemoteServer.start();
        DailySync.schedule(this);
        registerReceiver(netChange, new IntentFilter("android.net.conn.CONNECTIVITY_CHANGE"));
        updateStatus();
        loadWeather();
        refreshRemoteTile();
        updateWifiIcon();
        if (dockView != null) {
            dockView.post(() -> {
                if (dockView.findFocus() == null && dockView.getChildCount() > 0) {
                    dockView.getChildAt(0).requestFocus();
                }
            });
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            unregisterReceiver(netChange);
        } catch (Exception ignored) {
        }
        lastResumeAt = System.currentTimeMillis();
        lastPauseElapsed = android.os.SystemClock.elapsedRealtime();
    }

    // ---------------- status: RAM / disk / Wi-Fi signal ----------------

    private void updateStatus() {
        int ramPct = ramPercent();
        int diskPct = diskPercent();
        String net = networkLabel();
        status.setText(String.format(Locale.US, "RAM %d%%  ·  Disk %d%%  ·  %s", ramPct, diskPct, net));
    }

    private int ramPercent() {
        ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        return (int) Math.round(100.0 * (mi.totalMem - mi.availMem) / mi.totalMem);
    }

    private int diskPercent() {
        StatFs fs = new StatFs(Environment.getDataDirectory().getAbsolutePath());
        long total = fs.getBlockCountLong() * fs.getBlockSizeLong();
        long free = fs.getAvailableBlocksLong() * fs.getBlockSizeLong();
        return total == 0 ? 0 : (int) Math.round(100.0 * (total - free) / total);
    }

    private String networkLabel() {
        NetworkInfo info = cm == null ? null : cm.getActiveNetworkInfo();
        if (info == null || !info.isConnected()) return getString(R.string.offline);
        if (info.getType() != ConnectivityManager.TYPE_WIFI) {
            return getString(R.string.ethernet);
        }
        int rssi = wifi == null ? -127 : wifi.getConnectionInfo().getRssi();
        int level = WifiManager.calculateSignalLevel(rssi, 4); // 0..3
        int pct = Math.max(0, Math.min(100, (rssi + 100) * 2));
        String bars = level >= 3 ? "||||" : level == 2 ? "|||" : level == 1 ? "||" : "|";
        return getString(R.string.wifi) + " " + bars + " " + pct + "%";
    }

    @SuppressWarnings("deprecation")
    private String detectSsid() {
        try {
            if (cm != null) {
                NetworkInfo ni = cm.getActiveNetworkInfo();
                if (ni != null && ni.getType() == ConnectivityManager.TYPE_WIFI) {
                    String extra = ni.getExtraInfo();
                    if (extra != null && !extra.isEmpty() && !extra.startsWith("<")) {
                        return extra.replace("\"", "");
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            android.net.wifi.WifiInfo info = wifi.getConnectionInfo();
            if (info != null) {
                String s = info.getSSID();
                if (s != null && !s.isEmpty() && !s.startsWith("<")) {
                    return s.replace("\"", "");
                }
                String bssid = info.getBSSID();
                if (bssid != null) {
                    java.util.List<android.net.wifi.ScanResult> scans = wifi.getScanResults();
                    if (scans != null) {
                        for (android.net.wifi.ScanResult r : scans) {
                            if (r != null && bssid.equalsIgnoreCase(r.BSSID)
                                    && r.SSID != null && !r.SSID.isEmpty()) {
                                return r.SSID;
                            }
                        }
                    }
                }
                int netId = info.getNetworkId();
                java.util.List<android.net.wifi.WifiConfiguration> cfgs =
                        wifi.getConfiguredNetworks();
                if (cfgs != null) {
                    for (android.net.wifi.WifiConfiguration c : cfgs) {
                        if (c != null && c.networkId == netId && c.SSID != null) {
                            return c.SSID.replace("\"", "");
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private String ssid() {
        if (wifi == null) return "Wi-Fi";
        String configured = prefs.getString("wifi_ssid", "");
        if (!configured.isEmpty()) return configured;
        String s = wifi.getConnectionInfo().getSSID();
        if (s == null) return "Wi-Fi";
        s = s.replace("\"", "");
        if (s.isEmpty() || s.startsWith("<")) return "";
        return s;
    }

    // ---------------- weather ----------------

    private void loadWeather() {
        long at = prefs.getLong(WEATHER_AT, 0);
        String cached = prefs.getString(WEATHER_KEY, "");
        if (!cached.isEmpty()) weather.setText(cached);
        if (System.currentTimeMillis() - at < WEATHER_TTL) return;

        new Thread(() -> {
            try {
                String url = "https://api.open-meteo.com/v1/forecast?latitude=23.8103"
                        + "&longitude=90.4125&current=temperature_2m,weather_code&timezone=auto";
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(c.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                JSONObject cur = new JSONObject(sb.toString()).getJSONObject("current");
                int t = (int) Math.round(cur.getDouble("temperature_2m"));
                int code = cur.optInt("weather_code", -1);
                String text = t + "\u00B0C  ·  " + condition(code);
                prefs.edit().putString(WEATHER_KEY, text)
                        .putLong(WEATHER_AT, System.currentTimeMillis()).apply();
                main.post(() -> weather.setText(text));
            } catch (Exception e) {
                // keep the cached line; weather is decoration, never an error surface
            }
        }, "weather").start();
    }

    private static String condition(int code) {
        if (code == 0) return "Clear";
        if (code <= 3) return "Partly cloudy";
        if (code <= 48) return "Fog";
        if (code <= 67) return "Rain";
        if (code <= 77) return "Snow";
        if (code <= 82) return "Showers";
        if (code <= 86) return "Snow showers";
        return "Thunderstorm";
    }

    // ---------------- Wi-Fi QR ----------------

    /** The QR lives inside the Wi-Fi pill as its leading icon. */
    private void updateWifiIcon() {
        ImageView qr = findViewById(R.id.wifiQr);
        if (qr == null) return;
        String name = ssid();
        if (name.isEmpty()) name = "Wi-Fi";
        String pass = prefs.getString("wifi_password", "");
        qr.setImageBitmap(qrBitmap(wifiPayload(name, pass), 0xFF2A211B, 0xFFE7D9C2));
    }

    private void showWifiEditor() {
        String ssid = ssid();
        String pass = prefs.getString("wifi_password", "");

        View view = LayoutInflater.from(this).inflate(R.layout.dialog_wifi_qr, null);
        ImageView qr = view.findViewById(R.id.qr);
        EditText ssidField = view.findViewById(R.id.ssid);
        EditText passField = view.findViewById(R.id.pass);
        ssidField.setText(ssid);
        passField.setText(pass);

        final Runnable draw = () -> {
            String name = ssidField.getText().toString().trim();
            if (name.isEmpty()) name = "Wi-Fi";
            qr.setImageBitmap(qrBitmap(wifiPayload(name, passField.getText().toString()),
                    0xFF2A211B, 0xFFE7D9C2));
        };
        draw.run();

        final Dialog dlg = new Dialog(this);
        view.findViewById(R.id.save).setOnClickListener(v -> {
            prefs.edit().putString("wifi_ssid", ssidField.getText().toString().trim())
                    .putString("wifi_password", passField.getText().toString()).apply();
            draw.run();
            updateWifiIcon();
            toast("QR updated");
        });
        view.findViewById(R.id.close).setOnClickListener(v -> dlg.dismiss());

        dlg.setContentView(view);
        dlg.show();
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(Gravity.CENTER);
        }
        view.post(() -> view.findViewById(R.id.close).requestFocus());
    }

    private static String wifiPayload(String ssid, String pass) {
        if (pass == null || pass.isEmpty()) {
            return "WIFI:T:WPA;S:" + ssid + ";;";
        }
        return "WIFI:T:WPA;S:" + ssid + ";P:" + pass + ";;";
    }

    private static Bitmap qrBitmap(String content) {
        return qrBitmap(content, Color.BLACK, Color.WHITE);
    }

    private static Bitmap qrBitmap(String content, int fg, int bg) {
        try {
            BitMatrix m = new MultiFormatWriter().encode(content, BarcodeFormat.QR_CODE, 520, 520);
            int w = m.getWidth(), h = m.getHeight();
            int[] px = new int[w * h];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    px[y * w + x] = m.get(x, y) ? fg : bg;
                }
            }
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
            bmp.setPixels(px, 0, w, 0, 0, w, h);
            return bmp;
        } catch (Exception e) {
            return null;
        }
    }

    // ---------------- auto-play last channel ----------------

    // ---------------- tiles ----------------

    private String greeting() {
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        if (hour < 12) return getString(R.string.good_morning);
        if (hour < 17) return getString(R.string.good_afternoon);
        if (hour < 22) return getString(R.string.good_evening);
        return getString(R.string.good_night);
    }

    /** The Wi-Fi QR lives in the dock like an app, on a small frosted card. */
    /** Second QR: the phone remote page served by this box. */
    private void addRemoteTile() {
        View tile = LayoutInflater.from(this).inflate(R.layout.tile_qr, dockView, false);
        remoteTileImage = tile.findViewById(R.id.qrImage);
        ((TextView) tile.findViewById(R.id.label)).setText("Remote");
        bindTile(tile, "Remote", this::showRemoteSheet);
        dockView.addView(tile);
        refreshRemoteTile();
    }

    private void refreshRemoteTile() {
        if (remoteTileImage == null) return;
        String url = RemoteServer.url();
        remoteTileImage.setImageBitmap(url == null ? null
                : qrBitmap(url, 0xFF241C16, 0xFFF0E6D6));
    }

    private void showRemoteSheet() {
        String url = RemoteServer.url();
        if (url == null) {
            toast("No network");
            return;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(32, 32, 32, 8);
        ImageView qr = new ImageView(this);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(460, 460);
        ip.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        qr.setLayoutParams(ip);
        qr.setImageBitmap(qrBitmap(url));
        box.addView(qr);
        TextView tv = new TextView(this);
        tv.setText(url);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(15);
        tv.setGravity(android.view.Gravity.CENTER);
        box.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("Phone remote")
                .setView(box)
                .setPositiveButton("Close", null)
                .show();
    }

    private void addTile(String label, String pkg, String cls) {
        View tile = LayoutInflater.from(this).inflate(R.layout.tile, dockView, false);
        ImageView image = tile.findViewById(R.id.image);
        try {
            image.setImageDrawable(getPackageManager().getApplicationIcon(pkg));
        } catch (PackageManager.NameNotFoundException e) {
            image.setImageResource(R.drawable.ic_apps);
        }
        ((TextView) tile.findViewById(R.id.label)).setText(label);
        bindTile(tile, label, () -> launch(pkg, cls));
        dockView.addView(tile);
    }

    private void bindTile(View tile, String label, Runnable action) {
        tile.setOnClickListener(v -> action.run());
        tile.setOnFocusChangeListener((v, focused) -> {
            v.animate().scaleX(focused ? 1.07f : 1f).scaleY(focused ? 1.07f : 1f)
                    .translationZ(focused ? 14f : 0f)
                    .setDuration(110).start();
            if (focused) appName.setText(label);
        });
    }

    private void launch(String pkg, String cls) {
        try {
            Intent i = new Intent();
            i.setClassName(pkg, cls);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            toast("Not installed: " + pkg);
        }
    }

    private void openAllApps() {
        startSafely(new Intent(this, AllAppsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void startSafely(Intent i) {
        try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            toast(getString(R.string.not_available));
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onBackPressed() {
        // HOME: Back must not leave the launcher.
    }
}
