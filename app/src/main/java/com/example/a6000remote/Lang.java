package com.example.a6000remote;

import java.util.Locale;

/** Texts in Spanish and English, side by side where they are used. */
final class Lang {
    private static volatile boolean webSpanish = false;

    private Lang() {}

    /** Camera screen: follows the language set in the camera menu. */
    static String screen(String es, String en) {
        return "es".equals(Locale.getDefault().getLanguage()) ? es : en;
    }

    /** API answers: follow the language chosen in the web page that sent the last request. */
    static String web(String es, String en) {
        return webSpanish ? es : en;
    }

    static void useCookie(String cookie) {
        webSpanish = cookie != null && cookie.contains("lang=es");
    }
}
