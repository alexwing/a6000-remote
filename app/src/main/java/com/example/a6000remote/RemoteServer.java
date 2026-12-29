package com.example.a6000remote;

import android.content.Context;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import fi.iki.elonen.NanoHTTPD;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public class RemoteServer extends NanoHTTPD {
    private static final String TAG = "A6000Remote";
    public static final int PORT = 8080;

    private final Context appContext;
    private final CameraController controller;
    private final NetworkSwitch networkSwitch;
    private volatile long lastPageAtMs = 0;

    public interface NetworkSwitch {
        /** fallbackSec > 0: goes back to the previous network if nobody connects within that time. */
        void requestNetwork(boolean own, int fallbackSec);
    }

    public RemoteServer(Context context, CameraController controller, NetworkSwitch networkSwitch) {
        super(PORT);
        this.appContext = context.getApplicationContext();
        this.controller = controller;
        this.networkSwitch = networkSwitch;
    }

    public long getLastPageAtMs() {
        return lastPageAtMs;
    }

    // Control requests in progress: the live view slows down meanwhile, because both compete for the camera
    private final AtomicInteger controlRequests = new AtomicInteger();

    @Override
    public Response serve(IHTTPSession session) {
        String uri = session.getUri();
        boolean control = uri != null && uri.startsWith("/api/");
        if (control) controlRequests.incrementAndGet();
        try {
            return route(session);
        } finally {
            if (control) controlRequests.decrementAndGet();
        }
    }

    private Response route(IHTTPSession session) {
        String uri = session.getUri();
        if (uri == null) uri = "/";
        Map<String, String> parms = session.getParms();
        if (uri.startsWith("/api/")) Lang.useCookie(session.getHeaders().get("cookie"));

        try {
            if (isStateRoute(uri)) {
                // Protection against cross-site requests from other pages (this is not authentication):
                // requires POST and a custom header, which a foreign form or <img> cannot send.
                if (session.getMethod() != Method.POST) {
                    Response r = jsonError(Response.Status.METHOD_NOT_ALLOWED, Lang.web("Metodo no permitido: usa POST", "Method not allowed: use POST"));
                    r.addHeader("Allow", "POST");
                    return r;
                }
                if (!"1".equals(session.getHeaders().get("x-a6000-remote"))) {
                    return jsonError(Response.Status.FORBIDDEN, Lang.web("Falta la cabecera X-A6000-Remote", "Missing X-A6000-Remote header"));
                }
                // Parameters travel in the query string and the web page sends no body: parseBody is not called
                // (it always fails on this camera because there is no temp folder).
            }

            if ("/".equals(uri) || "/index.html".equals(uri)) {
                lastPageAtMs = System.currentTimeMillis();
                return serveAsset("web/index.html", "text/html; charset=utf-8");
            }
            if ("/remote.css".equals(uri)) {
                return serveAsset("web/remote.css", "text/css; charset=utf-8");
            }
            if ("/remote.js".equals(uri)) {
                return serveAsset("web/remote.js", "application/javascript; charset=utf-8");
            }

            if ("/i18n.js".equals(uri)) {
                return serveAsset("web/i18n.js", "application/javascript; charset=utf-8");
            }
            if ("/live".equals(uri)) {
                return openLiveSocket(session);
            }

            if ("/stream.mjpg".equals(uri)) {
                if (!controller.isLiveStreamReady() && !controller.isShooting()) {
                    return new Response(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Stream not ready");
                }
                return new MjpegResponse();
            }

            if ("/preview.jpg".equals(uri)) {
                byte[] jpg = controller.getPreviewJpeg();
                if (jpg == null) {
                    return new Response(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Preview unavailable");
                }
                Response r = new Response(Response.Status.OK, "image/jpeg", new ByteArrayInputStream(jpg));
                r.addHeader("Cache-Control", "no-store");
                return r;
            }

            if ("/api/status".equals(uri)) {
                return jsonResponse(controller.buildStatusJson(PORT).toString());
            }

            if ("/api/caps".equals(uri)) {
                return jsonResponse(controller.getCaps().toString());
            }

            if ("/api/shoot".equals(uri)) {
                boolean af = "1".equals(parms.get("af")) || "true".equals(parms.get("af"));
                return jsonResponse(controller.triggerShoot(af).toString());
            }

            if ("/api/af".equals(uri)) {
                boolean cancel = "1".equals(parms.get("cancel"));
                return jsonResponse(controller.triggerAutoFocus(cancel).toString());
            }

            if ("/api/touchaf".equals(uri)) {
                boolean restore = "1".equals(parms.get("restore"));
                float x = parseFloat(parms.get("x"), 0.5f);
                float y = parseFloat(parms.get("y"), 0.5f);
                return jsonResponse(controller.touchAf(x, y, restore).toString());
            }

            if ("/api/magnify".equals(uri)) {
                boolean on = "1".equals(parms.get("on"));
                int ratio = parseInt(parms.get("ratio"), 200);
                float x = parseFloat(parms.get("x"), 0.5f);
                float y = parseFloat(parms.get("y"), 0.5f);
                return jsonResponse(controller.setMagnify(on, ratio, x, y).toString());
            }

            if ("/api/histogram".equals(uri)) {
                return jsonResponse(controller.getHistogram().toString());
            }

            if ("/api/zoom".equals(uri)) {
                String dir = parms.get("dir");
                int ms = parms.containsKey("ms") ? parseInt(parms.get("ms"), 0) : 320;
                int rawSpeed = parseInt(parms.get("speed"), 0);
                int pct = parseInt(parms.get("pct"), 50);
                return jsonResponse(controller.controlZoom(dir != null ? dir : "stop", ms, rawSpeed, pct).toString());
            }

            if ("/api/aperture".equals(uri)) {
                int delta = parseInt(parms.get("delta"), 0);
                return jsonResponse(controller.stepAperture(delta).toString());
            }

            if ("/api/shutter".equals(uri)) {
                int delta = parseInt(parms.get("delta"), 0);
                return jsonResponse(controller.stepShutter(delta).toString());
            }

            if ("/api/setting".equals(uri)) {
                String key = parms.get("key");
                String val = parms.get("value");
                return jsonResponse(controller.applySetting(key, val).toString());
            }

            if ("/api/recipe".equals(uri)) {
                return jsonResponse(controller.applyRecipe(parms).toString());
            }

            if ("/api/timelapse/start".equals(uri)) {
                int interval = parseInt(parms.get("interval"), 5);
                int count = parseInt(parms.get("count"), 0);
                return jsonResponse(controller.startTimelapse(interval, count).toString());
            }

            if ("/api/timelapse/stop".equals(uri)) {
                return jsonResponse(controller.stopTimelapse().toString());
            }

            if ("/api/stack/start".equals(uri)) {
                return jsonResponse(controller.startFocusStack(parms.get("points")).toString());
            }

            if ("/api/stack/stop".equals(uri)) {
                return jsonResponse(controller.stopFocusStack().toString());
            }

            if ("/api/network".equals(uri)) {
                String mode = parms.get("mode");
                if (!"own".equals(mode) && !"home".equals(mode)) {
                    return jsonError(Response.Status.BAD_REQUEST, Lang.web("mode debe ser own o home", "mode must be own or home"));
                }
                int fallback = Math.max(30, Math.min(600, parseInt(parms.get("fallback"), 180)));
                networkSwitch.requestNetwork("own".equals(mode), fallback);
                return jsonResponse("{\"ok\":true}");
            }

            if ("/api/photos".equals(uri)) {
                int offset = Math.max(0, parseInt(parms.get("offset"), 0));
                int limit = Math.max(1, Math.min(60, parseInt(parms.get("limit"), 24)));
                boolean oldest = "oldest".equals(parms.get("order"));
                return jsonResponse(controller.listPhotosPage(offset, limit, oldest).toString());
            }

            if ("/api/photo/delete".equals(uri)) {
                String idsStr = parms.get("ids");
                if (idsStr == null || idsStr.length() == 0) {
                    idsStr = parms.get("id");
                }
                if (idsStr == null || idsStr.length() == 0) {
                    return new Response(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Missing id");
                }
                String[] parts = idsStr.split(",");
                long[] ids = new long[parts.length];
                int n = 0;
                for (int i = 0; i < parts.length; i++) {
                    long v = parseLong(parts[i].trim(), -1L);
                    if (v >= 0) ids[n++] = v;
                }
                long[] clean = new long[n];
                System.arraycopy(ids, 0, clean, 0, n);
                return jsonResponse(controller.deletePhotos(clean).toString());
            }

            if ("/api/photo/rotate".equals(uri)) {
                long id = parseLong(parms.get("id"), -1L);
                int deg = parseInt(parms.get("deg"), 90);
                if (id < 0) {
                    return new Response(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Missing id");
                }
                return jsonResponse(controller.rotatePhoto(id, deg).toString());
            }

            if ("/api/photo/thumb".equals(uri) || "/api/photo/preview".equals(uri) || "/api/photo/full".equals(uri)) {
                long id = parseLong(parms.get("id"), -1L);
                if (id < 0) {
                    return new Response(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Missing id");
                }
                String size = "/api/photo/full".equals(uri) ? "full" : ("/api/photo/preview".equals(uri) ? "preview" : "thumb");
                InputStream is = controller.openPhotoStream(id, size);
                if (is == null) {
                    return new Response(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Photo not found");
                }
                Response r = new Response(Response.Status.OK, "image/jpeg", is);
                try {
                    if (is.available() <= 0) {
                        r.setChunkedTransfer(true);
                    }
                } catch (Throwable ignored) {
                    r.setChunkedTransfer(true);
                }
                if ("full".equals(size) && "1".equals(parms.get("dl"))) {
                    String fname = parms.get("name");
                    if (fname == null || fname.length() == 0) fname = "DSC_" + id + ".jpg";
                    fname = fname.replaceAll("[^A-Za-z0-9._-]", "_");
                    r.addHeader("Content-Disposition", "attachment; filename=\"" + fname + "\"");
                }
                return r;
            }

            return new Response(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found");
        } catch (Throwable t) {
            return new Response(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Error: " + t.toString());
        }
    }

    private Response serveAsset(String path, String mime) {
        try {
            InputStream is = appContext.getAssets().open(path);
            Response r = new Response(Response.Status.OK, mime, is);
            r.addHeader("Cache-Control", "no-cache");
            return r;
        } catch (Exception e) {
            return new Response(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Missing asset: " + path);
        }
    }

    private static boolean isStateRoute(String uri) {
        return "/api/shoot".equals(uri) || "/api/af".equals(uri) || "/api/zoom".equals(uri)
                || "/api/touchaf".equals(uri) || "/api/magnify".equals(uri)
                || "/api/aperture".equals(uri) || "/api/shutter".equals(uri)
                || "/api/setting".equals(uri) || "/api/recipe".equals(uri) || "/api/network".equals(uri)
                || "/api/stack/start".equals(uri) || "/api/stack/stop".equals(uri)
                || "/api/timelapse/start".equals(uri) || "/api/timelapse/stop".equals(uri)
                || "/api/photo/delete".equals(uri) || "/api/photo/rotate".equals(uri);
    }

    private Response jsonError(Response.Status status, String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg);
        } catch (Exception ignored) {}
        Response r = new Response(status, "application/json; charset=utf-8", o.toString());
        r.addHeader("Cache-Control", "no-store");
        return r;
    }

    private Response jsonResponse(String json) {
        Response r = new Response(Response.Status.OK, "application/json; charset=utf-8", json);
        r.addHeader("Cache-Control", "no-store");
        return r;
    }

    private static int parseInt(String s, int def) {
        if (s == null || s.length() == 0) return def;
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    private static float parseFloat(String s, float def) {
        if (s == null || s.length() == 0) return def;
        try { return Float.parseFloat(s); } catch (Exception e) { return def; }
    }

    private static long parseLong(String s, long def) {
        if (s == null || s.length() == 0) return def;
        try { return Long.parseLong(s); } catch (Exception e) { return def; }
    }

    // The system clock rounds waits up: 25 gives about 30 frames per second
    private static final long FRAME_GAP_MS = 25L;
    private static final long BUSY_GAP_MS = 80L;

    private static class Viewer {
        long lastStamp;
        long lastServedAt;
    }

    // Waits for the next frame for that viewer; null if it does not arrive in time (shooting, app in the background)
    private CameraController.LiveFrame nextFrame(Viewer v, long timeoutMs) throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        synchronized (v) {
            while (true) {
                long now = SystemClock.elapsedRealtime();
                long rest = v.lastServedAt + (controlRequests.get() > 0 ? BUSY_GAP_MS : FRAME_GAP_MS) - now;
                if (rest <= 0) {
                    CameraController.LiveFrame f = controller.getFrameAfter(v.lastStamp);
                    if (f != null) {
                        v.lastStamp = f.stamp;
                        v.lastServedAt = now;
                        return f;
                    }
                    rest = controller.isLiveStreamReady() ? 5L : 60L;
                }
                if (now > deadline) return null;
                Thread.sleep(rest);
            }
        }
    }

    // NanoHTTPD splits each send into several writes: here everything goes out at once
    private static void writeFrame(OutputStream out, String head, byte[] jpeg, String tail) throws IOException {
        byte[] h = head.getBytes();
        byte[] t = tail.getBytes();
        byte[] buf = new byte[h.length + jpeg.length + t.length];
        System.arraycopy(h, 0, buf, 0, h.length);
        System.arraycopy(jpeg, 0, buf, h.length, jpeg.length);
        System.arraycopy(t, 0, buf, h.length + jpeg.length, t.length);
        out.write(buf);
    }

    private Response openLiveSocket(IHTTPSession session) throws Exception {
        Map<String, String> h = session.getHeaders();
        String key = h.get("sec-websocket-key");
        String origin = h.get("origin");
        // A WebSocket has no same-origin protection from the browser: without this, any page could watch the live view
        if (key == null || origin == null || !origin.equals("http://" + h.get("host"))) {
            return jsonError(Response.Status.FORBIDDEN, Lang.web("Conexion no permitida", "Connection not allowed"));
        }
        byte[] sha = MessageDigest.getInstance("SHA-1").digest((key.trim() + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes());
        return new LiveSocket(((HTTPSession) session).getInputStream(), Base64.encodeToString(sha, Base64.NO_WRAP));
    }

    // The web page's live view. Each frame is acknowledged when painted and there are never more than two pending:
    // if the network or the device is slow, fewer are sent instead of piling up and showing later and later
    private class LiveSocket extends Response {
        private static final int MAX_IN_FLIGHT = 2;
        private final InputStream in;
        private final String accept;
        private final Viewer viewer = new Viewer();
        private int inFlight;
        private boolean closed;

        LiveSocket(InputStream in, String accept) {
            super("");
            this.in = in;
            this.accept = accept;
        }

        @Override
        protected void send(OutputStream out) {
            try {
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes());
                Thread reader = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        readAcks();
                    }
                }, "live-acks");
                reader.setDaemon(true);
                reader.start();
                while (true) {
                    synchronized (this) {
                        while (!closed && inFlight >= MAX_IN_FLIGHT) wait();
                        if (closed) break;
                    }
                    CameraController.LiveFrame f = nextFrame(viewer, 1000L);
                    if (f == null) continue;
                    synchronized (this) {
                        inFlight++;
                    }
                    out.write(message(f));
                }
            } catch (Exception ignored) {
                // The viewer has gone
            } finally {
                try { out.close(); } catch (Exception ignored) {}
            }
        }

        // Binary message: 8 bytes with the timestamp, then the JPEG
        private byte[] message(CameraController.LiveFrame f) {
            int len = f.jpeg.length + 8;
            int head = len < 65536 ? 4 : 10;
            byte[] m = new byte[head + len];
            m[0] = (byte) 0x82;
            m[1] = (byte) (head == 4 ? 126 : 127);
            for (int i = head - 1, v = len; i > 1; i--, v >>>= 8) m[i] = (byte) v;
            for (int i = 0; i < 8; i++) m[head + i] = (byte) (f.stamp >>> (56 - 8 * i));
            System.arraycopy(f.jpeg, 0, m, head + 8, f.jpeg.length);
            return m;
        }

        // Any short message from the viewer acknowledges a frame. The socket times out after 5 s of silence:
        // the web page also sends an empty heartbeat every 2 s
        private void readAcks() {
            try {
                while (true) {
                    int op = in.read();
                    int size = in.read() & 0x7F;
                    if (op < 0 || (op & 0x0F) == 8 || size > 125) break;
                    for (int i = 0; i < size + 4; i++) if (in.read() < 0) return;
                    if (size > 0) {
                        synchronized (this) {
                            if (inFlight > 0) inFlight--;
                            notifyAll();
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                synchronized (this) {
                    closed = true;
                    notifyAll();
                }
            }
        }
    }

    // Continuous stream, for other programs that open /stream.mjpg
    private class MjpegResponse extends Response {
        MjpegResponse() {
            super("");
        }

        @Override
        protected void send(OutputStream out) {
            Viewer v = new Viewer();
            try {
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=a6000frame\r\n"
                        + "Cache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes());
                while (true) {
                    CameraController.LiveFrame f = nextFrame(v, 5000L);
                    if (f == null) {
                        if (controller.isShooting()) continue;
                        break;
                    }
                    writeFrame(out, "--a6000frame\r\nContent-Type: image/jpeg\r\nX-Frame: " + f.stamp
                            + "\r\nContent-Length: " + f.jpeg.length + "\r\n\r\n", f.jpeg, "\r\n");
                }
            } catch (Exception ignored) {
                // The client has gone
            } finally {
                try { out.close(); } catch (Exception ignored) {}
            }
        }
    }

    @Override
    public synchronized void registerConnection(Socket socket) {
        try { socket.setTcpNoDelay(true); } catch (Exception ignored) {}
        super.registerConnection(socket);
    }
}
