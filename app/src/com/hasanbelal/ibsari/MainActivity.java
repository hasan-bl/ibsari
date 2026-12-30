package com.hasanbelal.ibsari;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.AudioAttributes;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity implements TextToSpeech.OnInitListener {

    private static final String TAG = "IBSARI";
    private static final int REQ_CAM = 1001;
    private static final int MAX_TOKENS = 60;

    static {
        System.loadLibrary("ibsari");
    }

    private static native int nativeInit(String modelPath, String mmprojPath, int threads, String libDir);
    private static native String nativeDescribe(byte[] jpeg, int maxTokens);
    private static native String nativeLastStats();
    private static native String nativeInitStats();
    private static native String nativeDescribeHex(byte[] jpeg, int maxTokens);
    private static native int nativeHexAvailable();
    private static native String nativeHexStats();
    private static native String nativeDrainLog();
    private static native void nativeShutdown();

    // ---- speech ----
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private volatile String ttsEngineUsed = "";
    private volatile String currentEngineLabel = "default";
    private volatile String ttsLangUsed = "";
    private final ArrayDeque<String> engineQueue = new ArrayDeque<>();
    private int engineTries = 0;
    private boolean engineQueueDone = false;

    // ---- camera ----
    private CameraManager camManager;
    private CameraDevice camDevice;
    private CameraCaptureSession session;
    private ImageReader reader;
    private SurfaceView preview;
    private Surface previewSurface;
    private HandlerThread camThread;
    private Handler camHandler;
    private HandlerThread workThread;
    private Handler workHandler;
    private volatile boolean pendingStart = false;
    private volatile long streamingAt = 0;
    private boolean noFrameWarned = false;

    private final AtomicBoolean busy = new AtomicBoolean(false);
    private volatile boolean running = false;
    private volatile boolean engineReady = false;
    private volatile String engineError = "";
    private volatile boolean hexAvailable = false;
    private boolean hexTried = false;

    // ---- counters ----
    private long frames = 0;
    private long totalMs = 0;
    private long lastMs = 0;
    private long lastStart = 0;
    private long lastGap = 0;
    private String lastText = "";
    private String lastSpoken = "";
    private long sessionFrames = 0;
    private long sessionStart = 0;
    private long sessionSeen = 0;
    private long sessionSkipped = 0;
    private long sessionConvFail = 0;
    private long sessionEmpty = 0;
    private int frameW = 0;
    private int frameH = 0;
    private boolean firstFrameLogged = false;

    private File logFile;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        Trace.init(this);
        Trace.start();
        Trace.event("boot dev=" + android.os.Build.MANUFACTURER + "_" + android.os.Build.MODEL
                + " sdk=" + android.os.Build.VERSION.SDK_INT
                + " cores=" + Runtime.getRuntime().availableProcessors()
                + " mem_mb=" + availMemMb());

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        preview = new SurfaceView(this);
        root.addView(preview, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        preview.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder h) {
                previewSurface = h.getSurface();
                Trace.event("preview surface created valid=" + (previewSurface != null && previewSurface.isValid()));
                if (pendingStart) {
                    pendingStart = false;
                    openCamera();
                }
            }

            @Override
            public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {
                previewSurface = h.getSurface();
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder h) {
                previewSurface = null;
            }
        });

        Button btn = new Button(this);
        btn.setText("إبصاري");
        btn.setTextSize(36f);
        btn.setContentDescription("إبصاري. زر واحد. اضغط للبدء أو للإيقاف. اضغط مطولاً لسماع القياسات.");
        root.addView(btn, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        btn.setOnClickListener(v -> toggle());
        btn.setOnLongClickListener(v -> {
            speakStats();
            return true;
        });

        File ldir = getExternalFilesDir(null);
        if (ldir == null) ldir = getFilesDir();
        logFile = new File(ldir, "ibsari.log");

        workThread = new HandlerThread("infer");
        workThread.start();
        workHandler = new Handler(workThread.getLooper());
        camThread = new HandlerThread("cam");
        camThread.start();
        camHandler = new Handler(camThread.getLooper());
        camManager = (CameraManager) getSystemService(CAMERA_SERVICE);

        startTtsPicker();
        prepareEngine();
    }

    // ---------- speech ----------

    private void startTtsPicker() {
        engineQueue.clear();
        engineQueue.add("com.google.android.tts");
        engineQueue.add("com.samsung.android.tts");
        engineQueue.add("");            // system default
        engineTries = 0;
        engineQueueDone = false;
        tryNextEngine();
    }

    private void tryNextEngine() {
        String engine = engineQueue.poll();
        if (engine == null) {
            engineQueueDone = true;
            Trace.event("tts none engine supports arabic");
            speakFallbackNoArabic();
            return;
        }
        engineTries++;
        String label = engine.isEmpty() ? "default" : engine;
        currentEngineLabel = label;
        Trace.event("tts try engine=" + label);
        try {
            if (tts != null) {
                try {
                    tts.shutdown();
                } catch (Throwable ignored) {
                }
            }
            tts = engine.isEmpty()
                    ? new TextToSpeech(this, this)
                    : new TextToSpeech(this, this, engine);
        } catch (Throwable t) {
            Trace.event("tts engine create failed " + label + " " + Trace.describe(t));
            tryNextEngine();
        }
    }

    @Override
    public void onInit(int status) {
        if (status != TextToSpeech.SUCCESS) {
            Trace.event("tts init failed status=" + status + " try=" + engineTries);
            if (!engineQueue.isEmpty()) tryNextEngine();
            else engineQueueDone = true;
            return;
        }
        int r = tts.setLanguage(new Locale("ar", "SA"));
        Locale used = new Locale("ar", "SA");
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            r = tts.setLanguage(new Locale("ar"));
            used = new Locale("ar");
        }
        boolean ok = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED;
        Trace.event("tts lang ar r=" + r + " ok=" + ok + " try=" + engineTries);
        if (!ok) {
            if (!engineQueue.isEmpty()) {
                tryNextEngine();
            } else {
                engineQueueDone = true;
                Trace.event("tts no engine supports arabic");
                speakFallbackNoArabic();
            }
            return;
        }
        ttsEngineUsed = currentEngineLabel;
        ttsLangUsed = used.toString();
        try {
            tts.setSpeechRate(1.4f);
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            tts.setAudioAttributes(attrs);
        } catch (Throwable t) {
            Trace.event("tts config failed " + t.getClass().getName());
        }
        ttsReady = true;
        Trace.event("tts ok engine=" + ttsEngineUsed + " lang=" + ttsLangUsed + " rate=1.4");
        tts.speak("إبصاري", TextToSpeech.QUEUE_FLUSH, null, "name");
    }

    private void speakFallbackNoArabic() {
        // No Arabic voice on this phone: say it once, plainly, so it is not a silent failure.
        try {
            if (tts != null) {
                ttsReady = true;
                tts.speak("لا يوجد صوت عربي على هذا الهاتف", TextToSpeech.QUEUE_FLUSH, null, "noar");
            }
        } catch (Throwable ignored) {
        }
    }

    private void speak(String s) {
        if (tts == null || !ttsReady) return;
        try {
            tts.speak(s, TextToSpeech.QUEUE_FLUSH, null, "u" + SystemClock.elapsedRealtime());
        } catch (Throwable t) {
            Trace.event("speak failed " + t.getClass().getName());
        }
    }

    private void speakAdd(String s) {
        if (tts == null || !ttsReady) return;
        try {
            tts.speak(s, TextToSpeech.QUEUE_ADD, null, "a" + SystemClock.elapsedRealtime());
        } catch (Throwable t) {
            Trace.event("speak failed " + t.getClass().getName());
        }
    }

    private void speakStats() {
        if (frames == 0) {
            speakAdd("لا توجد قياسات بعد");
            speakAdd(Trace.statusText());
            return;
        }
        double avg = (totalMs / (double) frames) / 1000.0;
        double last = lastMs / 1000.0;
        String s = String.format(Locale.US,
                "آخر إطار %.1f ثانية، المتوسط %.1f ثانية، عدد الإطارات %d", last, avg, frames);
        speakAdd(s);
        speakAdd(Trace.statusText());
        Log.i(TAG, "STATS frames=" + frames + " avg_s=" + avg + " last_s=" + last
                + " trace=" + Trace.statusText());
        Trace.event("stats frames=" + frames + " avg_s=" + String.format(Locale.US, "%.2f", avg)
                + " last_s=" + String.format(Locale.US, "%.2f", last) + " trace=" + Trace.statusText());
    }

    // ---------- engine ----------

    private void prepareEngine() {
        new Thread(() -> {
            String stage = "التحضير";
            try {
                File dir = getFilesDir();
                File m = new File(dir, "lfm.gguf");
                File p = new File(dir, "mmproj.gguf");
                if (!ModelStore.allPresent(this)) {
                    stage = "تنزيل النموذج";
                    long free = freeMb(dir);
                    Trace.event("storage free_mb=" + free + " before_download");
                    if (free >= 0 && free < 800) {
                        fail(stage, null, "الذاكرة ما كفت لتنزيل النموذج، فاضل " + free + " ميغا");
                        return;
                    }
                    boolean ok = ModelStore.ensure(this, s -> speak(s));
                    Trace.event("model ensure " + (ok ? "ok" : "failed"));
                    if (!ok) {
                        fail(stage, null, "فشل تنزيل النموذج، جرّب لما يكون في إنترنت");
                        return;
                    }
                } else {
                    Trace.event("model present, no download needed");
                }
                stage = "تحميل المحرك";
                int threads = Math.min(6, Runtime.getRuntime().availableProcessors());
                long t0 = SystemClock.elapsedRealtime();
                int rc;
                try {
                    rc = nativeInit(m.getAbsolutePath(), p.getAbsolutePath(), threads,
                            getApplicationInfo().nativeLibraryDir);
                } catch (UnsatisfiedLinkError e) {
                    fail(stage + ":jni", e, "المكتبة ما اشتغلت");
                    return;
                }
                long dt = SystemClock.elapsedRealtime() - t0;
                String initStats = "";
                try {
                    initStats = nativeInitStats();
                } catch (Throwable t) {
                    Trace.event("initstats unavailable " + t.getClass().getName());
                }
                Log.i(TAG, "ENGINE init rc=" + rc + " ms=" + dt + " threads=" + threads);
                Trace.event("engine rc=" + rc + " init_ms=" + dt + " threads=" + threads + " " + initStats);
                try {
                    hexAvailable = nativeHexAvailable() == 1;
                } catch (Throwable t) {
                    hexAvailable = false;
                }
                Trace.event("hex available=" + hexAvailable);
                drainNativeLog("nativelog");
                if (rc == 0) {
                    engineReady = true;
                    speak("جاهز");
                } else {
                    String why = engineReason(rc);
                    Trace.event("engine failed rc=" + rc + " reason=" + why);
                    engineError = why;
                    speak(why);
                    Trace.flushNow();
                }
            } catch (Throwable t) {
                fail(stage, t, reasonFor(t));
            }
        }, "engine").start();
    }

    private String engineReason(int rc) {
        switch (rc) {
            case -1: return "ما قدرت أفتح النموذج";
            case -2: return "ما قدرت أجهّز ذاكرة المحرك";
            case -3: return "ما لقيت ملف الرؤية";
            case -4: return "ملف الرؤية ما اشتغل";
            default: return "المحرك ما اشتغل، رمز " + rc;
        }
    }

    private String reasonFor(Throwable t) {
        String msg = t.getMessage() == null ? "" : t.getMessage();
        if (t instanceof UnsatisfiedLinkError) return "المكتبة ما اشتغلت";
        if (msg.contains("ENOSPC") || msg.toLowerCase(Locale.US).contains("no space")) return "الذاكرة ما كفت";
        if (t instanceof OutOfMemoryError) return "الذاكرة ما كفت";
        if (t instanceof java.io.FileNotFoundException) return "ما لقيت ملف النموذج داخل التطبيق";
        return "ما قدرت أجهّز المحرك";
    }

    private void fail(String stage, Throwable t, String spoken) {
        String detail = t == null ? "stage=" + stage : "stage=" + stage + " " + Trace.describe(t);
        Log.e(TAG, "FAIL " + detail);
        Trace.event("engine fail " + detail);
        Trace.flushNow();
        engineError = spoken;
        speak(spoken);
    }

    private long freeMb(File dir) {
        try {
            android.os.StatFs st = new android.os.StatFs(dir.getAbsolutePath());
            return st.getAvailableBytes() / (1024L * 1024L);
        } catch (Throwable t) {
            return -1;
        }
    }

    private void copyAsset(String name, File out) throws Exception {
        if (out.exists() && out.length() > 0) return;
        File tmp = new File(out.getAbsolutePath() + ".part");
        InputStream in = getAssets().open(name);
        FileOutputStream fo = new FileOutputStream(tmp);
        byte[] buf = new byte[1 << 20];
        int n;
        while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
        fo.getFD().sync();
        fo.close();
        in.close();
        if (!tmp.renameTo(out)) {
            tmp.delete();
            throw new Exception("rename failed");
        }
    }

    // ---------- control ----------

    private void toggle() {
        if (running) stopAll();
        else startAll();
    }

    private void startAll() {
        if (!engineReady) {
            speak(engineError.isEmpty() ? "المحرك لم يجهز بعد" : engineError);
            Trace.event("start refused engine_ready=false");
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Trace.event("start refused camera_permission=missing");
            speak("أحتاج إذن الكاميرا");
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAM);
            return;
        }
        running = true;
        sessionStart = SystemClock.elapsedRealtime();
        sessionFrames = 0;
        sessionSeen = 0;
        sessionSkipped = 0;
        sessionConvFail = 0;
        sessionEmpty = 0;
        firstFrameLogged = false;
        hexTried = false;
        streamingAt = 0;
        noFrameWarned = false;
        Trace.event("session start engine=ready cam_permission=granted");
        speak("بدأت");
        openCamera();
    }

    private void stopAll() {
        running = false;
        try {
            if (session != null) session.close();
        } catch (Exception ignored) {
        }
        session = null;
        try {
            if (camDevice != null) camDevice.close();
        } catch (Exception ignored) {
        }
        camDevice = null;
        try {
            if (reader != null) reader.close();
        } catch (Exception ignored) {
        }
        reader = null;
        lastSpoken = "";
        if (sessionStart > 0) {
            Trace.event("session end n=" + sessionFrames + " seen=" + sessionSeen
                    + " skipped=" + sessionSkipped + " convfail=" + sessionConvFail
                    + " empty=" + sessionEmpty
                    + " dur_s=" + ((SystemClock.elapsedRealtime() - sessionStart) / 1000));
            sessionStart = 0;
            drainNativeLog("nativelog");
            Trace.flushNow();
        }
        speakAdd("توقفت");
        speakStats();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code == REQ_CAM) {
            boolean granted = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED;
            Trace.event("camera permission result granted=" + granted);
            if (granted) startAll();
            else speak("بدون إذن الكاميرا لا يعمل التطبيق");
        }
    }

    // ---------- camera ----------

    private String pickBackCamera() throws Exception {
        for (String id : camManager.getCameraIdList()) {
            CameraCharacteristics c = camManager.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) return id;
        }
        String[] ids = camManager.getCameraIdList();
        return ids.length > 0 ? ids[0] : null;
    }

    private Size pickSize(String id) throws Exception {
        CameraCharacteristics c = camManager.getCameraCharacteristics(id);
        StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
        if (sizes == null || sizes.length == 0) return new Size(640, 480);
        // Fixed comparison size: the supported size whose long edge is closest to 512, 4:3 preferred.
        Size best = null;
        double bestScore = Double.MAX_VALUE;
        for (Size s : sizes) {
            int lng = Math.max(s.getWidth(), s.getHeight());
            int sht = Math.min(s.getWidth(), s.getHeight());
            double ar = (double) lng / (double) sht;
            double score = Math.abs(lng - 512) * 10.0 + Math.abs(ar - 4.0 / 3.0) * 100.0;
            if (score < bestScore) { bestScore = score; best = s; }
        }
        if (best != null) return best;
        Arrays.sort(sizes, Comparator.comparingLong(s -> (long) s.getWidth() * s.getHeight()));
        return sizes[0];
    }

    private void openCamera() {
        Surface previewS = previewSurface;
        if (previewS == null || !previewS.isValid()) {
            pendingStart = true;
            Trace.event("camera waiting for preview surface");
            return;
        }
        try {
            final String id = pickBackCamera();
            if (id == null) {
                Trace.event("camera none found");
                speak("لا توجد كاميرا");
                running = false;
                return;
            }
            final Size size = pickSize(id);
            frameW = size.getWidth();
            frameH = size.getHeight();
            Trace.event("camera opening id=" + id + " size=" + frameW + "x" + frameH);
            Log.i(TAG, "CAMERA id=" + id + " size=" + frameW + "x" + frameH);
            reader = ImageReader.newInstance(frameW, frameH, ImageFormat.YUV_420_888, 3);
            reader.setOnImageAvailableListener(onImage, camHandler);
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                Trace.event("camera permission missing at open");
                return;
            }
            camManager.openCamera(id, deviceCallback, camHandler);
        } catch (Exception e) {
            Log.e(TAG, "CAMERA open failed", e);
            Trace.event("camera open failed " + Trace.describe(e));
            Trace.flushNow();
            speak("تعذر فتح الكاميرا");
            running = false;
        }
    }

    private final CameraDevice.StateCallback deviceCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice device) {
            camDevice = device;
            Trace.event("camera opened");
            try {
                java.util.List<Surface> targets = new java.util.ArrayList<>();
                Surface ps = previewSurface;
                if (ps != null && ps.isValid()) targets.add(ps);
                targets.add(reader.getSurface());
                device.createCaptureSession(targets, sessionCallback, camHandler);
            } catch (Exception e) {
                Log.e(TAG, "CAMERA session failed", e);
                Trace.event("camera session failed " + Trace.describe(e));
                Trace.flushNow();
                speak("تعذر تشغيل الكاميرا");
                running = false;
            }
        }

        @Override
        public void onDisconnected(CameraDevice device) {
            Trace.event("camera disconnected");
            device.close();
            camDevice = null;
        }

        @Override
        public void onError(CameraDevice device, int error) {
            Log.e(TAG, "CAMERA device error " + error);
            Trace.event("camera device error code=" + error);
            Trace.flushNow();
            speak("الكاميرا ما اشتغلت، رمز " + error);
            device.close();
            camDevice = null;
            running = false;
        }
    };

    private final CameraCaptureSession.StateCallback sessionCallback = new CameraCaptureSession.StateCallback() {
        @Override
        public void onConfigured(CameraCaptureSession s) {
            session = s;
            try {
                CaptureRequest.Builder b = camDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                Surface ps = previewSurface;
                if (ps != null && ps.isValid()) b.addTarget(ps);
                b.addTarget(reader.getSurface());
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                s.setRepeatingRequest(b.build(), null, camHandler);
                streamingAt = SystemClock.elapsedRealtime();
                Trace.event("camera streaming preview=" + (ps != null && ps.isValid()));
                camHandler.postDelayed(noFrameWatch, 3000);
            } catch (Exception e) {
                Log.e(TAG, "CAMERA request failed", e);
                Trace.event("camera request failed " + Trace.describe(e));
                Trace.flushNow();
                speak("تعذر تشغيل الكاميرا");
                running = false;
            }
        }

        @Override
        public void onConfigureFailed(CameraCaptureSession s) {
            Log.e(TAG, "CAMERA configure failed");
            Trace.event("camera configure failed");
            Trace.flushNow();
            speak("تعذر تشغيل الكاميرا");
            running = false;
        }
    };

    private final Runnable noFrameWatch = () -> {
        if (!running || noFrameWarned) return;
        if (sessionSeen == 0 && streamingAt > 0) {
            noFrameWarned = true;
            Trace.event("camera no frames in 3s since streaming");
        }
    };

    private final ImageReader.OnImageAvailableListener onImage = r -> {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            sessionSeen++;
            if (!running || !engineReady || !busy.compareAndSet(false, true)) {
                sessionSkipped++;
                img.close();
                return;
            }
            long t0 = SystemClock.elapsedRealtime();
            byte[] data = yuvToJpeg(img, 85);
            int w = img.getWidth();
            int h = img.getHeight();
            img.close();
            img = null;
            if (data == null || data.length == 0) {
                sessionConvFail++;
                busy.set(false);
                Trace.event("frame conv failed " + w + "x" + h);
                return;
            }
            if (!firstFrameLogged) {
                firstFrameLogged = true;
                Trace.event("first frame " + w + "x" + h + " jpeg=" + data.length
                        + " conv_ms=" + (SystemClock.elapsedRealtime() - t0)
                        + " since_stream_ms=" + (streamingAt > 0 ? (SystemClock.elapsedRealtime() - streamingAt) : -1));
            }
            final byte[] payload = data;
            workHandler.post(() -> process(payload));
        } catch (Throwable t) {
            Log.e(TAG, "FRAME read failed", t);
            Trace.event("frame read failed " + Trace.describe(t));
            if (img != null) img.close();
            busy.set(false);
        }
    };

    private static byte[] yuvToJpeg(Image img, int quality) {
        try {
            int w = img.getWidth();
            int h = img.getHeight();
            byte[] nv21 = new byte[w * h + (w * h) / 2];
            Image.Plane[] planes = img.getPlanes();
            ByteBuffer y = planes[0].getBuffer();
            int yRow = planes[0].getRowStride();
            int pos = 0;
            for (int r = 0; r < h; r++) {
                y.position(r * yRow);
                y.get(nv21, pos, w);
                pos += w;
            }
            ByteBuffer u = planes[1].getBuffer();
            ByteBuffer v = planes[2].getBuffer();
            int uvRow = planes[1].getRowStride();
            int uvPix = planes[1].getPixelStride();
            for (int r = 0; r < h / 2; r++) {
                for (int c = 0; c < w / 2; c++) {
                    int i = r * uvRow + c * uvPix;
                    nv21[pos++] = v.get(i);
                    nv21[pos++] = u.get(i);
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            new YuvImage(nv21, ImageFormat.NV21, w, h, null)
                    .compressToJpeg(new Rect(0, 0, w, h), quality, out);
            return out.toByteArray();
        } catch (Throwable t) {
            Log.e(TAG, "yuvToJpeg failed", t);
            Trace.event("yuv failed " + Trace.describe(t));
            return null;
        }
    }

    private void process(byte[] jpeg) {
        try {
            long t0 = SystemClock.elapsedRealtime();
            long gap = lastStart > 0 ? t0 - lastStart : 0;
            lastStart = t0;
            String text = nativeDescribe(jpeg, MAX_TOKENS);
            long dt = SystemClock.elapsedRealtime() - t0;
            lastMs = dt;
            lastGap = gap;
            frames++;
            totalMs += dt;
            String st = nativeLastStats();
            String trimmed = text == null ? "" : text.trim();
            if (trimmed.length() == 0) {
                sessionEmpty++;
                Trace.event("frame empty n=" + frames + " total=" + dt + " " + st);
            } else {
                sessionFrames++;
                lastText = trimmed;
                Log.i(TAG, "FRAME ms=" + dt + " gap=" + gap + " n=" + frames + " " + st);
                String shortText = trimmed.length() > 80 ? trimmed.substring(0, 80) : trimmed;
                Trace.event("frame n=" + frames + " " + frameW + "x" + frameH + " total=" + dt
                        + " gap=" + gap + " " + st + " txt=" + shortText);
            }
            if (hexAvailable && !hexTried) {
                hexTried = true;
                long h0 = SystemClock.elapsedRealtime();
                String hx = nativeDescribeHex(jpeg, MAX_TOKENS);
                long hdt = SystemClock.elapsedRealtime() - h0;
                String hs = nativeHexStats();
                String ht = hx == null ? "" : hx.trim();
                if (ht.length() > 60) ht = ht.substring(0, 60);
                Trace.event("hexframe total=" + hdt + " " + hs + " txt=" + ht);
                drainNativeLog("hexlog");
            }
            if (lastText.length() > 0) {
                boolean same = lastText.equals(lastSpoken);
                boolean busySpeaking = tts != null && tts.isSpeaking();
                if (same) {
                    Log.i(TAG, "SPEECH skipped (same)");
                } else if (busySpeaking) {
                    Log.i(TAG, "SPEECH skipped (still speaking)");
                } else {
                    lastSpoken = lastText;
                    speak(lastText);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "FRAME failed", t);
            Trace.event("frame failed " + Trace.describe(t));
        } finally {
            busy.set(false);
        }
    }

    // ---------- misc ----------

    private void drainNativeLog(String tag) {
        try {
            String log = nativeDrainLog();
            if (log == null || log.isEmpty()) return;
            String[] lines = log.split("\n");
            int sent = 0;
            for (String line : lines) {
                String t = line.trim();
                if (t.isEmpty()) continue;
                if (t.length() > 300) t = t.substring(0, 300);
                Trace.event(tag + " " + t);
                sent++;
            }
        } catch (Throwable t) {
            Trace.event("drainlog failed " + t.getClass().getName());
        }
    }

    private long availMemMb() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            return mi.availMem / (1024L * 1024L);
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    protected void onDestroy() {
        running = false;
        try {
            if (session != null) session.close();
        } catch (Exception ignored) {
        }
        try {
            if (camDevice != null) camDevice.close();
        } catch (Exception ignored) {
        }
        try {
            if (reader != null) reader.close();
        } catch (Exception ignored) {
        }
        if (tts != null) tts.shutdown();
        try {
            nativeShutdown();
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }
}
