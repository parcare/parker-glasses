package au.com.parcare.parker.glasses;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Pure helpers (no Android classes) so they run under plain JUnit on a Mac:
 * the WAV wrapper for a recorded clip, the voice-activity maths, and the
 * lines the screen shows when Parker can't answer.
 */
public final class Wire {
    private Wire() {}

    public static final int SAMPLE_RATE = 16000;

    /** 16-bit mono PCM wrapped as a WAV file, what /parker/rokid/voice takes. */
    public static byte[] wav(byte[] pcm, int sampleRate) {
        int dataLen = pcm.length;
        ByteBuffer b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        b.put(new byte[] {'R', 'I', 'F', 'F'});
        b.putInt(36 + dataLen);
        b.put(new byte[] {'W', 'A', 'V', 'E', 'f', 'm', 't', ' '});
        b.putInt(16);               // PCM header size
        b.putShort((short) 1);      // PCM
        b.putShort((short) 1);      // mono
        b.putInt(sampleRate);
        b.putInt(sampleRate * 2);   // byte rate
        b.putShort((short) 2);      // block align
        b.putShort((short) 16);     // bits per sample
        b.put(new byte[] {'d', 'a', 't', 'a'});
        b.putInt(dataLen);
        ByteArrayOutputStream out = new ByteArrayOutputStream(44 + dataLen);
        out.write(b.array(), 0, 44);
        out.write(pcm, 0, dataLen);
        return out.toByteArray();
    }

    /**
     * Rokid's 8-channel capture (mask 0x6000FC) puts the glasses' DSP-cleaned
     * voice on channel 0: keep that channel of each 16-byte frame.
     */
    public static byte[] channel0(byte[] interleaved, int len, int channels) {
        int frame = channels * 2;
        int frames = len / frame;
        byte[] out = new byte[frames * 2];
        for (int i = 0; i < frames; i++) {
            out[2 * i] = interleaved[i * frame];
            out[2 * i + 1] = interleaved[i * frame + 1];
        }
        return out;
    }

    /** Root-mean-square loudness of 16-bit little-endian samples. */
    public static double rms(byte[] buf, int len) {
        int n = len / 2;
        if (n == 0) return 0;
        double sum = 0;
        for (int i = 0; i < n; i++) {
            short s = (short) ((buf[2 * i] & 0xff) | (buf[2 * i + 1] << 8));
            sum += (double) s * s;
        }
        return Math.sqrt(sum / n);
    }

    /** 20 ms of 16 kHz 16-bit mono: the unit the endpoint judges. */
    public static final int FRAME_BYTES = SAMPLE_RATE / 50 * 2;
    public static final long FRAME_MS = 20;

    /**
     * Decides when a clip is finished, one 20 ms frame at a time (a single
     * calibration window over ~200 ms buffers reads warm-up zeros or the
     * voice itself as the room's noise).
     *
     * The noise floor is the quietest frame of the last 1.5 s, skipping the
     * first 100 ms of warm-up; speech is 3x that, held between MIN and MAX
     * (so a quiet room still needs real speech, and a loud start never
     * lifts the bar above normal speech). Speech starts after 3 frames in a
     * row above it; after speech, silenceMs below it ends the turn; with no
     * speech by noSpeechMs it gives up; maxMs caps a clip. (A fixed level
     * and 1.3 s of quiet cut people off mid-sentence.)
     */
    public static final class Endpoint {
        public static final double MIN = 300;
        public static final double MAX = 900;
        static final long WARMUP_MS = 100;
        static final int WINDOW = 75;            // 1.5 s of frames
        static final int ONSET = 3;              // 60 ms
        public final long silenceMs;
        public final long noSpeechMs;
        public final long maxMs;
        private final java.util.ArrayDeque<Double> recent = new java.util.ArrayDeque<>();
        private boolean spoke;
        private int loudRun;
        private long quietSince = -1;

        public Endpoint(long silenceMs, long noSpeechMs, long maxMs) {
            this.silenceMs = silenceMs;
            this.noSpeechMs = noSpeechMs;
            this.maxMs = maxMs;
        }

