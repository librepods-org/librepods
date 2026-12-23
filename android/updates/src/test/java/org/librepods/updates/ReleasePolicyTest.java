package org.librepods.updates;
import org.junit.Test;
import static org.junit.Assert.*;

public class ReleasePolicyTest {
    @Test public void openOnlyWhenWatchSupportsItAndLatestTransferIsVerified() {
        assertFalse(ReleasePolicy.canOpenInstaller(1007,1008,1008));
        assertFalse(ReleasePolicy.canOpenInstaller(1008,0,1009));
        assertFalse(ReleasePolicy.canOpenInstaller(1008,1008,1008));
        assertFalse(ReleasePolicy.canOpenInstaller(1008,1009,1010));
        assertTrue(ReleasePolicy.canOpenInstaller(1008,1009,1009));
        assertTrue(ReleasePolicy.canOpenInstaller(1009,1010,0));
    }
    @Test public void transferOnlyWhenNeededOrRequested() {
        assertFalse(ReleasePolicy.shouldTransfer(10,10,0,false));
        assertFalse(ReleasePolicy.shouldTransfer(10,11,11,false));
        assertTrue(ReleasePolicy.shouldTransfer(10,11,0,false));
        assertTrue(ReleasePolicy.shouldTransfer(10,10,10,true));
        assertFalse(ReleasePolicy.shouldTransfer(10,9,0,true));
    }
    @Test public void reportOnlyVerifiedPendingWatchUpdates() {
        assertTrue(ReleasePolicy.status(11,10,11).contains("verified"));
        assertTrue(ReleasePolicy.status(11,11,11).contains("match"));
        assertTrue(ReleasePolicy.status(11,10,0).contains("Send"));
        assertTrue(ReleasePolicy.status(10,11,0).contains("this phone"));
    }
    @Test public void onlyRelayTags() {
        assertEquals(1001L, ReleasePolicy.code("relay-1001"));
        for (String invalid : new String[]{"v2.0","relay-0","relay-01","relay-9999999999","relay-2-beta"})
            assertEquals(0L, ReleasePolicy.code(invalid));
    }
    @Test public void rejectDowngradesAndMismatchedVersions() {
        assertFalse(ReleasePolicy.accept(12,11,11,true));
        assertFalse(ReleasePolicy.accept(12,13,14,true));
        assertFalse(ReleasePolicy.accept(12,12,12,false));
        assertTrue(ReleasePolicy.accept(12,12,12,true));
        assertTrue(ReleasePolicy.accept(12,13,13,false));
    }
}
