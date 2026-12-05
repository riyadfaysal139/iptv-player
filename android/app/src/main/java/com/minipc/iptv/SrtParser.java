package com.minipc.iptv;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Minimal SRT parser for the VLSub overlay renderer. */
public final class SrtParser {

    public static class Cue {
        public final long startMs;
        public final long endMs;
        public final String text;

        Cue(long startMs, long endMs, String text) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.text = text;
        }
    }

    private static final Pattern TIME = Pattern.compile(
            "(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*"
                    + "(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})");

    private SrtParser() {
    }

    public static List<Cue> parse(String srt) {
        List<Cue> cues = new ArrayList<>();
        if (srt == null) return cues;
        String normalized = srt.replace("\r\n", "\n").replace('\r', '\n');
        for (String block : normalized.split("\n\\s*\n")) {
            String[] lines = block.split("\n");
            int timeLine = -1;
            Matcher m = null;
            for (int i = 0; i < lines.length; i++) {
                m = TIME.matcher(lines[i]);
                if (m.find()) {
                    timeLine = i;
                    break;
                }
            }
            if (timeLine < 0 || m == null) continue;
            long start = toMs(m.group(1), m.group(2), m.group(3), m.group(4));
            long end = toMs(m.group(5), m.group(6), m.group(7), m.group(8));
            StringBuilder text = new StringBuilder();
            for (int i = timeLine + 1; i < lines.length; i++) {
                if (text.length() > 0) text.append('\n');
                text.append(lines[i].replaceAll("<[^>]+>", ""));
            }
            if (text.length() > 0) cues.add(new Cue(start, end, text.toString().trim()));
        }
        return cues;
    }

    private static long toMs(String h, String m, String s, String frac) {
        long ms = Long.parseLong(frac);
        if (frac.length() == 1) ms *= 100;
        else if (frac.length() == 2) ms *= 10;
        return Long.parseLong(h) * 3600000L + Long.parseLong(m) * 60000L
                + Long.parseLong(s) * 1000L + ms;
    }
}
