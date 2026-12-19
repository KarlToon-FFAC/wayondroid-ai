#pragma once

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <charconv>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <mutex>
#include <string>
#include <string_view>
#include <thread>
#include <vector>

namespace vine::pa {

// These files are relative to vine_pulse's rootless instance directory.
inline constexpr char kCaptureRouteFile[] = "host-capture.route";
inline constexpr char kCaptureActiveFile[] = "host-capture.active";
inline constexpr char kCaptureStatusFile[] = "host-capture.status";
inline constexpr int32_t kDefaultCaptureRoute = -1;
inline constexpr char kPlaybackRouteFile[] = "host-playback.route";
inline constexpr char kPlaybackStatusFile[] = "host-playback.status";

enum class AudioState { error, stalled, opening, zero, live };

inline int64_t audio_time_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

struct AudioStatus {
    AudioState state;
    int32_t device;
    int peak;
};

struct AudioHealth {
    static constexpr int64_t stall_ms = 1000;
    std::atomic<AudioState> state{AudioState::opening};
    std::atomic<int32_t> device{0};
    std::atomic<int64_t> last_frame_ms{0};
    std::atomic<int64_t> last_nonzero_ms{0};
    std::atomic<int> peak{0};

    void reset() {
        state.store(AudioState::opening, std::memory_order_relaxed);
        device.store(0, std::memory_order_relaxed);
        last_frame_ms.store(0, std::memory_order_relaxed);
        last_nonzero_ms.store(0, std::memory_order_relaxed);
        peak.store(0, std::memory_order_relaxed);
    }

    void frames(int amplitude, int64_t now) {
        if (amplitude > 0) last_nonzero_ms.store(now, std::memory_order_relaxed);
        int previous = peak.load(std::memory_order_relaxed);
        while (amplitude > previous && !peak.compare_exchange_weak(previous, amplitude, std::memory_order_relaxed)) {}
        last_frame_ms.store(now, std::memory_order_release);
    }

    AudioStatus snapshot(int64_t now) {
        auto current = state.load(std::memory_order_relaxed);
        const int32_t actual_device = device.load(std::memory_order_relaxed);
        const auto last_frame = last_frame_ms.load(std::memory_order_acquire);
        const int recent_peak = peak.exchange(0, std::memory_order_relaxed);
        if (current == AudioState::live) {
            if (last_frame == 0) current = AudioState::opening;
            else if (now - last_frame >= stall_ms) current = AudioState::stalled;
            else if (recent_peak == 0) current = AudioState::zero;
        }
        return {current, actual_device, current == AudioState::live ? recent_peak : 0};
    }
};

inline int32_t read_audio_route(const char* path, int32_t min_id, int32_t default_id) {
    const int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return default_id;
    struct stat st {};
    char buf[32];
    const ssize_t n = fstat(fd, &st) == 0 && S_ISREG(st.st_mode) ? read(fd, buf, sizeof(buf)) : -1;
    close(fd);
    if (n <= 0 || static_cast<size_t>(n) == sizeof(buf)) return default_id;

    const std::string_view data(buf, static_cast<size_t>(n));
    const auto last = data.find_last_not_of(" \t\r\n");
    if (last == std::string_view::npos) return default_id;
    const char* end = data.data() + last + 1;
    int32_t id = default_id;
    const auto parsed = std::from_chars(data.data(), end, id);
    return parsed.ec == std::errc{} && parsed.ptr == end && id >= min_id ? id : default_id;
}

inline int32_t read_capture_route() {
    return read_audio_route(kCaptureRouteFile, 0, kDefaultCaptureRoute);
}

inline int32_t read_playback_route() {
    return read_audio_route(kPlaybackRouteFile, 1, 0);
}

// A worker aggregates status across streams while AAudio start/stop can block.
// Capture also publishes an activity heartbeat for the host service.
class AudioActivity {
public:
    explicit AudioActivity(const char* status_path, const char* active_path = nullptr)
        : status_path_(status_path), active_path_(active_path), worker_([this] { run(); }) {}
    ~AudioActivity() {
        {
            std::lock_guard<std::mutex> lock(mu_);
            quit_ = true;
        }
        cv_.notify_one();
        worker_.join();
    }

    void add(AudioHealth& stream) {
        std::lock_guard<std::mutex> lock(mu_);
        streams_.push_back(&stream);
        if (streams_.size() == 1) {
            touch();
            publish_status();
            cv_.notify_one();
        }
    }

    void remove(AudioHealth& stream) {
        std::lock_guard<std::mutex> lock(mu_);
        streams_.erase(std::remove(streams_.begin(), streams_.end(), &stream), streams_.end());
        if (streams_.empty()) {
            if (active_path_) remove_regular(active_path_);
            remove_regular(status_path_);
            cv_.notify_one();
        }
    }

private:
    static void remove_regular(const char* path) {
        struct stat st {};
        if (lstat(path, &st) == 0 && S_ISREG(st.st_mode)) unlink(path);
    }

    void touch() const {
        if (!active_path_) return;
        const int fd = open(active_path_, O_WRONLY | O_CREAT | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK, 0600);
        if (fd < 0) return;
        struct stat st {};
        if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_nlink == 1) futimens(fd, nullptr);
        close(fd);
    }

    void publish_status() {
        const auto now = audio_time_ms();
        AudioStatus best{AudioState::error, 0, 0};
        for (auto* stream : streams_) {
            const auto status = stream->snapshot(now);
            if (status.state > best.state ||
                (status.state == best.state && (status.peak > best.peak || best.device == 0))) best = status;
        }
        constexpr const char* states[] = {"error", "stalled", "opening", "zero", "live"};
        auto tmp = std::string(".") + status_path_ + ".XXXXXX";
        const int fd = mkstemp(tmp.data());
        if (fd < 0) return;
        const int written = dprintf(fd, "%s %d %d", states[static_cast<size_t>(best.state)], best.device, best.peak);
        const int closed = close(fd);
        if (written < 0 || closed != 0 || rename(tmp.c_str(), status_path_) != 0) unlink(tmp.c_str());
    }

    void run() {
        using namespace std::chrono_literals;
        std::unique_lock<std::mutex> lock(mu_);
        while (!quit_) {
            cv_.wait(lock, [this] { return quit_ || !streams_.empty(); });
            if (quit_) break;
            if (!cv_.wait_for(lock, 700ms, [this] { return quit_ || streams_.empty(); })) {
                touch();
                publish_status();
            }
        }
    }

    const char* const status_path_;
    const char* const active_path_;
    std::mutex mu_;
    std::condition_variable cv_;
    std::vector<AudioHealth*> streams_;
    bool quit_ = false;
    std::thread worker_;
};

} // namespace vine::pa
