package com.example.a6000remote;

import android.content.Context;
import android.util.Log;
import fi.iki.elonen.NanoHTTPD;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Arrays;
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
        /** fallbackSec > 0: vuelve a la red anterior si nadie se conecta en ese tiempo. */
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

    // Peticiones de control en curso: el visor afloja mientras tanto, porque ambos compiten por la camara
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

        try {
            if (isStateRoute(uri)) {
                // Proteccion contra peticiones cruzadas desde otras webs (no es autenticacion):
                // exige POST y una cabecera propia, que un formulario o <img> ajeno no puede enviar.
                if (session.getMethod() != Method.POST) {
                    Response r = jsonError(Response.Status.METHOD_NOT_ALLOWED, "Metodo no permitido: usa POST");
                    r.addHeader("Allow", "POST");
                    return r;
                }
                if (!"1".equals(session.getHeaders().get("x-a6000-remote"))) {
                    return jsonError(Response.Status.FORBIDDEN, "Falta la cabecera X-A6000-Remote");
                }
                // Los parametros viajan en la query string y la web no envia cuerpo: no se llama a parseBody
                // (en esta camara falla siempre porque no hay directorio temporal).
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
                    return jsonError(Response.Status.BAD_REQUEST, "mode debe ser own o home");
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

    // El envio normal de NanoHTTPD trocea cada fotograma en unas nueve escrituras, y con Nagle cada una espera
    // al acuse del cliente: aqui sale de una vez
    private class MjpegResponse extends Response {
        // El reloj del sistema redondea las esperas hacia arriba: 25 da unos 30 fotogramas por segundo
        private static final long FRAME_GAP_MS = 25L;
        private static final long BUSY_GAP_MS = 80L;

        MjpegResponse() {
            super("");
        }

        @Override
        protected void send(OutputStream out) {
            try {
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=a6000frame\r\n"
                        + "Cache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes());
                byte[] buf = new byte[0];
                byte[] last = null;
                int misses = 0;
                long sentAt = 0;
                while (true) {
                    long start = System.currentTimeMillis();
                    byte[] jpg = controller.isLiveStreamReady() ? controller.getPreviewJpeg() : null;
                    if (jpg == null) {
                        if (!controller.isShooting() && ++misses > 80) break;
                        Thread.sleep(60L);
                        continue;
                    }
                    misses = 0;
                    // Repetido: se espera al siguiente, pero cada 2 s se reenvia para notar si el cliente se ha ido
                    if (start - sentAt < 2000L && (jpg == last || Arrays.equals(jpg, last))) {
                        Thread.sleep(5L);
                        continue;
                    }
                    last = jpg;
                    sentAt = start;
                    byte[] head = ("--a6000frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                            + jpg.length + "\r\n\r\n").getBytes();
                    int len = head.length + jpg.length + 2;
                    if (buf.length < len) buf = new byte[len + 8192];
                    System.arraycopy(head, 0, buf, 0, head.length);
                    System.arraycopy(jpg, 0, buf, head.length, jpg.length);
                    buf[len - 2] = '\r';
                    buf[len - 1] = '\n';
                    out.write(buf, 0, len);
                    long rest = (controlRequests.get() > 0 ? BUSY_GAP_MS : FRAME_GAP_MS) - (System.currentTimeMillis() - start);
                    if (rest > 0) Thread.sleep(rest);
                }
            } catch (Exception ignored) {
                // El cliente se ha ido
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
