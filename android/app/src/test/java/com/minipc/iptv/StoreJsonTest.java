package com.minipc.iptv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class StoreJsonTest {

    private Channel live() {
        return new Channel("20180", "BBC One", "http://logo/bbc.png", "",
                "", XtreamClient.KIND_LIVE);
    }

    private Channel movie() {
        return new Channel("55", "Avatar", "http://logo/av.jpg", "7.577",
                "mp4", XtreamClient.KIND_VOD);
    }

    @Test
    public void encodeDecodeRoundTripPreservesFields() {
        List<Channel> in = new ArrayList<>();
        in.add(live());
        in.add(movie());

        List<Channel> out = Store.decode(Store.encode(in));

        assertEquals(2, out.size());
        assertEquals("BBC One", out.get(0).name);
        assertEquals(XtreamClient.KIND_LIVE, out.get(0).kind);
        assertEquals("http://logo/bbc.png", out.get(0).logo);
        assertEquals("Avatar", out.get(1).name);
        assertEquals(XtreamClient.KIND_VOD, out.get(1).kind);
        assertEquals("7.577", out.get(1).rating);
        assertEquals("mp4", out.get(1).ext);
    }

    @Test
    public void decodeToleratesGarbage() {
        assertTrue(Store.decode("").isEmpty());
        assertTrue(Store.decode("not json").isEmpty());
        assertTrue(Store.decode(null).isEmpty());
    }

    @Test
    public void encodeEmptyListGivesEmptyArray() {
        assertEquals("[]", Store.encode(new ArrayList<>()));
    }
}