        public boolean spoke() {
            return spoke;
        }

        public double threshold() {
            double floor = Double.MAX_VALUE;
            for (double v : recent) floor = Math.min(floor, v);
            if (recent.isEmpty()) floor = 0;
            return Math.min(MAX, Math.max(MIN, floor * 3));
        }

        /** Feed one 20 ms frame's loudness at time t (ms into the clip); true = stop now. */
        public boolean stop(double level, long t) {
            if (t >= maxMs) return true;
            if (t < WARMUP_MS) return false;
            double bar = threshold();
            recent.addLast(level);
            if (recent.size() > WINDOW) recent.removeFirst();
            if (level >= bar) {
                loudRun++;
                if (loudRun >= ONSET) spoke = true;
                quietSince = -1;
                return false;
            }
            loudRun = 0;
            if (!spoke) return t >= noSpeechMs;
            if (quietSince < 0) quietSince = t;
            return t - quietSince >= silenceMs;
        }
    }

    /** Every 60 s while Parker is open, ask the server for new alerts. */
    public static final long NEWS_EVERY_MS = 60000;
    public static final long NEWS_FIRST_MS = 10000;

    /** The alerts address sits beside the voice one: .../parker/rokid/news. */
    public static String newsUrl(String voiceUrl) {
        return beside(voiceUrl, "news");
    }

    /** The Ops board's numbers: .../parker/rokid/home. */
    public static String homeUrl(String voiceUrl) {
        return beside(voiceUrl, "home");
    }

    private static String beside(String voiceUrl, String name) {
        String u = voiceUrl == null ? "" : voiceUrl.trim();
        return u.endsWith("/voice") ? u.substring(0, u.length() - "/voice".length()) + "/" + name : u + "/" + name;
    }

    /**
     * The Ops board (0.2.6): its numbers
     * are read once a minute, the clock redrawn every 15 s, and after an
     * answer the words stay this long before the board comes back.
     */
    public static final long BOARD_EVERY_MS = 60000;
    public static final long BOARD_FIRST_MS = 1500;
    public static final long BOARD_LINGER_MS = 15000;
    public static final long CLOCK_EVERY_MS = 15000;

    /** "09:12 · 84%"; a battery Android can't read is left out. */
    public static String clockLine(String hhmm, int battery) {
        StringBuilder b = new StringBuilder(hhmm == null ? "" : hhmm);
        if (battery >= 0 && battery <= 100) b.append(" · ").append(battery).append('%');
        return b.toString();
    }

    /** Parker's state under the mark: "● READY" at rest, "● LISTENING" and so on. */
    public static String stateLine(String state) {
        return "● " + (state == null || state.isEmpty() ? "READY" : state);
    }

    /** One board number: unknown (below 0) is a dash, past 999 is "999+". */
    public static String count(int n) {
        if (n < 0) return "–";
        return n > 999 ? "999+" : String.valueOf(n);
    }

