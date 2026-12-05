package com.minipc.iptv;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SearchFilterTest {

    @Test
    public void matchesSubstringCaseInsensitive() {
        assertTrue(SearchFilter.matches("BD | Zee Bangla FHD", "bangla"));
        assertTrue(SearchFilter.matches("Avatar: The Way of Water", "AVATAR"));
        assertTrue(SearchFilter.matches("Sky Sports", "sports"));
    }

    @Test
    public void matchesIgnoresSurroundingWhitespace() {
        assertTrue(SearchFilter.matches("Discovery World", "  world  "));
    }

    @Test
    public void emptyQueryMatchesNothing() {
        assertFalse(SearchFilter.matches("Anything", ""));
        assertFalse(SearchFilter.matches("Anything", "   "));
        assertFalse(SearchFilter.matches("Anything", null));
    }

    @Test
    public void nullOrMissingNameNeverMatches() {
        assertFalse(SearchFilter.matches(null, "anything"));
    }

    @Test
    public void noMatchWhenAbsent() {
        assertFalse(SearchFilter.matches("BBC One", "netflix"));
    }
}
