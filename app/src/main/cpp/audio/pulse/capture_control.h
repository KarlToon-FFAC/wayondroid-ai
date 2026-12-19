#pragma once

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <charconv>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <string_view>
#include <thread>

namespace vine::pa {

// These files are relative to vine_pulse's rootless instance directory.
inline constexpr char kCaptureRouteFile[] = "host-capture.route";
inline constexpr char kCaptureActiveFile[] = "host-capture.active";
inline constexpr int32_t kDefaultCaptureRoute = -1;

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

    void add() {
        std::lock_guard<std::mutex> lock(mu_);
        if (++inputs_ == 1) {
            touch();
            cv_.notify_one();
        }
    }

    void remove() {
        std::lock_guard<std::mutex> lock(mu_);
        if (--inputs_ == 0) {
            struct stat st {};
            if (lstat(kCaptureActiveFile, &st) == 0 && S_ISREG(st.st_mode)) unlink(kCaptureActiveFile);
            cv_.notify_one();
        }
    }

private:
    static void touch() {
        const int fd = open(kCaptureActiveFile, O_WRONLY | O_CREAT | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK, 0600);
        if (fd < 0) return;
        struct stat st {};
        if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_nlink == 1) futimens(fd, nullptr);
        close(fd);
    }

    void run() {
        using namespace std::chrono_literals;
        std::unique_lock<std::mutex> lock(mu_);
        while (!quit_) {
            cv_.wait(lock, [this] { return quit_ || inputs_ != 0; });
            if (quit_) break;
            if (!cv_.wait_for(lock, 700ms, [this] { return quit_ || inputs_ == 0; })) touch();
        }
    }

    std::mutex mu_;
    std::condition_variable cv_;
    unsigned inputs_ = 0;
    bool quit_ = false;
    std::thread worker_;
};

} // namespace vine::pa
