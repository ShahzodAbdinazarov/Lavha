package org.telegram.svipe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SvipeDirectTest {

    @Test
    public void clientIdIsServerFormat() {
        String a = SvipeDirect.newClientId();
        assertTrue(a.matches("^[0-9a-f]{32}$"));
        assertNotEquals(a, SvipeDirect.newClientId());
    }

    @Test
    public void midBodyIsStable28BitAndNeverZero() {
        assertEquals(0x0abcdef1, SvipeDirect.midBody("abcdef1" + "0".repeat(25)));
        assertEquals(0x0fffffff, SvipeDirect.midBody("fffffff" + "f".repeat(25)));
        assertEquals(1, SvipeDirect.midBody("0000000" + "f".repeat(25)));
    }
}
