package com.minipc.iptv;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Keyless OpenSubtitles access using the same XML-RPC protocol VLSub (the VLC
 * extension) speaks: anonymous LogIn with a registered user agent, no API key.
 */
public class VlsubClient {

    private static final String ENDPOINT = "https://api.opensubtitles.org/xml-rpc";
    private static final String USER_AGENT = "VLSub 0.10.2";
    private static final int SEARCH_LIMIT = 20;

    private String token;
    private long tokenAt;

    private static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private String call(String method, String paramsXml) throws Exception {
        String body = "<?xml version=\"1.0\"?><methodCall><methodName>" + method
                + "</methodName><params>" + paramsXml + "</params></methodCall>";

        HttpURLConnection c = (HttpURLConnection) new URL(ENDPOINT).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(45000);
        c.setRequestProperty("Content-Type", "text/xml");
        c.setRequestProperty("User-Agent", USER_AGENT);
        try (OutputStream out = c.getOutputStream()) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        }
        try (InputStream in = c.getInputStream()) {
            return readAll(in);
        } finally {
            c.disconnect();
        }
    }

    public synchronized String login() throws Exception {
        if (token != null && System.currentTimeMillis() - tokenAt < 600_000) return token;
        String params =
                param(str("")) + param(str("")) + param(str("en")) + param(str(USER_AGENT));
        String resp = call("LogIn", params);
        Object parsed = parse(resp);
        if (parsed instanceof Map) {
            Object t = ((Map<?, ?>) parsed).get("token");
            if (t != null && !String.valueOf(t).isEmpty()) {
                token = String.valueOf(t);
                tokenAt = System.currentTimeMillis();
                return token;
            }
        }
        throw new Exception("OpenSubtitles login failed");
    }

    /** Returns subtitles for a title query, best match first. */
    public List<Map<String, String>> search(String query) throws Exception {
        String tok = login();
        String searchParams = "<param><value><array><data><value><struct>"
                + "<member><name>query</name><value><string>" + xml(clean(query))
                + "</string></value></member>"
                + "<member><name>sublanguageid</name><value><string>all</string></value></member>"
                + "</struct></value></data></array></value></param>"
                + "<param><value><struct>"
                + "<member><name>limit</name><value><int>" + SEARCH_LIMIT + "</int></value></member>"
                + "</struct></value></param>";
        String resp = call("SearchSubtitles", param(str(tok)) + searchParams);
        Object parsed = parse(resp);
        List<Map<String, String>> out = new ArrayList<>();
        if (parsed instanceof Map) {
            Object data = ((Map<?, ?>) parsed).get("data");
            if (data instanceof List) {
                for (Object row : (List<?>) data) {
                    if (row instanceof Map) {
                        Map<?, ?> m = (Map<?, ?>) row;
                        Map<String, String> item = new HashMap<>();
                        for (Map.Entry<?, ?> e : m.entrySet()) {
                            item.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                        }
                        out.add(item);
                    }
                }
            }
        }
        return out;
    }

    /** Downloads and decodes a subtitle file to UTF-8 SRT text. */
    public String fetch(String downloadLink) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(downloadLink).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        c.setRequestProperty("User-Agent", USER_AGENT);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream raw = c.getInputStream()) {
            InputStream in = raw;
            if (raw.markSupported()) raw.mark(2);
            byte[] head = new byte[2];
            int n = raw.read(head);
            if (n == 2 && (head[0] & 0xff) == 0x1f && (head[1] & 0xff) == 0x8b) {
                in = new GZIPInputStream(new ByteArrayInputStream(concat(head, readAllBytes(raw))));
            } else {
                bos.write(head, 0, Math.max(0, n));
                in = raw;
            }
            byte[] rest = readAllBytes(in);
            bos.write(rest);
        } finally {
            c.disconnect();
        }
        return decodeText(bos.toByteArray());
    }

    private static String decodeText(byte[] data) {
        try {
            String utf8 = new String(data, StandardCharsets.UTF_8);
            if (!utf8.contains("\uFFFD")) return utf8;
        } catch (Exception ignored) {
        }
        for (String cs : new String[]{"windows-1256", "windows-1251", "ISO-8859-1"}) {
            try {
                return new String(data, Charset.forName(cs));
            } catch (Exception ignored) {
            }
        }
        return new String(data, StandardCharsets.ISO_8859_1);
    }

    static String clean(String name) {
        if (name == null) return "";
        String s = name;
        s = s.replaceAll("(?i)\\b(4k|8k|uhd|fhd|hevc|x265|h265|x264|h264|aac)\\b", " ");
        s = s.replaceAll("(?i)\\b\\d{3,4}p\\b", " ");
        s = s.replaceAll("(?i)\\b(web|webrip|web-dl|webdl|bluray|brrip|bdrip|dvdrip|xvid|divx|amzn|dsnp|nf)\\b", " ");
        s = s.replaceAll("(?i)^(uk|us|ca|in|bd|pk|ar|fr|de|es|it)-\\s*", "");
        s = s.replaceAll("[:|•·]+", " ");
        s = s.replaceAll("\\s{2,}", " ").trim();
        return s;
    }

    // ---------- XML-RPC plumbing ----------

    private static String param(String value) {
        return "<param>" + value + "</param>";
    }

    private static String str(String v) {
        return "<value><string>" + xml(v == null ? "" : v) + "</string></value>";
    }

    private static Object parse(String xmlText) throws Exception {
        XmlPullParser p = Xml.newPullParser();
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
        p.setInput(new ByteArrayInputStream(xmlText.getBytes(StandardCharsets.UTF_8)), "UTF-8");
        int ev = p.getEventType();
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG && "value".equals(p.getName())) {
                return readValue(p);
            }
            ev = p.next();
        }
        return null;
    }

    private static Object readValue(XmlPullParser p) throws Exception {
        int ev = p.nextTag();
        if (ev == XmlPullParser.END_TAG) return "";
        String tag = p.getName();
        if ("struct".equals(tag)) {
            Map<String, Object> map = new HashMap<>();
            while (true) {
                if (p.nextTag() != XmlPullParser.START_TAG) break;
                if (p.getName().equals("member")) {
                    String name = null;
                    Object value = null;
                    while (true) {
                        if (p.nextTag() != XmlPullParser.START_TAG) break;
                        if ("name".equals(p.getName())) {
                            name = p.nextText();
                        } else if ("value".equals(p.getName())) {
                            value = readValue(p);
                        }
                    }
                    if (name != null) map.put(name, value);
                }
                if (p.getEventType() == XmlPullParser.END_TAG
                        && "struct".equals(p.getName())) break;
            }
            p.nextTag(); // </value>
            return map;
        }
        if ("array".equals(tag)) {
            List<Object> list = new ArrayList<>();
            while (true) {
                if (p.nextTag() != XmlPullParser.START_TAG) break;
                if ("data".equals(p.getName())) continue;
                list.add(readValue(p));
            }
            p.nextTag(); // </value>
            return list;
        }

        String text = p.nextText();
        p.nextTag(); // </value>
        if ("int".equals(tag) || "i4".equals(tag)) {
            try { return Integer.parseInt(text.trim()); } catch (Exception e) { return 0; }
        }
        if ("double".equals(tag)) {
            try { return Double.parseDouble(text.trim()); } catch (Exception e) { return 0.0; }
        }
        if ("boolean".equals(tag)) return "1".equals(text.trim());
        return text;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    static String readAll(InputStream in) throws Exception {
        return new String(readAllBytes(in), StandardCharsets.UTF_8);
    }

    static byte[] readAllBytes(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
