package com.minipc.iptv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class SrtParserTest {

    @Test
    public void parsesCuesWithCommaAndDotSeparators() {
        String srt = "1\n00:00:48,917 --> 00:00:49,917\nCome on, Bro.\n\n"
                + "2\n00:01:13.500 --> 00:01:14,000\n<i>Hey</i>, watch it.\n";
        List<SrtParser.Cue> cues = SrtParser.parse(srt);
        assertEquals(2, cues.size());
        assertEquals(48917L, cues.get(0).startMs);
        assertEquals(49917L, cues.get(0).endMs);
        assertEquals("Come on, Bro.", cues.get(0).text);
        assertEquals(73500L, cues.get(1).startMs);
        assertEquals("Hey, watch it.", cues.get(1).text); // tags stripped
    }

    @Test
    public void toleratesCrlfAndGarbage() {
        String crlf = "1\r\n00:00:01,000 --> 00:00:02,000\r\nhello\r\n";
        assertEquals(1, SrtParser.parse(crlf).size());
        assertTrue(SrtParser.parse("").isEmpty());
        assertTrue(SrtParser.parse(null).isEmpty());
        assertTrue(SrtParser.parse("not a subtitle").isEmpty());
    }

    @Test
    public void multipleLinesJoin() {
        String srt = "1\n00:00:01,000 --> 00:00:03,000\nline one\nline two\n";
        assertEquals("line one\nline two", SrtParser.parse(srt).get(0).text);
    }
}
