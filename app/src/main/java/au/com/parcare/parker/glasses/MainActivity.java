package au.com.parcare.parker.glasses;

import android.Manifest;
import android.app.Activity;
import android.app.role.RoleManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Base64;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Parker on Rokid Glasses. Tap the temple (or open the app): it listens,
 * stops when you stop talking, posts the clip to your Parker server
 * (POST .../voice, see PROTOCOL.md) and plays the answer in the server's
 * voice while the words sit on the display. Black is clear
 * on the waveguide, so the screen is black with green text.
 *
 * At rest (0.2.6) the screen is the Ops board: the time, battery and
 * Parker's state on top, then five numbers from GET .../home once a minute
 * (new alerts, the action ledger, roster gaps, missing notes, the next
 * meeting). While Parker listens, thinks or speaks the conversation takes the
 * screen, and the board comes back BOARD_LINGER_MS after the answer.
 */
public class MainActivity extends Activity {
    private static final int GREEN = Color.rgb(0x3c, 0xff, 0x6e);
    private static final int DIM = Color.rgb(0x2b, 0xb3, 0x50);
    private static final int RULE = Color.argb(0x3d, 0x3c, 0xff, 0x6e);
    private static final String REST = "Tap to talk to Parker.";
    private static final String[] BOARD_ROWS = {"HQ alerts", "Ledger", "Roster gaps", "Notes missing", "Next"};
    private static final int REQ_MIC = 7;
    private static final int REQ_HOME = 8;
    private static final int TIMEOUT_MS = 175000;

