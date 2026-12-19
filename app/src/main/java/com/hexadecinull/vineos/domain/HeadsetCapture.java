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
 * thread. Output diagnostics never start or switch the microphone.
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
    private int generation;
    private final CaptureHealth.Recovery recovery = new CaptureHealth.Recovery();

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
                            if (MARKER.equals(path) || "host-capture.status".equals(path)) {
                                handler.removeCallbacks(refresh);
                                handler.postDelayed(refresh, 25);
                            } else if ("host-playback.status".equals(path)) {
                                handler.post(() -> {
                                    if (watched.get(dir) == this) readPlayback(dir);
                                });
                            }
                        }
                    };
                    watched.put(dir, observer);
                    observer.startWatching();
                    readPlayback(dir);
                } else {
                    publish(dir, -1);
                    GuestMicMonitor.clear(instance.getName());
                    GuestMicMonitor.clearPlayback(instance.getName());
                }
                update();
            } catch (IOException | RuntimeException failure) {
                Log.w(TAG, "Cannot observe guest microphone");
            }
        });
    }

    private void readPlayback(File dir) {
        String id = dir.getParentFile().getName();
        CaptureHealth status = CaptureHealth.playback(dir, System.currentTimeMillis());
        if (status == CaptureHealth.UNKNOWN) {
            GuestMicMonitor.clearPlayback(id);
            return;
        }
        String label = "输出设备待确认";
        if (status.device > 0 && audio != null) {
            try {
                for (AudioDeviceInfo sink : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    if (sink.getId() != status.device) continue;
                    switch (sink.getType()) {
                        case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: label = "蓝牙耳机 · 通话"; break;
                        case AudioDeviceInfo.TYPE_BLE_HEADSET: label = "蓝牙耳机 · LE"; break;
                        case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: label = "蓝牙 · 媒体"; break;
                        case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: label = "手机扬声器"; break;
                        case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: label = "手机听筒"; break;
                        case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                        case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: label = "有线耳机"; break;
                        default: label = "其他音频输出";
                    }
                    break;
                }
            } catch (RuntimeException ignored) {
                // Missing diagnostic data must never tear down an active call.
            }
        }
        String message;
        switch (status.state) {
            case "live": message = "有播放信号"; break;
            case "zero": message = "当前没有播放信号"; break;
            case "stalled": message = "播放流没有响应，正在恢复"; break;
            case "error": message = "无法打开播放设备，正在重试"; break;
            default: message = "正在连接播放设备";
        }
        GuestMicMonitor.updatePlayback(id, label, message, status.peak);
    }

    private void update() {
        handler.removeCallbacks(refresh);
        boolean active = false;
        try {
            long now = System.currentTimeMillis();
            for (File dir : watched.keySet()) {
                if (fresh(dir, now)) active = true;
            }
            boolean granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            boolean prefer = GuestMicMonitor.preferHeadset(context);
            long elapsed = SystemClock.elapsedRealtime();
            int request = GuestMicMonitor.generation();
            if (!active || generation != request) {
                generation = request;
                release();
                retryAt = active ? elapsed + 800 : 0;
                recovery.reset();
            }
            int route = -1;
            if (active && prefer && audio != null && granted) {
                int mode = audio.getMode();
                if (mode == AudioManager.MODE_NORMAL || mode == AudioManager.MODE_IN_COMMUNICATION) {
                    route = select();
                } else release();
            } else release();
            boolean reconnect = false;
            for (File dir : watched.keySet()) {
                String instance = dir.getParentFile().getName();
                if (!fresh(dir, now)) {
                    GuestMicMonitor.clear(instance);
                    continue;
                }
                CaptureHealth status = CaptureHealth.read(dir, now);
                int source = sourceType(status.device);
                boolean muted = audio != null && audio.isMicrophoneMute();
                boolean wrongSource = source == AudioDeviceInfo.TYPE_BUILTIN_MIC;
                if (route >= 0 && !muted && recovery.reconnect(elapsed, status, wrongSource)) reconnect = true;
                GuestMicMonitor.update(instance, inputLabel(source),
                        captureHint(status, granted, muted, prefer, route, wrongSource), muted || !granted ? 0 : status.peak);
            }
            if (reconnect) {
                // A successful output selection does not guarantee a healthy input.
                // Release our request long enough for the native poll to see it.
                release();
                retryAt = elapsed + 1000;
                route = -1;
                Log.i(TAG, "Retrying headset after an input routing failure");
            }
            for (File dir : watched.keySet()) publish(dir, fresh(dir, now) ? route : -1);
        } catch (RuntimeException failure) {
            Log.w(TAG, "Headset route unavailable, using system input");
            release();
            for (File dir : watched.keySet()) {
                publish(dir, -1);
                GuestMicMonitor.clear(dir.getParentFile().getName());
            }
        } finally {
            // Covers delayed SCO/LE connection, hotplug, or an unclean pulse exit.
            if (active) handler.postDelayed(refresh, 1000);
        }
    }

    private int sourceType(int device) {
        if (device > 0 && audio != null) {
            for (AudioDeviceInfo input : audio.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                if (input.getId() == device) return input.getType();
            }
        }
        return AudioDeviceInfo.TYPE_UNKNOWN;
    }

    private static String inputLabel(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "蓝牙耳机麦克风";
            case AudioDeviceInfo.TYPE_BLE_HEADSET: return "蓝牙耳机麦克风 · LE";
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: return "手机麦克风";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "有线耳机麦克风";
            case AudioDeviceInfo.TYPE_UNKNOWN: return "输入设备待确认";
            default: return "其他音频输入";
        }
    }

    private String captureHint(CaptureHealth status, boolean granted, boolean muted, boolean prefer, int route,
                               boolean phoneMic) {
        if (!granted) return "请在手机设置中允许 Wayondroid 使用麦克风";
        if (muted) return "手机麦克风已静音";
        if (selected >= 0 && route < 0) return "正在连接耳机通话音频";
        if (prefer && selected < 0 && retryAt > SystemClock.elapsedRealtime()) return "正在等待重新连接耳机";
        if (prefer && phoneMic && route >= 0) return "耳机已连接，但录音仍来自手机";
        if (prefer && phoneMic && selected < 0 && "live".equals(status.state))
            return "手机正在收音，未找到可用的蓝牙通话设备";
        switch (status.state) {
            case "live": return "收到音频信号";
            case "zero": return "收到的音频全为零，请说话或检查耳机静音";
            case "error": return "录音设备打开失败，正在重试";
            case "stalled": return "未收到录音数据，正在恢复";
            case "opening": return "正在打开录音设备";
            default: return "正在等待录音数据";
        }
    }

    private static boolean fresh(File dir, long now) {
        File file = new File(dir, MARKER);
        return Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
                && Math.abs(now - file.lastModified()) < 3500;
    }

    private int select() {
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
            recovery.reset();
            return -1;
        }
        if (target.getId() != selected) {
            release();
            if (SystemClock.elapsedRealtime() < retryAt) return -1;
            // Communication requests are owned by the client that requested
            // the mode. A global MODE_IN_COMMUNICATION value isn't ownership.
            audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
            ownsMode = true;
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
        // Never count the time spent successfully connected towards a
        // subsequent hotplug timeout.
        requestedAt = SystemClock.elapsedRealtime();

        // Sink and source port IDs are different. Zero leaves selection of
        // the paired source to Android when there is no unambiguous match.
        AudioDeviceInfo candidate = null;
        int count = 0;
        for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            if (device.getType() != target.getType()) continue;
            if (Build.VERSION.SDK_INT >= 28 && device.getAddress() != null && !device.getAddress().isEmpty()
                    && target.getAddress() != null && !target.getAddress().isEmpty()) {
                if (device.getAddress().equals(target.getAddress())) return device.getId();
                continue;
            }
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

    private void publish(File dir, int source) {
        // select() returns -1 until Android confirms the communication sink.
        // Zero is a valid *input* choice when Android pairs it automatically.
        // Always use the sink's own port ID for playback in both cases.
        writeRoute(dir, "host-playback.route", source >= 0 && selected > 0 ? selected : -1);
        writeRoute(dir, "host-capture.route", source);
    }

    private static void writeRoute(File dir, String name, int port) {
        File route = new File(dir, name);
        File tmp = null;
        try {
            if (port < 0) {
                Files.deleteIfExists(route.toPath());
                return;
            }
            byte[] bytes = Integer.toString(port).getBytes(StandardCharsets.US_ASCII);
            if (Files.isRegularFile(route.toPath(), LinkOption.NOFOLLOW_LINKS)
                    && route.length() == bytes.length && Arrays.equals(bytes, Files.readAllBytes(route.toPath()))) return;
            tmp = File.createTempFile(".mic-route-", ".tmp", dir);
            Files.write(tmp.toPath(), bytes);
            Files.move(tmp.toPath(), route.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            Log.i(TAG, "Updated " + name);
        } catch (IOException | SecurityException failure) {
            Log.w(TAG, "Unable to update " + name);
        } finally {
            if (tmp != null) tmp.delete();
        }
    }
}
