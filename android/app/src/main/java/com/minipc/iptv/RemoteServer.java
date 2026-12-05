package com.minipc.iptv;

import android.app.Activity;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Tiny LAN remote: serves a phone web page and turns taps into D-pad keys for
 * the app that is currently in front (launcher, IPTV, player).
 */
public class RemoteServer {

    public static final int PORT = 8099;

    private static Activity current;
    private static volatile boolean started;

    public static synchronized void start() {
        if (started) return;
        started = true;
        new Thread(RemoteServer::loop, "lan-remote").start();
    }

    public static void track(Activity activity) {
        current = activity;
    }

    public static void untrack(Activity activity) {
        if (current == activity) current = null;
    }

    private static void loop() {
        try (ServerSocket server = new ServerSocket()) {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(PORT));
            while (true) {
                Socket socket = server.accept();
                new Thread(() -> handle(socket), "lan-remote-conn").start();
            }
        } catch (Exception ignored) {
        }
    }

    private static void handle(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(5000);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
            String line = in.readLine();
            if (line == null) return;
            String path = line.split(" ").length > 1 ? line.split(" ")[1] : "/";
            Map<String, String> q = query(path);
            int idx = path.indexOf('?');
            String route = idx < 0 ? path : path.substring(0, idx);

            String body;
            String type = "text/html; charset=utf-8";
            if (route.equals("/cmd")) {
                key(q.get("k"));
                body = "{\"ok\":true}";
                type = "application/json";
            } else if (route.equals("/app")) {
                String p = q.get("p");
                launch(p);
                body = "{\"ok\":true}";
                type = "application/json";
            } else {
                body = PAGE;
            }
            byte[] bytes = body.getBytes("UTF-8");
            OutputStream out = s.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + type
                    + "\r\nContent-Length: " + bytes.length
                    + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
            out.write(bytes);
            out.flush();
        } catch (Exception ignored) {
        }
    }

    private static Map<String, String> query(String path) {
        Map<String, String> out = new HashMap<>();
        int i = path.indexOf('?');
        if (i < 0) return out;
        for (String kv : path.substring(i + 1).split("&")) {
            String[] p = kv.split("=", 2);
            try {
                out.put(p[0], p.length > 1 ? URLDecoder.decode(p[1], "UTF-8") : "");
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static final Map<String, Integer> KEYS = new HashMap<>();

    static {
        KEYS.put("UP", KeyEvent.KEYCODE_DPAD_UP);
        KEYS.put("DOWN", KeyEvent.KEYCODE_DPAD_DOWN);
        KEYS.put("LEFT", KeyEvent.KEYCODE_DPAD_LEFT);
        KEYS.put("RIGHT", KeyEvent.KEYCODE_DPAD_RIGHT);
        KEYS.put("OK", KeyEvent.KEYCODE_DPAD_CENTER);
        KEYS.put("BACK", KeyEvent.KEYCODE_BACK);
        KEYS.put("HOME", KeyEvent.KEYCODE_HOME);
        KEYS.put("PLAY", KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        KEYS.put("VUP", KeyEvent.KEYCODE_VOLUME_UP);
        KEYS.put("VDOWN", KeyEvent.KEYCODE_VOLUME_DOWN);
        KEYS.put("MUTE", KeyEvent.KEYCODE_VOLUME_MUTE);
    }

    private static void key(final String name) {
        final Activity a = current;
        if (name == null || a == null) return;
        a.runOnUiThread(() -> {
            try {
                int dir = 0;
                switch (name) {
                    case "UP": dir = android.view.View.FOCUS_UP; break;
                    case "DOWN": dir = android.view.View.FOCUS_DOWN; break;
                    case "LEFT": dir = android.view.View.FOCUS_LEFT; break;
                    case "RIGHT": dir = android.view.View.FOCUS_RIGHT; break;
                    default: break;
                }
                android.view.View root = a.getWindow().getDecorView();
                android.view.View focused = root.findFocus();
                if (dir != 0) {
                    if (focused != null) {
                        android.view.View next = focused.focusSearch(dir);
                        if (next != null) next.requestFocus(dir);
                    }
                    return;
                }
                switch (name) {
                    case "OK":
                        if (focused != null) focused.performClick();
                        break;
                    case "BACK":
                        a.onBackPressed();
                        break;
                    case "HOME":
                        android.content.Intent home = new android.content.Intent(a, LauncherActivity.class);
                        home.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                        a.startActivity(home);
                        break;
                    case "PLAY":
                        a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
                        a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
                        break;
                    case "VUP":
                    case "VDOWN":
                    case "MUTE": {
                        Integer code = KEYS.get(name);
                        if (code != null) {
                            a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
                            a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
                        }
                        break;
                    }
                    default:
                        break;
                }
            } catch (Exception ignored) {
            }
        });
    }

    private static void launch(String target) {
        final Activity a = current;
        if (a == null || target == null) return;
        final String cls;
        final String pkg;
        if (target.equals("youtube")) {
            pkg = "org.smarttube.stable";
            cls = "com.liskovsoft.smartyoutubetv2.tv.ui.main.SplashActivity";
        } else {
            pkg = "com.minipc.iptv";
            cls = "com.minipc.iptv.MainActivity";
        }
        a.runOnUiThread(() -> {
            try {
                android.content.Intent i = new android.content.Intent();
                i.setClassName(pkg, cls);
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                a.startActivity(i);
            } catch (Exception ignored) {
            }
        });
    }

    public static String url() {
        String ip = localIp();
        return ip == null ? null : "http://" + ip + ":" + PORT + "/";
    }

    public static String localIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String host = addr.getHostAddress();
                        if (host != null && !host.startsWith("127.")) return host;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static final String PAGE = "<!doctype html><html><head>"
            + "<meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"
            + "<title>TV Remote</title><style>"
            + "body{margin:0;background:#111;color:#eee;font-family:system-ui,sans-serif;"
            + "display:flex;flex-direction:column;align-items:center;padding:18px;user-select:none}"
            + "h1{font-size:18px;font-weight:600;opacity:.8;margin:6px 0 18px}"
            + ".pad{display:grid;grid-template-columns:repeat(3,84px);grid-template-rows:repeat(3,84px);gap:10px}"
            + "button{background:#2a2a2a;color:#eee;border:1px solid #3a3a3a;border-radius:16px;"
            + "font-size:20px;font-weight:600}"
            + "button:active{background:#3a3a3a}"
            + ".wide{display:grid;grid-template-columns:repeat(3,1fr);gap:10px;margin-top:16px;width:100%;max-width:520px}"
            + ".wide button{height:56px;font-size:14px}"
            + ".apps{display:flex;gap:10px;margin-top:12px;width:100%;max-width:520px}"
            + ".apps button{flex:1;height:54px;font-size:14px}"
            + "</style></head><body><h1>Mi Box Remote</h1>"
            + "<div class=pad>"
            + "<span></span><button onclick=\"k('UP')\">&#9650;</button><span></span>"
            + "<button onclick=\"k('LEFT')\">&#9664;</button>"
            + "<button onclick=\"k('OK')\">OK</button>"
            + "<button onclick=\"k('RIGHT')\">&#9654;</button>"
            + "<span></span><button onclick=\"k('DOWN')\">&#9660;</button><span></span>"
            + "</div>"
            + "<div class=wide>"
            + "<button onclick=\"k('BACK')\">Back</button>"
            + "<button onclick=\"k('HOME')\">Home</button>"
            + "<button onclick=\"k('PLAY')\">Play/Pause</button>"
            + "<button onclick=\"k('VUP')\">Vol +</button>"
            + "<button onclick=\"k('MUTE')\">Mute</button>"
            + "<button onclick=\"k('VDOWN')\">Vol -</button>"
            + "</div>"
            + "<div class=apps>"
            + "<button onclick=\"a('iptv')\">IPTV</button>"
            + "<button onclick=\"a('youtube')\">SmartTube</button>"
            + "</div>"
            + "<script>function k(x){fetch('/cmd?k='+x)}function a(x){fetch('/app?p='+x)}</script>"
            + "</body></html>";
}
