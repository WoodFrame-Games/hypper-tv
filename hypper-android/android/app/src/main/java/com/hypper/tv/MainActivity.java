package com.hypper.tv;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.MediaMetadataRetriever;
import android.os.Bundle;
import android.text.method.ScrollingMovementMethod;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewParent;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

public class MainActivity extends Activity {

    static {
        System.loadLibrary("hypper_android");
    }

    public native boolean nativeStart(String cfg);

    public native void nativeStop();

    public native boolean nativeIsRunning();

    public native String nativeLogDrain();

    public native void nativePushFrame(byte[] rgb, int w, int h);

    private static TextView logView;
    private static Activity current;
    private static volatile boolean pumping = false;
    /** Поколение видеопотока: старый поток после рестарта видит gen != pumpGen и умирает. */
    private static volatile int pumpGen = 0;
    private volatile boolean sessionActive = false;
    private android.os.Handler pollHandler;

    private EditText room, cols, rows, cellW, cellH, textSize, fps, maxPlayers, password, mode,
            url, startSec, waitSec, cyField;
    private CheckBox patternBox;
    private Button startButton;

    public static void log(String line) {
        // дублируем в logcat — так видно строки приложения через adb
        android.util.Log.i("HypperTV", line);
        final Activity act = current;
        if (act == null || logView == null) {
            return;
        }
        act.runOnUiThread(() -> {
            boolean followTail = isLogAtBottom();
            logView.append(line);
            logView.append("\n");
            if (followTail) {
                logView.post(() -> {
                    if (logView.getLayout() != null) {
                        int contentHeight = logView.getLayout().getHeight()
                                + logView.getPaddingTop() + logView.getPaddingBottom();
                        int maxScroll = Math.max(0, contentHeight - logView.getHeight());
                        logView.scrollTo(0, maxScroll);
                    }
                });
            }
        });
    }

    private static boolean isLogAtBottom() {
        if (logView == null || logView.getLayout() == null) {
            return true;
        }
        int contentHeight = logView.getLayout().getHeight()
                + logView.getPaddingTop() + logView.getPaddingBottom();
        return logView.getScrollY() + logView.getHeight() >= contentHeight - 24;
    }

    static boolean isPumping() {
        return pumping;
    }

    static boolean isPumping(int gen) {
        return pumping && gen == pumpGen;
    }

    static boolean isWorkerRunning() {
        Activity act = current;
        return act instanceof MainActivity && ((MainActivity) act).nativeIsRunning();
    }

    static Activity currentActivity() {
        return current;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = this;

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 24, 24, 24);
        scroll.addView(root);

        room = field(root, "Room (tags allowed: <color=green>HypperTV</color>)", "HypperTV");
        cols = field(root, "Columns", "7");
        rows = field(root, "Rows", "5");
        // Resolution inside a monitor is fixed (18x10 at 50%); the knobs are
        // hidden on purpose - they only make the picture worse.
        cellW = hiddenField("22");
        cellH = hiddenField("12");
        textSize = hiddenField("42");
        fps = field(root, "Frames/s", "2");
        maxPlayers = field(root, "Max players", "10");
        password = field(root, "Password", "");
        mode = field(root, "Mode (0 Free / 1 Private / 2 Adventure)", "0");
        url = field(root, "Video URL (YouTube or mp4)", "");
        startSec = field(root, "Start at second", "0");
        waitSec = field(root, "Wait for player/load (sec, 0 = off)", "20");
        cyField = field(root, "Wall center Y (0 = auto)", "0");

        patternBox = new CheckBox(this);
        patternBox.setText("Calibration: hue per column, brightness per row, white marker top-left");
        patternBox.setTextSize(12f);
        root.addView(patternBox);

        restorePrefs();
        restoreBool("pattern", patternBox);

        // Параметры можно передать интентом (удобно для проверок):
        //   adb shell am start -n com.hypper.tv/.MainActivity \
        //     --es room HypperTV --es password 1234 --es wait 60 \
        //     --es url https://youtu.be/XXX --ez pattern true --ez autostart true
        android.content.Intent it = getIntent();
        applyIntentField(it, "room", room);
        applyIntentField(it, "cols", cols);
        applyIntentField(it, "rows", rows);
        applyIntentField(it, "w", cellW);
        applyIntentField(it, "h", cellH);
        applyIntentField(it, "size", textSize);
        applyIntentField(it, "fps", fps);
        applyIntentField(it, "max", maxPlayers);
        applyIntentField(it, "password", password);
        applyIntentField(it, "mode", mode);
        applyIntentField(it, "url", url);
        applyIntentField(it, "startSec", startSec);
        applyIntentField(it, "wait", waitSec);
        applyIntentField(it, "cy", cyField);
        if (it.hasExtra("pattern")) {
            patternBox.setChecked(it.getBooleanExtra("pattern", false));
        }
        final boolean autoStart = it.getBooleanExtra("autostart", false);

