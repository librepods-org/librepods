package org.librepods.updates;
import org.junit.Test;
import static org.junit.Assert.*;

public class ReleasePolicyTest {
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
