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
    private int panelStep = 0; // 0 automatic, 1 Wi-Fi QR, 2 web QR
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
        title.setText(Lang.screen("ILCE-6000  |  Control Remoto Web", "ILCE-6000  |  Web Remote Control"));
        title.setTextColor(Color.rgb(238, 242, 247));
        title.setTextSize(15f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        topCard.addView(title);

        urlView = new TextView(this);
        urlView.setText(Lang.screen("Iniciando servidor...", "Starting server..."));
        urlView.setTextColor(Color.rgb(96, 165, 250));
        urlView.setTextSize(17f);
        urlView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        topCard.addView(urlView);

        exposureView = new TextView(this);
        exposureView.setText(Lang.screen("Camara lista", "Camera ready"));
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
        eventView.setText(Lang.screen("MENU: Salir  |  Fn: Conectar movil", "MENU: Exit  |  Fn: Connect phone"));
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
            eventView.setText(summary + Lang.screen("  |  MENU: Salir  |  Fn: Conectar", "  |  MENU: Exit  |  Fn: Connect"));
        }
    }

    // Background thread: buildStatusJson makes blocking IPC calls (getParameters) and uses registerReceiver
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
                urlView.setText(Lang.screen("Conectando Wi-Fi (", "Connecting to Wi-Fi (") + noIpTicks + "s)" + (ssid.length() > 0 ? " " + ssid : "") + "..."
                        + (noIpTicks > 10 ? Lang.screen("  Fn: red propia", "  Fn: own network") : ""));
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
                // Right after the camera is turned on, the IP arrives after onResume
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
            onCameraEvent(Lang.screen("Nadie se ha conectado: vuelve la red anterior", "Nobody connected: going back to the previous network"));
            return;
        }
        urlView.setText(ownNetwork.isReady()
                ? "http://" + OwnNetwork.IP + ":" + RemoteServer.PORT + "  (" + ownNetwork.getSsid() + ")"
                : ownNetwork.getError().length() > 0 ? ownNetwork.getError() : Lang.screen("Creando la red de la camara...", "Creating the camera's network..."));
        updatePanel();
    }

    // Switches between the home network and the camera's own. fallbackSec > 0 only when requested from the web.
    private void setOwnNetwork(boolean own, int fallbackSec) {
        // With automatic fallback it is not saved: it is a trial until chosen on the camera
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
            // After closing the group, reconnect() does not bring back the home network: Wi-Fi has to be restarted
            try { wifiManager.setWifiEnabled(false); } catch (Throwable ignored) {}
            uiHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try { wifiManager.setWifiEnabled(true); } catch (Throwable ignored) {}
                }
            }, 1200L);
            closePanel(); // at home the live view is wanted, not the QR: Fn shows it again
        }
    }

    @Override
    public void requestNetwork(final boolean own, final int fallbackSec) {
        // Leaves time for the HTTP response to go out before the network is cut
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
            closePanel(); // the phone has already opened the web page
            return;
        }
        String url = "http://" + controller.getWifiIp() + ":" + RemoteServer.PORT;
        if (!ownNetwork.isActive()) {
            String keys = Lang.screen("Centro: crear la red de la camara\nMENU: cerrar", "Center: create the camera's network\nMENU: close");
            if ("0.0.0.0".equals(controller.getWifiIp())) {
                connectPanel.show("", Lang.screen("Sin conexion Wi-Fi", "No Wi-Fi connection"), Lang.screen("Fuera de casa, la camara puede crear su propia red.", "Away from home, the camera can create its own network."), keys);
            } else {
                connectPanel.show(url, Lang.screen("Abre el mando", "Open the remote"), Lang.screen("Con el movil en la red ", "With your phone on the network ") + controller.getWifiSsid()
                        + Lang.screen(", escanea el codigo.\n\n", ", scan the code.\n\n") + url, keys);
            }
            return;
        }
        String back = Lang.screen("Centro: volver a la Wi-Fi de casa\nMENU: cerrar", "Center: back to home Wi-Fi\nMENU: close");
        if (ownNetwork.getError().length() > 0) {
            connectPanel.show("", Lang.screen("No se pudo crear la red", "Could not create the network"), ownNetwork.getError(), Lang.screen("Derecha: reintentar\n", "Right: try again\n") + back);
        } else if (!ownNetwork.isReady()) {
            connectPanel.show("", Lang.screen("Creando la red...", "Creating the network..."), Lang.screen("Suele tardar unos segundos.", "It usually takes a few seconds."), back);
        } else if (panelStep == 2 || (panelStep == 0 && ownNetwork.getStationCount() > 0)) {
            connectPanel.show(url, Lang.screen("2. Abre el mando", "2. Open the remote"), Lang.screen("Escanea este codigo.\n\n", "Scan this code.\n\n") + url
                            // Phones send the browser through mobile data when the Wi-Fi has no Internet
                            + Lang.screen("\n\nSi no carga, apaga los datos moviles.", "\n\nIf it does not load, turn off mobile data."),
                    Lang.screen("Izquierda: ver el codigo Wi-Fi\n", "Left: show the Wi-Fi code\n") + back);
        } else {
            connectPanel.show(OwnNetwork.wifiQr(ownNetwork.getSsid(), ownNetwork.getPassword()),
                    Lang.screen("1. Conecta el movil", "1. Connect your phone"), Lang.screen("Escanea este codigo.\n\nRed: ", "Scan this code.\n\nNetwork: ") + ownNetwork.getSsid()
                            + Lang.screen("\nClave: ", "\nPassword: ") + ownNetwork.getPassword(),
                    Lang.screen("Derecha: ver el codigo de la web\n", "Right: show the web code\n") + back);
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
                    controller.setAdbError(Lang.screen("libadbd.so no encontrado", "libadbd.so not found"));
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
                controller.setAdbError(up ? "" : (lastErr.length() > 0 ? lastErr : Lang.screen("Puerto 5555 cerrado tras lanzar ", "Port 5555 closed after starting ") + adbdPath));
                if (up) {
                    notifyOnUi(Lang.screen("ADB :5555 activo", "ADB :5555 on"));
                }
            }
        }, "adb-starter").start();
    }

    // Android's DHCP renewal (at ~144 s) times out and disconnects ath0.
    // With a static IP (the one DHCP already gave) there is no renewal and the Wi-Fi stays up.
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
            notifyOnUi(Lang.screen("IP fija ", "Static IP ") + intToIp(d.ipAddress) + Lang.screen(" (sin DHCP)", " (no DHCP)"));
            wifiManager.setWifiEnabled(false);
            uiHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try { wifiManager.setWifiEnabled(true); } catch (Throwable ignored) {}
                }
            }, 1500L);
        } catch (Throwable t) {
            notifyOnUi(Lang.screen("IP fija err: ", "Static IP err: ") + t);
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
