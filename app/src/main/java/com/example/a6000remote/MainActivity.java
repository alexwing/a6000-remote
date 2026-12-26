package com.example.a6000remote;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.NetworkInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.github.ma1co.openmemories.framework.DisplayManager;
import com.github.ma1co.openmemories.tweak.Shell;
import com.sony.scalar.sysutil.ScalarInput;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

public class MainActivity extends Activity implements SurfaceHolder.Callback,
        CameraController.StatusListener, CameraController.SurfaceHost,
        RemoteServer.NetworkSwitch {
    private static final String TAG = "A6000Remote";

    private DisplayManager displayManager;
    private SurfaceView surfaceView;
    private SurfaceHolder surfaceHolder;
    private CameraController controller;
    private RemoteServer server;
    private WifiManager wifiManager;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;
    private BroadcastReceiver wifiReceiver;
    private final Handler uiHandler = new Handler();

    private TextView urlView;
    private TextView exposureView;
    private TextView eventView;
    private boolean surfaceReady = false;
    private volatile boolean adbRunning = false;
    private volatile HandlerThread hudThread;
    private volatile Handler hudHandler;
    private static final String PREFS = "red";
    private static final String PREF_OWN = "propia";
    private OwnNetwork ownNetwork;
    private ConnectPanel connectPanel;
    private long panelOpenedAtMs = 0;
    private int panelStep = 0; // 0 automatico, 1 QR de la Wi-Fi, 2 QR de la web
    private long fallbackAtMs = 0;
    private int noIpTicks = 0;
    private long lastWifiResetAtMs = 0;

    private final Runnable refreshHudRunnable = new Runnable() {
        @Override
        public void run() {
            updateHud();
            uiHandler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        controller = new CameraController(this);
        controller.setStatusListener(this);
        controller.setSurfaceHost(this);
        server = new RemoteServer(this, controller, this);
        ownNetwork = new OwnNetwork(this);
        wifiManager = (WifiManager) getSystemService(Context.WIFI_SERVICE);
        wifiReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                updateHud();
            }
        };

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(11, 17, 28));

        surfaceView = new SurfaceView(this);
        surfaceHolder = surfaceView.getHolder();
        surfaceHolder.setType(SurfaceHolder.SURFACE_TYPE_PUSH_BUFFERS);
        surfaceHolder.addCallback(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // Compact MapPuzzle-styled HUD bar at top & bottom of camera screen
        LinearLayout hud = new LinearLayout(this);
        hud.setOrientation(LinearLayout.VERTICAL);
        hud.setPadding(16, 12, 16, 12);

        LinearLayout topCard = new LinearLayout(this);
        topCard.setOrientation(LinearLayout.VERTICAL);
        topCard.setBackgroundColor(Color.argb(205, 18, 26, 42));
        topCard.setPadding(14, 10, 14, 10);

        TextView title = new TextView(this);
        title.setText("ILCE-6000  |  Control Remoto Web");
        title.setTextColor(Color.rgb(238, 242, 247));
        title.setTextSize(15f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        topCard.addView(title);

        urlView = new TextView(this);
        urlView.setText("Iniciando servidor...");
        urlView.setTextColor(Color.rgb(96, 165, 250));
        urlView.setTextSize(17f);
        urlView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        topCard.addView(urlView);

        exposureView = new TextView(this);
        exposureView.setText("Camara lista");
        exposureView.setTextColor(Color.rgb(152, 164, 184));
        exposureView.setTextSize(13f);
        exposureView.setTypeface(Typeface.MONOSPACE);
        topCard.addView(exposureView);

        hud.addView(topCard);

        FrameLayout.LayoutParams bottomLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        LinearLayout bottomCard = new LinearLayout(this);
        bottomCard.setOrientation(LinearLayout.HORIZONTAL);
        bottomCard.setBackgroundColor(Color.argb(205, 18, 26, 42));
        bottomCard.setPadding(14, 8, 14, 8);

        eventView = new TextView(this);
        eventView.setText("MENU: Salir  |  Fn: Conectar movil");
        eventView.setTextColor(Color.rgb(74, 222, 128));
        eventView.setTextSize(13f);
        bottomCard.addView(eventView);

        root.addView(hud, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP));
        root.addView(bottomCard, bottomLp);

        connectPanel = new ConnectPanel(this);
        connectPanel.setVisibility(View.GONE);
        root.addView(connectPanel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();

        displayManager = DisplayManager.create(this);
        displayManager.setColorDepth(DisplayManager.ColorDepth.LOW);

        notifyAppInfo();
        setAutoPowerOffMode(false);

        if (wifiManager != null) {
            try { wifiManager.setWifiEnabled(true); } catch (Throwable ignored) {}
            try {
                if (wifiLock == null) {
                    int mode = WifiManager.WIFI_MODE_FULL;
                    try {
                        mode = WifiManager.class.getField("WIFI_MODE_FULL_HIGH_PERF").getInt(null);
                    } catch (Throwable ignored) {}
                    wifiLock = wifiManager.createWifiLock(mode, "a6000remote:wifi");
                    wifiLock.setReferenceCounted(false);
                }
                if (!wifiLock.isHeld()) wifiLock.acquire();
            } catch (Throwable ignored) {}
        }
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                if (wakeLock == null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "a6000remote:cpu");
                    wakeLock.setReferenceCounted(false);
                }
                if (!wakeLock.isHeld()) wakeLock.acquire();
            }
        } catch (Throwable ignored) {}

        IntentFilter wf = new IntentFilter();
        wf.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        wf.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        registerReceiver(wifiReceiver, wf);

        ensureAdbRunning();
        if (getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_OWN, false)) {
            setOwnNetwork(true, 0);
        } else {
            applyStaticIpOnce();
        }

        controller.openCamera();
        if (surfaceReady) {
            controller.startPreview(surfaceHolder);
        }

        try {
            server.start();
        } catch (IOException e) {
            onCameraEvent("HTTP err: " + e.getMessage());
        }

        uiHandler.removeCallbacks(refreshHudRunnable);
        uiHandler.post(refreshHudRunnable);
        startHudThread();
    }

    @Override
    protected void onPause() {
        super.onPause();
        uiHandler.removeCallbacks(refreshHudRunnable);
        stopHudThread();
        try { unregisterReceiver(wifiReceiver); } catch (Throwable ignored) {}
        ownNetwork.stop();
        controller.setOwnNetwork(null, 0);
        setAutoPowerOffMode(true);

        if (wifiLock != null && wifiLock.isHeld()) {
            try { wifiLock.release(); } catch (Throwable ignored) {}
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Throwable ignored) {}
        }

        if (server != null) {
            try { server.stop(); } catch (Throwable ignored) {}
        }
        controller.releaseCamera();

        if (displayManager != null) {
            displayManager.release();
            displayManager = null;
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        controller.startPreview(holder);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void setPreviewSurfaceVisible(boolean visible) {
        surfaceView.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        controller.stopPreview();
    }

    @Override
    public void onCameraEvent(String summary) {
        if (eventView != null) {
            eventView.setText(summary + "  |  MENU: Salir  |  Fn: Conectar");
        }
    }

    // Hilo de fondo: buildStatusJson hace IPC bloqueante (getParameters) y registerReceiver
    private class HudPoll implements Runnable {
        private final Handler handler;

        HudPoll(Handler handler) {
            this.handler = handler;
        }

        @Override
        public void run() {
            if (handler != hudHandler) return;
            try {
                final JSONObject st = controller.buildStatusJson(RemoteServer.PORT);
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        paintStatus(st);
                    }
                });
            } catch (Throwable t) {
                Log.w(TAG, "HUD poll: " + t);
            }
            handler.postDelayed(this, 1000);
        }
    }

    private void startHudThread() {
        stopHudThread();
        HandlerThread t = new HandlerThread("hud-status");
        t.start();
        hudThread = t;
        hudHandler = new Handler(t.getLooper());
        hudHandler.post(new HudPoll(hudHandler));
    }

    private void stopHudThread() {
        Handler h = hudHandler;
        HandlerThread t = hudThread;
        hudHandler = null;
        hudThread = null;
        if (h != null) h.removeCallbacksAndMessages(null);
        if (t != null) t.quit();
    }

    private void paintStatus(JSONObject st) {
        try {
            int bat = st.optInt("batteryPct", -1);
            JSONObject exp = st.optJSONObject("exposure");
            JSONObject tl = st.optJSONObject("timelapse");
            StringBuilder sb = new StringBuilder();
            if (exp != null) {
                sb.append(exp.optString("aperture", "--")).append("  ")
                  .append(exp.optString("shutter", "--")).append("  ISO ")
                  .append(exp.optInt("iso", 0));
            }
            if (bat >= 0) sb.append("  |  Bat ").append(bat).append("%");
            if (tl != null && tl.optBoolean("active")) {
                sb.append("  |  TL ").append(tl.optInt("done")).append("/").append(tl.optInt("target"));
            }
            exposureView.setText(sb.toString());
        } catch (Throwable ignored) {}
    }

    private void updateHud() {
        try {
            if (ownNetwork.isActive()) {
                updateOwnNetwork();
                return;
            }
            updatePanel();
            String ip = controller.getWifiIp();
            String ssid = controller.getWifiSsid();
            if ("0.0.0.0".equals(ip)) {
                noIpTicks++;
                urlView.setText("Conectando Wi-Fi (" + noIpTicks + "s)" + (ssid.length() > 0 ? " " + ssid : "") + "..."
                        + (noIpTicks > 10 ? "  Fn: red propia" : ""));
                if (wifiManager != null) {
                    if (wifiManager.getWifiState() == WifiManager.WIFI_STATE_DISABLED) {
                        wifiManager.setWifiEnabled(true);
                    } else if (noIpTicks == 8 || noIpTicks == 14) {
                        wifiManager.reconnect();
                    } else if (noIpTicks >= 20 && (System.currentTimeMillis() - lastWifiResetAtMs) > 25000L) {
                        lastWifiResetAtMs = System.currentTimeMillis();
                        noIpTicks = 0;
                        wifiManager.setWifiEnabled(false);
                        uiHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                if (wifiManager != null) {
                                    try { wifiManager.setWifiEnabled(true); } catch (Throwable ignored) {}
                                }
                            }
                        }, 1200L);
                    }
                }
            } else {
                noIpTicks = 0;
                // Con la camara recien encendida la IP llega despues de onResume
                applyStaticIpOnce();
                if (wifiLock != null && !wifiLock.isHeld()) {
                    try { wifiLock.acquire(); } catch (Throwable ignored) {}
                }
                urlView.setText("http://" + ip + ":" + RemoteServer.PORT
                        + (ssid.length() > 0 ? "  (" + ssid + ")" : "")
                        + (adbRunning ? "  [ADB]" : ""));
            }
        } catch (Throwable ignored) {}
    }

    private void updateOwnNetwork() {
        ownNetwork.tick();
        controller.setOwnNetwork(ownNetwork.getSsid(), ownNetwork.getStationCount());
        if (ownNetwork.getStationCount() > 0) {
            fallbackAtMs = 0;
        } else if (fallbackAtMs > 0 && System.currentTimeMillis() > fallbackAtMs) {
            setOwnNetwork(false, 0);
            onCameraEvent("Nadie se ha conectado: vuelve la red anterior");
            return;
        }
        urlView.setText(ownNetwork.isReady()
                ? "http://" + OwnNetwork.IP + ":" + RemoteServer.PORT + "  (" + ownNetwork.getSsid() + ")"
                : ownNetwork.getError().length() > 0 ? ownNetwork.getError() : "Creando la red de la camara...");
        updatePanel();
    }

    // Cambia entre la red de casa y la de la camara. fallbackSec > 0 solo cuando se pide desde la web.
    private void setOwnNetwork(boolean own, int fallbackSec) {
        // Con vuelta automatica no se guarda: es una prueba hasta que se elige en la camara
        if (fallbackSec == 0) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_OWN, own).commit();
        }
        fallbackAtMs = own && fallbackSec > 0 ? System.currentTimeMillis() + fallbackSec * 1000L : 0;
        noIpTicks = 0;
        if (own) {
            ownNetwork.start();
            controller.setOwnNetwork(ownNetwork.getSsid(), ownNetwork.getStationCount());
            openPanel();
        } else {
            ownNetwork.stop();
            controller.setOwnNetwork(null, 0);
            // Tras cerrar el grupo, reconnect() no recupera la red de casa: hay que reiniciar la Wi-Fi
            try { wifiManager.setWifiEnabled(false); } catch (Throwable ignored) {}
            uiHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try { wifiManager.setWifiEnabled(true); } catch (Throwable ignored) {}
                }
            }, 1200L);
            updatePanel();
        }
    }

    @Override
    public void requestNetwork(final boolean own, final int fallbackSec) {
        // Margen para que la respuesta HTTP salga antes de cortar la red
        uiHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                setOwnNetwork(own, own ? fallbackSec : 0);
            }
        }, 800L);
    }

    private boolean isPanelOpen() {
        return connectPanel.getVisibility() == View.VISIBLE;
    }

    private void openPanel() {
        panelOpenedAtMs = System.currentTimeMillis();
        panelStep = 0;
        connectPanel.setVisibility(View.VISIBLE);
        updatePanel();
    }

    private void closePanel() {
        connectPanel.setVisibility(View.GONE);
    }

    private void updatePanel() {
        if (!isPanelOpen()) return;
        if (server.getLastPageAtMs() > panelOpenedAtMs) {
            closePanel(); // el movil ya ha abierto la web
            return;
        }
        String url = "http://" + controller.getWifiIp() + ":" + RemoteServer.PORT;
        if (!ownNetwork.isActive()) {
            String keys = "Centro: crear la red de la camara\nMENU: cerrar";
            if ("0.0.0.0".equals(controller.getWifiIp())) {
                connectPanel.show("", "Sin conexion Wi-Fi", "Fuera de casa, la camara puede crear su propia red.", keys);
            } else {
                connectPanel.show(url, "Abre el mando", "Con el movil en la red " + controller.getWifiSsid()
                        + ", escanea el codigo.\n\n" + url, keys);
            }
            return;
        }
        String back = "Centro: volver a la Wi-Fi de casa\nMENU: cerrar";
        if (ownNetwork.getError().length() > 0) {
            connectPanel.show("", "No se pudo crear la red", ownNetwork.getError(), "Derecha: reintentar\n" + back);
        } else if (!ownNetwork.isReady()) {
            connectPanel.show("", "Creando la red...", "Suele tardar unos segundos.", back);
        } else if (panelStep == 2 || (panelStep == 0 && ownNetwork.getStationCount() > 0)) {
            connectPanel.show(url, "2. Abre el mando", "Escanea este codigo.\n\n" + url,
                    "Izquierda: ver el codigo Wi-Fi\n" + back);
        } else {
            connectPanel.show(OwnNetwork.wifiQr(ownNetwork.getSsid(), ownNetwork.getPassword()),
                    "1. Conecta el movil", "Escanea este codigo.\n\nRed: " + ownNetwork.getSsid()
                            + "\nClave: " + ownNetwork.getPassword(),
                    "Derecha: ver el codigo de la web\n" + back);
        }
    }

    private boolean onPanelKey(int scan) {
        if (scan == ScalarInput.ISV_KEY_ENTER) {
            setOwnNetwork(!ownNetwork.isActive(), 0);
            if (!isPanelOpen()) openPanel();
        } else if (scan == ScalarInput.ISV_KEY_LEFT) {
            panelStep = 1;
        } else if (scan == ScalarInput.ISV_KEY_RIGHT) {
            if (ownNetwork.getError().length() > 0) ownNetwork.retry();
            else panelStep = 2;
        } else if (scan == ScalarInput.ISV_KEY_MENU || scan == ScalarInput.ISV_KEY_SK1
                || scan == ScalarInput.ISV_KEY_FN) {
            closePanel();
        } else {
            return false;
        }
        updatePanel();
        return true;
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        int scan = event.getScanCode();
        if (isPanelOpen() && onPanelKey(scan)) return true;
        if (scan == ScalarInput.ISV_KEY_FN) {
            openPanel();
            return true;
        }
        if (scan == ScalarInput.ISV_KEY_MENU || scan == ScalarInput.ISV_KEY_SK1
                || keyCode == KeyEvent.KEYCODE_MENU) {
            finish();
            return true;
        }
        if (scan == ScalarInput.ISV_KEY_S1_1) {
            controller.triggerAutoFocus(false);
            return true;
        }
        if (scan == ScalarInput.ISV_KEY_S2) {
            controller.triggerShoot(false);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        int scan = event.getScanCode();
        if (scan == ScalarInput.ISV_KEY_S1_1) {
            controller.triggerAutoFocus(true);
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    private void ensureAdbRunning() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (isLocalPortOpen(5555)) {
                    adbRunning = true;
                    controller.setAdbActive(true);
                    controller.setAdbError("");
                    return;
                }
                String[] candidates = new String[] {
                        "/data/lib/com.example.a6000remote/lib/libadbd.so",
                        getApplicationInfo().nativeLibraryDir + "/libadbd.so",
                        "/data/lib/com.github.ma1co.openmemories.tweak/lib/libadbd.so"
                };
                String adbdPath = null;
                for (int i = 0; i < candidates.length; i++) {
                    File f = new File(candidates[i]);
                    if (f.exists()) {
                        adbdPath = f.getAbsolutePath();
                        break;
                    }
                }
                if (adbdPath == null) {
                    controller.setAdbError("libadbd.so no encontrado");
                    return;
                }
                String lastErr = "";
                try {
                    Shell.execAndroid(adbdPath + " &");
                } catch (Throwable t) {
                    lastErr = t.toString();
                    try {
                        Runtime.getRuntime().exec(new String[] { adbdPath });
                    } catch (Throwable t2) {
                        lastErr += " | " + t2.toString();
                    }
                }
                boolean up = false;
                for (int i = 0; i < 20; i++) {
                    try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                    if (isLocalPortOpen(5555)) {
                        up = true;
                        break;
                    }
                }
                adbRunning = up;
                controller.setAdbActive(up);
                controller.setAdbError(up ? "" : (lastErr.length() > 0 ? lastErr : "Puerto 5555 cerrado tras lanzar " + adbdPath));
                if (up) {
                    notifyOnUi("ADB :5555 activo");
                }
            }
        }, "adb-starter").start();
    }

    // La renovacion DHCP de Android (a los ~144 s) hace timeout y desconecta ath0.
    // Con IP estatica (la misma que ya dio el DHCP) no hay renovacion y el Wi-Fi no cae.
    private void applyStaticIpOnce() {
        try {
            if (wifiManager == null) return;
            android.content.ContentResolver cr = getContentResolver();
            if (android.provider.Settings.System.getInt(cr, "wifi_use_static_ip", 0) == 1) return;
            android.net.DhcpInfo d = wifiManager.getDhcpInfo();
            if (d == null || d.ipAddress == 0 || d.gateway == 0 || d.netmask == 0) return;
            android.provider.Settings.System.putString(cr, "wifi_static_ip", intToIp(d.ipAddress));
            android.provider.Settings.System.putString(cr, "wifi_static_gateway", intToIp(d.gateway));
            android.provider.Settings.System.putString(cr, "wifi_static_netmask", intToIp(d.netmask));
            android.provider.Settings.System.putString(cr, "wifi_static_dns1", intToIp(d.dns1 != 0 ? d.dns1 : d.gateway));
            if (d.dns2 != 0) android.provider.Settings.System.putString(cr, "wifi_static_dns2", intToIp(d.dns2));
            android.provider.Settings.System.putInt(cr, "wifi_use_static_ip", 1);
            notifyOnUi("IP fija " + intToIp(d.ipAddress) + " (sin DHCP)");
            wifiManager.setWifiEnabled(false);
            uiHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try { wifiManager.setWifiEnabled(true); } catch (Throwable ignored) {}
                }
            }, 1500L);
        } catch (Throwable t) {
            notifyOnUi("IP fija err: " + t);
        }
    }

    private static String intToIp(int v) {
        return (v & 0xFF) + "." + ((v >> 8) & 0xFF) + "." + ((v >> 16) & 0xFF) + "." + ((v >> 24) & 0xFF);
    }

    private void notifyOnUi(final String msg) {
        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                onCameraEvent(msg);
            }
        });
    }

    private static boolean isLocalPortOpen(int port) {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress("127.0.0.1", port), 180);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (s != null) {
                try { s.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private void setAutoPowerOffMode(boolean enable) {
        Intent intent = new Intent("com.android.server.DAConnectionManagerService.apo");
        intent.putExtra("apo_info", enable ? "APO/NORMAL" : "APO/NO");
        sendBroadcast(intent);
    }

    private void notifyAppInfo() {
        Intent intent = new Intent("com.android.server.DAConnectionManagerService.AppInfoReceive");
        intent.putExtra("package_name", getComponentName().getPackageName());
        intent.putExtra("class_name", getComponentName().getClassName());
        sendBroadcast(intent);
    }
}
