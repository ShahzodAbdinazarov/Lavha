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

    @Test
    public void fileDocIdIsStablePositiveAndNeverZero() {
        assertEquals(0x0abcdef01234567L, SvipeDirectFiles.docId("0abcdef01234567" + "f".repeat(17)));
        assertEquals(1L, SvipeDirectFiles.docId("0".repeat(32)));
        assertTrue(SvipeDirectFiles.docId("f".repeat(32)) > 0);
    }

    @Test
    public void fileNamesNeverCarryAPath() {
        assertEquals("a.apk", SvipeDirectFiles.safeName("../../data/a.apk"));
        assertEquals("b.txt", SvipeDirectFiles.safeName("C:\\x\\b.txt"));
        assertEquals("file", SvipeDirectFiles.safeName(".."));
        assertEquals("file", SvipeDirectFiles.safeName(null));
    }

    @Test
    public void chatIdsMapBotApiStyle() {
        assertEquals(-777000111L, SvipeDirect.dialogFromBotApi(-(1_000_000_000_000L + 777000111L)));
        assertEquals(-4242L, SvipeDirect.dialogFromBotApi(-4242L));
    }

    @Test
    public void apkNamesAreRecognised() {
        assertTrue(SvipeApkPolicy.isApkName("X.APK"));
        assertTrue(SvipeApkPolicy.isApkName("a.apks"));
        assertTrue(SvipeApkPolicy.isApkName("a.xapk"));
        assertTrue(SvipeApkPolicy.isApkName("a.apkm"));
        assertTrue(!SvipeApkPolicy.isApkName("a.apk.txt"));
        assertTrue(!SvipeApkPolicy.isApkName(null));
    }
}
