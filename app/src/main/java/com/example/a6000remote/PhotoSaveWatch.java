package com.example.a6000remote;

import java.io.File;
import java.util.HashSet;
import java.util.Set;

// The firmware reports a shot as good once captured, but writing comes later and can get stuck:
// new files in the photo folder are counted to know whether each shot reached the card.
// For a burst or bracket (one notice, several photos) only the first one is checked.
class PhotoSaveWatch {
    interface Listener {
        // Called once per batch, when nothing is left to write or it is given up as lost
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

    // Before shooting: notes what is already on the card, unless an earlier batch is still pending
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

    // Only the folder in use (the highest number): with thousands of photos, listing them all would be slow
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
