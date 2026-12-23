package org.librepods.updates;

import org.junit.Test;
import static org.junit.Assert.*;
import static org.librepods.updates.RelayPacket.*;

public class RelayPacketTest {
    @Test public void exactBpmOnWire() {
        for(int bpm=1;bpm<=255;bpm++) {
            RelayPacket p = decode(new RelayPacket(SAMPLE,22,12345,bpm,true).encode());
            assertEquals(22,p.session);
            assertTrue(p.rename);
            assertEquals(12345,p.time);
            assertArrayEquals(new byte[]{0,(byte)bpm},p.measurement());
        }
    }
    @Test public void rejectReplayWrongSessionAndStale() {
        RelayPacket p = new RelayPacket(SAMPLE,42,8000,132,false);
        assertTrue(p.validSample(42,7999,8200));
        assertFalse(p.validSample(41,0,8200));
        assertFalse(p.validSample(42,8000,8200));
        assertFalse(p.validSample(42,9000,8200));
        assertFalse(p.validSample(42,0,13001));
        assertFalse(p.validSample(42,0,4999));
    }
    @Test public void delayedSampleIsDroppedWithoutEndingSession() {
        RelayPacket p = new RelayPacket(SAMPLE,42,1000,90,false);
        assertFalse(p.clockRejected(42,9000));
        assertFalse(p.validSample(42,0,9000));
    }
    @Test public void onlyNewSessionsCheckClocks() {
        assertTrue(new RelayPacket(START,42,1000,0,false).clockRejected(0,31001));
        assertFalse(new RelayPacket(START,42,1000,0,false).clockRejected(0,9000));
        assertFalse(new RelayPacket(START,42,8000,0,false).clockRejected(0,9000));
        assertFalse(new RelayPacket(START,42,1000,0,false).clockRejected(42,9000));
        assertFalse(new RelayPacket(SAMPLE,42,1000,90,false).clockRejected(42,9000));
        assertFalse(new RelayPacket(PING,42,1000,0,false).clockRejected(42,9000));
    }
    @Test public void skewedClocksStillAcceptSamples() {
        // The watch is 8 seconds ahead, then 8 seconds behind.
        for (long skew : new long[]{8000,-8000}) {
            long offset = new RelayPacket(START,42,100000,0,false).offset(Long.MAX_VALUE,100000+skew+4000);
            offset = new RelayPacket(PING,42,103000,0,false).offset(offset,103000+skew+100);
            RelayPacket sample = new RelayPacket(SAMPLE,42,104000,90,false);
            assertTrue(sample.validSample(42,0,104000+skew+300-offset));
            assertFalse(sample.validSample(42,0,104000+skew+9000-offset));
        }
    }
    @Test(expected=IllegalArgumentException.class) public void malformed() { decode(new byte[17]); }
    @Test(expected=IllegalArgumentException.class) public void zero() { new RelayPacket(SAMPLE,1,5,0,false); }
    @Test(expected=IllegalStateException.class) public void noSyntheticBpm() {
        new RelayPacket(PING,1,123,0,false).measurement();
    }
}
