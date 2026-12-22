package com.fruscio.launcher;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VersionsTest {
    @Test
    public void comparesNumerically() {
        assertTrue(Versions.isNewer("v1.0.0", "0.1.0-alpha-3"));
        assertTrue(Versions.isNewer("v1.10.0", "1.9.9"));
        assertTrue(Versions.isNewer("v1.0.1", "1.0"));
        assertFalse(Versions.isNewer("v1.0.0", "1.0.0"));
        assertFalse(Versions.isNewer("v1.0", "1.0.0"));
        assertFalse(Versions.isNewer("v0.9.0", "1.0.0"));
    }

    @Test
    public void skipsWhatMustNotBeDownloadedAgain() {
        assertTrue(Versions.wanted("v1.1.0", null, "v1.1.0", "v1.1.0"));
        assertTrue(Versions.wanted("v1.1.0", "1.0.0", null, null));
        assertFalse(Versions.wanted("v1.1.0", "1.0.0", "v1.1.0", null));
        assertFalse(Versions.wanted("v1.1.0", "1.0.0", null, "v1.1.0"));
        assertFalse(Versions.wanted("v1.1.0", "1.1.0", null, null));
    }
}
