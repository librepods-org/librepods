package org.librepods.updates;

import org.junit.Test;
import static org.junit.Assert.*;

public class ReadingsTest {
    @Test public void startupStillExpiresWithoutNewSamples() {
        Readings r = new Readings(10,0);
        r.observe(10,100,119999);
        assertFalse(r.expired(119999));
        assertTrue(r.expired(120000));
        assertEquals(Readings.Retry.NONE,r.retry(120000,true));
    }
    @Test public void sameBpmWithNewTimestampResumesAfterLongGap() {
        Readings r = new Readings(0,0);
        r.observe(10,100,1000);
        assertFalse(r.expired(121000));
        r.observe(10,100,201000);
        assertEquals(200000,r.quietFor(201000));
        r.observe(11,100,202000);
        assertEquals(0,r.quietFor(202000));
        assertFalse(r.expired(801999));
        assertTrue(r.expired(802000));
    }
    @Test public void retriesBackOffAndNeverCycleSharedMonitoring() {
        Readings r = new Readings(0,0);
        assertEquals(Readings.Retry.NONE,r.retry(5999,true));
        assertEquals(Readings.Retry.REQUEST,r.retry(6000,true));
        assertEquals(Readings.Retry.NONE,r.retry(19999,true));
        assertEquals(Readings.Retry.RESTART,r.retry(20000,true));
        assertEquals(Readings.Retry.REQUEST,r.retry(40000,false));
        assertEquals(Readings.Retry.REQUEST,r.retry(60000,false));
        assertEquals(Readings.Retry.NONE,r.retry(119999,true));
        r.observe(11,100,120000);
        assertEquals(Readings.Retry.NONE,r.retry(120000,true));
        assertEquals(Readings.Retry.REQUEST,r.retry(126000,true));
    }
    @Test public void readingsCountWhileWaitingForWatch() {
        Readings r = new Readings(0,0);
        for(int i=1;i<=200;i++) r.observe(i,90,i*1000L);
        assertEquals(0,r.quietFor(200000));
    }
    @Test public void repeatedOldOrInvalidReadingsDoNotCount() {
        Readings r = new Readings(10,0);
        r.observe(10,90,5000);
        r.observe(9,90,6000);
        r.observe(11,0,7000);
        assertEquals(8000,r.quietFor(8000));
    }
}
