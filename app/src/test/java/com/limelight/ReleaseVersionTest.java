package com.limelight;

import org.junit.Test;
import static org.junit.Assert.*;

public class ReleaseVersionTest {
    @Test public void comparesReleaseTagToInstalledXrVersion() {
        assertTrue(ReleaseVersion.newer("v0.10", "12.1-xr0.9"));
        assertTrue(ReleaseVersion.newer("v0.8.1", "12.1-xr0.8"));
        assertFalse(ReleaseVersion.newer("v0.8.0", "12.1-xr0.8"));
        assertFalse(ReleaseVersion.newer("v0.8", "12.1-xr0.9"));
        assertFalse(ReleaseVersion.newer("v0.9-beta", "12.1-xr0.8"));
        assertFalse(ReleaseVersion.newer("../v1.0", "12.1-xr0.8"));
        assertFalse(ReleaseVersion.newer("v0.9", "unknown"));
    }
}
