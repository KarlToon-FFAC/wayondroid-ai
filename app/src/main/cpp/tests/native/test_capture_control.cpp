#include "../../audio/pulse/capture_control.h"

#include <cassert>
#include <cstdio>
#include <cstdlib>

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
        CaptureActivity activity;
        assert(access(kCaptureActiveFile, F_OK) != 0);
        activity.add();
        assert(access(kCaptureActiveFile, F_OK) == 0);
        activity.add();
        activity.remove();

        const timespec old[] = {{1, 0}, {1, 0}};
        assert(utimensat(AT_FDCWD, kCaptureActiveFile, old, 0) == 0);
        const auto deadline = std::chrono::steady_clock::now() + 1s;
        while (mtime(kCaptureActiveFile) == 1 && std::chrono::steady_clock::now() < deadline)
            std::this_thread::sleep_for(10ms);
        assert(mtime(kCaptureActiveFile) > 1);
        activity.remove();
        assert(access(kCaptureActiveFile, F_OK) != 0);

        assert(utimensat(AT_FDCWD, "target", old, 0) == 0);
        assert(symlink("target", kCaptureActiveFile) == 0);
        activity.add();
        activity.remove();
        assert(mtime("target") == 1);
        assert(unlink(kCaptureActiveFile) == 0);
    }
    assert(unlink("target") == 0);
    assert(fchdir(original_dir) == 0);
    close(original_dir);
    assert(rmdir(dir) == 0);
    puts("Capture control tests passed");
}
