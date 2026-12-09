package au.com.parcare.parker.glasses;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.Test;

public class WireTest {
    @Test
    public void wavHeaderIsSixteenKMonoPcm() {
        byte[] pcm = new byte[320];
        byte[] w = Wire.wav(pcm, 16000);
        assertEquals(44 + 320, w.length);
        assertEquals("RIFF", new String(w, 0, 4));
        assertEquals("WAVE", new String(w, 8, 4));
        ByteBuffer b = ByteBuffer.wrap(w).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(36 + 320, b.getInt(4));
        assertEquals(1, b.getShort(20));        // PCM
        assertEquals(1, b.getShort(22));        // mono
        assertEquals(16000, b.getInt(24));
        assertEquals(32000, b.getInt(28));
        assertEquals(16, b.getShort(34));
        assertEquals("data", new String(w, 36, 4));
        assertEquals(320, b.getInt(40));
    }

    @Test
    public void rmsOfSilenceAndTone() {
        assertEquals(0.0, Wire.rms(new byte[100], 100), 0.0001);
        byte[] loud = new byte[4];
        loud[0] = (byte) 0xe8; loud[1] = 0x03;  // 1000
        loud[2] = 0x18; loud[3] = (byte) 0xfc;  // -1000
        assertEquals(1000.0, Wire.rms(loud, 4), 0.0001);
    }

    /** Feed `ms` of frames at one level, starting at t; returns the time after, or -1 if it stopped. */
    private static long feed(Wire.Endpoint e, double level, long t, long ms) {
        for (long end = t + ms; t < end; t += Wire.FRAME_MS) {
            if (e.stop(level, t)) return -1 - t;
        }
        return t;
    }

    @Test
    public void warmupZerosDoNotSetTheFloor() {
        Wire.Endpoint e = new Wire.Endpoint(1800, 8000, 60000);
        long t = feed(e, 0, 0, 100);            // warm-up zeros, ignored
        t = feed(e, 150, t, 500);               // room noise
        assertEquals(450.0, e.threshold(), 0.001);
        t = feed(e, 2000, t, 1000);             // speech
        assertTrue(e.spoke());
        long r = feed(e, 150, t, 3000);         // back to room noise
        assertTrue(r < 0);
        assertEquals(t + 1800, -1 - r);         // ends 1.8 s into the quiet
    }

    @Test
    public void talkingStraightAwayIsKeptAndEnds() {
        Wire.Endpoint e = new Wire.Endpoint(1800, 8000, 60000);
        long t = feed(e, 2500, 0, 1500);        // speech from the first frame
        assertTrue(e.spoke());
        assertEquals(900.0, e.threshold(), 0.001);   // capped: the voice never lifts the bar past MAX
        long r = feed(e, 120, t, 3000);         // quiet room
        assertTrue(r < 0);
    }

    @Test
    public void quietSpeechInAQuietRoomCounts() {
        Wire.Endpoint e = new Wire.Endpoint(1800, 8000, 60000);
        long t = feed(e, 20, 0, 400);
        assertEquals(300.0, e.threshold(), 0.001);   // MIN in a silent room
        feed(e, 500, t, 200);
        assertTrue(e.spoke());
    }

    @Test
    public void aClickIsNotSpeechAndNoSpeechGivesUp() {
        Wire.Endpoint e = new Wire.Endpoint(1800, 6000, 60000);
        long t = feed(e, 100, 0, 300);
        assertFalse(e.stop(3000, t));           // one loud frame: a click
        assertFalse(e.stop(3000, t + 20));
        assertFalse(e.spoke());
        long r = feed(e, 100, t + 40, 7000);
        assertTrue(r < 0);
        assertFalse(e.spoke());
    }

    @Test
    public void lengthIsCapped() {
        Wire.Endpoint e = new Wire.Endpoint(1800, 6000, 60000);
        assertTrue(e.stop(5000, 60000));
    }

    @Test
    public void channelZeroIsPulledFromEightChannelFrames() {
        byte[] in = new byte[32];               // two frames of 8 channels x 16-bit
        in[0] = 1; in[1] = 2;                   // frame 0, channel 0
        in[2] = 9; in[3] = 9;                   // frame 0, channel 1 (dropped)
        in[16] = 3; in[17] = 4;                 // frame 1, channel 0
        byte[] out = Wire.channel0(in, 32, 8);
        assertEquals(4, out.length);
        assertEquals(1, out[0]); assertEquals(2, out[1]);
        assertEquals(3, out[2]); assertEquals(4, out[3]);
        assertEquals(0, Wire.channel0(in, 10, 8).length);   // a partial frame is dropped
    }

    @Test
    public void newsUrlSitsBesideTheVoiceUrl() {
        assertEquals("https://ops.example/parker/rokid/news", Wire.newsUrl("https://ops.example/parker/rokid/voice"));
        assertEquals("https://ops.example/x/news", Wire.newsUrl("https://ops.example/x"));
    }

