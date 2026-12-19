package com.hexadecinull.vineos.domain;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.FileObserver;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * vine_pulse is a separate native process. Its input heartbeat is outside
 * the guest mounts. All route decisions and file operations run off the UI
 * thread, and no polling is needed while all guest microphones are idle.
 */
@SuppressWarnings("deprecation")
final class HeadsetCapture {
    private static final String MARKER = "host-capture.active";
    private static final String TAG = "HeadsetCapture";
    private final Context context;
    private final AudioManager audio;
    private final Handler handler;
    private final Map<File, FileObserver> watched = new HashMap<>();
    private final Runnable refresh = this::update;
    private int selected = -1;
    private boolean ownsMode, ownsSco;
    private long retryAt, requestedAt;

    HeadsetCapture(Context context) {
        this.context = context;
        audio = context.getSystemService(AudioManager.class);
        HandlerThread thread = new HandlerThread("GuestMicRoute");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    void track(File instance, boolean running) {
        handler.post(() -> {
            try {
                File dir = new File(instance.getCanonicalFile(), "rootless");
                if (!dir.getCanonicalFile().equals(dir.getAbsoluteFile())) return;
                FileObserver existing = watched.remove(dir);
                if (existing != null) existing.stopWatching();
                if (running) {
                    FileObserver observer = new FileObserver(dir.getPath(),
                            FileObserver.CREATE | FileObserver.ATTRIB | FileObserver.CLOSE_WRITE |
                            FileObserver.DELETE | FileObserver.MOVED_TO | FileObserver.MOVED_FROM) {
                        @Override public void onEvent(int event, String path) {
                            if (MARKER.equals(path)) handler.post(refresh);
                        }
                    };
                    watched.put(dir, observer);
                    observer.startWatching();
                } else {
                    publish(dir, -1);
                }
                update();
            } catch (IOException | RuntimeException failure) {
                Log.w(TAG, "Cannot observe guest microphone");
            }
        });
    }

    private void update() {
        handler.removeCallbacks(refresh);
        boolean active = false;
        try {
            long now = System.currentTimeMillis();
            for (File dir : watched.keySet()) {
                if (fresh(dir, now)) active = true;
            }
            int route = -1;
            if (active && audio != null &&
                    context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                int mode = audio.getMode();
                if (mode == AudioManager.MODE_NORMAL || mode == AudioManager.MODE_IN_COMMUNICATION) {
                    route = select(mode);
                } else release();
            } else release();
            for (File dir : watched.keySet()) publish(dir, fresh(dir, now) ? route : -1);
        } catch (RuntimeException failure) {
            Log.w(TAG, "Headset route unavailable, using system input");
            release();
            for (File dir : watched.keySet()) publish(dir, -1);
        } finally {
            // Covers delayed SCO/LE connection, hotplug, or an unclean pulse exit.
            if (active) handler.postDelayed(refresh, 1000);
        }
    }

    private static boolean fresh(File dir, long now) {
        File file = new File(dir, MARKER);
        return Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
                && Math.abs(now - file.lastModified()) < 3500;
    }

    private int select(int mode) {
        boolean modern = Build.VERSION.SDK_INT >= 31;
        Iterable<AudioDeviceInfo> devices = modern ? audio.getAvailableCommunicationDevices()
                : Arrays.asList(audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS));
        AudioDeviceInfo current = modern ? audio.getCommunicationDevice() : null;
        AudioDeviceInfo target = null;
        for (AudioDeviceInfo device : devices) {
            int type = device.getType();
            if (type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO &&
                    !(modern && type == AudioDeviceInfo.TYPE_BLE_HEADSET)) continue;
            if (target == null || device.getId() == selected) target = device;
            if (current != null && device.getId() == current.getId()) {
                target = device;
                break;
            }
        }
        if (target == null) {
            release();
            return -1;
        }
        if (target.getId() != selected) {
            release();
            if (SystemClock.elapsedRealtime() < retryAt) return -1;
            if (mode == AudioManager.MODE_NORMAL || audio.getMode() == AudioManager.MODE_NORMAL) {
                audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
                ownsMode = true;
            }
            if (modern) {
                if (!audio.setCommunicationDevice(target)) {
                    release();
                    retryAt = SystemClock.elapsedRealtime() + 5000;
                    return -1;
                }
            } else if (!audio.isBluetoothScoOn()) {
                audio.startBluetoothSco();
                ownsSco = true;
            }
            selected = target.getId();
            requestedAt = SystemClock.elapsedRealtime();
            Log.i(TAG, "Requested headset communication route");
        }
        if (modern) {
            AudioDeviceInfo routed = audio.getCommunicationDevice();
            if (routed == null || routed.getId() != selected) return pending();
        } else if (!audio.isBluetoothScoOn()) return pending();

        // Sink and source port IDs are different. Zero leaves selection of
        // the paired source to Android when there is no unambiguous match.
        AudioDeviceInfo candidate = null;
        int count = 0;
        for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            if (device.getType() != target.getType()) continue;
            if (Build.VERSION.SDK_INT >= 28 && device.getAddress() != null && !device.getAddress().isEmpty()
                    && device.getAddress().equals(target.getAddress())) return device.getId();
            candidate = device;
            count++;
        }
        return count == 1 ? candidate.getId() : 0;
    }

    private int pending() {
        if (SystemClock.elapsedRealtime() - requestedAt > 12000) {
            release();
            retryAt = SystemClock.elapsedRealtime() + 30000;
            Log.w(TAG, "Headset connection timed out, using system input");
        }
        return -1;
    }

    private void release() {
        if (Build.VERSION.SDK_INT >= 31 && selected >= 0) {
            try { audio.clearCommunicationDevice(); } catch (RuntimeException ignored) { }
        }
        if (ownsSco) {
            try { audio.stopBluetoothSco(); } catch (RuntimeException ignored) { }
        }
        if (ownsMode) {
            try { audio.setMode(AudioManager.MODE_NORMAL); } catch (RuntimeException ignored) { }
        }
        ownsMode = ownsSco = false;
        selected = -1;
    }

    private static void publish(File dir, int source) {
        File route = new File(dir, "host-capture.route");
        File tmp = null;
        try {
            if (source < 0) {
                Files.deleteIfExists(route.toPath());
                return;
            }
            byte[] bytes = Integer.toString(source).getBytes(StandardCharsets.US_ASCII);
            if (Files.isRegularFile(route.toPath(), LinkOption.NOFOLLOW_LINKS)
                    && route.length() == bytes.length && Arrays.equals(bytes, Files.readAllBytes(route.toPath()))) return;
            tmp = File.createTempFile(".mic-route-", ".tmp", dir);
            Files.write(tmp.toPath(), bytes);
            Files.move(tmp.toPath(), route.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            Log.i(TAG, source > 0 ? "Requested headset input port" : "Using Android paired headset input");
        } catch (IOException | SecurityException failure) {
            Log.w(TAG, "Unable to update input route");
        } finally {
            if (tmp != null) tmp.delete();
        }
    }
}
