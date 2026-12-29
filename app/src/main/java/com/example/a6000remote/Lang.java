package com.example.a6000remote;

import java.util.Locale;

/** Texts in Spanish and English, side by side where they are used. */
final class Lang {
    // Each request keeps its own language: two open pages may use different ones
    private static final ThreadLocal<Boolean> requestSpanish = new ThreadLocal<Boolean>();
    private static volatile boolean lastSpanish = false;

    private Lang() {}

    /** Camera screen: follows the language set in the camera menu. */
    static String screen(String es, String en) {
        return "es".equals(Locale.getDefault().getLanguage()) ? es : en;
    }

    /** API answers: follow the language of the request handled by this thread, or of the last one on other threads. */
    static String web(String es, String en) {
        Boolean spanish = requestSpanish.get();
        return (spanish != null ? spanish : lastSpanish) ? es : en;
    }

    static void useCookie(String cookie) {
        lastSpanish = cookie != null && cookie.contains("lang=es");
        requestSpanish.set(lastSpanish);
    }
}