    @Test
    public void opsBoardHelpers() {
        assertEquals("https://ops.example/parker/rokid/home", Wire.homeUrl("https://ops.example/parker/rokid/voice"));
        assertEquals("09:12 · 84%", Wire.clockLine("09:12", 84));
        assertEquals("09:12", Wire.clockLine("09:12", Integer.MIN_VALUE));
        assertEquals("● LISTENING", Wire.stateLine("LISTENING"));
        assertEquals("● READY", Wire.stateLine(""));
        assertEquals("–", Wire.count(-1));
        assertEquals("0", Wire.count(0));
        assertEquals("12", Wire.count(12));
        assertEquals("999+", Wire.count(1200));
        java.util.TimeZone shenzhen = java.util.TimeZone.getTimeZone("Asia/Shanghai");
        long now = 1764456000000L;        // Sun 30 Nov 2025 06:40 at UTC+8
        assertEquals("7:30 A.B.", Wire.nextCell(1764459000L, "A.B.", shenzhen, now));
        assertEquals("Mon 7:30", Wire.nextCell(1764459000L + 86400, "", shenzhen, now));
        assertEquals("–", Wire.nextCell(0, "A.B.", shenzhen, now));
        java.util.TimeZone brisbane = java.util.TimeZone.getTimeZone("Australia/Brisbane");
        assertEquals("9:30 A.B. +1", Wire.nextCell(1764459000L, "A.B. +1", brisbane, now));
    }

    @Test
    public void serverNamesTheTiles() {
        assertEquals("ASKED TODAY", Wire.label("Asked today", "HQ alerts"));
        assertEquals("HQ ALERTS", Wire.label("", "HQ alerts"));
        assertEquals("HQ ALERTS", Wire.label(null, "HQ alerts"));
        assertEquals(Wire.LABEL_MAX, Wire.label("A caption far too long for a tile", "x").length());
        java.util.TimeZone shenzhen = java.util.TimeZone.getTimeZone("Asia/Shanghai");
        long now = 1764456000000L;
        assertEquals("Ready", Wire.wideCell("Ready", 0, "", shenzhen, now));
        assertEquals("7:30 A.B.", Wire.wideCell("", 1764459000L, "A.B.", shenzhen, now));
        assertEquals("–", Wire.wideCell(null, 0, "", shenzhen, now));
    }

    @Test
    public void asksForHomeUntilItHasIt() {
        long now = 1_000_000_000L;
        assertTrue(Wire.shouldAskHome(false, 31, now, now - 1000, 17, 18));          // new build: ask
        assertFalse(Wire.shouldAskHome(false, 31, now, now - 1000, 18, 18));         // asked a second ago
        assertTrue(Wire.shouldAskHome(false, 31, now, now - Wire.HOME_ASK_EVERY_MS, 18, 18));
        assertFalse(Wire.shouldAskHome(true, 31, now, 0, 0, 18));                    // already home
        assertFalse(Wire.shouldAskHome(false, 28, now, 0, 0, 18));                   // no role prompt
    }

    @Test
    public void otherHomeIsRokidsLauncher() {
        String ours = "au.com.parcare.parker.glasses";
        String[] pk = {ours, "android", "com.android.settings", "com.rokid.launcher"};
        String[] cl = {ours + ".MainActivity", "com.android.internal.app.ResolverActivity",
                "com.android.settings.FallbackHome", "com.rokid.launcher.Home"};
        assertEquals(3, Wire.otherHome(pk, cl, ours));
        assertEquals(-1, Wire.otherHome(new String[] {ours}, new String[] {ours + ".MainActivity"}, ours));
        assertEquals(-1, Wire.otherHome(new String[0], new String[0], ours));
    }

    @Test
    public void screenStaysLitOnlyWhileBusyAsHome() {
        assertTrue(Wire.keepScreenOn(false, true));    // opened as an app: as before
        assertTrue(Wire.keepScreenOn(true, false));    // home and busy
        assertFalse(Wire.keepScreenOn(true, true));    // home and resting: let it sleep
    }

    @Test
    public void appTagNamesTheBuild() {
        assertEquals("X-Parker-App", Wire.APP_HEADER);
        assertEquals("0.2.2 (13)", Wire.appTag("0.2.2", 13));
        assertEquals("0.2.2 (13)", Wire.appTag(" 0.2.2 ", 13));
        assertEquals("unknown (13)", Wire.appTag(null, 13));
    }

    @Test
    public void conversationStaysOpenForTwoMinutes() {
        assertEquals(120000, Wire.CONVO_MS);
        assertTrue(Wire.keepListening(1000, 1000 + Wire.CONVO_MS));
        assertFalse(Wire.keepListening(1000 + Wire.CONVO_MS, 1000 + Wire.CONVO_MS));
        assertFalse(Wire.keepListening(5000, 0));          // no conversation yet: a tap starts one
    }

    @Test
    public void handsFreeTurnsAreMarked() {
        assertEquals("X-Parker-Listen", Wire.LISTEN_HEADER);
        assertEquals("followup", Wire.LISTEN_FOLLOWUP);
    }

    @Test
    public void errorLinesAndClip() {
        assertTrue(Wire.errorLine(401).contains("key"));
        assertTrue(Wire.errorLine(403).contains("paired"));
        assertTrue(Wire.errorLine(-2).contains("server"));
        assertTrue(Wire.errorLine(-1).contains("Wi-Fi"));
        assertTrue(Wire.errorLine(-3).contains("hotspot"));
        assertEquals("a b", Wire.clip("a   b", 10));
        assertEquals(10, Wire.clip("xxxxxxxxxxxxxxxxxxxx", 10).length());
    }
}