    private enum State { READY, LISTENING, THINKING, SPEAKING }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile State state = State.READY;
    private volatile boolean stopRequested;
    private TextView clock, status, heard, reply;
    private Typeface outfit, outfitBold;
    private LinearLayout board, talk;
    private final TextView[] cells = new TextView[BOARD_ROWS.length];
    private final TextView[] captions = new TextView[BOARD_ROWS.length];
    private final Runnable boardTick = this::checkBoard;
    private final Runnable clockTick = new Runnable() {
        @Override public void run() {
            if (closed) return;
            drawTop();
            ui.postDelayed(this, Wire.CLOCK_EVERY_MS);
        }
    };
    /** Back to the board once Parker is at rest (a newer turn cancels it). */
    private final Runnable boardBack = () -> {
        if (state != State.READY) return;
        talk.setVisibility(View.GONE);
        board.setVisibility(View.VISIBLE);
    };
    private MediaPlayer player;
    private TextToSpeech tts;
    private boolean ttsReady;
    private WifiManager wifi;
    /** After an answer, listen again by itself, so a conversation carries on. */
    private volatile boolean keepTalking;
    /** Until when (elapsedRealtime) the conversation stays open hands free (0.2.3). */
    private volatile long convoUntil;
    /** Set when the app closes, so no queued follow-up opens the mic. */
    private volatile boolean closed;
    /** The last locked count said, so a locked count is said once, not every minute. */
    private int lastLockedCount = -1;
    private final Runnable newsTick = this::checkNews;
    /** When the current state began, for the watchdog. */
    private volatile long stateSince = SystemClock.elapsedRealtime();
    private final Runnable watchdog = this::watch;
    /**
     * Each question's number. The watchdog and every new listen move it on, so
     * an answer that comes back after its turn was given up never talks over
     * a newer one; the server still has it.
     */
    private final java.util.concurrent.atomic.AtomicInteger turn = new java.util.concurrent.atomic.AtomicInteger();
    private AudioManager audio;
    private WifiManager.WifiLock wifiLock;
    /** Parker is the glasses' home screen (0.2.1): checked on every resume. */
    private volatile boolean home;
    private boolean resumedOnce;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setPadding(24, 84, 24, 84);   // 480x640 portrait, usable band y 80-560
        // Parkways branding (0.2.8): the Parkways mark, Outfit (Parkways'
        // typeface, SIL OFL 1.1, assets/fonts) and stat tiles.
        outfit = font("fonts/Outfit-Regular.ttf", Typeface.DEFAULT);
        outfitBold = font("fonts/Outfit-Bold.ttf", Typeface.DEFAULT_BOLD);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.parkways_mark);
        head.addView(mark, new LinearLayout.LayoutParams(dp(26), dp(26)));
        TextView word = text("PARKER", 19, GREEN, true);
        word.setLetterSpacing(0.14f);
        word.setPadding(dp(8), 0, 0, 0);
        head.addView(word, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        clock = text("", 15, DIM, false);
        clock.setGravity(Gravity.END);
        head.addView(clock);
        status = text("", 12, DIM, false);
        status.setLetterSpacing(0.12f);
        status.setPadding(0, dp(4), 0, 0);

        board = new LinearLayout(this);
        board.setOrientation(LinearLayout.VERTICAL);
        board.setPadding(0, dp(10), 0, 0);
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.addView(tile(r * 2), weighted(0, dp(4)));
            row.addView(tile(r * 2 + 1), weighted(dp(4), 0));
            board.addView(row);
        }
        board.addView(tile(4));          // Next: the full width

        talk = new LinearLayout(this);
        talk.setOrientation(LinearLayout.VERTICAL);
        talk.setPadding(0, dp(12), 0, 0);
        heard = text("", 17, DIM, false);
        reply = text("", 22, GREEN, false);
        talk.addView(heard);
        talk.addView(reply);
        talk.setVisibility(View.GONE);
        TextView hint = text("PARKWAYS  ·  tap to talk  ·  hold for camera  ·  " + BuildConfig.VERSION_NAME, 11, DIM, false);
        hint.setLetterSpacing(0.06f);
        root.addView(head);
        root.addView(status);
        root.addView(board, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(talk, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(hint);
        drawTop();
        root.setOnTouchListener((View v, MotionEvent e) -> {
            if (e.getAction() == MotionEvent.ACTION_UP) tap();
            return true;
        });
        setContentView(root);
        root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        tts = new TextToSpeech(this, code -> {
            ttsReady = code == TextToSpeech.SUCCESS;
            if (ttsReady) {
                tts.setLanguage(Locale.US);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) {}
                    @Override public void onDone(String id) { ui.post(MainActivity.this::done); }
                    @Override public void onError(String id) { ui.post(MainActivity.this::done); }
                });
            }
        });
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA}, REQ_MIC);
        } else {
            start();
        }
    }

    /**
     * Until Parker is the glasses' home screen it asks to be (askHome, to
     * get the stock launcher out of the way). Otherwise Parker
     * listens straight away, except when the glasses have just woken to him
     * as their home screen.
     */
    private void start() {
        if (askHome()) return;
        Intent i = getIntent();
        if (i == null || !i.hasCategory(Intent.CATEGORY_HOME)) ui.postDelayed(this::tap, 400);
    }

    /**
     * Until Parker is the glasses' home screen, each new build asks on its
     * first open, and any open asks again after Wire.HOME_ASK_EVERY_MS (asking
     * once, ever, left Rokid's launcher in charge after every update). Android's role
     * prompt first; where that is missing or leaves Rokid in place, Android's
     * own Home app picker, where Parker is chosen with the touchpad.
     */
    private boolean askHome() {
        SharedPreferences prefs = getSharedPreferences("parker", MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (!Wire.shouldAskHome(isDefaultHome(), Build.VERSION.SDK_INT, now,
                prefs.getLong("home_asked_at", 0), prefs.getInt("home_asked_code", 0), BuildConfig.VERSION_CODE)) {
            return false;
        }
        boolean opened = false;
        try {
            RoleManager rm = getSystemService(RoleManager.class);
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME) && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_HOME), REQ_HOME);
                opened = true;
            }
        } catch (Exception ignored) {
            // no role prompt on this ROM: the picker below
        }
        if (!opened) opened = openHomePicker();
        // Only once a prompt or the picker really opened, so a ROM with neither is asked again next open.
        if (opened) prefs.edit().putLong("home_asked_at", now).putInt("home_asked_code", BuildConfig.VERSION_CODE).apply();
        return opened;
    }

    /** Android's "Home app" setting, opened over Parker; true when it opened. */
    private boolean openHomePicker() {
        for (String action : new String[] {Settings.ACTION_HOME_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS}) {
            try {
                Intent i = new Intent(action);
                if (i.resolveActivity(getPackageManager()) == null) continue;
                show(State.READY, "", "Pick Parker as the Home app: swipe to Parker, then tap.");
                startActivity(i);
                return true;
            } catch (Exception ignored) {
                // try the next one
            }
        }
        return false;
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != REQ_HOME) return;
        home = isDefaultHome();
        if (home) {
            show(State.READY, "", "Parker is your home screen now. Double tap opens Rokid's apps.");
        } else if (!openHomePicker()) {
            show(State.READY, "", "Rokid kept its home screen. Tap to talk to Parker.");
        }
    }

    /**
     * FLAG_KEEP_SCREEN_ON stops a timeout but never lights a dark display, so
     * a busy Parker whose display has already slept turns it back on, or you
     * would hear the answer without seeing it.
     */
    @SuppressWarnings("deprecation")
    private void wakeDisplay() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null || pm.isInteractive()) return;
            pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "parker:wake").acquire(3000);
        } catch (Exception ignored) {
        }
    }

    private static Intent homeIntent() {
        return new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
    }

    private boolean isDefaultHome() {
        try {
            ResolveInfo r = getPackageManager().resolveActivity(homeIntent(), PackageManager.MATCH_DEFAULT_ONLY);
            return r != null && r.activityInfo != null && getPackageName().equals(r.activityInfo.packageName);
        } catch (Exception e) {
            return false;
        }
    }

    /** Rokid's own launcher, opened like any app, so every Rokid app is still one double tap away. */
    private boolean openRokidHome() {
        try {
            List<ResolveInfo> all = getPackageManager().queryIntentActivities(homeIntent(), 0);
            String[] pk = new String[all.size()];
            String[] cl = new String[all.size()];
            for (int i = 0; i < all.size(); i++) {
                pk[i] = all.get(i).activityInfo.packageName;
                cl[i] = all.get(i).activityInfo.name;
            }
            int i = Wire.otherHome(pk, cl, getPackageName());
            if (i < 0) return false;
            startActivity(new Intent(Intent.ACTION_MAIN)
                    .setComponent(new ComponentName(pk[i], cl[i]))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Double tap (BACK). As the home screen it opens Rokid's own apps; a
     * question in flight finishes first. Opened as an app it closes Parker,
     * as before.
     */
    @Override
    public void onBackPressed() {
        if (!home) {
            super.onBackPressed();
            return;
        }
        if (state == State.LISTENING || state == State.THINKING) return;
        keepTalking = false;
        stopPlayback();
        show(State.READY, null, null);
        if (!openRokidHome()) note("Rokid's home screen isn't on these glasses.");
    }

    /** Runs on the UI thread. */
    private void applyScreen() {
        if (Wire.keepScreenOn(home, state == State.READY)) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (state != State.READY) wakeDisplay();
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (code == REQ_MIC && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            start();
        } else if (code == REQ_MIC) {
            show(State.READY, "", "Parker needs the microphone. Allow it in the glasses' settings.");
        }
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.START);
        t.setIncludeFontPadding(false);
        Typeface face = bold ? outfitBold : outfit;
        t.setTypeface(face != null ? face : (bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT));
        return t;
    }

    private Typeface font(String asset, Typeface fallback) {
        try {
            return Typeface.createFromAsset(getAssets(), asset);
        } catch (Exception e) {
            return fallback;
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** A grid tile's place in its row: equal width, the gutter on one side, tile() spacing above and below. */
    private LinearLayout.LayoutParams weighted(int left, int right) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(left, dp(4), right, dp(4));
        return lp;
    }

    /** One stat tile: a small label over a big number, in a thin rounded outline. */
    private LinearLayout tile(int i) {
        LinearLayout t = new LinearLayout(this);
        t.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable box = new GradientDrawable();
        box.setColor(Color.BLACK);
        box.setCornerRadius(dp(12));
        box.setStroke(Math.max(1, dp(1)), RULE);
        t.setBackground(box);
        t.setPadding(dp(12), dp(8), dp(12), dp(8));
        TextView label = text(BOARD_ROWS[i].toUpperCase(Locale.US), 11, DIM, false);
        label.setLetterSpacing(0.1f);
        label.setSingleLine(true);
        captions[i] = label;
        cells[i] = text("–", i == 4 ? 24 : 30, GREEN, true);
        t.addView(label);
        t.addView(cells[i]);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(4));
        t.setLayoutParams(lp);
        return t;
    }

    /**
     * Rokid touchpad: a tap arrives as KEYCODE_ENTER (the first touch also
     * sends KEYCODE_NOTIFICATION, ignored here), a long press as
     * KEYCODE_PROG_BLUE (taken here so the system assistant doesn't open over
     * Parker): since 0.2.0 that takes a photo for Parker to look at. A double
     * tap is BACK: it closes the app, or as the home screen (0.2.1) opens
     * Rokid's own apps (onBackPressed).
     */
    private static boolean isTalkKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_PROG_BLUE:
                return true;
            default:
                return false;
        }
    }

    private long lastTap;

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        return isTalkKey(keyCode) || super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (!isTalkKey(keyCode)) return super.onKeyUp(keyCode, event);
        long now = System.currentTimeMillis();
        if (now - lastTap > 350) {     // one tap can arrive as two key events
            lastTap = now;
            if (keyCode == KeyEvent.KEYCODE_PROG_BLUE) look();
            else tap();
        }
        return true;
    }

    private void tap() {
        switch (state) {
            case READY:
                listen(false);
                break;
            case LISTENING:
                stopRequested = true;   // send what he said so far
                break;
            case SPEAKING:
                stopPlayback();
                listen(false);
                break;
            default:
                break;                  // THINKING: wait for Parker
        }
    }

    /**
     * Set the state now (so the next tap and the worker thread see it at
     * once) and draw it on the UI thread.
     */
    private void show(State s, String heardText, String replyText) {
        if (state != s) stateSince = SystemClock.elapsedRealtime();
        state = s;
        ui.post(() -> {
            applyScreen();
            drawTop();
            if (heardText != null) heard.setText(heardText.isEmpty() ? "" : "“" + Wire.clip(heardText, 120) + "”");
            if (replyText != null) reply.setText(Wire.clip(replyText, 260));
            if (s != State.READY) {
                reveal(true);
            } else if (REST.equals(replyText)) {
                ui.removeCallbacks(boardBack);
                boardBack.run();                    // nothing to read: straight back to the board
            } else if ((replyText != null && !replyText.isEmpty()) || talk.getVisibility() == View.VISIBLE) {
                reveal(false);
            }
        });
    }

    /** Change only the words on screen, never the state. */
    private void note(String replyText) {
        ui.post(() -> {
            reply.setText(Wire.clip(replyText, 260));
            reveal(state != State.READY);
        });
    }

    /**
     * UI thread: the conversation takes the screen. At rest it stays
     * BOARD_LINGER_MS so the last answer can be read, then the board is back.
     */
    private void reveal(boolean busy) {
        ui.removeCallbacks(boardBack);
        board.setVisibility(View.GONE);
        talk.setVisibility(View.VISIBLE);
        if (!busy) ui.postDelayed(boardBack, Wire.BOARD_LINGER_MS);
    }

    /** UI thread: "09:12 · 84%" by the mark, and Parker's state under it. */
    private void drawTop() {
        String hhmm = new SimpleDateFormat("HH:mm", Locale.US).format(new Date());
        clock.setText(Wire.clockLine(hhmm, battery()));
        status.setText(Wire.stateLine(state.name()));
    }

    private int battery() {
        try {
            BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
            return bm == null ? -1 : bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * followUp: listening again by itself after an answer. Then six quiet
     * seconds just end the conversation without a word; a tap starts a
     * fresh one.
     */
    private void listen(boolean followUp) {
        if (closed || isFinishing()) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        stopRequested = false;
        turn.incrementAndGet();
        stateSince = SystemClock.elapsedRealtime();   // each listen gets its own 70 s, not the whole chat
        // A follow-up keeps Parker's answer on the display; only the status changes.
        show(State.LISTENING, followUp ? null : "", followUp ? null : "Listening…");
        new Thread(() -> recordAndAsk(followUp, null), "parker-mic").start();
    }

    /**
     * Long press: Parker looks through the glasses' camera. A photo, then your
     * question; with no
     * question Parker says what he's looking at. The photo goes to Parker's
     * server for that one answer and is never kept.
     */
    private void look() {
        if (closed || isFinishing()) return;
        if (state == State.THINKING || state == State.LISTENING) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA}, REQ_MIC);
            return;
        }
        if (state == State.SPEAKING) stopPlayback();
        stopRequested = false;
        turn.incrementAndGet();
        show(State.LISTENING, "", "Looking…");
        new Thread(() -> {
            byte[] photo = null;
            try {
                photo = takePhoto();
            } catch (Exception e) {
                note("Couldn't use the camera. Ask anyway.");
            }
            if (photo != null) note("Ask about it…");
            recordAndAsk(false, photo);
        }, "parker-eyes").start();
    }

    /** One JPEG from the glasses' camera, about 1600 px wide. */
    private static byte[] takePhoto() throws Exception {
        Camera cam = Camera.open();
        if (cam == null) throw new IllegalStateException("no camera");
        try {
            cam.setPreviewTexture(new SurfaceTexture(10));
            Camera.Parameters p = cam.getParameters();
            Camera.Size best = null;
            for (Camera.Size z : p.getSupportedPictureSizes()) {
                if (z.width <= 1600 && (best == null || z.width > best.width)) best = z;
            }
            if (best != null) p.setPictureSize(best.width, best.height);
            p.setJpegQuality(80);
            cam.setParameters(p);
            cam.startPreview();
            Thread.sleep(700);                          // let exposure settle
            final byte[][] out = new byte[1][];
            final CountDownLatch done = new CountDownLatch(1);
            cam.takePicture(null, null, (data, c) -> {
                out[0] = data;
                done.countDown();
            });
            if (!done.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("camera timed out");
            return out[0];
        } finally {
            cam.release();
        }
    }

    private void recordAndAsk(boolean followUp, byte[] photo) {
        byte[] wav;
        try {
            wav = record(followUp);
        } catch (Exception e) {
            if (photo == null) {
                show(State.READY, "", "Couldn't open the microphone.");
                return;
            }
            wav = null;                                // the photo alone: "what am I looking at?"
        }
        if (photo != null) {
            show(State.THINKING, null, "Parker is looking…");
            ask(wav, photo, false);
            return;
        }
        if (wav == null) {
            if (followUp && Wire.keepListening(SystemClock.elapsedRealtime(), convoUntil)) {
                ui.post(() -> { if (!closed) listen(true); });   // still in the conversation: no tap
                return;
            }
            show(State.READY, followUp ? null : "", followUp ? REST : "Didn't catch that. Tap and try again.");
            return;
        }
        show(State.THINKING, null, "Parker is on it…");
        ask(wav, null, followUp);
    }

    private static final int ROKID_MASK = 0x6000FC;

    private static int chunkBytes(int channels) {
        return Wire.SAMPLE_RATE / 5 * 2 * channels;           // ~200 ms
    }

    private static AudioRecord open(int mask, int channels) {
        try {
            int min = AudioRecord.getMinBufferSize(Wire.SAMPLE_RATE, mask, AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) return null;
            AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.MIC, Wire.SAMPLE_RATE, mask,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(min, chunkBytes(channels) * 2));
            if (r.getState() == AudioRecord.STATE_INITIALIZED) return r;
            r.release();
        } catch (Exception ignored) {
        }
        return null;
    }

    private byte[] record(boolean followUp) {
        // Rokid's 8-channel mask puts the DSP-cleaned voice on channel 0;
        // plain mono (no DSP) is the fallback. VOICE_RECOGNITION can return
        // zeros on these glasses, so the source is MIC.
        int channels = 8;
        AudioRecord rec = open(ROKID_MASK, 8);
        if (rec == null) {
            channels = 1;
            rec = open(AudioFormat.CHANNEL_IN_MONO, 1);
        }
        if (rec == null) throw new IllegalStateException("no microphone");
        int size = chunkBytes(channels);
        // Room-adaptive level, 1.8 s of quiet ends a turn (pauses mid-sentence
        // are kept), 8 s to start talking (6 s on a follow-up), 60 s cap.
        Wire.Endpoint end = new Wire.Endpoint(1800, followUp ? 6000 : 8000, 60000);
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        byte[] buf = new byte[size];
        long t = 0;                                   // clip time, from the samples themselves
        boolean finished = false;
        long lastAudio = SystemClock.elapsedRealtime();
        rec.startRecording();
        try {
            while (!stopRequested) {
                int n = rec.read(buf, 0, buf.length);
                if (n <= 0) {
                    if (SystemClock.elapsedRealtime() - lastAudio > 3000) {
                        throw new IllegalStateException("microphone gave no audio");
                    }
                    continue;
                }
                lastAudio = SystemClock.elapsedRealtime();
                byte[] mono = channels == 1 ? java.util.Arrays.copyOf(buf, n) : Wire.channel0(buf, n, channels);
                pcm.write(mono, 0, mono.length);
                for (int off = 0; off + Wire.FRAME_BYTES <= mono.length; off += Wire.FRAME_BYTES) {
                    byte[] frame = java.util.Arrays.copyOfRange(mono, off, off + Wire.FRAME_BYTES);
                    if (end.stop(Wire.rms(frame, frame.length), t)) {
                        finished = true;
                        break;
                    }
                    t += Wire.FRAME_MS;
                }
                if (finished) break;
            }
        } finally {
            rec.stop();
            rec.release();
        }
        if (!end.spoke() && !stopRequested) return null;
        return Wire.wav(pcm.toByteArray(), Wire.SAMPLE_RATE);
    }

    /**
     * followUp: a hands-free listen (no tap). The server then answers only speech
     * meant for Parker, and "stop" ends the window (so it never answers a
     * video you're filming or people nearby).
     */
    private void ask(byte[] wav, byte[] photo, boolean followUp) {
        final int mine = turn.get();
        String say;
        String heardText = "";
        String audioB64 = null;
        boolean keep = false;     // only the live turn may set keepTalking
        boolean ignored = false;  // the server dropped room noise: say nothing
        boolean stopped = false;  // "stop" / "shut up": the conversation is over
        if (!ensureOnline()) {
            if (mine != turn.get() || closed) return;
            keepTalking = false;
            say = Wire.errorLine(-3);
            show(State.SPEAKING, "", say);
            speak(say, null);
            return;
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(BuildConfig.PARKER_URL).openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(20000);
            c.setReadTimeout(TIMEOUT_MS);
            c.setDoOutput(true);
            byte[] body;
            String type;
            if (photo != null) {
                JSONObject j = new JSONObject();
                j.put("audio", wav == null ? "" : Base64.encodeToString(wav, Base64.NO_WRAP));
                j.put("image", Base64.encodeToString(photo, Base64.NO_WRAP));
                body = j.toString().getBytes("UTF-8");
                type = "application/json";
            } else {
                body = wav;
                type = "audio/wav";
            }
            c.setFixedLengthStreamingMode(body.length);
            c.setRequestProperty("Authorization", "Bearer " + BuildConfig.PARKER_KEY);
            c.setRequestProperty("X-Parker-Account", BuildConfig.PARKER_ACCOUNT);
            c.setRequestProperty(Wire.APP_HEADER, Wire.appTag(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE));
            c.setRequestProperty("X-Parker-Message", "apk-" + System.currentTimeMillis());
            if (followUp) c.setRequestProperty(Wire.LISTEN_HEADER, Wire.LISTEN_FOLLOWUP);
            c.setRequestProperty("Content-Type", type);
            try (OutputStream out = c.getOutputStream()) {
                out.write(body);
            }
            int code = c.getResponseCode();
            if (code != 200) {
                say = Wire.errorLine(code);
            } else {
                JSONObject j = new JSONObject(readAll(c.getInputStream()));
                say = j.optString("say", "");
                heardText = j.optString("heard", "");
                audioB64 = j.isNull("audio") ? null : j.optString("audio", null);
                String st = j.optString("status", "");
                keep = st.equals("answered") || st.equals("gate") || st.equals("working");
                ignored = st.equals("ignored");
                stopped = st.equals("stop");
            }
        } catch (java.net.SocketTimeoutException e) {
            say = Wire.errorLine(-2);
        } catch (Exception e) {
            say = Wire.errorLine(-1);
        } finally {
            if (c != null) c.disconnect();
        }
        if (stopped) {
            if (mine != turn.get() || closed) return;
            convoUntil = 0;
            keepTalking = false;
            show(State.READY, "", REST);
            return;
        }
        if (ignored) {
            if (mine != turn.get() || closed) return;
            if (Wire.keepListening(SystemClock.elapsedRealtime(), convoUntil)) {
                note("Listening…");                       // not "Parker is on it…"
                ui.post(() -> { if (!closed) listen(true); });
            } else {
                show(State.READY, null, REST);
            }
            return;
        }
        if (say == null || say.isEmpty()) say = "Done.";
        if (mine != turn.get() || closed) return;   // given up on: the thread has it
        if (keep) convoUntil = SystemClock.elapsedRealtime() + Wire.CONVO_MS;
        keepTalking = keep;
        show(State.SPEAKING, heardText, say);
        speak(say, audioB64);
    }

    private static String readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
        return out.toString("UTF-8");
    }

    private void speak(String say, String audioB64) {
        if (audioB64 != null && !audioB64.isEmpty()) {
            try {
                File f = new File(getCacheDir(), "parker-reply.mp3");
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(Base64.decode(audioB64, Base64.DEFAULT));
                }
                ui.post(() -> {
                    try {
                        stopPlayback();
                        holdAudioFocus();
                        player = new MediaPlayer();
                        player.setAudioStreamType(AudioManager.STREAM_MUSIC);
                        player.setDataSource(f.getAbsolutePath());
                        player.setOnCompletionListener(mp -> done());
                        player.setOnErrorListener((mp, what, extra) -> {
                            speakFallback(say);   // he still hears the answer
                            return true;
                        });
                        player.prepare();
                        player.start();
                    } catch (Exception e) {
                        speakFallback(say);
                    }
                });
                return;
            } catch (Exception ignored) {
                // fall through to the device voice
            }
        }
        ui.post(() -> speakFallback(say));
    }

    private void speakFallback(String say) {
        // The glasses' own voice may have no English or never call back, and 0.1.3 to 0.1.6 waited
        // on it forever. Now a failed speak moves on at once, and a voice that
        // never reports back is given about as long as the words take.
        if (!ttsReady) {
            done();
            return;
        }
        holdAudioFocus();
        int r = tts.speak(say, TextToSpeech.QUEUE_FLUSH, null, "parker");   // onDone -> done()
        if (r != TextToSpeech.SUCCESS) {
            done();
            return;
        }
        final long started = stateSince;
        ui.postDelayed(() -> {
            if (state == State.SPEAKING && stateSince == started) {
                tts.stop();     // never listen over its own voice
                done();
            }
        }, 2500 + 90L * say.length());
    }

    /** Parker's voice gets the speaker to itself, so nothing ducks or cuts it. */
    private void holdAudioFocus() {
        try {
            audio.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
        } catch (Exception ignored) {
        }
    }

    /** The answer has finished playing: listen again, or rest. */
    private void releaseAudioFocus() {
        try {
            if (audio != null) audio.abandonAudioFocus(null);
        } catch (Exception ignored) {
        }
    }

    private void done() {
        if (state != State.SPEAKING) return;
        releaseAudioFocus();
        if (keepTalking) {
            ui.postDelayed(() -> {
                if (!closed && state == State.SPEAKING) listen(true);
            }, 300);
        } else {
            // Through show() so the home screen's display can sleep again.
            show(State.READY, null, null);
        }
    }

    private void stopPlayback() {
        if (player != null) {
            try {
                player.stop();
            } catch (Exception ignored) {
            }
            player.release();
            player = null;
        }
        if (tts != null) tts.stop();
        releaseAudioFocus();     // a tap that interrupts Parker hands the speaker back
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean wasHome = home;
        home = isDefaultHome();
        if (home && !wasHome && resumedOnce) note("Parker is your home screen now. Double tap opens Rokid's apps.");
        // singleTask: reopening a live Parker resumes it without onCreate, so the
        // six-hourly home-screen ask is checked here too (askHome rate-limits it).
        if (resumedOnce && !home && state == State.READY
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            askHome();
        }
        resumedOnce = true;
        applyScreen();
        try {
            if (wifiLock == null && wifi != null) {
                wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "parker");
                wifiLock.setReferenceCounted(false);
            }
            if (wifiLock != null) wifiLock.acquire();
        } catch (Exception ignored) {
        }
        new Thread(this::ensureOnline, "parker-wifi").start();
        ui.removeCallbacks(newsTick);
        ui.postDelayed(newsTick, Wire.NEWS_FIRST_MS);
        ui.removeCallbacks(boardTick);
        ui.postDelayed(boardTick, Wire.BOARD_FIRST_MS);
        ui.removeCallbacks(clockTick);
        ui.post(clockTick);
        ui.removeCallbacks(watchdog);
        ui.postDelayed(watchdog, 5000);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(newsTick);
        ui.removeCallbacks(boardTick);
        ui.removeCallbacks(clockTick);
        ui.removeCallbacks(watchdog);
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
        super.onPause();
    }

    /**
     * Every 5 s: no state may hang. Speaking ends after 60 s, listening after
     * 70 s (the clip cap is 60), thinking after 200 s (the request gives up at
     * 175), each back to READY so a tap, or the minute's alert check, works.
     */
    private void watch() {
        if (closed) return;
        ui.postDelayed(watchdog, 5000);
        long held = SystemClock.elapsedRealtime() - stateSince;
        if (state == State.SPEAKING && held > 60000) {
            stopPlayback();
            show(State.READY, null, null);
        } else if (state == State.LISTENING && held > 70000) {
            stopRequested = true;
        } else if (state == State.THINKING && held > 200000) {
            turn.incrementAndGet();
            show(State.READY, null, Wire.errorLine(-2));
        }
    }

    /**
     * Once a minute while Parker is open and resting: ask Parker's server for
     * new alerts and say them (Rokid's own push needs a Rokid developer
     * sign-in). Locked, it says the count once.
     */
    private void checkNews() {
        if (closed) return;
        ui.postDelayed(newsTick, Wire.NEWS_EVERY_MS);
        if (state != State.READY) return;
        new Thread(() -> {
            if (!online()) return;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(Wire.newsUrl(BuildConfig.PARKER_URL)).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setRequestProperty("Authorization", "Bearer " + BuildConfig.PARKER_KEY);
                c.setRequestProperty("X-Parker-Account", BuildConfig.PARKER_ACCOUNT);
                c.setRequestProperty(Wire.APP_HEADER, Wire.appTag(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE));
                if (c.getResponseCode() != 200) return;
                JSONObject j = new JSONObject(readAll(c.getInputStream()));
                String st = j.optString("status", "");
                String say = j.optString("say", "");
                int count = j.optInt("count", 0);
                String audioB64 = j.isNull("audio") ? null : j.optString("audio", null);
                if (say.isEmpty()) return;
                if (st.equals("locked")) {
                    if (count == lastLockedCount) return;
                    lastLockedCount = count;
                } else if (st.equals("news")) {
                    lastLockedCount = -1;
                } else {
                    return;
                }
                ui.post(() -> {
                    if (closed || state != State.READY) return;
                    keepTalking = true;       // so he can answer straight away
                    show(State.SPEAKING, "", say);
                    speak(say, audioB64);
                });
            } catch (Exception ignored) {
                // a missed check is tried again next minute
            } finally {
                if (c != null) c.disconnect();
            }
        }, "parker-news").start();
    }

    /**
     * Once a minute while Parker is open, busy or not: the Ops board's
     * numbers. Only counts and initials come back; a miss keeps the last
     * numbers and is tried again next minute.
     */
    private void checkBoard() {
        if (closed) return;
        ui.postDelayed(boardTick, Wire.BOARD_EVERY_MS);
        new Thread(() -> {
            if (!online()) return;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(Wire.homeUrl(BuildConfig.PARKER_URL)).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(45000);
                c.setRequestProperty("Authorization", "Bearer " + BuildConfig.PARKER_KEY);
                c.setRequestProperty("X-Parker-Account", BuildConfig.PARKER_ACCOUNT);
                c.setRequestProperty(Wire.APP_HEADER, Wire.appTag(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE));
                if (c.getResponseCode() != 200) return;
                JSONObject j = new JSONObject(readAll(c.getInputStream()));
                boolean live = "board".equals(j.optString("status", ""));
                String who = !live || j.isNull("next_who") ? "" : j.optString("next_who", "");
                long at = !live || j.isNull("next_at") ? 0 : j.optLong("next_at", 0);
                String nextText = !live || j.isNull("next_text") ? "" : j.optString("next_text", "");
                JSONObject names = live ? j.optJSONObject("labels") : null;
                final String[] caps = new String[BOARD_ROWS.length];
                for (int i = 0; i < caps.length; i++) {
                    String given = names == null || names.isNull(Wire.BOARD_KEYS[i]) ? "" : names.optString(Wire.BOARD_KEYS[i], "");
                    caps[i] = Wire.label(given, BOARD_ROWS[i]);
                }
                final String[] v = {
                    Wire.count(live ? num(j, "hq") : -1),
                    Wire.count(live ? num(j, "ledger") : -1),
                    Wire.count(live ? num(j, "gaps") : -1),
                    Wire.count(live ? num(j, "notes") : -1),
                    live ? Wire.wideCell(nextText, at, who, TimeZone.getDefault(), System.currentTimeMillis()) : "–",
                };
                ui.post(() -> {
                    if (closed) return;
                    for (int i = 0; i < cells.length; i++) {
                        cells[i].setText(v[i]);
                        captions[i].setText(caps[i]);
                    }
                });
            } catch (Exception ignored) {
                // a missed read keeps the last numbers; tried again next minute
            } finally {
                if (c != null) c.disconnect();
            }
        }, "parker-board").start();
    }

    private static int num(JSONObject j, String key) {
        return j.isNull(key) ? -1 : j.optInt(key, -1);
    }

    /** True when there's a validated internet connection right now. */
    private boolean online() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            return c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Rokid's system switches the glasses' Wi-Fi off to save power. Switch it
     * back on (allowed at targetSdk 28) and give it up to 15 s to rejoin a
     * known network, such as a phone's hotspot. Returns whether we're online.
     */
    private boolean ensureOnline() {
        if (online()) return true;
        try {
            if (wifi != null && !wifi.isWifiEnabled()) {
                note("Turning Wi-Fi on…");
                wifi.setWifiEnabled(true);
            }
        } catch (Exception ignored) {
        }
        long until = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < until) {
            if (online()) return true;
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return online();
            }
        }
        return online();
    }

    @Override
    protected void onDestroy() {
        closed = true;
        ui.removeCallbacksAndMessages(null);
        stopRequested = true;
        stopPlayback();
        if (tts != null) tts.shutdown();
        super.onDestroy();
    }
}
