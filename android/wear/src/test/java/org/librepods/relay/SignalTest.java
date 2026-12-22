package org.librepods.relay;

import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;

public class SignalTest {
    @Test public void alternatesAtTenSecondBoundaries() {
        for (int cycle = 0; cycle < 15; cycle++) {
            long start = cycle * 20000L;
            assertArrayEquals(new byte[]{0, 80}, Signal.measurement(start));
            assertArrayEquals(new byte[]{0, 80}, Signal.measurement(start + 9999));
            assertArrayEquals(new byte[]{0, 120}, Signal.measurement(start + 10000));
            assertArrayEquals(new byte[]{0, 120}, Signal.measurement(start + 19999));
        }
    }
}
