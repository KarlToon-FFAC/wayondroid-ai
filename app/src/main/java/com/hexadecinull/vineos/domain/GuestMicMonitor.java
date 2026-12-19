package com.hexadecinull.vineos.domain;

import android.content.Context;
import android.os.SystemClock;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Host display only; never opens the microphone itself. */
public final class GuestMicMonitor {
    private static final String PREFS = "guest_mic_route";
    private static final ConcurrentHashMap<String, Reading> current = new ConcurrentHashMap<>();
    private static final AtomicInteger serial = new AtomicInteger();

    private GuestMicMonitor() { }

    public static boolean preferHeadset(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("prefer_headset", true);
    }

    public static void preferHeadset(Context context, boolean prefer) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("prefer_headset", prefer).apply();
        retry();
    }

    public static void retry() { serial.incrementAndGet(); }
    static int generation() { return serial.get(); }

    public static final class Reading {
        public final String input;
        public final String state;
        public final int peak;
        private final long updatedAt = SystemClock.elapsedRealtime();
        Reading(String input, String state, int peak) {
            this.input = input;
            this.state = state;
            this.peak = peak;
        }
    }

    static void update(String id, String input, String state, int peak) {
        current.put(id, new Reading(input, state, peak));
    }
    static void clear(String id) { current.remove(id); }

    public static Reading reading(String id) {
        Reading reading = current.get(id);
        return reading != null && SystemClock.elapsedRealtime() - reading.updatedAt < 3500 ? reading : null;
    }
}
