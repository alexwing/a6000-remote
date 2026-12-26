package com.github.ma1co.openmemories.tweak;

import java.io.File;

public class Shell {
    private static volatile boolean loaded = false;
    private static volatile Throwable loadError = null;

    static {
        try {
            System.loadLibrary("tweak");
            loaded = true;
        } catch (Throwable t) {
            loadError = t;
            String[] fallbacks = new String[] {
                    "/data/lib/com.example.a6000remote/lib/libtweak.so",
                    "/data/lib/com.github.ma1co.openmemories.tweak/lib/libtweak.so"
            };
            for (int i = 0; i < fallbacks.length; i++) {
                try {
                    if (new File(fallbacks[i]).exists()) {
                        System.load(fallbacks[i]);
                        loaded = true;
                        loadError = null;
                        break;
                    }
                } catch (Throwable t2) {
                    loadError = t2;
                }
            }
        }
    }

    public static void exec(String command) throws NativeException {
        if (!loaded) {
            throw new NativeException("libtweak no cargada: " + (loadError != null ? loadError.toString() : "unknown"));
        }
        nativeExec(command);
    }

    // nativeExec corre como root en el sistema base de la camara, fuera del chroot /android: alli no existe
    // /data/lib/... Igual que OpenMemories-Tweak, se recupera el entorno de este proceso (incluido el descriptor
    // de las propiedades de Android) y se ejecuta el comando dentro del chroot
    public static void execAndroid(String command) throws NativeException {
        int pid = android.os.Process.myPid();
        exec("ps e --no-heading " + pid
                + " | (read _ _ _ _ _ e;export $e;echo $ANDROID_PROPERTY_WORKSPACE | (IFS=, read f _;eval \"exec $f< /proc/"
                + pid + "/fd/$f\";/bin/busybox chroot /android " + command + "))");
    }

    private static native void nativeExec(String command) throws NativeException;
}
