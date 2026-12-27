package com.example.a6000remote;

import java.io.File;
import java.util.HashSet;
import java.util.Set;

// El firmware da un disparo por bueno al capturarlo, pero la escritura va despues y puede atascarse:
// se cuentan los archivos nuevos de la carpeta de fotos para saber si cada disparo ha llegado a la tarjeta.
// De una rafaga o un horquillado (un solo aviso, varias fotos) solo se comprueba la primera.
class PhotoSaveWatch {
    interface Listener {
        // Se llama una vez por tanda, cuando ya no queda nada por escribir o se da por perdido
        void onSaveResult(int saved, int lost);
    }

    private final File dcim;
    private final long stallMs;
    private final long pollMs;
    private final Listener listener;

    private Thread worker;
    private boolean exposing;
    private int shots;
    private int filesPerShot = 1;
    private long lastProgressMs;
    private int written;
    private int totalSaved;
    private int totalLost;

    PhotoSaveWatch(File dcim, long stallMs, long pollMs, Listener listener) {
        this.dcim = dcim;
        this.stallMs = stallMs;
        this.pollMs = pollMs;
        this.listener = listener;
    }

    // Antes de disparar: apunta lo que ya hay en la tarjeta, salvo que siga pendiente una tanda anterior
    synchronized void beforeShot() {
        exposing = true;
        start();
    }

    synchronized void shotTaken(int files) {
        exposing = false;
        shots++;
        filesPerShot = Math.max(1, files);
        lastProgressMs = System.currentTimeMillis();
        start();
    }

    synchronized void shotFailed() {
        exposing = false;
    }

    synchronized int pending() {
        return Math.max(0, shots - written / filesPerShot);
    }

    synchronized int saved() {
        return totalSaved + shots - pending();
    }

    synchronized int lost() {
        return totalLost;
    }

    private void start() {
        if (worker != null) return;
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                watch();
            }
        }, "photo-save");
        worker.setDaemon(true);
        worker.start();
    }

    private void watch() {
        Set<String> before = listPhotos();
        Set<String> fresh = new HashSet<String>();
        int saved;
        int lost;
        while (true) {
            Set<String> now = listPhotos();
            now.removeAll(before);
            synchronized (this) {
                if (fresh.addAll(now)) lastProgressMs = System.currentTimeMillis();
                written = fresh.size();
                lost = pending();
                boolean stalled = System.currentTimeMillis() - lastProgressMs > stallMs;
                if (!exposing && (lost == 0 || stalled)) {
                    saved = shots - lost;
                    totalSaved += saved;
                    totalLost += lost;
                    shots = 0;
                    written = 0;
                    worker = null;
                    break;
                }
            }
            try { Thread.sleep(pollMs); } catch (InterruptedException ignored) {}
        }
        if (saved + lost > 0) listener.onSaveResult(saved, lost);
    }

    // Solo la carpeta en uso (la de numero mas alto): con miles de fotos, listarlas todas seria lento
    private Set<String> listPhotos() {
        Set<String> out = new HashSet<String>();
        String[] folders = dcim.list();
        if (folders == null) return out;
        String last = null;
        for (String f : folders) {
            if (f.matches("[1-9]\\d\\d.{5}") && (last == null || f.compareTo(last) > 0)) last = f;
        }
        if (last == null) return out;
        File dir = new File(dcim, last);
        String[] names = dir.list();
        if (names == null) return out;
        for (String n : names) {
            if (n.endsWith(".JPG") || n.endsWith(".ARW")) out.add(last + "/" + n);
        }
        return out;
    }
}
