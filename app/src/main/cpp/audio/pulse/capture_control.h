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
#include <string_view>
#include <thread>
#include <vector>

namespace vine::pa {

// These files are relative to vine_pulse's rootless instance directory.
inline constexpr char kCaptureRouteFile[] = "host-capture.route";
inline constexpr char kCaptureActiveFile[] = "host-capture.active";
inline constexpr char kCaptureStatusFile[] = "host-capture.status";
inline constexpr int32_t kDefaultCaptureRoute = -1;

enum class CaptureState { error, stalled, opening, zero, live };

inline int64_t capture_time_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

struct CaptureStatus {
    CaptureState state;
    int32_t device;
    int peak;
};

struct CaptureHealth {
    static constexpr int64_t stall_ms = 1000;
    std::atomic<CaptureState> state{CaptureState::opening};
    std::atomic<int32_t> device{0};
    std::atomic<int64_t> last_frame_ms{0};
    std::atomic<int64_t> last_nonzero_ms{0};
    std::atomic<int> peak{0};

    void reset() {
        state.store(CaptureState::opening, std::memory_order_relaxed);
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

    CaptureStatus snapshot(int64_t now) {
        auto current = state.load(std::memory_order_relaxed);
        const int32_t actual_device = device.load(std::memory_order_relaxed);
        const auto last_frame = last_frame_ms.load(std::memory_order_acquire);
        const int recent_peak = peak.exchange(0, std::memory_order_relaxed);
        if (current == CaptureState::live) {
            if (last_frame == 0) current = CaptureState::opening;
            else if (now - last_frame >= stall_ms) current = CaptureState::stalled;
            else if (recent_peak == 0) current = CaptureState::zero;
        }
        return {current, actual_device, current == CaptureState::live ? recent_peak : 0};
    }
};

inline int32_t read_capture_route() {
    const int fd = open(kCaptureRouteFile, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return kDefaultCaptureRoute;
    struct stat st {};
    char buf[32];
    const ssize_t n = fstat(fd, &st) == 0 && S_ISREG(st.st_mode) ? read(fd, buf, sizeof(buf)) : -1;
    close(fd);
    if (n <= 0 || static_cast<size_t>(n) == sizeof(buf)) return kDefaultCaptureRoute;

    const std::string_view data(buf, static_cast<size_t>(n));
    const auto last = data.find_last_not_of(" \t\r\n");
    if (last == std::string_view::npos) return kDefaultCaptureRoute;
    const char* end = data.data() + last + 1;
    int32_t id = kDefaultCaptureRoute;
    const auto parsed = std::from_chars(data.data(), end, id);
    return parsed.ec == std::errc{} && parsed.ptr == end && id >= 0 ? id : kDefaultCaptureRoute;
}

// Share one marker among all input devices. A separate worker keeps it fresh
// during AAudio's blocking start/stop calls without involving audio callbacks.
class CaptureActivity {
public:
    CaptureActivity() : worker_([this] { run(); }) {}
    ~CaptureActivity() {
        {
            std::lock_guard<std::mutex> lock(mu_);
            quit_ = true;
        }
        cv_.notify_one();
        worker_.join();
    }

    void add(CaptureHealth& input) {
        std::lock_guard<std::mutex> lock(mu_);
        inputs_.push_back(&input);
        if (inputs_.size() == 1) {
            touch();
            publish_status();
            cv_.notify_one();
        }
    }

    void remove(CaptureHealth& input) {
        std::lock_guard<std::mutex> lock(mu_);
        inputs_.erase(std::remove(inputs_.begin(), inputs_.end(), &input), inputs_.end());
        if (inputs_.empty()) {
            remove_regular(kCaptureActiveFile);
            remove_regular(kCaptureStatusFile);
            cv_.notify_one();
        }
    }

private:
    static void remove_regular(const char* path) {
        struct stat st {};
        if (lstat(path, &st) == 0 && S_ISREG(st.st_mode)) unlink(path);
    }

    static void touch() {
        const int fd = open(kCaptureActiveFile, O_WRONLY | O_CREAT | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK, 0600);
        if (fd < 0) return;
        struct stat st {};
        if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_nlink == 1) futimens(fd, nullptr);
        close(fd);
    }

    void publish_status() {
        const auto now = capture_time_ms();
        CaptureStatus best{CaptureState::error, 0, 0};
        for (auto* input : inputs_) {
            const auto status = input->snapshot(now);
            if (status.state > best.state ||
                (status.state == best.state && (status.peak > best.peak || best.device == 0))) best = status;
        }
        constexpr const char* states[] = {"error", "stalled", "opening", "zero", "live"};
        char tmp[] = ".host-capture.status.XXXXXX";
        const int fd = mkstemp(tmp);
        if (fd < 0) return;
        const int written = dprintf(fd, "%s %d %d", states[static_cast<size_t>(best.state)], best.device, best.peak);
        const int closed = close(fd);
        if (written < 0 || closed != 0 || rename(tmp, kCaptureStatusFile) != 0) unlink(tmp);
    }

    void run() {
        using namespace std::chrono_literals;
        std::unique_lock<std::mutex> lock(mu_);
        while (!quit_) {
            cv_.wait(lock, [this] { return quit_ || !inputs_.empty(); });
            if (quit_) break;
            if (!cv_.wait_for(lock, 700ms, [this] { return quit_ || inputs_.empty(); })) {
                touch();
                publish_status();
            }
        }
    }

    std::mutex mu_;
    std::condition_variable cv_;
    std::vector<CaptureHealth*> inputs_;
    bool quit_ = false;
    std::thread worker_;
};

} // namespace vine::pa