    /**
     * The next meeting in the glasses' own time zone: "9:30 A.B." today,
     * "Tue 9:30 A.B." another day, a dash when there is none.
     */
    public static String nextCell(long atSecs, String who, java.util.TimeZone tz, long nowMs) {
        if (atSecs <= 0) return "–";
        java.util.Calendar at = java.util.Calendar.getInstance(tz, java.util.Locale.US);
        at.setTimeInMillis(atSecs * 1000L);
        java.util.Calendar now = java.util.Calendar.getInstance(tz, java.util.Locale.US);
        now.setTimeInMillis(nowMs);
        boolean today = at.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR)
                && at.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR);
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat(today ? "H:mm" : "EEE H:mm", java.util.Locale.US);
        f.setTimeZone(tz);
        String w = who == null ? "" : who.trim();
        return f.format(new java.util.Date(atSecs * 1000L)) + (w.isEmpty() ? "" : " " + w);
    }

    /** Board keys, in tile order: the four counts, then the wide tile. */
    public static final String[] BOARD_KEYS = {"hq", "ledger", "gaps", "notes", "next"};
    public static final int LABEL_MAX = 14;
    public static final int NEXT_TEXT_MAX = 22;

    /**
     * A tile's caption: the server's own from /home's optional "labels" (so a server can name its tiles),
     * otherwise the default. Upper case, one line, at most LABEL_MAX characters.
     */
    public static String label(String given, String fallback) {
        String t = clip(given, LABEL_MAX);
        return (t.isEmpty() ? fallback : t).toUpperCase(java.util.Locale.US);
    }

    /** The wide tile: /home's optional "next_text" when given, otherwise the next meeting. */
    public static String wideCell(String nextText, long atSecs, String who, java.util.TimeZone tz, long nowMs) {
        String t = clip(nextText, NEXT_TEXT_MAX);
        return t.isEmpty() ? nextCell(atSecs, who, tz, nowMs) : t;
    }

    public static String errorLine(int status) {
        if (status == 401) return "Parker refused the key on these glasses.";
        if (status == 403) return "These glasses aren't paired with Parker.";
        if (status == 404) return "Parker's glasses door is switched off.";
        if (status == 413) return "That was too long. Keep it under a minute.";
        if (status == 503) return "Parker's glasses door isn't set up on the server.";
        if (status == -2) return "Parker took too long. The answer will be on your server.";
        if (status == -3) return "No Wi-Fi. Join the glasses to your phone's hotspot (keep Personal Hotspot open on the phone).";
        return "Couldn't reach Parker. Check the glasses' Wi-Fi (your phone's hotspot works) and try again.";
    }

    /**
     * Rokid's own home screen among the glasses' HOME activities (packages[i],
     * classes[i]): anything but Parker, the system chooser ("android") and the
     * boot-time FallbackHome. -1 when there is none.
     */
    public static int otherHome(String[] packages, String[] classes, String ours) {
        for (int i = 0; i < packages.length; i++) {
            String p = packages[i];
            String c = classes[i];
            if (p == null || p.equals(ours) || p.equals("android")) continue;
            if (c != null && c.endsWith("FallbackHome")) continue;
            return i;
        }
        return -1;
    }

    /**
     * Opened as an app Parker keeps the display lit, as before; as the home
     * screen it does so only while busy, so the glasses can sleep between
     * questions instead of burning the battery all day.
     */
    /** How often an open asks again while Rokid's launcher still holds the home screen (0.2.7). */
    public static final long HOME_ASK_EVERY_MS = 6L * 3600 * 1000;

    /**
     * Ask to be the home screen? Never once Parker is home or below Android
     * 10 (no role prompt); otherwise on a build's first open and then every
     * HOME_ASK_EVERY_MS (asking once ever left the stock launcher in charge).
     */
    public static boolean shouldAskHome(boolean isHome, int sdk, long nowMs, long lastAskMs, int lastAskCode, int code) {
        if (isHome || sdk < 29) return false;
        return lastAskCode != code || nowMs - lastAskMs >= HOME_ASK_EVERY_MS;
    }

    public static boolean keepScreenOn(boolean isHome, boolean ready) {
        return !isHome || !ready;
    }

    /**
     * Every call says which app build sent it, so the server's access log
     * shows what the glasses are running (Android's own user agent carries no
     * app version).
     */
    public static final String APP_HEADER = "X-Parker-App";

    public static String appTag(String versionName, int versionCode) {
        String v = versionName == null ? "" : versionName.trim();
        return (v.isEmpty() ? "unknown" : v) + " (" + versionCode + ")";
    }

    /**
     * No tap before every question: after every real answer the conversation stays open this long: the app
     * keeps listening by itself, and room noise (the server answers
     * "ignored") never closes it. Past it, a tap starts the next one.
     */
    public static final long CONVO_MS = 120000;

    /** Sent on a hands-free listen, so the server answers only speech meant for Parker (0.2.4). */
    public static final String LISTEN_HEADER = "X-Parker-Listen";
    public static final String LISTEN_FOLLOWUP = "followup";

    public static boolean keepListening(long now, long convoUntil) {
        return now < convoUntil;
    }

    public static String clip(String s, int max) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max - 1).trim() + "…";
    }
}
