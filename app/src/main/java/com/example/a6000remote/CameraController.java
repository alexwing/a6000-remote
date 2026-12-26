package com.example.a6000remote;

import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.Camera;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.text.format.Formatter;
import android.util.Pair;
import android.view.SurfaceHolder;
import com.github.ma1co.openmemories.framework.DeviceInfo;
import com.github.ma1co.openmemories.framework.ImageInfo;
import com.github.ma1co.openmemories.framework.MediaManager;
import com.sony.scalar.hardware.CameraEx;
import com.sony.scalar.hardware.CameraSequence;
import com.sony.scalar.hardware.DeviceBuffer;
import com.sony.scalar.hardware.DeviceMemory;
import com.sony.scalar.provider.AvindexStore;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class CameraController {
    public interface StatusListener {
        void onCameraEvent(String summary);
    }

    private static final int LV_WIDTH = 640;
    private static final int LV_HEIGHT = 0;
    private static final int LV_FORMAT_JPEG = 256;
    private static final int LV_FPS_MILLI = 30000;
    private static final int LV_MAX_KB = 100;
    private static final int LV_MAX_BYTES = LV_MAX_KB * 1024;
    private static final int LV_COMPRESS_RATE = 15;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private StatusListener listener;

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
    private long framesCaptured = 0;
    private String previewError = "";

    private volatile boolean shooting = false;
    private volatile boolean mediaBusy = false;
    private volatile String lastShotTime = "";
    private volatile String lastShotStatus = "Listo";
    private volatile int totalShots = 0;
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
    private volatile long tlNextShotAtMs = 0;

    private final Runnable tlRunnable = new Runnable() {
        @Override
        public void run() {
            if (!tlActive) return;
            triggerShoot(false);
            tlDoneCount++;
            if (tlTargetCount > 0 && tlDoneCount >= tlTargetCount) {
                tlActive = false;
                tlNextShotAtMs = 0;
                notifyEvent("Timelapse completado (" + tlDoneCount + ")");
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
            lastShotStatus = "Timeout";
            try { if (cameraEx != null) cameraEx.cancelTakePicture(); } catch (Throwable ignored) {}
            restartPreviewAfterShot();
            notifyEvent("Disparo: timeout");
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
                        mainHandler.removeCallbacks(shotTimeoutRunnable);
                        shooting = false;
                        if (status == CameraEx.ShutterListener.STATUS_OK) {
                            totalShots++;
                            lastShotStatus = "OK";
                            lastShotTime = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date());
                        } else if (status == CameraEx.ShutterListener.STATUS_CANCELED) {
                            lastShotStatus = "Cancelado";
                        } else {
                            lastShotStatus = "Error (" + status + ")";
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
                        notifyEvent("Disparo: " + lastShotStatus);
                    }
                });
                metaCacheAtMs = 0;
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
        } catch (Throwable t) {
            previewError = "Restart: " + t.toString();
        }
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
        stopTimelapse();
        stopPreview();
        currentHolder = null;
        if (cameraEx != null) {
            try { cameraEx.setPowerZoomListener(null); } catch (Throwable ignored) {}
            try { cameraEx.setZoomChangeListener(null); } catch (Throwable ignored) {}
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

    public byte[] getPreviewJpeg() {
        synchronized (lvLock) {
            long now = System.currentTimeMillis();
            if (cachedJpeg != null && (now - cachedJpegTimeMs) < 28L) {
                return cachedJpeg;
            }
            if (shooting || !liveSeqRunning || cameraSeq == null) {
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

    public JSONObject triggerAutoFocus(final boolean cancel) {
        final JSONObject res = new JSONObject();
        try {
            if (normalCam == null) {
                res.put("ok", false);
                res.put("error", "Camara no abierta");
                return res;
            }
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (normalCam == null) return;
                        if (cancel) {
                            normalCam.cancelAutoFocus();
                        } else {
                            normalCam.autoFocus(null);
                        }
                    } catch (Throwable ignored) {}
                }
            });
            res.put("ok", true);
            notifyEvent(cancel ? "AF cancelado" : "AF disparado");
        } catch (Throwable t) {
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
                res.put("error", "Camara no abierta");
                return res;
            }
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (normalCam == null) return;
                    try {
                        if (withAf) {
                            normalCam.autoFocus(new Camera.AutoFocusCallback() {
                                @Override
                                public void onAutoFocus(boolean success, Camera camera) {
                                    takePictureNow();
                                }
                            });
                        } else {
                            takePictureNow();
                        }
                    } catch (Throwable t) {
                        lastShotStatus = "Err: " + t.getMessage();
                        shooting = false;
                        notifyEvent(lastShotStatus);
                    }
                }
            });
            res.put("ok", true);
            res.put("message", "Disparo enviado");
        } catch (Throwable t) {
            try {
                res.put("ok", false);
                res.put("error", t.toString());
            } catch (Exception ignored) {}
        }
        return res;
    }

    private void takePictureNow() {
        if (normalCam == null) return;
        try {
            shooting = true;
            lastShotStatus = "Disparando...";
            if (cameraEx != null) {
                stopLiveViewSequence();
                previewRunning = false;
                mainHandler.removeCallbacks(shotTimeoutRunnable);
                mainHandler.postDelayed(shotTimeoutRunnable, 8000L);
            }
            normalCam.takePicture(null, null, null);
            if (cameraEx == null) {
                shooting = false;
                totalShots++;
                lastShotStatus = "OK";
                startPreview(currentHolder);
            }
        } catch (Throwable t) {
            mainHandler.removeCallbacks(shotTimeoutRunnable);
            shooting = false;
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

    public JSONObject controlZoom(final String dir, final int durationMs) {
        return controlZoom(dir, durationMs, 0, 50);
    }

    public JSONObject controlZoom(final String dir, final int durationMs, final int rawSpeed, final int speedPct) {
        JSONObject res = new JSONObject();
        try {
            if (cameraEx == null) {
                res.put("ok", false);
                res.put("error", "Zoom solo disponible en camara Sony");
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
            notifyEvent("Zoom " + dir + " (vel " + chosenSpeed + ")");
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
                res.put("error", "Solo disponible en camara Sony");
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
            notifyEvent("Apertura " + (delta > 0 ? "+" : "-"));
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
                res.put("error", "Solo disponible en camara Sony");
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
            notifyEvent("Velocidad " + (delta > 0 ? "+" : "-"));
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
                res.put("error", "Camara no abierta");
                return res;
            }
            Camera.Parameters params = normalCam.getParameters();
            CameraEx.ParametersModifier mod = (cameraEx != null) ? cameraEx.createParametersModifier(params) : null;

            if ("iso".equals(key)) {
                if (mod == null) throw new IllegalStateException("ISO requiere CameraEx");
                mod.setISOSensitivity(Integer.parseInt(value));
            } else if ("ev".equals(key)) {
                params.setExposureCompensation(Integer.parseInt(value));
            } else if ("wb".equals(key)) {
                params.setWhiteBalance(value);
            } else if ("focusMode".equals(key)) {
                params.setFocusMode(value);
            } else if ("driveMode".equals(key)) {
                if (mod == null) throw new IllegalStateException("DriveMode requiere CameraEx");
                mod.setDriveMode(value);
            } else if ("selfTimer".equals(key)) {
                if (mod == null) throw new IllegalStateException("SelfTimer requiere CameraEx");
                mod.setSelfTimer(Integer.parseInt(value));
            } else if ("colorMode".equals(key)) {
                if (mod == null) throw new IllegalStateException("ColorMode requiere CameraEx");
                mod.setColorMode(value);
            } else {
                res.put("ok", false);
                res.put("error", "Ajuste desconocido: " + key);
                return res;
            }

            normalCam.setParameters(params);
            metaCacheAtMs = 0;
            res.put("ok", true);
            notifyEvent(key + " -> " + value);
        } catch (Throwable t) {
            try {
                res.put("ok", false);
                res.put("error", t.getMessage() != null ? t.getMessage() : t.toString());
            } catch (Exception ignored) {}
        }
        return res;
    }

    public JSONObject startTimelapse(int intervalSec, int count) {
        JSONObject res = new JSONObject();
        try {
            stopTimelapse();
            tlIntervalSec = Math.max(2, Math.min(3600, intervalSec));
            tlTargetCount = Math.max(0, count);
            tlDoneCount = 0;
            tlActive = true;
            tlNextShotAtMs = System.currentTimeMillis() + 300L;
            mainHandler.postDelayed(tlRunnable, 300L);
            res.put("ok", true);
            notifyEvent("Timelapse: cada " + tlIntervalSec + "s");
        } catch (Throwable t) {
            try { res.put("ok", false); res.put("error", t.toString()); } catch (Exception ignored) {}
        }
        return res;
    }

    public JSONObject stopTimelapse() {
        tlActive = false;
        tlNextShotAtMs = 0;
        mainHandler.removeCallbacks(tlRunnable);
        JSONObject res = new JSONObject();
        try { res.put("ok", true); } catch (Exception ignored) {}
        notifyEvent("Timelapse detenido");
        return res;
    }

    public String getWifiIp() {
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
            tlObj.put("target", tlTargetCount);
            tlObj.put("intervalSec", tlIntervalSec);
            long rem = tlActive && tlNextShotAtMs > 0 ? Math.max(0, tlNextShotAtMs - System.currentTimeMillis()) : 0;
            tlObj.put("nextInMs", rem);
            root.put("timelapse", tlObj);

            JSONObject shotObj = new JSONObject();
            shotObj.put("shooting", shooting);
            shotObj.put("total", totalShots);
            shotObj.put("lastTime", lastShotTime);
            shotObj.put("lastStatus", lastShotStatus);
            root.put("shot", shotObj);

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
            if (cam != null && !shooting) {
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
                        expObj.put("selfTimer", m.getSelfTimer());
                        expObj.put("colorMode", safeStr(m.getColorMode()));
                        expObj.put("focusArea", safeStr(m.getFocusAreaMode()));
                        expObj.put("meteringMode", safeStr(m.getMeteringMode()));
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
                    ImageInfo info = mm.getImageInfo(cursor);
                    JSONObject item = new JSONObject();
                    item.put("id", mm.getImageId(cursor));
                    item.put("folder", safeStr(info.getFolder()));
                    item.put("filename", safeStr(info.getFilename()));
                    item.put("date", info.getDate() != null ? fmt.format(info.getDate()) : "");
                    item.put("width", info.getWidth());
                    item.put("height", info.getHeight());
                    item.put("focalLength", info.getFocalLength());
                    item.put("aperture", info.getAperture());
                    item.put("exposureTime", info.getExposureTime());
                    item.put("iso", info.getIso());
                    item.put("orientation", info.getOrientation());
                    arr.put(item);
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
        try {
            MediaManager mm = MediaManager.create(appContext);
            ImageInfo info = mm.getImageInfo(id);
            if (info == null) return null;
            if ("full".equals(size)) return info.getFullImage();
            if ("preview".equals(size)) {
                byte[] cached;
                synchronized (previewCacheLock) {
                    cached = previewCache.get(id);
                }
                if (cached != null) return new ByteArrayInputStream(cached);

                byte[] scaled = extractMpfPreview(info);
                if (scaled == null) {
                    scaled = decodeResampledPreview(info);
                }
                if (scaled != null) {
                    synchronized (previewCacheLock) {
                        previewCache.put(id, scaled);
                    }
                    return new ByteArrayInputStream(scaled);
                }
                return info.getFullImage();
            }
            return info.getThumbnail();
        } catch (Throwable t) {
            return null;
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

    private byte[] decodeResampledPreview(ImageInfo info) {
        InputStream is = null;
        Bitmap bmp = null;
        try {
            is = info.getFullImage();
            if (is == null) return null;
            int w = info.getWidth();
            int sample = 4;
            if (w > 0 && w <= 1800) sample = 1;
            else if (w > 1800 && w <= 3400) sample = 2;

            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.RGB_565;
            bmp = BitmapFactory.decodeStream(is, null, opts);
            if (bmp == null) return null;

            ByteArrayOutputStream baos = new ByteArrayOutputStream(131072);
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos);
            return baos.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (bmp != null) {
                try { bmp.recycle(); } catch (Throwable ignored) {}
            }
            if (is != null) {
                try { is.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private void reopenCameraAfterMediaOp(final SurfaceHolder savedHolder) {
        try { Thread.sleep(260L); } catch (InterruptedException ignored) {}
        runOnMainSync(new Runnable() {
            @Override
            public void run() {
                openCamera();
                if (savedHolder != null) {
                    startPreview(savedHolder);
                }
            }
        });
        if (savedHolder != null && !liveSeqRunning) {
            try { Thread.sleep(320L); } catch (InterruptedException ignored) {}
            runOnMainSync(new Runnable() {
                @Override
                public void run() {
                    restartPreviewAfterShot();
                }
            });
        }
    }

    public JSONObject deletePhotos(final long[] ids) {
        JSONObject out = new JSONObject();
        JSONArray deleted = new JSONArray();
        JSONArray failed = new JSONArray();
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
                notifyEvent("Eliminadas: " + deleted.length());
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
        final SurfaceHolder savedHolder = currentHolder;
        mediaBusy = true;
        try {
            if (!DeviceInfo.getInstance().isCamera()) {
                out.put("ok", false);
                out.put("error", "Rotacion solo disponible en camara Sony");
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
            if (!ok) out.put("error", "No se pudo rotar la imagen");
            else notifyEvent("Foto rotada");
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
