package com.example.a6000remote;

import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.hardware.Camera;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.SystemClock;
import android.text.format.Formatter;
import android.util.Log;
import android.util.Pair;
import android.view.SurfaceHolder;
import com.github.ma1co.openmemories.framework.DeviceInfo;
import com.github.ma1co.openmemories.framework.ImageInfo;
import com.github.ma1co.openmemories.framework.MediaManager;
import com.sony.scalar.hardware.CameraEx;
import com.sony.scalar.hardware.CameraSequence;
import com.sony.scalar.hardware.DeviceBuffer;
import com.sony.scalar.hardware.DeviceMemory;
import com.sony.scalar.media.AvindexContentInfo;
import com.sony.scalar.provider.AvindexStore;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class CameraController {
    public interface StatusListener {
        void onCameraEvent(String summary);
    }

    // Reopening the camera on the same surface fails (the old overlay is not released): it has to be recreated.
    // Called on the main thread; when it is shown again, surfaceCreated starts the live view.
    public interface SurfaceHost {
        void setPreviewSurfaceVisible(boolean visible);
    }

    private static final String TAG = "A6000Remote";
    private static final int LV_WIDTH = 640;
    private static final int LV_HEIGHT = 0;
    private static final int LV_FORMAT_JPEG = 256;
    // About 30 per second are sent; asking for 60 means there is always a fresh one waiting
    private static final int LV_FPS_MILLI = 60000;
    private static final int LV_MAX_KB = 100;
    private static final int LV_MAX_BYTES = LV_MAX_KB * 1024;
    private static final int LV_COMPRESS_RATE = 22;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private StatusListener listener;
    private SurfaceHost surfaceHost;

    private CameraEx cameraEx;
    private Camera normalCam;
    private CameraSequence cameraSeq;
    private boolean previewRunning = false;
    private boolean liveSeqRunning = false;
    private SurfaceHolder currentHolder;

    private final Object lvLock = new Object();
    private final ByteBuffer lvDirectBuf = ByteBuffer.allocateDirect(LV_MAX_BYTES);
    private byte[] cachedJpeg;
    private long cachedJpegTimeMs = 0;
    private long cachedJpegStamp = 0;
    private long framesCaptured = 0;
    private String previewError = "";

    private final Object shootLock = new Object();
    private volatile boolean shooting = false;
    private volatile boolean mediaBusy = false;
    private volatile String lastShotTime = "";
    private volatile String lastShotStatus = Lang.screen("Listo", "Ready");
    private volatile int totalShots = 0;
    private volatile int selfTimerSec = 0;
    // End of the self-timer countdown (elapsedRealtime clock); 0 if none
    private volatile long timerEndsAt = 0;
    private volatile boolean timerCancelled = false;
    private volatile int failedShots = 0;
    // No new files in 45 s counts as lost: leaves room for noise reduction on long exposures
    private final PhotoSaveWatch saveWatch = new PhotoSaveWatch(
            new File(Environment.getExternalStorageDirectory(), "DCIM"), 45000L, 1000L, new PhotoSaveWatch.Listener() {
        @Override
        public void onSaveResult(int saved, int lost) {
            if (Lang.screen("Guardando...", "Saving...").equals(lastShotStatus)) lastShotStatus = lost > 0 ? Lang.screen("No guardada", "Not saved") : "OK";
            notifyEvent(lost > 0 ? lost + (lost == 1 ? Lang.screen(" foto NO GUARDADA", " photo NOT SAVED") : Lang.screen(" fotos NO GUARDADAS", " photos NOT SAVED")) + Lang.screen(" en la tarjeta", " to the card")
                    : saved == 1 ? Lang.screen("Foto guardada", "Photo saved") : saved + Lang.screen(" fotos guardadas", " photos saved"));
        }
    });
    private volatile boolean adbActive = false;
    private volatile String adbError = "";
    private volatile long lastFrameOkMs = 0;
    private volatile long lastSeqRestartAttemptMs = 0;

    private String cachedModel;
    private String cachedFirmware;
    private String cachedSerial;
    private Boolean cachedIsCamera;
    private JSONObject cachedLensJson;
    private JSONObject cachedSupJson;
    private long metaCacheAtMs = 0;

    // Actual result of the last AF (Camera.autoFocus callback)
    private volatile long afSeq = 0;
    private volatile boolean lastAfKnown = false;
    private volatile boolean lastAfOk = false;
    private volatile long lastAfTimeMs = 0;
    private volatile String lastAfError = "";

    // Touch focus and magnifier
    private String savedFocusArea;
    private volatile float lastTouchX = 0.5f;
    private volatile float lastTouchY = 0.5f;
    private volatile String lastFocusPoint = "";
    private volatile String lastFocusRects = "";
    private volatile boolean magOn = false;
    private volatile int magRatio = 100;
    private volatile long magSeq = 0;
    private volatile String lastMagInfo = "";

    // Preview histogram (last AnalizedData)
    private volatile short[] histY;
    private volatile short[] histR;
    private volatile short[] histG;
    private volatile short[] histB;
    private volatile long histTimeMs = 0;
    private volatile long histCount = 0;

    private final Set<String> warnedKeys = new HashSet<String>();

    private volatile int powerZoomStatus = -1;
    private volatile int maxZoomSpeed = -1;
    private volatile int zoomOpticalPos = -1;
    private volatile int zoomOpticalMag = 100;
    private volatile int zoomDigitalMag = 100;
    private volatile boolean zoomStopped = true;
    private volatile String lastZoomError = "";

    // Timelapse state
    private volatile boolean tlActive = false;
    private volatile int tlIntervalSec = 5;
    private volatile int tlTargetCount = 0;
    private volatile int tlDoneCount = 0;
    private volatile int tlFailedCount = 0;
    private volatile long tlNextShotAtMs = 0;

    private final Runnable tlRunnable = new Runnable() {
        @Override
        public void run() {
            if (!tlActive) return;
            if (shooting) {
                tlFailedCount++;
                Log.w(TAG, "Timelapse: tick skipped, previous shot in progress");
            } else if (triggerShoot(false).optBoolean("ok", false)) {
                tlDoneCount++;
            } else {
                tlFailedCount++;
                Log.w(TAG, "Timelapse: shot rejected");
            }
            // Failed attempts also count towards the target: the series always ends
            if (tlTargetCount > 0 && tlDoneCount + tlFailedCount >= tlTargetCount) {
                tlActive = false;
                tlNextShotAtMs = 0;
                notifyEvent(Lang.screen("Timelapse completado (", "Timelapse finished (") + tlDoneCount + (tlFailedCount > 0 ? ", " + tlFailedCount + Lang.screen(" fallidas", " failed") : "") + ")");
                return;
            }
            long delayMs = tlIntervalSec * 1000L;
            tlNextShotAtMs = System.currentTimeMillis() + delayMs;
            mainHandler.postDelayed(this, delayMs);
        }
    };

    private final Runnable zoomStopRunnable = new Runnable() {
        @Override
        public void run() {
            stopZoom();
        }
    };

    private final Runnable shotTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (!shooting) return;
            shooting = false;
            if (timerEndsAt > 0) {
                timerEndsAt = 0;
                try { cameraEx.cancelSelfTimerShutter(); } catch (Throwable ignored) {}
            }
            shotFailed();
            lastShotStatus = "Timeout";
            try { if (cameraEx != null) cameraEx.cancelTakePicture(); } catch (Throwable ignored) {}
            restartPreviewAfterShot();
            notifyEvent(Lang.screen("Disparo: timeout", "Shot: timeout"));
        }
    };

    private final Runnable restartSeqRunnable = new Runnable() {
        @Override
        public void run() {
            if (shooting || cameraEx == null || currentHolder == null) return;
            synchronized (CameraController.this) {
                stopLiveViewSequence();
                startLiveViewSequence();
            }
        }
    };

    public CameraController(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public void setAdbActive(boolean active) {
        this.adbActive = active;
    }

    public void setAdbError(String err) {
        this.adbError = err != null ? err : "";
    }

    public boolean isShooting() {
        return shooting || mediaBusy;
    }

    public void setSurfaceHost(SurfaceHost h) {
        surfaceHost = h;
    }

    private void showSurface(boolean visible) {
        if (surfaceHost != null) surfaceHost.setPreviewSurfaceVisible(visible);
    }

    public void setStatusListener(StatusListener l) {
        this.listener = l;
    }

    private void notifyEvent(final String msg) {
        if (listener != null) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (listener != null) listener.onCameraEvent(msg);
                }
            });
        }
    }

    public synchronized void openCamera() {
        if (cameraEx != null || normalCam != null) return;
        try {
            if (DeviceInfo.getInstance().isCamera()) {
                cameraEx = CameraEx.open(0, null);
                normalCam = cameraEx.getNormalCamera();
                cameraEx.setPowerZoomListener(new CameraEx.PowerZoomListener() {
                    @Override
                    public void onChanged(int status, CameraEx cam) {
                        powerZoomStatus = status;
                    }
                });
                cameraEx.setZoomChangeListener(new CameraEx.ZoomChangeListener() {
                    @Override
                    public void onChanged(CameraEx.ZoomInfo info, CameraEx cam) {
                        if (info != null) {
                            zoomOpticalPos = info.opticalPosition;
                            zoomOpticalMag = info.opticalMagnification;
                            zoomDigitalMag = info.digitalMagnification;
                            zoomStopped = info.stopped;
                        }
                    }
                });
                refreshMaxZoomSpeed();
                cameraEx.setShutterListener(new CameraEx.ShutterListener() {
                    @Override
                    public void onShutter(int status, CameraEx cam) {
                        // The user cancelled the countdown: not a failure
                        if (timerCancelled && status == CameraEx.ShutterListener.STATUS_CANCELED) {
                            timerCancelled = false;
                            return;
                        }
                        mainHandler.removeCallbacks(shotTimeoutRunnable);
                        shooting = false;
                        timerEndsAt = 0;
                        if (status == CameraEx.ShutterListener.STATUS_OK) {
                            totalShots++;
                            lastShotStatus = Lang.screen("Guardando...", "Saving...");
                            saveWatch.shotTaken(filesPerShot());
                            lastShotTime = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date());
                        } else if (status == CameraEx.ShutterListener.STATUS_CANCELED) {
                            lastShotStatus = Lang.screen("Cancelado", "Cancelled");
                            shotFailed();
                        } else {
                            lastShotStatus = "Error (" + status + ")";
                            shotFailed();
                        }
                        try {
                            cam.cancelTakePicture();
                        } catch (Throwable ignored) {}
                        try {
                            if (normalCam != null) normalCam.cancelAutoFocus();
                        } catch (Throwable ignored) {}
                        mainHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                restartPreviewAfterShot();
                            }
                        }, 120L);
                        notifyEvent(Lang.screen("Disparo: ", "Shot: ") + lastShotStatus);
                    }
                });
                metaCacheAtMs = 0;
                restoreColor();
                selfTimerSec = cameraEx.createParametersModifier(normalCam.getParameters()).getSelfTimer();
                registerExtraListeners();
            } else {
                normalCam = Camera.open();
            }
        } catch (Throwable t) {
            previewError = t.toString();
            cameraEx = null;
            normalCam = null;
        }
    }

    public synchronized void startPreview(SurfaceHolder holder) {
        currentHolder = holder;
        if (normalCam == null || holder == null) return;
        try {
            if (!previewRunning) {
                normalCam.setPreviewDisplay(holder);
                normalCam.startPreview();
                previewRunning = true;
            }
            if (cameraEx != null && !liveSeqRunning) {
                startLiveViewSequence();
            }
            previewError = "";
        } catch (Throwable t) {
            previewError = t.toString();
        }
    }

    private void startLiveViewSequence() {
        if (cameraEx == null || liveSeqRunning) return;
        try {
            cameraSeq = CameraSequence.open(cameraEx);
            CameraSequence.Options opts = new CameraSequence.Options();
            opts.setOption(CameraSequence.Options.PREVIEW_FRAME_RATE, LV_FPS_MILLI);
            opts.setOption(CameraSequence.Options.PREVIEW_FRAME_WIDTH, LV_WIDTH);
            opts.setOption(CameraSequence.Options.PREVIEW_FRAME_HEIGHT, LV_HEIGHT);
            opts.setOption(CameraSequence.Options.PREVIEW_FRAME_FORMAT, LV_FORMAT_JPEG);
            opts.setOption(CameraSequence.Options.PREVIEW_FRAME_MAX_NUM, 1);
            opts.setOption(CameraSequence.Options.JPEG_COMPRESS_RATE_DENOM, LV_COMPRESS_RATE);
            opts.setOption(CameraSequence.Options.JPEG_COMPRESS_MAX_SIZE, LV_MAX_KB);
            cameraSeq.startPreviewSequence(opts);
            liveSeqRunning = true;
            lastFrameOkMs = System.currentTimeMillis();
        } catch (Throwable t) {
            previewError = "LiveSeq: " + t.toString();
            stopLiveViewSequence();
        }
    }

    private synchronized void restartPreviewAfterShot() {
        if (normalCam == null || currentHolder == null) return;
        try {
            stopLiveViewSequence();
            try { normalCam.stopPreview(); } catch (Throwable ignored) {}
            previewRunning = false;
            normalCam.setPreviewDisplay(currentHolder);
            normalCam.startPreview();
            previewRunning = true;
            if (cameraEx != null) {
                startLiveViewSequence();
            }
            previewError = "";
            restartAttempts = 0;
        } catch (Throwable t) {
            previewError = "Restart: " + t.toString();
            previewRunning = false;
            Log.w(TAG, "restartPreview attempt " + restartAttempts + ": " + t);
            scheduleRestartRetry();
        }
    }

    // If the live view does not start after a shot (camera still busy), retry; as a last resort, reopen the camera
    private int restartAttempts = 0;
    private static final int RESTART_MAX_ATTEMPTS = 6;

    private final Runnable restartRetryRunnable = new Runnable() {
        @Override
        public void run() {
            if (shooting || mediaBusy) {
                restartAttempts = 0;
                return;
            }
            if (restartAttempts == RESTART_MAX_ATTEMPTS) {
                restartAttempts = 0;
                // Last resort: release and reopen the camera, keeping the timelapse series
                if (currentHolder == null) return;
                Log.w(TAG, "restartPreview: reopening the camera");
                synchronized (CameraController.this) {
                    stopPreview();
                    if (cameraEx != null) {
                        try { cameraEx.setPreviewAnalizeListener(null); } catch (Throwable ignored) {}
                        try { cameraEx.setPreviewMagnificationListener(null); } catch (Throwable ignored) {}
                        try { cameraEx.setFocusAreaListener(null); } catch (Throwable ignored) {}
                        magOn = false;
                        try { cameraEx.release(); } catch (Throwable ignored) {}
                        cameraEx = null;
                        normalCam = null;
                    }
                    showSurface(false);
                    openCamera();
                }
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        showSurface(true);
                    }
                }, 300L);
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        notifyEvent(previewRunning ? Lang.screen("Visor recuperado", "Live view recovered") : Lang.screen("Visor: no se pudo recuperar", "Live view: could not recover"));
                    }
                }, 2500L);
                return;
            }
            restartPreviewAfterShot();
        }
    };

    private void scheduleRestartRetry() {
        mainHandler.removeCallbacks(restartRetryRunnable);
        if (restartAttempts >= RESTART_MAX_ATTEMPTS) return;
        restartAttempts++;
        mainHandler.postDelayed(restartRetryRunnable, 350L * restartAttempts);
    }

    private void stopLiveViewSequence() {
        liveSeqRunning = false;
        if (cameraSeq != null) {
            try { cameraSeq.stopPreviewSequence(); } catch (Throwable ignored) {}
            try { cameraSeq.release(); } catch (Throwable ignored) {}
            cameraSeq = null;
        }
    }

    public synchronized void stopPreview() {
        stopLiveViewSequence();
        if (normalCam != null && previewRunning) {
            try { normalCam.stopPreview(); } catch (Throwable ignored) {}
        }
        previewRunning = false;
    }

    public synchronized void releaseCamera() {
        stackActive = false;
        stopTimelapse();
        stopPreview();
        currentHolder = null;
        if (cameraEx != null) {
            try { cameraEx.setPowerZoomListener(null); } catch (Throwable ignored) {}
            try { cameraEx.setZoomChangeListener(null); } catch (Throwable ignored) {}
            try { cameraEx.setPreviewAnalizeListener(null); } catch (Throwable ignored) {}
            try { cameraEx.setPreviewMagnificationListener(null); } catch (Throwable ignored) {}
            try { cameraEx.setFocusAreaListener(null); } catch (Throwable ignored) {}
            magOn = false;
            try { cameraEx.release(); } catch (Throwable ignored) {}
            cameraEx = null;
            normalCam = null;
        } else if (normalCam != null) {
            try { normalCam.release(); } catch (Throwable ignored) {}
            normalCam = null;
        }
    }

    public boolean isLiveStreamReady() {
        return liveSeqRunning && cameraSeq != null;
    }

    static class LiveFrame {
        final byte[] jpeg;
        final long stamp;

        LiveFrame(byte[] jpeg, long stamp) {
            this.jpeg = jpeg;
            this.stamp = stamp;
        }
    }

    // Frame just read, or null if the camera has none newer than "after" yet
    LiveFrame getFrameAfter(long after) {
        if (!isLiveStreamReady()) return null;
        synchronized (lvLock) {
            // With two viewers, one reuses what the other has just read: each read takes about 17 ms
            boolean fresh = cachedJpegStamp > after && SystemClock.elapsedRealtime() - cachedJpegStamp < 20L;
            byte[] jpeg = fresh ? cachedJpeg : getPreviewJpeg();
            return jpeg == null || cachedJpegStamp <= after ? null : new LiveFrame(jpeg, cachedJpegStamp);
        }
    }

    public byte[] getPreviewJpeg() {
        synchronized (lvLock) {
            long now = System.currentTimeMillis();
            if (cachedJpeg != null && (now - cachedJpegTimeMs) < 10L) {
                return cachedJpeg;
            }
            if ((shooting && timerEndsAt == 0) || !liveSeqRunning || cameraSeq == null) {
                return cachedJpeg;
            }

            DeviceMemory[] mems = null;
            try {
                mems = cameraSeq.getPreviewSequenceFrames(1);
                if (mems == null || mems.length == 0 || !(mems[0] instanceof DeviceBuffer)) {
                    if (lastFrameOkMs > 0 && (now - lastFrameOkMs) > 2500L
                            && (now - lastSeqRestartAttemptMs) > 3000L) {
                        lastSeqRestartAttemptMs = now;
                        mainHandler.post(restartSeqRunnable);
                    }
                    return cachedJpeg;
                }
                DeviceBuffer dbuf = (DeviceBuffer) mems[0];
                int size = dbuf.getSize();
                if (size <= 0 || size > LV_MAX_BYTES) {
                    return cachedJpeg;
                }
                lvDirectBuf.rewind();
                dbuf.read(lvDirectBuf, size, 0);
                byte[] jpeg = new byte[size];
                lvDirectBuf.rewind();
                lvDirectBuf.get(jpeg, 0, size);
                if (!Arrays.equals(jpeg, cachedJpeg)) cachedJpegStamp = SystemClock.elapsedRealtime();
                cachedJpeg = jpeg;
                cachedJpegTimeMs = now;
                lastFrameOkMs = now;
                framesCaptured++;
                previewError = "";
                return jpeg;
            } catch (Throwable t) {
                previewError = t.toString();
                if ((now - lastSeqRestartAttemptMs) > 2500L) {
                    lastSeqRestartAttemptMs = now;
                    mainHandler.post(restartSeqRunnable);
                }
                return cachedJpeg;
            } finally {
                if (mems != null) {
                    for (int i = 0; i < mems.length; i++) {
                        if (mems[i] != null) {
                            try { mems[i].release(); } catch (Throwable ignored) {}
                        }
                    }
                }
            }
        }
    }

    private void warnOnce(String key, Throwable t) {
        synchronized (warnedKeys) {
            if (!warnedKeys.add(key)) return;
        }
        Log.w(TAG, key + ": " + t);
    }

    // Listeners for the extra features (histogram, magnifier, focus area): a failure does not stop the camera from opening
    private void registerExtraListeners() {
        try {
            cameraEx.setPreviewAnalizeListener(new CameraEx.PreviewAnalizeListener() {
                @Override
                public void onAnalizedData(CameraEx.AnalizedData data, CameraEx cam) {
                    try {
                        if (data == null || data.hist == null) return;
                        histY = copyShorts(data.hist.Y);
                        histR = copyShorts(data.hist.R);
                        histG = copyShorts(data.hist.G);
                        histB = copyShorts(data.hist.B);
                        histTimeMs = System.currentTimeMillis();
                        histCount++;
                    } catch (Throwable t) {
                        warnOnce("hist listener", t);
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "setPreviewAnalizeListener: " + t);
        }
        try {
            cameraEx.setPreviewMagnificationListener(new CameraEx.PreviewMagnificationListener() {
                @Override
                public void onChanged(boolean enabled, int ratio, int unused, Pair pos, CameraEx cam) {
                    lastMagInfo = "changed enabled=" + enabled + " ratio=" + ratio + " arg3=" + unused + " pos=" + pairStr(pos);
                    // arg3 is the requested ratio (100/200); ratio is the magnification actually applied
                    magOn = enabled;
                    magRatio = enabled && unused > 0 ? unused : 100;
                    magSeq++;
                }

                @Override
                public void onInfoUpdated(boolean enabled, Pair pos, CameraEx cam) {
                    lastMagInfo = "info enabled=" + enabled + " pos=" + pairStr(pos);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "setPreviewMagnificationListener: " + t);
        }
        try {
            cameraEx.setFocusAreaListener(new CameraEx.FocusAreaListener() {
                @Override
                public void onChanged(CameraEx.FocusAreaInfos infos, CameraEx cam) {
                    try {
                        if (infos == null) return;
                        StringBuilder sb = new StringBuilder(safeStr(infos.focusAreaMode));
                        if (infos.rectInfos != null) {
                            for (int i = 0; i < infos.rectInfos.length; i++) {
                                CameraEx.FocusAreaRectInfo ri = infos.rectInfos[i];
                                if (ri == null || !ri.enable || ri.rect == null) continue;
                                sb.append(" [").append(ri.rect.left).append(",").append(ri.rect.top)
                                        .append(",").append(ri.rect.right).append(",").append(ri.rect.bottom).append("]");
                            }
                        }
                        lastFocusRects = sb.toString();
                    } catch (Throwable t) {
                        warnOnce("focusarea listener", t);
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "setFocusAreaListener: " + t);
        }
    }

    private static String pairStr(Pair p) {
        return p == null ? "null" : p.first + "," + p.second;
    }

    private static short[] copyShorts(short[] src) {
        return src != null ? (short[]) src.clone() : null;
    }

    private void recordAf(boolean success) {
        lastAfOk = success;
        lastAfTimeMs = System.currentTimeMillis();
        lastAfKnown = true;
        afSeq++;
    }

    private final Camera.AutoFocusCallback afCallback = new Camera.AutoFocusCallback() {
        @Override
        public void onAutoFocus(boolean success, Camera camera) {
            recordAf(success);
        }
    };

    // After cancelling a stuck AF the firmware needs a pause: without it the next one fails or never reports back
    private static final long AF_RESTART_DELAY_MS = 150L;
    private Runnable pendingAf;

    // Main thread only. onFail (optional) runs if AF never starts; the reason is left in lastAfError
    private void startAutoFocus(final Camera.AutoFocusCallback cb, final Runnable onFail) {
        cancelAf();
        pendingAf = new Runnable() {
            @Override
            public void run() {
                pendingAf = null;
                try {
                    if (normalCam == null) throw new IllegalStateException(Lang.web("Camara no abierta", "Camera not open"));
                    normalCam.autoFocus(new Camera.AutoFocusCallback() {
                        private boolean fired = false;

                        @Override
                        public void onAutoFocus(boolean success, Camera camera) {
                            // The firmware may report more than once per focus
                            if (fired) return;
                            fired = true;
                            cb.onAutoFocus(success, camera);
                        }
                    });
                } catch (Throwable t) {
                    lastAfError = t.toString();
                    Log.w(TAG, "autoFocus: " + t);
                    if (onFail != null) onFail.run();
                }
            }
        };
        mainHandler.postDelayed(pendingAf, AF_RESTART_DELAY_MS);
    }

    // Main thread only
    private void cancelAf() {
        if (pendingAf != null) {
            mainHandler.removeCallbacks(pendingAf);
            pendingAf = null;
        }
        try { if (normalCam != null) normalCam.cancelAutoFocus(); } catch (Throwable ignored) {}
    }

    // Starts AF on the main thread and waits (up to waitMs) for the callback to return the actual result
    private void runAutoFocusAndWait(JSONObject res, int waitMs) throws Exception {
        final long seq = afSeq;
        lastAfError = "";
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // Physical button (main thread): the callback arrives on this same thread, so it cannot wait here
            startAutoFocus(afCallback, null);
            res.put("afDone", false);
            return;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                startAutoFocus(afCallback, null);
            }
        });
        long deadline = System.currentTimeMillis() + waitMs;
        while (afSeq == seq && lastAfError.length() == 0 && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(30L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        boolean done = afSeq != seq;
        res.put("afDone", done);
        if (done) res.put("focused", lastAfOk);
        if (lastAfError.length() > 0) res.put("afError", lastAfError);
    }

    public JSONObject triggerAutoFocus(final boolean cancel) {
        final JSONObject res = new JSONObject();
        try {
            if (normalCam == null) {
                res.put("ok", false);
                res.put("error", Lang.web("Camara no abierta", "Camera not open"));
                return res;
            }
            if (cancel) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        cancelAf();
                    }
                });
                res.put("ok", true);
                notifyEvent(Lang.screen("AF cancelado", "AF cancelled"));
                return res;
            }
            runAutoFocusAndWait(res, 3000);
            res.put("ok", true);
            boolean done = res.optBoolean("afDone", false);
            boolean focused = res.optBoolean("focused", false);
            String es = !done ? "AF disparado (sin respuesta aun)" : focused ? "AF: enfocado" : "AF: sin enfoque";
            String en = !done ? "AF started (no answer yet)" : focused ? "AF: in focus" : "AF: not in focus";
            res.put("message", Lang.web(es, en));
            notifyEvent(Lang.screen(es, en));
        } catch (Throwable t) {
            try {
                res.put("ok", false);
                res.put("error", t.toString());
            } catch (Exception ignored) {}
        }
        return res;
    }

    private static final int FOCUS_COORD_MIN = -1000;
    private static final int FOCUS_COORD_MAX = 1000;

    private static int toFocusCoord(float n) {
        float c = Math.max(0f, Math.min(1f, n));
        return FOCUS_COORD_MIN + Math.round(c * (FOCUS_COORD_MAX - FOCUS_COORD_MIN));
    }

    // Touch focus: x,y normalized 0..1 over the visible image. restore=true brings back the previous focusAreaMode.
    public JSONObject touchAf(float nx, float ny, boolean restore) {
        JSONObject res = new JSONObject();
        try {
            if (normalCam == null || cameraEx == null) {
                res.put("ok", false);
                res.put("error", Lang.web("Enfoque tactil solo disponible en camara Sony", "Touch focus is only available on a Sony camera"));
                return res;
            }
            if (restore) {
                synchronized (this) {
                    String prev = savedFocusArea;
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            cancelAf();
                        }
                    });
                    if (prev == null) {
                        res.put("ok", true);
                        res.put("message", Lang.web("AF normal: nada que restaurar", "Normal AF: nothing to restore"));
                        return res;
                    }
                    Camera.Parameters params = normalCam.getParameters();
                    CameraEx.ParametersModifier mod = cameraEx.createParametersModifier(params);
                    mod.setFocusAreaMode(prev);
                    normalCam.setParameters(params);
                    savedFocusArea = null;
                    metaCacheAtMs = 0;
                    res.put("ok", true);
                    res.put("restored", prev);
                    res.put("message", Lang.web("AF normal: ", "Normal AF: ") + prev);
                }
                return res;
            }
            int px = toFocusCoord(nx);
            int py = toFocusCoord(ny);
            synchronized (this) {
                Camera.Parameters params = normalCam.getParameters();
                CameraEx.ParametersModifier mod = cameraEx.createParametersModifier(params);
                String cur = mod.getFocusAreaMode();
                if (!"flex-spot".equals(cur) && savedFocusArea == null) savedFocusArea = cur;
                mod.setFocusAreaMode("flex-spot");
                mod.setFocusPoint(px, py);
                normalCam.setParameters(params);
                metaCacheAtMs = 0;
                lastTouchX = nx;
                lastTouchY = ny;
                try {
                    Pair fp = cameraEx.createParametersModifier(normalCam.getParameters()).getFocusPoint();
                    lastFocusPoint = pairStr(fp);
                } catch (Throwable t) {
                    warnOnce("getFocusPoint", t);
                }
            }
            res.put("set", px + "," + py);
            res.put("readback", lastFocusPoint);
            runAutoFocusAndWait(res, 3000);
            res.put("ok", true);
            boolean done = res.optBoolean("afDone", false);
            boolean focused = res.optBoolean("focused", false);
            String es = !done ? "AF tactil lanzado (sin respuesta aun)" : focused ? "AF tactil: enfocado" : "AF tactil: sin enfoque";
            String en = !done ? "Touch AF started (no answer yet)" : focused ? "Touch AF: in focus" : "Touch AF: not in focus";
            res.put("message", Lang.web(es, en));
            notifyEvent(Lang.screen(es, en));
        } catch (Throwable t) {
            Log.w(TAG, "touchAf: " + t);
            try {
                res.put("ok", false);
                res.put("error", t.getMessage() != null ? t.getMessage() : t.toString());
            } catch (Exception ignored) {}
        }
        return res;
    }

    // Focus magnifier: on=true enables it at ratio (100/200) centered on x,y; on=false goes back to 100
    public JSONObject setMagnify(final boolean on, final int ratio, float nx, float ny) {
        JSONObject res = new JSONObject();
        try {
            if (cameraEx == null) {
                res.put("ok", false);
                res.put("error", Lang.web("Lupa solo disponible en camara Sony", "The magnifier is only available on a Sony camera"));
                return res;
            }
            final long seq = magSeq;
            final Pair<Integer, Integer> pos = new Pair<Integer, Integer>(
                    Integer.valueOf(toFocusCoord(nx)), Integer.valueOf(toFocusCoord(ny)));
            Throwable err = runOnMainSync(new Runnable() {
                @Override
                public void run() {
                    if (cameraEx == null) return;
                    if (on) {
                        cameraEx.setPreviewMagnification(ratio, pos);
                    } else {
                        cameraEx.stopPreviewMagnification();
                    }
                }
            });
            if (err != null) throw err;
            // The firmware confirms through the listener; without manual focus it silently ignores the request
            long deadline = System.currentTimeMillis() + 900L;
            while (magSeq == seq && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(30L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            if (on && !magOn) {
                res.put("ok", false);
                res.put("error", Lang.web("La lupa solo se activa en enfoque manual (MF)", "The magnifier only works in manual focus (MF)"));
                return res;
            }
            if (!on) {
                magOn = false;
                magRatio = 100;
            }
            res.put("ok", true);
            res.put("on", magOn);
            res.put("ratio", magRatio);
            String es = on ? "Lupa " + ratio + "%" : "Lupa desactivada";
            String en = on ? "Magnifier " + ratio + "%" : "Magnifier off";
            res.put("message", Lang.web(es, en));
            notifyEvent(Lang.screen(es, en));
        } catch (Throwable t) {
            Log.w(TAG, "setMagnify: " + t);
            try {
                res.put("ok", false);
                res.put("error", t.getMessage() != null ? t.getMessage() : t.toString());
            } catch (Exception ignored) {}
        }
        return res;
    }

    private static JSONArray reduceHist(short[] src, int bins) {
        if (src == null || src.length == 0) return null;
        long[] acc = new long[bins];
        for (int i = 0; i < src.length; i++) {
            acc[(int) ((long) i * bins / src.length)] += (src[i] & 0xFFFF);
        }
        JSONArray arr = new JSONArray();
        for (int i = 0; i < bins; i++) arr.put(acc[i]);
        return arr;
    }

    public JSONObject getHistogram() {
        JSONObject res = new JSONObject();
        try {
            res.put("ok", true);
            res.put("available", histTimeMs > 0);
            res.put("count", histCount);
            res.put("ageMs", histTimeMs > 0 ? System.currentTimeMillis() - histTimeMs : -1);
            JSONArray y = reduceHist(histY, 64);
            JSONArray r = reduceHist(histR, 64);
            JSONArray g = reduceHist(histG, 64);
            JSONArray b = reduceHist(histB, 64);
            if (y != null) res.put("y", y);
            if (r != null) res.put("r", r);
            if (g != null) res.put("g", g);
            if (b != null) res.put("b", b);
            res.put("srcLen", histY != null ? histY.length : 0);
        } catch (Throwable t) {
            warnOnce("getHistogram", t);
            try {
                res.put("ok", false);
                res.put("error", t.toString());
            } catch (Exception ignored) {}
        }
        return res;
    }

    public JSONObject triggerShoot(final boolean withAf) {
        final JSONObject res = new JSONObject();
        try {
            if (normalCam == null) {
                res.put("ok", false);
                res.put("error", Lang.web("Camara no abierta", "Camera not open"));
                return res;
            }
            synchronized (shootLock) {
                if (timerEndsAt > 0) {
                    cancelSelfTimer();
                    res.put("ok", true);
                    res.put("message", Lang.web("Cuenta atras cancelada", "Countdown cancelled"));
                    return res;
                }
                if (shooting) {
                    res.put("ok", false);
                    res.put("error", Lang.web("Disparo en curso", "Already shooting"));
                    return res;
                }
                shooting = true;
            }
            // Covers the AF phase: takePictureNow rearms this timeout when it really shoots
            mainHandler.removeCallbacks(shotTimeoutRunnable);
            mainHandler.postDelayed(shotTimeoutRunnable, 10000L);
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (normalCam == null) {
                        mainHandler.removeCallbacks(shotTimeoutRunnable);
                        shooting = false;
                        return;
                    }
                    try {
                        // The firmware may need the magnifier off to shoot
                        if (magOn && cameraEx != null) {
                            try { cameraEx.stopPreviewMagnification(); } catch (Throwable t) { warnOnce("stopMagnify", t); }
                            magOn = false;
                            magRatio = 100;
                        }
                        if (withAf) {
                            startAutoFocus(new Camera.AutoFocusCallback() {
                                @Override
                                public void onAutoFocus(boolean success, Camera camera) {
                                    recordAf(success);
                                    // If the shot already timed out, a late callback must not shoot
                                    if (shooting) takePictureNow();
                                }
                            }, new Runnable() {
                                @Override
                                public void run() {
                                    mainHandler.removeCallbacks(shotTimeoutRunnable);
                                    lastShotStatus = "Err: " + lastAfError;
                                    shooting = false;
                                    notifyEvent(lastShotStatus);
                                }
                            });
                        } else {
                            takePictureNow();
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "triggerShoot: " + t);
                        mainHandler.removeCallbacks(shotTimeoutRunnable);
                        lastShotStatus = "Err: " + t.getMessage();
                        shooting = false;
                        notifyEvent(lastShotStatus);
                    }
                }
            });
            res.put("ok", true);
            res.put("message", Lang.web("Disparo enviado", "Shot sent"));
        } catch (Throwable t) {
            try {
                res.put("ok", false);
                res.put("error", t.toString());
            } catch (Exception ignored) {}
        }
        return res;
    }

    private void shotFailed() {
        failedShots++;
        saveWatch.shotFailed();
    }

    private int filesPerShot() {
        try {
            String format = cameraEx.createParametersModifier(normalCam.getParameters()).getPictureStorageFormat();
            return "rawjpeg".equals(format) ? 2 : 1;
        } catch (Throwable t) {
            warnOnce("filesPerShot", t);
            return 1;
        }
    }

    // With the self-timer on the camera rejects takePicture: it has its own command, and the live view goes on until the photo
    private void startSelfTimer() {
        long waitMs = selfTimerSec * 1000L;
        mainHandler.removeCallbacks(shotTimeoutRunnable);
        mainHandler.postDelayed(shotTimeoutRunnable, waitMs + 8000L);
        saveWatch.beforeShot();
        timerCancelled = false;
        timerEndsAt = SystemClock.elapsedRealtime() + waitMs;
        cameraEx.startSelfTimerShutter();
        notifyEvent(Lang.screen("Foto en ", "Photo in ") + selfTimerSec + Lang.screen(" s (dispara otra vez para cancelar)", " s (press again to cancel)"));
    }

    private void cancelSelfTimer() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (timerEndsAt == 0 || cameraEx == null) return;
                timerEndsAt = 0;
                timerCancelled = true;
                mainHandler.removeCallbacks(shotTimeoutRunnable);
                try { cameraEx.cancelSelfTimerShutter(); } catch (Throwable t) { warnOnce("cancelSelfTimer", t); }
                saveWatch.shotFailed();
                lastShotStatus = Lang.screen("Cancelado", "Cancelled");
                shooting = false;
                notifyEvent(Lang.screen("Cuenta atras cancelada", "Countdown cancelled"));
            }
        });
    }

    private void takePictureNow() {
        if (normalCam == null) return;
        try {
            shooting = true;
            timerCancelled = false;
            lastShotStatus = Lang.screen("Disparando...", "Shooting...");
            if (cameraEx != null && selfTimerSec > 0) {
                startSelfTimer();
                return;
            }
            if (cameraEx != null) {
                stopLiveViewSequence();
                previewRunning = false;
                mainHandler.removeCallbacks(shotTimeoutRunnable);
                mainHandler.postDelayed(shotTimeoutRunnable, 8000L);
                saveWatch.beforeShot();
            }
            normalCam.takePicture(null, null, null);
            if (cameraEx == null) {
                mainHandler.removeCallbacks(shotTimeoutRunnable);
                shooting = false;
                totalShots++;
                lastShotStatus = "OK";
                startPreview(currentHolder);
            }
        } catch (Throwable t) {
            mainHandler.removeCallbacks(shotTimeoutRunnable);
            shooting = false;
            timerEndsAt = 0;
            shotFailed();
            lastShotStatus = "Err: " + t.getMessage();
            try { if (cameraEx != null) cameraEx.cancelTakePicture(); } catch (Throwable ignored) {}
            restartPreviewAfterShot();
            notifyEvent(lastShotStatus);
        }
    }

    private int refreshMaxZoomSpeed() {
        if (cameraEx == null) return -1;
        try {
            Camera.Parameters sup = cameraEx.getSupportedParameters();
            if (sup != null) {
                int m = cameraEx.createParametersModifier(sup).getMaxZoomSpeed();
                if (m > 0) {
                    maxZoomSpeed = m;
                    return m;
                }
            }
        } catch (Throwable ignored) {}
        try {
            if (normalCam != null) {
                Camera.Parameters p = normalCam.getParameters();
                if (p != null) {
                    int m = cameraEx.createParametersModifier(p).getMaxZoomSpeed();
                    if (m > 0) {
                        maxZoomSpeed = m;
                        return m;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return maxZoomSpeed;
    }

    private Throwable runOnMainSync(final Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                action.run();
                return null;
            } catch (Throwable t) {
                return t;
            }
        }
        final Throwable[] err = new Throwable[1];
        final CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    action.run();
                } catch (Throwable t) {
                    err[0] = t;
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            if (!latch.await(1500, TimeUnit.MILLISECONDS)) {
                return new RuntimeException("Timeout ejecutando en hilo principal");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return e;
        }
        return err[0];
    }

    public JSONObject controlZoom(final String dir, final int durationMs, final int rawSpeed, final int speedPct) {
        JSONObject res = new JSONObject();
        try {
            if (cameraEx == null) {
                res.put("ok", false);
                res.put("error", Lang.web("Zoom solo disponible en camara Sony", "Zoom is only available on a Sony camera"));
                return res;
            }
            mainHandler.removeCallbacks(zoomStopRunnable);
            if ("stop".equals(dir)) {
                Throwable err = runOnMainSync(zoomStopRunnable);
                if (err != null) {
                    lastZoomError = err.toString();
                    res.put("ok", false);
                    res.put("error", lastZoomError);
                    return res;
                }
                lastZoomError = "";
                res.put("ok", true);
                res.put("stopped", true);
                return res;
            }

            final int maxSpd = refreshMaxZoomSpeed();
            int spd;
            if (rawSpeed > 0) {
                spd = maxSpd > 0 ? Math.min(rawSpeed, maxSpd) : rawSpeed;
            } else {
                int pct = Math.max(10, Math.min(100, speedPct > 0 ? speedPct : 50));
                if (maxSpd > 0) {
                    spd = Math.max(1, (maxSpd * pct) / 100);
                } else {
                    spd = pct >= 70 ? 3 : (pct >= 40 ? 2 : 1);
                }
            }
            final int chosenSpeed = spd;
            final int d = "tele".equals(dir) ? CameraEx.ZOOM_DIRECTION_TELE : CameraEx.ZOOM_DIRECTION_WIDE;

            Throwable err = runOnMainSync(new Runnable() {
                @Override
                public void run() {
                    if (cameraEx != null) {
                        cameraEx.startZoom(d, chosenSpeed);
                    }
                }
            });

            if (err != null) {
                lastZoomError = err.toString();
                res.put("ok", false);
                res.put("error", lastZoomError);
                res.put("maxSpeed", maxSpd);
                res.put("usedSpeed", chosenSpeed);
                res.put("powerZoomStatus", powerZoomStatus);
                notifyEvent("Zoom error: " + err.getMessage());
                return res;
            }

            lastZoomError = "";
            int autoStopMs = durationMs > 0 ? Math.min(4000, durationMs) : 5000;
            mainHandler.postDelayed(zoomStopRunnable, autoStopMs);

            res.put("ok", true);
            res.put("dir", dir);
            res.put("usedSpeed", chosenSpeed);
            res.put("maxSpeed", maxSpd);
            res.put("powerZoomStatus", powerZoomStatus);
            res.put("autoStopMs", autoStopMs);
            notifyEvent("Zoom " + dir + Lang.screen(" (vel ", " (speed ") + chosenSpeed + ")");
        } catch (Throwable t) {
            lastZoomError = t.toString();
            try {
                res.put("ok", false);
                res.put("error", lastZoomError);
            } catch (Exception ignored) {}
        }
        return res;
    }

    private void stopZoom() {
        if (cameraEx != null) {
            try {
                cameraEx.stopZoom();
            } catch (Throwable t) {
                lastZoomError = t.toString();
            }
        }
    }

    public JSONObject stepAperture(final int delta) {
        JSONObject res = new JSONObject();
        try {
            if (cameraEx == null) {
                res.put("ok", false);
                res.put("error", Lang.web("Solo disponible en camara Sony", "Only available on a Sony camera"));
                return res;
            }
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (cameraEx == null) return;
                    try {
                        if (delta > 0) cameraEx.incrementAperture();
                        else if (delta < 0) cameraEx.decrementAperture();
                    } catch (Throwable ignored) {}
                }
            });
            res.put("ok", true);
            notifyEvent(Lang.screen("Apertura ", "Aperture ") + (delta > 0 ? "+" : "-"));
        } catch (Throwable t) {
            try { res.put("ok", false); res.put("error", t.toString()); } catch (Exception ignored) {}
        }
        return res;
    }

    public JSONObject stepShutter(final int delta) {
        JSONObject res = new JSONObject();
        try {
            if (cameraEx == null) {
                res.put("ok", false);
                res.put("error", Lang.web("Solo disponible en camara Sony", "Only available on a Sony camera"));
                return res;
            }
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (cameraEx == null) return;
                    try {
                        if (delta > 0) cameraEx.incrementShutterSpeed();
                        else if (delta < 0) cameraEx.decrementShutterSpeed();
                    } catch (Throwable ignored) {}
                }
            });
            res.put("ok", true);
            notifyEvent(Lang.screen("Velocidad ", "Shutter speed ") + (delta > 0 ? "+" : "-"));
        } catch (Throwable t) {
            try { res.put("ok", false); res.put("error", t.toString()); } catch (Exception ignored) {}
        }
        return res;
    }

    public synchronized JSONObject applySetting(String key, String value) {
        JSONObject res = new JSONObject();
        try {
            if (normalCam == null) {
                res.put("ok", false);
                res.put("error", Lang.web("Camara no abierta", "Camera not open"));
                return res;
            }
            Camera.Parameters params = normalCam.getParameters();
            CameraEx.ParametersModifier mod = (cameraEx != null) ? cameraEx.createParametersModifier(params) : null;

            if ("iso".equals(key)) {
                if (mod == null) throw new IllegalStateException(Lang.web("ISO requiere CameraEx", "ISO needs CameraEx"));
                mod.setISOSensitivity(Integer.parseInt(value));
            } else if ("ev".equals(key)) {
                params.setExposureCompensation(Integer.parseInt(value));
            } else if ("wb".equals(key)) {
                params.setWhiteBalance(value);
            } else if ("focusMode".equals(key)) {
                params.setFocusMode(value);
            } else if ("driveMode".equals(key)) {
                if (mod == null) throw new IllegalStateException(Lang.web("DriveMode requiere CameraEx", "DriveMode needs CameraEx"));
                mod.setDriveMode(value);
            } else if ("selfTimer".equals(key)) {
                if (mod == null) throw new IllegalStateException(Lang.web("SelfTimer requiere CameraEx", "SelfTimer needs CameraEx"));
                mod.setSelfTimer(Integer.parseInt(value));
            } else if ("colorMode".equals(key)) {
                if (mod == null) throw new IllegalStateException(Lang.web("ColorMode requiere CameraEx", "ColorMode needs CameraEx"));
                mod.setColorMode(value);
            } else if ("flashMode".equals(key)) {
                params.setFlashMode(value);
            } else if ("sceneMode".equals(key)) {
                params.setSceneMode(value);
            } else if (!applyModifierSetting(mod, key, value)) {
                res.put("ok", false);
                res.put("error", Lang.web("Ajuste desconocido: ", "Unknown setting: ") + key);
                return res;
            }

            normalCam.setParameters(params);
            metaCacheAtMs = 0;
            res.put("ok", true);
            if (isFineColor(key) || "colorMode".equals(key) || "dro".equals(key)) rememberColor(mod);
            notifyEvent(key + " -> " + value);
        } catch (Throwable t) {
            try {
                res.put("ok", false);
                res.put("error", t.getMessage() != null ? t.getMessage() : t.toString());
            } catch (Exception ignored) {}
        }
        return res;
    }

    // Color recipe: all settings in a single setParameters, to avoid passing through intermediate colors
    public synchronized JSONObject applyRecipe(Map<String, String> values) {
        JSONObject res = new JSONObject();
        try {
            if (normalCam == null || cameraEx == null) throw new IllegalStateException(Lang.web("Camara no abierta", "Camera not open"));
            Camera.Parameters params = normalCam.getParameters();
            CameraEx.ParametersModifier mod = cameraEx.createParametersModifier(params);
            if (values.get("wb") != null) params.setWhiteBalance(values.get("wb"));
            if (values.get("colorMode") != null) mod.setColorMode(values.get("colorMode"));
            if (values.get("dro") != null) mod.setDROMode(values.get("dro"));
            for (String k : FINE_COLOR) {
                if (values.get(k) != null) setFineColor(mod, k, Integer.parseInt(values.get(k)));
            }
            normalCam.setParameters(params);
            res.put("ok", true);
            rememberColor(mod);
            notifyEvent(Lang.screen("Receta de color aplicada", "Color recipe applied"));
        } catch (Throwable t) {
            try {
                res.put("ok", false);
                res.put("error", t.getMessage() != null ? t.getMessage() : t.toString());
            } catch (Exception ignored) {}
        }
        return res;
    }

    // Extra settings only exposed by ParametersModifier; false if the key is not one of them
    private static boolean applyModifierSetting(CameraEx.ParametersModifier mod, String key, String value) {
        if (!("pictureEffect".equals(key) || "dro".equals(key) || "hdr".equals(key)
                || "meteringMode".equals(key) || "storageFormat".equals(key)
                || "focusAreaMode".equals(key) || "afMode".equals(key)
                || "burstSpeed".equals(key) || "bracketMode".equals(key)
                || "bracketCount".equals(key) || "bracketStep".equals(key)
                || "aspectRatio".equals(key) || "imageSize".equals(key) || isFineColor(key))) {
            return false;
        }
        if (mod == null) throw new IllegalStateException(key + Lang.web(" requiere CameraEx", " needs CameraEx"));
        if (isFineColor(key)) {
            setFineColor(mod, key, Integer.parseInt(value));
            return true;
        }
        if ("pictureEffect".equals(key)) mod.setPictureEffect(value);
        else if ("dro".equals(key)) mod.setDROMode(value);
        else if ("hdr".equals(key)) mod.setHDRMode(value);
        else if ("meteringMode".equals(key)) mod.setMeteringMode(value);
        else if ("storageFormat".equals(key)) mod.setPictureStorageFormat(value);
        else if ("focusAreaMode".equals(key)) mod.setFocusAreaMode(value);
        else if ("afMode".equals(key)) mod.setAutoFocusMode(value);
        else if ("burstSpeed".equals(key)) mod.setBurstDriveSpeed(value);
        else if ("bracketMode".equals(key)) mod.setBracketMode(value);
        else if ("bracketCount".equals(key)) mod.setNumOfBracketPicture(Integer.parseInt(value));
        else if ("bracketStep".equals(key)) mod.setExposureBracketPeriod(Integer.parseInt(value));
        else if ("aspectRatio".equals(key)) mod.setImageAspectRatio(value);
        else mod.setImageSize(value);
        return true;
    }

    // Fine tuning of the JPEG color. wbAmber: + amber, - blue. wbMagenta: + magenta, - green
    private static final String[] FINE_COLOR = {
            "contrast", "saturation", "sharpness", "wbTemp", "wbAmber", "wbMagenta", "droLevel"};

    private static boolean isFineColor(String key) {
        for (String k : FINE_COLOR) if (k.equals(key)) return true;
        return false;
    }

    // When the app closes, the camera keeps style and white balance but resets contrast, saturation, sharpness and DRO.
    // The set is saved and restored on opening only if style and white balance are unchanged: going through Auto clears them
    private static String colorBase(CameraEx.ParametersModifier m) {
        return m.getColorMode() + "," + m.getLightBalanceForWhiteBalance() + "," + m.getColorCompensationForWhiteBalance();
    }

    private void rememberColor(CameraEx.ParametersModifier m) {
        try {
            appContext.getSharedPreferences("color", Context.MODE_PRIVATE).edit()
                    .putString("base", colorBase(m)).putString("dro", m.getDROMode())
                    .putInt("contrast", m.getContrast()).putInt("saturation", m.getSaturation())
                    .putInt("sharpness", m.getSharpness()).putInt("droLevel", m.getDROLevel()).commit();
        } catch (Throwable t) {
            warnOnce("rememberColor", t);
        }
    }

    private void restoreColor() {
        try {
            SharedPreferences saved = appContext.getSharedPreferences("color", Context.MODE_PRIVATE);
            Camera.Parameters params = normalCam.getParameters();
            CameraEx.ParametersModifier mod = cameraEx.createParametersModifier(params);
            if (!saved.getString("base", "").equals(colorBase(mod))) return;
            mod.setDROMode(saved.getString("dro", mod.getDROMode()));
            for (String k : new String[]{"contrast", "saturation", "sharpness", "droLevel"}) {
                setFineColor(mod, k, saved.getInt(k, getFineColor(mod, k)));
            }
            normalCam.setParameters(params);
        } catch (Throwable t) {
            warnOnce("restoreColor", t);
        }
    }

    private static void setFineColor(CameraEx.ParametersModifier m, String key, int v) {
        if ("contrast".equals(key)) m.setContrast(v);
        else if ("saturation".equals(key)) m.setSaturation(v);
        else if ("sharpness".equals(key)) m.setSharpness(v);
        else if ("wbTemp".equals(key)) m.setColorTemperatureForWhiteBalance(v);
        else if ("wbAmber".equals(key)) m.setLightBalanceForWhiteBalance(v);
        else if ("wbMagenta".equals(key)) m.setColorCompensationForWhiteBalance(v);
        else m.setDROLevel(v);
    }

    private static int getFineColor(CameraEx.ParametersModifier m, String key) {
        if ("contrast".equals(key)) return m.getContrast();
        if ("saturation".equals(key)) return m.getSaturation();
        if ("sharpness".equals(key)) return m.getSharpness();
        if ("wbTemp".equals(key)) return m.getColorTemperatureForWhiteBalance();
        if ("wbAmber".equals(key)) return m.getLightBalanceForWhiteBalance();
        if ("wbMagenta".equals(key)) return m.getColorCompensationForWhiteBalance();
        return m.getDROLevel();
    }

    private static JSONArray fineColorRange(CameraEx.ParametersModifier m, String key) {
        JSONArray r = new JSONArray();
        if ("contrast".equals(key)) r.put(m.getMinContrast()).put(m.getMaxContrast());
        else if ("saturation".equals(key)) r.put(m.getMinSaturation()).put(m.getMaxSaturation());
        else if ("sharpness".equals(key)) r.put(m.getMinSharpness()).put(m.getMaxSharpness());
        else if ("wbTemp".equals(key)) r.put(m.getMinColorTemperatureForWhiteBalance()).put(m.getMaxColorTemperatureForWhiteBalance());
        else if ("wbAmber".equals(key)) r.put(m.getMinLightBalanceForWhiteBalance()).put(m.getMaxLightBalanceForWhiteBalance());
        else if ("wbMagenta".equals(key)) r.put(m.getMinColorCompensationForWhiteBalance()).put(m.getMaxColorCompensationForWhiteBalance());
        else r.put(1).put(m.getMaxDROLevel());
        return r;
    }

    // Each new read has its own try: if the firmware fails on one, the rest of the status goes on
    private void putSupportedExtras(JSONObject sup, Camera.Parameters p, CameraEx camEx) {
        try { sup.put("flashMode", toJsonArray(p.getSupportedFlashModes())); } catch (Throwable t) { warnOnce("sup flashMode", t); }
        try { sup.put("sceneMode", toJsonArray(p.getSupportedSceneModes())); } catch (Throwable t) { warnOnce("sup sceneMode", t); }
        if (camEx == null) return;
        CameraEx.ParametersModifier m;
        try {
            m = camEx.createParametersModifier(p);
        } catch (Throwable t) {
            warnOnce("sup modifier", t);
            return;
        }
        try { sup.put("pictureEffect", toJsonArray(m.getSupportedPictureEffects())); } catch (Throwable t) { warnOnce("sup pictureEffect", t); }
        try { sup.put("dro", toJsonArray(m.getSupportedDROModes())); } catch (Throwable t) { warnOnce("sup dro", t); }
        try { sup.put("hdr", toJsonArray(m.getSupportedHDRModes())); } catch (Throwable t) { warnOnce("sup hdr", t); }
        try { sup.put("meteringMode", toJsonArray(m.getSupportedMeteringModes())); } catch (Throwable t) { warnOnce("sup meteringMode", t); }
        try { sup.put("storageFormat", toJsonArray(m.getSupportedPictureStorageFormats())); } catch (Throwable t) { warnOnce("sup storageFormat", t); }
        try { sup.put("focusAreaMode", toJsonArray(m.getSupportedFocusAreaModes())); } catch (Throwable t) { warnOnce("sup focusAreaMode", t); }
        try { sup.put("afMode", toJsonArray(m.getSupportedAutoFocusModes())); } catch (Throwable t) { warnOnce("sup afMode", t); }
        try { sup.put("burstSpeed", toJsonArray(m.getSupportedBurstDriveSpeeds())); } catch (Throwable t) { warnOnce("sup burstSpeed", t); }
        try { sup.put("bracketMode", toJsonArray(m.getSupportedBracketModes())); } catch (Throwable t) { warnOnce("sup bracketMode", t); }
        try { sup.put("bracketCount", toJsonArray(m.getSupportedNumsOfBracketPicture())); } catch (Throwable t) { warnOnce("sup bracketCount", t); }
        try { sup.put("bracketStep", toJsonArray(m.getSupportedExposureBracketPeriods())); } catch (Throwable t) { warnOnce("sup bracketStep", t); }
        try { sup.put("aspectRatio", toJsonArray(m.getSupportedImageAspectRatios())); } catch (Throwable t) { warnOnce("sup aspectRatio", t); }
        try { sup.put("imageSize", toJsonArray(m.getSupportedImageSizes())); } catch (Throwable t) { warnOnce("sup imageSize", t); }
        for (String k : FINE_COLOR) {
            try { sup.put(k, fineColorRange(m, k)); } catch (Throwable t) { warnOnce("sup " + k, t); }
        }
        try { sup.put("magnify", toJsonArray(m.getSupportedPreviewMagnification())); } catch (Throwable t) { warnOnce("sup magnify", t); }
        try { sup.put("previewAnalize", m.isSupportedPreviewAnalize()); } catch (Throwable t) { warnOnce("sup previewAnalize", t); }
    }

    private void putExposureExtras(JSONObject exp, Camera.Parameters p, CameraEx.ParametersModifier m) {
        try { exp.put("flashMode", safeStr(p.getFlashMode())); } catch (Throwable t) { warnOnce("exp flashMode", t); }
        try { exp.put("pictureEffect", safeStr(m.getPictureEffect())); } catch (Throwable t) { warnOnce("exp pictureEffect", t); }
        try { exp.put("dro", safeStr(m.getDROMode())); } catch (Throwable t) { warnOnce("exp dro", t); }
        try { exp.put("hdr", safeStr(m.getHDRMode())); } catch (Throwable t) { warnOnce("exp hdr", t); }
        try { exp.put("storageFormat", safeStr(m.getPictureStorageFormat())); } catch (Throwable t) { warnOnce("exp storageFormat", t); }
        try { exp.put("afMode", safeStr(m.getAutoFocusMode())); } catch (Throwable t) { warnOnce("exp afMode", t); }
        try { exp.put("burstSpeed", safeStr(m.getBurstDriveSpeed())); } catch (Throwable t) { warnOnce("exp burstSpeed", t); }
        try { exp.put("bracketMode", safeStr(m.getBracketMode())); } catch (Throwable t) { warnOnce("exp bracketMode", t); }
        try { exp.put("bracketCount", m.getNumOfBracketPicture()); } catch (Throwable t) { warnOnce("exp bracketCount", t); }
        try { exp.put("bracketStep", m.getExposureBracketPeriod()); } catch (Throwable t) { warnOnce("exp bracketStep", t); }
        for (String k : FINE_COLOR) {
            try { exp.put(k, getFineColor(m, k)); } catch (Throwable t) { warnOnce("exp " + k, t); }
        }
        try { exp.put("aspectRatio", safeStr(m.getImageAspectRatio())); } catch (Throwable t) { warnOnce("exp aspectRatio", t); }
        try { exp.put("imageSize", safeStr(m.getImageSize())); } catch (Throwable t) { warnOnce("exp imageSize", t); }
    }

    // lastAf, touch focus, magnifier and histogram; must never break the status
    private void putExtraStatus(JSONObject root) {
        try {
            JSONObject af = new JSONObject();
            af.put("known", lastAfKnown);
            af.put("ok", lastAfOk);
            af.put("time", lastAfTimeMs);
            af.put("ageMs", lastAfTimeMs > 0 ? System.currentTimeMillis() - lastAfTimeMs : -1);
            root.put("lastAf", af);

            JSONObject touch = new JSONObject();
            touch.put("savedArea", savedFocusArea != null ? savedFocusArea : JSONObject.NULL);
            touch.put("x", lastTouchX);
            touch.put("y", lastTouchY);
            touch.put("focusPoint", lastFocusPoint);
            touch.put("rects", lastFocusRects);
            root.put("touchAf", touch);

            JSONObject mag = new JSONObject();
            mag.put("on", magOn);
            mag.put("ratio", magRatio);
            mag.put("info", lastMagInfo);
            root.put("magnify", mag);

            JSONObject hist = new JSONObject();
            hist.put("available", histTimeMs > 0 && (System.currentTimeMillis() - histTimeMs) < 5000L);
            hist.put("count", histCount);
            root.put("histogram", hist);
        } catch (Throwable t) {
            warnOnce("putExtraStatus", t);
        }
    }

    // Same lock (this) and same getParameters as applySetting
    public synchronized JSONObject getCaps() {
        JSONObject res = new JSONObject();
        try {
            if (normalCam == null) {
                res.put("ok", false);
                res.put("error", Lang.web("Camara no abierta", "Camera not open"));
                return res;
            }
            Camera.Parameters params = null;
            try {
                params = normalCam.getParameters();
            } catch (Throwable t) {
                Log.w(TAG, "getCaps getParameters: " + t);
                res.put("parametersError", t.toString());
            }
            res.put("ok", true);

            Object mod = null;
            if (params != null && cameraEx != null) {
                try {
                    mod = cameraEx.createParametersModifier(params);
                } catch (Throwable t) {
                    res.put("modifierError", t.toString());
                }
            }
            res.put("parameters", dumpSupported(params));
            res.put("modifier", dumpSupported(mod));
            try {
                res.put("flatten", params != null ? params.flatten() : JSONObject.NULL);
            } catch (Throwable t) {
                res.put("flatten", "ERR: " + t);
            }
        } catch (Throwable t) {
            Log.w(TAG, "getCaps: " + t);
            try {
                res.put("ok", false);
                res.put("error", t.toString());
            } catch (Exception ignored) {}
        }
        return res;
    }

    // Walks the no-argument getSupported*/isSupported*/is*Supported methods by reflection
    private static JSONObject dumpSupported(Object target) {
        JSONObject out = new JSONObject();
        if (target == null) return out;
        Method[] methods = target.getClass().getMethods();
        for (int i = 0; i < methods.length; i++) {
            Method m = methods[i];
            String name = m.getName();
            boolean wanted = name.startsWith("getSupported") || name.startsWith("isSupported")
                    || (name.startsWith("is") && name.endsWith("Supported"));
            if (!wanted || m.getParameterTypes().length != 0) continue;
            try {
                out.put(name, describeValue(m.invoke(target)));
            } catch (Throwable t) {
                Throwable c = (t instanceof InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
                try { out.put(name, "ERR: " + c); } catch (Exception ignored) {}
            }
        }
        return out;
    }

    private static String describeValue(Object v) {
        if (v == null) return "null";
        if (v instanceof Camera.Size) {
            Camera.Size s = (Camera.Size) v;
            return s.width + "x" + s.height;
        }
        if (v instanceof int[]) return Arrays.toString((int[]) v);
        if (v instanceof Object[]) {
            Object[] a = (Object[]) v;
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < a.length; i++) {
                if (i > 0) sb.append(", ");
                sb.append(describeValue(a[i]));
            }
            return sb.append("]").toString();
        }
        if (v instanceof List) {
            List<?> l = (List<?>) v;
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < l.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(describeValue(l.get(i)));
            }
            return sb.append("]").toString();
        }
        return String.valueOf(v);
    }

    // Focus stacking by points. The A6000 does not let an app move the focus motor
    // (focus-drive-supported=false) and shiftFocusPosition is known to freeze it: do not use it.
    // Instead, AF focuses on each chosen point and the shot is taken without focusing again.
    private static final int STACK_MAX_POINTS = 20;
    private volatile Thread stackThread;
    private volatile boolean stackActive = false;
    private volatile int stackTotal = 0;
    private volatile String stackStates = ""; // one character per point: k photo taken, f no photo

    public synchronized JSONObject startFocusStack(String pointsText) {
        try {
            String[] parts = pointsText != null && pointsText.length() > 0 ? pointsText.split(";") : new String[0];
            if (parts.length < 2 || parts.length > STACK_MAX_POINTS) {
                return stackError(Lang.web("Marca entre 2 y ", "Mark between 2 and ") + STACK_MAX_POINTS + Lang.web(" puntos", " points"));
            }
            final float[][] points = new float[parts.length][2];
            for (int i = 0; i < parts.length; i++) {
                String[] xy = parts[i].split(",");
                points[i][0] = Float.parseFloat(xy[0]);
                points[i][1] = Float.parseFloat(xy[1]);
                if (!(points[i][0] >= 0f && points[i][0] <= 1f && points[i][1] >= 0f && points[i][1] <= 1f)) {
                    return stackError(Lang.web("Punto fuera de la imagen", "Point outside the image"));
                }
            }
            if (normalCam == null || cameraEx == null) return stackError(Lang.web("Camara no abierta", "Camera not open"));
            if (stackThread != null || tlActive || shooting || mediaBusy) return stackError(Lang.web("La camara esta ocupada", "The camera is busy"));
            Camera.Parameters params = normalCam.getParameters();
            CameraEx.ParametersModifier mod = cameraEx.createParametersModifier(params);
            if ("manual".equals(params.getFocusMode())) return stackError(Lang.web("Pon el enfoque en automatico (AF)", "Set focus to automatic (AF)"));
            if (!"single".equals(mod.getDriveMode()) || mod.getSelfTimer() != 0) {
                return stackError(Lang.web("Quita la rafaga, el bracketing y el autodisparador", "Turn off burst, bracketing and the self-timer"));
            }
            stackTotal = points.length;
            stackStates = "";
            stackActive = true;
            stackThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    runFocusStack(points);
                }
            }, "focus-stack");
            stackThread.start();
            return new JSONObject().put("ok", true);
        } catch (Throwable t) {
            return stackError(Lang.web("Puntos no validos: ", "Invalid points: ") + t.getMessage());
        }
    }

    public JSONObject stopFocusStack() {
        stackActive = false;
        JSONObject res = new JSONObject();
        try { res.put("ok", true); } catch (Exception ignored) {}
        return res;
    }

    private static JSONObject stackError(String msg) {
        JSONObject res = new JSONObject();
        try {
            res.put("ok", false);
            res.put("error", msg);
        } catch (Exception ignored) {}
        return res;
    }

    private void runFocusStack(float[][] points) {
        boolean restoreArea = savedFocusArea == null;
        try {
            for (int i = 0; i < points.length && stackActive; i++) {
                notifyEvent(Lang.screen("Apilado: punto ", "Stacking: point ") + (i + 1) + "/" + points.length);
                boolean focused = false;
                for (int attempt = 0; attempt < 2 && !focused && stackActive; attempt++) {
                    focused = touchAf(points[i][0], points[i][1], false).optBoolean("focused", false);
                }
                if (!stackActive) break;
                stackStates += focused && stackShoot() ? "k" : "f";
            }
        } finally {
            if (restoreArea) touchAf(0f, 0f, true);
            stackActive = false;
            stackThread = null;
            int done = countStackOk();
            notifyEvent(Lang.screen("Apilado: ", "Stacking: ") + done + Lang.screen(" de ", " of ") + points.length + Lang.screen(" fotos", " photos"));
        }
    }

    private boolean stackShoot() {
        int before = totalShots;
        if (!triggerShoot(false).optBoolean("ok", false)) return false;
        // The shot itself times out after 8 s; then the live view is needed to focus again
        long deadline = System.currentTimeMillis() + 15000L;
        while ((shooting || !liveSeqRunning) && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(50L); } catch (InterruptedException e) { break; }
        }
        return totalShots > before;
    }

    private int countStackOk() {
        int n = 0;
        String s = stackStates;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == 'k') n++;
        return n;
    }

    public JSONObject startTimelapse(int intervalSec, int count) {
        if (stackThread != null) return stackError(Lang.web("Apilado de enfoque en curso", "Focus stacking in progress"));
        JSONObject res = new JSONObject();
        try {
            stopTimelapse();
            tlIntervalSec = Math.max(2, Math.min(3600, intervalSec));
            tlTargetCount = Math.max(0, count);
            tlDoneCount = 0;
            tlFailedCount = 0;
            tlActive = true;
            tlNextShotAtMs = System.currentTimeMillis() + 300L;
            mainHandler.postDelayed(tlRunnable, 300L);
            res.put("ok", true);
            notifyEvent(Lang.screen("Timelapse: cada ", "Timelapse: every ") + tlIntervalSec + "s");
        } catch (Throwable t) {
            try { res.put("ok", false); res.put("error", t.toString()); } catch (Exception ignored) {}
        }
        return res;
    }

    public JSONObject stopTimelapse() {
        boolean wasActive = tlActive;
        tlActive = false;
        tlNextShotAtMs = 0;
        mainHandler.removeCallbacks(tlRunnable);
        JSONObject res = new JSONObject();
        try { res.put("ok", true); } catch (Exception ignored) {}
        if (wasActive) notifyEvent(Lang.screen("Timelapse detenido", "Timelapse stopped"));
        return res;
    }

    // On its own network WifiManager reports nothing: MainActivity sets its name here (null = home network)
    private volatile String ownSsid = null;
    private volatile int ownStations = 0;

    public void setOwnNetwork(String ssid, int stations) {
        ownSsid = ssid;
        ownStations = stations;
    }

    public String getWifiIp() {
        if (ownSsid != null) return ownSsid.length() > 0 ? OwnNetwork.IP : "0.0.0.0";
        try {
            WifiManager wm = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo wi = wm.getConnectionInfo();
                if (wi != null && wi.getIpAddress() != 0) {
                    return Formatter.formatIpAddress(wi.getIpAddress());
                }
            }
        } catch (Throwable ignored) {}
        return "0.0.0.0";
    }

    public String getWifiSsid() {
        if (ownSsid != null) return ownSsid;
        try {
            WifiManager wm = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo wi = wm.getConnectionInfo();
                if (wi != null && wi.getSSID() != null) {
                    return wi.getSSID().replace("\"", "");
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    public int getBatteryPct() {
        try {
            Intent bat = appContext.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bat != null) {
                int level = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) {
                    return (level * 100) / scale;
                }
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    public JSONObject buildStatusJson(int port) {
        JSONObject root = new JSONObject();
        try {
            if (cachedModel == null) {
                DeviceInfo dev = DeviceInfo.getInstance();
                boolean isCam = dev.isCamera();
                cachedIsCamera = Boolean.valueOf(isCam);
                cachedModel = isCam ? dev.getModel() : android.os.Build.MODEL;
                cachedFirmware = isCam ? dev.getFirmwareVersion() : android.os.Build.VERSION.RELEASE;
                cachedSerial = isCam ? dev.getSerialNumber() : "EMU";
            }
            root.put("model", cachedModel);
            root.put("firmware", cachedFirmware);
            root.put("serial", cachedSerial);
            root.put("isCamera", cachedIsCamera != null && cachedIsCamera.booleanValue());
            root.put("adbActive", adbActive);
            root.put("adbError", adbError);
            root.put("batteryPct", getBatteryPct());
            root.put("wifiSsid", getWifiSsid());
            root.put("ip", getWifiIp());
            root.put("port", port);
            JSONObject netObj = new JSONObject();
            netObj.put("own", ownSsid != null);
            netObj.put("stations", ownStations);
            root.put("network", netObj);

            JSONObject previewObj = new JSONObject();
            previewObj.put("available", liveSeqRunning || shooting || mediaBusy);
            previewObj.put("width", LV_WIDTH);
            previewObj.put("height", 424);
            previewObj.put("format", LV_FORMAT_JPEG);
            previewObj.put("frames", framesCaptured);
            previewObj.put("error", previewError);
            root.put("preview", previewObj);

            JSONObject tlObj = new JSONObject();
            tlObj.put("active", tlActive);
            tlObj.put("done", tlDoneCount);
            tlObj.put("failed", tlFailedCount);
            tlObj.put("target", tlTargetCount);
            tlObj.put("intervalSec", tlIntervalSec);
            long rem = tlActive && tlNextShotAtMs > 0 ? Math.max(0, tlNextShotAtMs - System.currentTimeMillis()) : 0;
            tlObj.put("nextInMs", rem);
            root.put("timelapse", tlObj);

            JSONObject stObj = new JSONObject();
            stObj.put("active", stackThread != null);
            stObj.put("total", stackTotal);
            stObj.put("states", stackStates);
            root.put("stack", stObj);

            JSONObject shotObj = new JSONObject();
            shotObj.put("shooting", shooting);
            shotObj.put("timerMs", timerEndsAt > 0 ? Math.max(1L, timerEndsAt - SystemClock.elapsedRealtime()) : 0L);
            shotObj.put("total", totalShots);
            shotObj.put("saving", saveWatch.pending());
            shotObj.put("saved", saveWatch.saved());
            shotObj.put("lost", saveWatch.lost());
            shotObj.put("failed", failedShots);
            shotObj.put("lastTime", lastShotTime);
            shotObj.put("lastStatus", lastShotStatus);
            root.put("shot", shotObj);
            putExtraStatus(root);

            long now = System.currentTimeMillis();
            boolean refreshMeta = (cachedLensJson == null || cachedSupJson == null || (now - metaCacheAtMs) > 10000L);
            if (refreshMeta) {
                JSONObject lensObj = new JSONObject();
                if (cameraEx != null) {
                    try {
                        CameraEx.LensInfo li = cameraEx.getLensInfo();
                        if (li != null) {
                            lensObj.put("name", li.LensName != null ? li.LensName : "");
                            lensObj.put("version", li.LensVersion);
                            lensObj.put("fixedAperture", li.FixedAperture);
                            if (li.FocalLength != null) {
                                lensObj.put("focalWide", li.FocalLength.wide);
                                lensObj.put("focalTele", li.FocalLength.tele);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
                cachedLensJson = lensObj;
            }
            root.put("lens", cachedLensJson != null ? cachedLensJson : new JSONObject());

            JSONObject zoomObj = new JSONObject();
            zoomObj.put("maxSpeed", maxZoomSpeed);
            zoomObj.put("powerZoomStatus", powerZoomStatus);
            zoomObj.put("opticalPosition", zoomOpticalPos);
            zoomObj.put("opticalMagnification", zoomOpticalMag);
            zoomObj.put("digitalMagnification", zoomDigitalMag);
            zoomObj.put("stopped", zoomStopped);
            zoomObj.put("lastError", lastZoomError);
            root.put("zoom", zoomObj);

            JSONObject expObj = new JSONObject();
            Camera cam = normalCam;
            CameraEx camEx = cameraEx;
            if (cam != null && (!shooting || timerEndsAt > 0)) {
                try {
                    Camera.Parameters p = cam.getParameters();
                    expObj.put("ev", p.getExposureCompensation());
                    expObj.put("evMin", p.getMinExposureCompensation());
                    expObj.put("evMax", p.getMaxExposureCompensation());
                    expObj.put("evStep", p.getExposureCompensationStep());
                    expObj.put("wb", safeStr(p.getWhiteBalance()));
                    expObj.put("focusMode", safeStr(p.getFocusMode()));
                    expObj.put("sceneMode", safeStr(p.getSceneMode()));

                    if (refreshMeta) {
                        JSONObject supObj = new JSONObject();
                        supObj.put("wb", toJsonArray(p.getSupportedWhiteBalance()));
                        supObj.put("focusMode", toJsonArray(p.getSupportedFocusModes()));
                        putSupportedExtras(supObj, p, camEx);
                        if (camEx != null) {
                            CameraEx.ParametersModifier m = camEx.createParametersModifier(p);
                            supObj.put("iso", toJsonArray(m.getSupportedISOSensitivities()));
                            supObj.put("driveMode", toJsonArray(m.getSupportedDriveModes()));
                            supObj.put("selfTimer", toJsonArray(m.getSupportedSelfTimers()));
                            supObj.put("colorMode", toJsonArray(m.getSupportedColorModes()));
                        }
                        cachedSupJson = supObj;
                        metaCacheAtMs = now;
                    }

                    if (camEx != null) {
                        CameraEx.ParametersModifier m = camEx.createParametersModifier(p);
                        int ap = m.getAperture();
                        expObj.put("apertureRaw", ap);
                        expObj.put("aperture", ap > 0 ? String.format(Locale.US, "f/%.1f", ap / 100.0) : "--");

                        Pair ss = m.getShutterSpeed();
                        String ssStr = "--";
                        if (ss != null && ss.first != null && ss.second != null) {
                            int num = ((Number) ss.first).intValue();
                            int den = ((Number) ss.second).intValue();
                            if (num > 0 && den > 0) {
                                if (num == 1 && den > 1) ssStr = "1/" + den + "s";
                                else if (den == 1) ssStr = num + "s";
                                else ssStr = num + "/" + den + "s";
                            }
                        }
                        expObj.put("shutter", ssStr);
                        expObj.put("iso", m.getISOSensitivity());
                        expObj.put("driveMode", safeStr(m.getDriveMode()));
                        selfTimerSec = m.getSelfTimer();
                        expObj.put("selfTimer", selfTimerSec);
                        expObj.put("colorMode", safeStr(m.getColorMode()));
                        expObj.put("focusArea", safeStr(m.getFocusAreaMode()));
                        expObj.put("focusPoint", pairStr(m.getFocusPoint()));
                        expObj.put("meteringMode", safeStr(m.getMeteringMode()));
                        putExposureExtras(expObj, p, m);
                    }
                } catch (Throwable ignored) {}
            }
            root.put("exposure", expObj);
            root.put("supported", cachedSupJson != null ? cachedSupJson : new JSONObject());
        } catch (Throwable ignored) {}
        return root;
    }

    public JSONObject listPhotosPage(int offset, int limit, boolean oldestFirst) {
        JSONObject out = new JSONObject();
        JSONArray arr = new JSONArray();
        Cursor cursor = null;
        int total = 0;
        try {
            MediaManager mm = MediaManager.create(appContext);
            cursor = oldestFirst ? mm.queryOldestImages() : mm.queryNewestImages();
            if (cursor != null) {
                total = cursor.getCount();
                if (offset > 0 && !cursor.moveToPosition(offset - 1)) {
                    out.put("ok", true);
                    out.put("total", total);
                    out.put("offset", offset);
                    out.put("limit", limit);
                    out.put("freeBytes", getSdFreeBytes());
                    out.put("photos", arr);
                    return out;
                }
                int count = 0;
                SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
                while (cursor.moveToNext() && count < limit) {
                    arr.put(describePhoto(mm, cursor, fmt));
                    count++;
                }
            }
            out.put("ok", true);
            out.put("total", total);
            out.put("offset", offset);
            out.put("limit", limit);
            out.put("freeBytes", getSdFreeBytes());
            out.put("photos", arr);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", t.toString());
                out.put("photos", arr);
            } catch (Exception ignored) {}
        } finally {
            if (cursor != null) {
                try { cursor.close(); } catch (Throwable ignored) {}
            }
        }
        return out;
    }

    // The index may include photos no longer on the card or that the firmware cannot read: they are returned as "unreadable"
    // instead of being left out, because the web page pages by position
    private JSONObject describePhoto(MediaManager mm, Cursor cursor, SimpleDateFormat fmt) throws Exception {
        JSONObject item = new JSONObject();
        item.put("id", mm.getImageId(cursor));
        ImageInfo info = null;
        try {
            info = mm.getImageInfo(cursor);
            item.put("folder", safeStr(info.getFolder()));
            String filename = safeStr(info.getFilename());
            item.put("filename", filename);
            // File deleted outside the camera: the index keeps the entry, but all its data comes back empty
            if (filename.length() == 0) {
                item.put("unreadable", true);
                return item;
            }
            item.put("date", photoDate(info, fmt));
            item.put("width", info.getWidth());
            item.put("height", info.getHeight());
            item.put("focalLength", info.getFocalLength());
            item.put("aperture", info.getAperture());
            item.put("exposureTime", info.getExposureTime());
            item.put("iso", info.getIso());
            item.put("orientation", info.getOrientation());
        } catch (Throwable t) {
            warnOnce("photoInfo", t);
            item.put("unreadable", true);
        } finally {
            releaseImageInfo(info);
        }
        return item;
    }

    // ImageInfo opens a cursor (1 MB of shared memory) and a native record per photo and offers no way to close them.
    // Left to the garbage collector, each gallery listing piles up about 100 MB of virtual memory.
    private void releaseImageInfo(ImageInfo info) {
        if (info == null) return;
        try {
            Field f = ImageInfo.class.getDeclaredField("cursor");
            f.setAccessible(true);
            ((Cursor) f.get(info)).close();
        } catch (Throwable t) {
            warnOnce("release cursor", t);
        }
        if (!DeviceInfo.getInstance().isCamera()) return;
        try {
            Field f = info.getClass().getDeclaredField("info");
            f.setAccessible(true);
            ((AvindexContentInfo) f.get(info)).recycle();
        } catch (Throwable t) {
            warnOnce("release info", t);
        }
    }

    // ImageInfo.getDate throws NullPointerException if the photo has no date
    private static String photoDate(ImageInfo info, SimpleDateFormat fmt) {
        try {
            java.util.Date d = info.getDate();
            return d != null ? fmt.format(d) : "";
        } catch (Throwable t) {
            return "";
        }
    }

    public long getSdFreeBytes() {
        try {
            StatFs sf = new StatFs(Environment.getExternalStorageDirectory().getPath());
            long bytes = (long) sf.getAvailableBlocks() * (long) sf.getBlockSize();
            if (bytes > 0) return bytes;
        } catch (Throwable ignored) {}
        return -1L;
    }

    private final Object previewCacheLock = new Object();
    private final Map<Long, byte[]> previewCache = new LinkedHashMap<Long, byte[]>(8, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, byte[]> eldest) {
            return size() > 6;
        }
    };

    public InputStream openPhotoStream(long id, String size) {
        ImageInfo info = null;
        try {
            if ("preview".equals(size)) {
                byte[] cached;
                synchronized (previewCacheLock) {
                    cached = previewCache.get(id);
                }
                if (cached != null) return new ByteArrayInputStream(cached);
            }
            info = MediaManager.create(appContext).getImageInfo(id);
            if (info == null) return null;
            if ("full".equals(size)) return info.getFullImage();
            if ("preview".equals(size)) {
                byte[] embedded = extractMpfPreview(info);
                if (embedded != null) {
                    synchronized (previewCacheLock) {
                        previewCache.put(id, embedded);
                    }
                    return new ByteArrayInputStream(embedded);
                }
                // Without an embedded preview (edited photos) the browser scales it down: decoding a progressive
                // 24 MP JPEG here needs over 70 MB and freezes the whole camera
                return info.getFullImage();
            }
            return info.getThumbnail();
        } catch (Throwable t) {
            return null;
        } finally {
            // The full photo is read through its URI: the stream stays valid afterwards
            releaseImageInfo(info);
        }
    }

    private static int readU16(byte[] b, int off, boolean le) {
        if (le) return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int readU32(byte[] b, int off, boolean le) {
        if (le) {
            return (b[off] & 0xFF)
                    | ((b[off + 1] & 0xFF) << 8)
                    | ((b[off + 2] & 0xFF) << 16)
                    | ((b[off + 3] & 0xFF) << 24);
        }
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private byte[] extractMpfPreview(ImageInfo info) {
        String folder = info.getFolder();
        String fname = info.getFilename();
        if (folder == null || fname == null || folder.length() == 0 || fname.length() == 0) return null;
        File f = new File(new File(Environment.getExternalStorageDirectory(), "DCIM/" + folder), fname);
        if (!f.exists() || f.length() < 65536) return null;

        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "r");
            long totalLen = raf.length();
            int headLen = (int) Math.min(65536L, totalLen);
            byte[] head = new byte[headLen];
            raf.readFully(head);

            int mpfPos = -1;
            for (int i = 0; i <= headLen - 16; i++) {
                if (head[i] == 'M' && head[i + 1] == 'P' && head[i + 2] == 'F' && head[i + 3] == 0) {
                    mpfPos = i;
                    break;
                }
            }
            if (mpfPos < 0) return null;

            int mpfBase = mpfPos + 4;
            boolean le = (head[mpfBase] == 'I' && head[mpfBase + 1] == 'I');
            if (!le && !(head[mpfBase] == 'M' && head[mpfBase + 1] == 'M')) return null;

            int ifdOff = readU32(head, mpfBase + 4, le);
            int ifdAbs = mpfBase + ifdOff;
            if (ifdAbs < 0 || ifdAbs + 2 > headLen) return null;
            int tagCount = readU16(head, ifdAbs, le);
            for (int t = 0; t < tagCount; t++) {
                int pos = ifdAbs + 2 + t * 12;
                if (pos + 12 > headLen) break;
                int tag = readU16(head, pos, le);
                if (tag == 0xB002) {
                    int cnt = readU32(head, pos + 4, le);
                    int valOff = readU32(head, pos + 8, le);
                    int entriesAbs = mpfBase + valOff;
                    int numEntries = cnt / 16;
                    if (numEntries >= 2 && entriesAbs + 32 <= headLen) {
                        int e1 = entriesAbs + 16;
                        int sz = readU32(head, e1 + 4, le);
                        int relOff = readU32(head, e1 + 8, le);
                        long absOff = (long) mpfBase + (relOff & 0xFFFFFFFFL);
                        if (sz > 10000 && sz < 2000000 && absOff > 0 && absOff + sz <= totalLen) {
                            byte[] preview = new byte[sz];
                            raf.seek(absOff);
                            raf.readFully(preview);
                            if ((preview[0] & 0xFF) == 0xFF && (preview[1] & 0xFF) == 0xD8) {
                                return preview;
                            }
                        }
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (raf != null) {
                try { raf.close(); } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private void reopenCameraAfterMediaOp(final SurfaceHolder savedHolder) {
        try { Thread.sleep(260L); } catch (InterruptedException ignored) {}
        runOnMainSync(new Runnable() {
            @Override
            public void run() {
                if (savedHolder != null) showSurface(false);
                openCamera();
            }
        });
        if (savedHolder == null) return;
        try { Thread.sleep(200L); } catch (InterruptedException ignored) {}
        runOnMainSync(new Runnable() {
            @Override
            public void run() {
                showSurface(true);
            }
        });
        long deadline = System.currentTimeMillis() + 2500L;
        while (!liveSeqRunning && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(50L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        if (!liveSeqRunning) {
            runOnMainSync(new Runnable() {
                @Override
                public void run() {
                    restartPreviewAfterShot();
                }
            });
        }
    }

    // Deleting or rotating releases the camera (releaseCamera), which would cancel the series
    private JSONObject timelapseBusyError() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("error", Lang.web("Hay una serie en curso: detenla antes de borrar o rotar", "A series is running: stop it before deleting or rotating"));
        } catch (Exception ignored) {}
        return out;
    }

    public JSONObject deletePhotos(final long[] ids) {
        JSONObject out = new JSONObject();
        JSONArray deleted = new JSONArray();
        JSONArray failed = new JSONArray();
        if (tlActive || stackThread != null) return timelapseBusyError();
        final SurfaceHolder savedHolder = currentHolder;
        final boolean isCam = DeviceInfo.getInstance().isCamera();
        mediaBusy = true;
        try {
            MediaManager mm = MediaManager.create(appContext);
            Uri uri = mm.getImageContentUri();

            if (isCam) {
                runOnMainSync(new Runnable() {
                    @Override
                    public void run() {
                        releaseCamera();
                    }
                });
                try { Thread.sleep(180L); } catch (InterruptedException ignored) {}
                try {
                    String mediaId = AvindexStore.Images.Media.getMediaId(uri);
                    if (mediaId != null) {
                        AvindexStore.loadMedia(mediaId, AvindexStore.CONTENT_TYPE_LOAD_STILL);
                        AvindexStore.waitLoadMediaComplete(mediaId);
                    }
                } catch (Throwable ignored) {}
            }

            for (int i = 0; i < ids.length; i++) {
                long id = ids[i];
                if (id < 0) continue;
                boolean ok = false;
                try {
                    if (isCam) {
                        ok = AvindexStore.Images.Media.deleteImage(appContext.getContentResolver(), uri, id);
                    } else {
                        ok = appContext.getContentResolver().delete(ContentUris.withAppendedId(uri, id), null, null) > 0;
                    }
                } catch (Throwable ignored) {}
                if (ok) {
                    deleted.put(id);
                    synchronized (previewCacheLock) {
                        previewCache.remove(id);
                    }
                } else {
                    failed.put(id);
                }
            }
            out.put("ok", deleted.length() > 0 || failed.length() == 0);
            out.put("deleted", deleted);
            out.put("failed", failed);
            out.put("freeBytes", getSdFreeBytes());
            if (deleted.length() > 0) {
                notifyEvent(Lang.screen("Eliminadas: ", "Deleted: ") + deleted.length());
            }
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", t.toString());
            } catch (Exception ignored) {}
        } finally {
            if (isCam) {
                reopenCameraAfterMediaOp(savedHolder);
            }
            mediaBusy = false;
        }
        return out;
    }

    public JSONObject rotatePhoto(long id, int deg) {
        JSONObject out = new JSONObject();
        if (tlActive || stackThread != null) return timelapseBusyError();
        final SurfaceHolder savedHolder = currentHolder;
        mediaBusy = true;
        try {
            if (!DeviceInfo.getInstance().isCamera()) {
                out.put("ok", false);
                out.put("error", Lang.web("Rotacion solo disponible en camara Sony", "Rotation is only available on a Sony camera"));
                return out;
            }
            MediaManager mm = MediaManager.create(appContext);
            Uri uri = mm.getImageContentUri();
            runOnMainSync(new Runnable() {
                @Override
                public void run() {
                    releaseCamera();
                }
            });
            try { Thread.sleep(180L); } catch (InterruptedException ignored) {}
            try {
                String mediaId = AvindexStore.Images.Media.getMediaId(uri);
                if (mediaId != null) {
                    AvindexStore.loadMedia(mediaId, AvindexStore.CONTENT_TYPE_LOAD_STILL);
                    AvindexStore.waitLoadMediaComplete(mediaId);
                }
            } catch (Throwable ignored) {}

            int angle = deg < 0
                    ? AvindexStore.Images.Media.RELATIVE_ANGLE_MINUS_90
                    : AvindexStore.Images.Media.RELATIVE_ANGLE_PLUS_90;
            boolean ok = AvindexStore.Images.Media.rotateImage(appContext.getContentResolver(), uri, id, angle);
            if (ok) {
                synchronized (previewCacheLock) {
                    previewCache.remove(id);
                }
            }
            out.put("ok", ok);
            if (!ok) out.put("error", Lang.web("No se pudo rotar la imagen", "Could not rotate the image"));
            else notifyEvent(Lang.screen("Foto rotada", "Photo rotated"));
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", t.toString());
            } catch (Exception ignored) {}
        } finally {
            if (DeviceInfo.getInstance().isCamera()) {
                reopenCameraAfterMediaOp(savedHolder);
            }
            mediaBusy = false;
        }
        return out;
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }

    private static JSONArray toJsonArray(List<?> list) {
        JSONArray arr = new JSONArray();
        if (list != null) {
            for (int i = 0; i < list.size(); i++) {
                arr.put(list.get(i));
            }
        }
        return arr;
    }
}
