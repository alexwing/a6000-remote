package com.example.a6000remote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WifiManager;
import android.util.Log;
import com.sony.wifi.direct.DirectConfiguration;
import com.sony.wifi.direct.DirectManager;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Wi-Fi network created by the camera itself (Wi-Fi Direct group owner), to use the remote without a router.
 * Phones see it as a normal WPA2 network. Everything is called on the main thread; tick() advances once per second.
 */
public class OwnNetwork {
    private static final String TAG = "A6000Remote";
    public static final String IP = "192.168.122.1";
    private static final long CREATE_TIMEOUT_MS = 40000L;

    private final Context context;
    private final WifiManager wifi;
    private DirectManager direct;
    private BroadcastReceiver receiver;

    private boolean active;
    private boolean enableAsked;
    private boolean groupAsked;
    private long startedAtMs;
    private String ssid = "";
    private String password = "";
    private String error = "";
    private final Set<String> stations = new HashSet<String>();

    public OwnNetwork(Context context) {
        this.context = context;
        this.wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
    }

    public boolean isActive() { return active; }
    public boolean isReady() { return active && ssid.length() > 0; }
    public String getSsid() { return ssid; }
    public String getPassword() { return password; }
    public String getError() { return error; }
    public int getStationCount() { return stations.size(); }

    public void start() {
        if (active) return;
        active = true;
        reset();
        try {
            direct = (DirectManager) context.getSystemService(DirectManager.WIFI_DIRECT_SERVICE);
        } catch (Throwable t) {
            Log.w(TAG, "Wi-Fi Direct: " + t);
        }
        if (direct == null) {
            error = Lang.screen("Esta camara no ofrece Wi-Fi Direct", "This camera has no Wi-Fi Direct");
            return;
        }
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                onDirectEvent(i);
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(DirectManager.GROUP_CREATE_SUCCESS_ACTION);
        f.addAction(DirectManager.GROUP_CREATE_FAILURE_ACTION);
        f.addAction(DirectManager.GROUP_TERMINATE_ACTION);
        f.addAction(DirectManager.STA_CONNECTED_ACTION);
        f.addAction(DirectManager.STA_DISCONNECTED_ACTION);
        context.registerReceiver(receiver, f);
        tick();
    }

    public void stop() {
        if (!active) return;
        active = false;
        if (receiver != null) {
            try { context.unregisterReceiver(receiver); } catch (Throwable ignored) {}
            receiver = null;
        }
        if (direct != null) {
            try { direct.removeGroup(); } catch (Throwable t) { Log.w(TAG, "removeGroup: " + t); }
            try { direct.setDirectEnabled(false); } catch (Throwable t) { Log.w(TAG, "setDirectEnabled: " + t); }
        }
        reset();
    }

    public void retry() {
        if (!active || direct == null) return;
        reset();
        tick();
    }

    private void reset() {
        enableAsked = false;
        groupAsked = false;
        startedAtMs = System.currentTimeMillis();
        ssid = "";
        password = "";
        error = "";
        stations.clear();
    }

    public void tick() {
        if (!active || direct == null || isReady() || error.length() > 0) return;
        try {
            if (System.currentTimeMillis() - startedAtMs > CREATE_TIMEOUT_MS) {
                error = Lang.screen("La camara no ha creado la red", "The camera did not create the network");
                return;
            }
            int state = wifi.getWifiState();
            if (state == WifiManager.WIFI_STATE_DISABLED) {
                wifi.setWifiEnabled(true);
            } else if (state == WifiManager.WIFI_STATE_ENABLED) {
                if (direct.getDirectState() != DirectManager.DIRECT_STATE_ENABLED) {
                    if (!enableAsked) {
                        enableAsked = true;
                        direct.setDirectEnabled(true);
                    }
                } else if (!groupAsked) {
                    groupAsked = true;
                    // The last saved network keeps its name and password: the phone remembers it between sessions
                    List configs = direct.getConfigurations();
                    int id = DirectManager.PERSISTENT_GO;
                    if (configs != null && !configs.isEmpty()) {
                        id = ((DirectConfiguration) configs.get(configs.size() - 1)).getNetworkId();
                    }
                    boolean ok = direct.startGo(id);
                    Log.i(TAG, "startGo(" + id + ") = " + ok);
                    if (!ok) error = Lang.screen("La camara ha rechazado crear la red", "The camera refused to create the network");
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Red propia", t);
            error = t.toString();
        }
    }

    private void onDirectEvent(Intent i) {
        String action = i.getAction();
        String station = i.getStringExtra(DirectManager.EXTRA_STA_ADDR);
        if (DirectManager.GROUP_CREATE_SUCCESS_ACTION.equals(action)) {
            DirectConfiguration c = (DirectConfiguration) i.getParcelableExtra(DirectManager.EXTRA_DIRECT_CONFIG);
            if (c == null) return;
            password = clean(c.getPreSharedKey());
            ssid = clean(c.getSsid());
            error = "";
            Log.i(TAG, "Own network created: " + ssid);
        } else if (DirectManager.GROUP_CREATE_FAILURE_ACTION.equals(action)) {
            error = Lang.screen("La camara no ha podido crear la red", "The camera could not create the network");
        } else if (DirectManager.GROUP_TERMINATE_ACTION.equals(action)) {
            if (isReady()) retry();
        } else if (DirectManager.STA_CONNECTED_ACTION.equals(action) && station != null) {
            stations.add(station);
        } else if (DirectManager.STA_DISCONNECTED_ACTION.equals(action) && station != null) {
            stations.remove(station);
        }
    }

    private static String clean(String s) {
        if (s == null) return "";
        return s.length() > 1 && s.startsWith("\"") && s.endsWith("\"") ? s.substring(1, s.length() - 1) : s;
    }

    /** QR text understood by iOS and Android cameras to join a Wi-Fi network. */
    public static String wifiQr(String ssid, String password) {
        return "WIFI:T:WPA;S:" + escape(ssid) + ";P:" + escape(password) + ";;";
    }

    private static String escape(String s) {
        return s.replaceAll("([\\\\;,:\"])", "\\\\$1");
    }
}