        LinearLayout buttons = new LinearLayout(this);
        startButton = new Button(this);
        startButton.setText("Start");
        Button stop = new Button(this);
        stop.setText("Stop");
        buttons.addView(startButton);
        buttons.addView(stop);
        root.addView(buttons);

        TextView hint = new TextView(this);
        hint.setText("Start creates a room, waits for a game client to join and finish loading, "
                + "then builds the wall and streams frames. Join the room from the game on "
                + "another device. 0 seconds = no waiting.");
        hint.setTextSize(12f);
        root.addView(hint);

        logView = new TextView(this);
        logView.setMovementMethod(new ScrollingMovementMethod());
        logView.setTextColor(Color.parseColor("#CCCCCC"));
        logView.setBackgroundColor(Color.parseColor("#101014"));
        logView.setGravity(Gravity.TOP | Gravity.START);
        logView.setPadding(16, 16, 16, 16);
        logView.setTextSize(12f);
        int logHeight = (int) (220 * getResources().getDisplayMetrics().density);
        root.addView(logView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, logHeight));
        logView.setOnTouchListener((v, event) -> {
            ViewParent parent = v.getParent();
            if (parent != null) {
                int action = event.getActionMasked();
                parent.requestDisallowInterceptTouchEvent(
                        action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE);
            }
            return false;
        });

        startButton.setOnClickListener(v -> {
            if (sessionActive || nativeIsRunning()) {
                log("session already running or still stopping; press Stop and wait");
                return;
            }
            String video = text(url);
            String cfg = "room=" + enc(text(room))
                    + ";cols=" + text(cols)
                    + ";rows=" + text(rows)
                    + ";w=" + text(cellW)
                    + ";h=" + text(cellH)
                    + ";size=" + text(textSize)
                    + ";fps=" + text(fps)
                    + ";max=" + text(maxPlayers)
                    + ";password=" + enc(text(password))
                    + ";mode=" + text(mode)
                    + ";wait=" + text(waitSec)
                    + ";pattern=" + (patternBox.isChecked() ? "1" : "0")
                    + ";video=" + ((!text(url).isEmpty() && !patternBox.isChecked()) ? "1" : "0")
                    + ";cy=" + text(cyField)
                    + ";props=1000;vehicles=40";
            log("start: " + cfg);
            savePrefs();
            sessionActive = true;
            startButton.setEnabled(false);
            if (!nativeStart(cfg)) {
                sessionActive = false;
                startButton.setEnabled(true);
                log("failed to start worker thread");
                return;
            }
            try {
                android.content.Intent svc = new android.content.Intent(this, PumpService.class);
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }
            } catch (Throwable e) {
                log("service failed to start: " + e);
            }
            if (!video.isEmpty() && !patternBox.isChecked()) {
                startFramePump(video, text(startSec));
            }
        });

        stop.setOnClickListener(v -> {
            pumping = false;
            pumpGen++;
            nativeStop();
            sessionActive = false;
            // «Старт» включит handler, когда worker реально завершится:
            // nativeIsRunning() остаётся true, пока поток жив.
            startButton.setEnabled(false);
            stopService(new android.content.Intent(this, PumpService.class));
            log("stop");
        });

        setContentView(scroll);

        final android.os.Handler handler = new android.os.Handler(getMainLooper());
        pollHandler = handler;
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    String chunk = nativeLogDrain();
                    if (chunk != null && !chunk.isEmpty()) {
                        for (String line : chunk.split("\n")) {
                            if (!line.isEmpty()) {
                                log(line);
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                boolean running = nativeIsRunning();
                if (sessionActive && !running) {
                    sessionActive = false;
                    pumping = false;
                    pumpGen++;
                    stopService(new android.content.Intent(MainActivity.this, PumpService.class));
                    log("session ended; ready to start again");
                    if (startButton != null) {
                        startButton.setEnabled(true);
                    }
                } else if (!sessionActive && !running && startButton != null
                        && !startButton.isEnabled()) {
                    startButton.setEnabled(true);
                }
                handler.postDelayed(this, 500);
            }
        }, 500);

        if (autoStart) {
            new android.os.Handler(getMainLooper()).postDelayed(
                    () -> startButton.performClick(), 700);
        }
    }

    @Override
    protected void onDestroy() {
        if (pollHandler != null) {
            pollHandler.removeCallbacksAndMessages(null);
        }
        if (current == this) {
            current = null;
            logView = null;
        }
        super.onDestroy();
    }

    /** percent-encode значения для cfg-строки (room/password могут содержать ';' и '='). */
    private static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private void applyIntentField(android.content.Intent it, String key, EditText target) {
        if (it != null && it.hasExtra(key)) {
            String v = it.getStringExtra(key);
            if (v != null) {
                target.setText(v);
            }
        }
    }

    /** Поле, которое не показывается в UI (фиксированный параметр). */
    private EditText hiddenField(String def) {
        EditText e = new EditText(this);
        e.setText(def);
        return e;
    }

    /** Сохранение всех параметров между запусками приложения. */
    private void savePrefs() {
        android.content.SharedPreferences.Editor e =
                getSharedPreferences("hypper_tv", MODE_PRIVATE).edit();
        e.putString("room", text(room));
        e.putString("cols", text(cols));
        e.putString("rows", text(rows));
        e.putString("fps", text(fps));
        e.putString("max", text(maxPlayers));
        e.putString("password", text(password));
        e.putString("mode", text(mode));
        e.putString("url", text(url));
        e.putString("startSec", text(startSec));
        e.putString("wait", text(waitSec));
        e.putString("cy", text(cyField));
        e.putBoolean("pattern", patternBox != null && patternBox.isChecked());
        e.apply();
    }

    private void restorePrefs() {
        android.content.SharedPreferences p = getSharedPreferences("hypper_tv", MODE_PRIVATE);
        restoreField(p, "room", room);
        restoreField(p, "cols", cols);
        restoreField(p, "rows", rows);
        restoreField(p, "fps", fps);
        restoreField(p, "max", maxPlayers);
        restoreField(p, "password", password);
        restoreField(p, "mode", mode);
        restoreField(p, "url", url);
        restoreField(p, "startSec", startSec);
        restoreField(p, "wait", waitSec);
        restoreField(p, "cy", cyField);
    }

    private void restoreField(android.content.SharedPreferences p, String key, EditText target) {
        String v = p.getString(key, null);
        if (v != null) {
            target.setText(v);
        }
    }

    private void restoreBool(String key, android.widget.CheckBox box) {
        box.setChecked(getSharedPreferences("hypper_tv", MODE_PRIVATE)
                .getBoolean(key, false));
    }

    /** Достаём кадры из видео и отдаём в ядро: стена рисует их как текст. */
    private void startFramePump(final String input, final String startSecStr) {
        final float fpsValue;
        try {
            fpsValue = Math.max(0.2f, Float.parseFloat(text(fps)));
        } catch (Exception e) {
            return;
        }
        // Лимиты совпадают с parse_cfg() в Rust (w<=64, h<=48, cols<=40, rows<=25),
        // иначе размер кадра из Java не совпадёт с ожидаемым в ядре и вместо
        // видео молча включится градиент.
        final int tileW = Math.max(1, Math.min(64, parseInt(text(cellW), 22)));
        final int tileH = Math.max(1, Math.min(48, parseInt(text(cellH), 12)));
        final int wallW = Math.max(1, Math.min(40, parseInt(text(cols), 7))) * tileW;
        final int wallH = Math.max(1, Math.min(25, parseInt(text(rows), 5))) * tileH;
        long sm;
        try {
            sm = (long) (Double.parseDouble(startSecStr) * 1000);
        } catch (Exception e) {
            sm = 0;
        }
        final long startMs = sm;
        final int gen = ++pumpGen;
        pumping = true;
        log("video: frame " + wallW + "x" + wallH + " (" + tileW + "x" + tileH
                + " per panel, " + wallW / Math.max(1, tileW) + "x"
                + wallH / Math.max(1, tileH) + " panels)");
        final File dir = getCacheDir();
        new Thread(() -> {
            VideoResolver.Log log = MainActivity::log;
            log.line("video: " + input);
            if (!MainActivity.isPumping(gen)) {
                return;
            }
            File cached = VideoResolver.cached(dir, input, log);
            if (cached != null) {
                if (playFile(cached, wallW, wallH, fpsValue, startMs, log, gen)) {
                    return;
                }
                log.line("video: cache unreadable, resolving link again");
            }
            if (!MainActivity.isPumping(gen)) {
                return;
            }
            List<VideoResolver.Candidate> cands = VideoResolver.resolve(input, log);
            log.line("video: candidates " + cands.size() + ", wall " + wallW + "x" + wallH);
            List<VideoResolver.Candidate> dash = new ArrayList<>();
            List<VideoResolver.Candidate> hls = new ArrayList<>();
            for (VideoResolver.Candidate c : cands) {
                if (c.hls) {
                    hls.add(c);
                } else {
                    dash.add(c);
                }
            }
            boolean played = false;
            if (!dash.isEmpty()) {
                played = tryCandidates(dash, input, dir, wallW, wallH, fpsValue, startMs, log, gen);
            }
            if (!played && MainActivity.isPumping(gen)) {
                // Own parser: watch page + player JS n/sig solve -> direct URLs.
                List<VideoResolver.Candidate> own = VideoResolver.resolveOwn(input, dir, log);
                if (!own.isEmpty()) {
                    log.line("video: own parser candidates " + own.size());
                    played = tryCandidates(own, input, dir, wallW, wallH, fpsValue, startMs, log, gen);
                }
            }
            if (!played && MainActivity.isPumping(gen) && !hls.isEmpty()) {
                log.line("video: trying HLS fallback (" + hls.size() + ")");
                played = tryCandidates(hls, input, dir, wallW, wallH, fpsValue, startMs, log, gen);
            }
            if (!played) {
                log.line("video: all sources failed");
            }
        }, "video-pump-" + gen).start();
    }

    /** Tries candidates in order: download to cache, play file, else stream URL. */
    private boolean tryCandidates(List<VideoResolver.Candidate> cands, String source, File dir,
                                  int wallW, int wallH, float fpsValue, long startMs,
                                  VideoResolver.Log log, int gen) {
        for (int i = 0; i < cands.size() && i < 40 && MainActivity.isPumping(gen); i++) {
            VideoResolver.Candidate c = cands.get(i);
            log.line("trying: " + c.label);
            File f = VideoResolver.download(c, dir, 300L * 1024 * 1024, source, log, gen);
            if (f != null) {
                if (playFile(f, wallW, wallH, fpsValue, startMs, log, gen)) {
                    return true;
                }
                log.line("file unreadable, trying stream");
            } else {
                int http = VideoResolver.lastHttpCode;
                if (http == 400 || http == 403 || http == 404 || http == 410) {
                    // URL rejected by the CDN: streaming the same URL will fail too.
                    if (!c.hls) {
                        // DASH URLs of one video share the same restriction (e.g.
                        // googlevideo serves only a partial byte range): don't
                        // waste time on the remaining resolutions/clients.
                        log.line("DASH URLs rejected (HTTP " + http
                                + "), switching to own parser");
                        return false;
                    }
                    log.line("download rejected (HTTP " + http + "), next candidate");
                    continue;
                }
            }
            if (!MainActivity.isPumping(gen)) {
                return false;
            }
            HashMap<String, String> headers = new HashMap<>();
            headers.put("User-Agent", c.userAgent);
            headers.put("Referer", "https://www.youtube.com/");
            if (playUrl(c.url, headers, wallW, wallH, fpsValue, startMs, log, gen)) {
                return true;
            }
        }
        return false;
    }

    private boolean playFile(final File f, int wallW, int wallH, final float fpsValue,
                             final long startMs, final VideoResolver.Log log, final int gen) {
        // Fast path: sequential MediaCodec decoding (real-time capable).
        boolean ok = VideoPump.pump(f, wallW, wallH, fpsValue, startMs, new VideoPump.Sink() {
            @Override
            public void push(byte[] rgb, int w, int h) {
                if (!isPumping(gen)) {
                    return;
                }
                nativePushFrame(rgb, w, h);
            }

            @Override
            public boolean running() {
                return isPumping(gen) && MainActivity.this.nativeIsRunning();
            }

            @Override
            public void line(String s) {
                log.line(s);
            }
        });
        if (ok) {
            return true;
        }
        if (!isPumping(gen)) {
            return false;
        }
        log.line("video: MediaCodec failed, trying MediaMetadataRetriever");
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(f.getAbsolutePath());
            return pumpFrames(r, wallW, wallH, fpsValue, startMs, log, gen);
        } catch (Throwable e) {
            log.line("video: file - " + e);
            return false;
        } finally {
            try {
                r.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean playUrl(String url, HashMap<String, String> headers, int wallW, int wallH,
                            float fpsValue, long startMs, VideoResolver.Log log, int gen) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(url, headers);
            return pumpFrames(r, wallW, wallH, fpsValue, startMs, log, gen);
        } catch (Throwable e) {
            log.line("video: stream - " + e);
            return false;
        } finally {
            try {
                r.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean pumpFrames(MediaMetadataRetriever r, int wallW, int wallH, float fpsValue,
                               long startMs, VideoResolver.Log log, int gen) {
        String durStr = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
        long durMs = 0;
        try {
            durMs = durStr == null ? 0 : Long.parseLong(durStr);
        } catch (Exception ignored) {
        }
        String wStr = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
        String hStr = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
        log.line("video: " + wStr + "x" + hStr + ", " + (durMs / 1000) + " s, "
                + fpsValue + " fps");
        if (durMs <= 0) {
            log.line("video: duration unknown, reading frame by frame");
        }
        long step = (long) (1000 / fpsValue);
        long t = Math.max(0, startMs);
        int sent = 0;
        long startedAt = System.currentTimeMillis();
        Bitmap scaled = null;
        int[] px = new int[wallW * wallH];
        byte[] rgb = new byte[wallW * wallH * 3];
        try {
            while (isPumping(gen)) {
                if (!nativeIsRunning()) {
                    log.line("room closed/creation failed; stopping video");
                    pumping = false;
                    return sent > 0;
                }
                try {
                    Bitmap bm = r.getFrameAtTime(t * 1000L, MediaMetadataRetriever.OPTION_CLOSEST);
                    if (bm == null) {
                        if (t == 0) {
                            log.line("video: frame decode failed");
                            return false;
                        }
                        t = 0;
                        continue;
                    }
                    try {
                        if (scaled == null || scaled.getWidth() != wallW || scaled.getHeight() != wallH) {
                            scaled = Bitmap.createScaledBitmap(bm, wallW, wallH, false);
                        } else {
                            android.graphics.Canvas cv = new android.graphics.Canvas(scaled);
                            cv.drawBitmap(bm, new android.graphics.Rect(0, 0, bm.getWidth(), bm.getHeight()),
                                    new android.graphics.Rect(0, 0, wallW, wallH), null);
                        }
                    } finally {
                        if (bm != scaled) {
                            bm.recycle();
                        }
                    }
                    scaled.getPixels(px, 0, wallW, 0, 0, wallW, wallH);
                    for (int i = 0; i < px.length; i++) {
                        int c = px[i];
                        rgb[i * 3] = (byte) ((c >> 16) & 0xFF);
                        rgb[i * 3 + 1] = (byte) ((c >> 8) & 0xFF);
                        rgb[i * 3 + 2] = (byte) (c & 0xFF);
                    }
                    if (!isPumping(gen)) {
                        break;
                    }
                    nativePushFrame(rgb, wallW, wallH);
                    sent++;
                    if (sent % 10 == 0) {
                        long sec = Math.max(1, (System.currentTimeMillis() - startedAt) / 1000);
                        log.line("frames: " + sent + " (" + (sent / sec) + "/s), " + (t / 1000) + " s");
                    }
                    t += step;
                    if (durMs > 0 && t >= durMs) {
                        t = 0;
                    }
                    Thread.sleep(Math.max(10, step));
                } catch (InterruptedException e) {
                    break;
                } catch (Throwable e) {
                    log.line("video: frame error - " + e);
                    return sent > 0;
                }
            }
        } finally {
            if (scaled != null) {
                scaled.recycle();
            }
        }
        return true;
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private EditText field(LinearLayout parent, String label, String value) {
        TextView l = new TextView(this);
        l.setText(label);
        parent.addView(l);
        EditText e = new EditText(this);
        e.setText(value);
        e.setSingleLine(true);
        parent.addView(e);
        return e;
    }

    private String text(EditText e) {
        return e.getText().toString().trim();
    }
}
