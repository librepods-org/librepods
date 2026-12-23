package org.librepods.updates;

import org.junit.Test;
import static org.junit.Assert.*;

public class ReadingsTest {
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
