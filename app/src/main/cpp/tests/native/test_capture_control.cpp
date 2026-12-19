#include "../../audio/pulse/audio_control.h"
#include "../../audio/pulse/record_format.h"

#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <limits>

using namespace std::chrono_literals;
using namespace vine::pa;

namespace {

void publish_route(const char* value) {
    FILE* file = fopen("route.tmp", "w");
    assert(file);
    assert(fputs(value, file) >= 0);
    assert(fclose(file) == 0);
    assert(rename("route.tmp", kCaptureRouteFile) == 0);
}

time_t mtime(const char* path) {
    struct stat st {};
    assert(stat(path, &st) == 0);
    return st.st_mtime;
}

void check_status(const char* expected, int device, int peak) {
    FILE* file = fopen(kCaptureStatusFile, "r");
    assert(file);
    char state[16];
    int actual_device = 0, actual_peak = 0;
    assert(fscanf(file, "%15s %d %d", state, &actual_device, &actual_peak) == 3);
    assert(fclose(file) == 0);
    assert(std::string_view(state) == expected && actual_device == device && actual_peak == peak);
}

} // namespace

int main() {
    const int original_dir = open(".", O_DIRECTORY | O_RDONLY);
    assert(original_dir >= 0);
    char dir[] = "/tmp/vine_capture_test.XXXXXX";
    assert(mkdtemp(dir));
    assert(chdir(dir) == 0);

    assert(read_capture_route() == kDefaultCaptureRoute);
    publish_route("0\n");
    assert(read_capture_route() == 0);
    publish_route("42");
    assert(read_capture_route() == 42);
    publish_route("2147483648");
    assert(read_capture_route() == kDefaultCaptureRoute);
    publish_route("42 trailing\n");
    assert(read_capture_route() == kDefaultCaptureRoute);
    publish_route("17");
    assert(rename(kCaptureRouteFile, "target") == 0);
    assert(symlink("target", kCaptureRouteFile) == 0);
    assert(read_capture_route() == kDefaultCaptureRoute);
    assert(unlink(kCaptureRouteFile) == 0);
    assert(mkfifo(kCaptureRouteFile, 0600) == 0);
    assert(read_capture_route() == kDefaultCaptureRoute);
    assert(unlink(kCaptureRouteFile) == 0);

    {
        AudioActivity activity(kCaptureStatusFile, kCaptureActiveFile);
        AudioHealth first, second;
        assert(access(kCaptureActiveFile, F_OK) != 0);
        activity.add(first);
        assert(access(kCaptureActiveFile, F_OK) == 0);
        check_status("opening", 0, 0);
        activity.add(second);
        activity.remove(first);
        second.device = 42;
        second.state = AudioState::live;
        second.frames(437, audio_time_ms());

        const timespec old[] = {{1, 0}, {1, 0}};
        assert(utimensat(AT_FDCWD, kCaptureActiveFile, old, 0) == 0);
        assert(utimensat(AT_FDCWD, kCaptureStatusFile, old, 0) == 0);
        const auto deadline = std::chrono::steady_clock::now() + 1s;
        while (mtime(kCaptureStatusFile) == 1 && std::chrono::steady_clock::now() < deadline)
            std::this_thread::sleep_for(10ms);
        assert(mtime(kCaptureStatusFile) > 1);
        assert(mtime(kCaptureActiveFile) > 1);
        check_status("live", 42, 437);
        activity.remove(second);
        assert(access(kCaptureActiveFile, F_OK) != 0);
        assert(access(kCaptureStatusFile, F_OK) != 0);

        assert(utimensat(AT_FDCWD, "target", old, 0) == 0);
        assert(symlink("target", kCaptureActiveFile) == 0);
        assert(symlink("target", kCaptureStatusFile) == 0);
        activity.add(first);
        check_status("opening", 0, 0);
        activity.remove(first);
        assert(mtime("target") == 1);
        assert(unlink(kCaptureActiveFile) == 0);
    }

    AudioHealth health;
    health.state = AudioState::live;
    assert(health.snapshot(1000).state == AudioState::opening);
    health.frames(250, 1000);
    health.frames(50, 1100);
    assert(health.snapshot(1100).peak == 250);
    health.frames(0, 1200);
    assert(health.snapshot(1200).state == AudioState::zero);
    assert(health.snapshot(2200).state == AudioState::stalled);
    health.state = AudioState::error;
    assert(health.snapshot(2300).state == AudioState::error);

    const int16_t samples[] = {100, -150, INT16_MIN};
    assert(pcm16_peak(samples, 3) == 32767);
    const float floats[] = {std::numeric_limits<float>::quiet_NaN(), -0.5f, 0.125f};
    assert(float_peak(floats, 3) == 16383);
    assert(unlink("target") == 0);
    assert(fchdir(original_dir) == 0);
    close(original_dir);
    assert(rmdir(dir) == 0);
    puts("Capture control tests passed");
}
