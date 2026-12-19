#include "../../audio/pulse/aaudio_backend.h"
#include "../../audio/pulse/audio_control.h"

#include <aaudio/AAudio.h>

#include <array>
#include <cassert>
#include <fstream>

using namespace std::chrono_literals;
using namespace vine::pa;

struct AAudioStreamBuilderStruct {
    int device = AAUDIO_UNSPECIFIED;
    int rate = 0;
    int frames = 0;
    int usage = 0;
    int content = 0;
    int performance = AAUDIO_PERFORMANCE_MODE_NONE;
    AAudioStream_dataCallback data = nullptr;
    AAudioStream_errorCallback error = nullptr;
    void* user = nullptr;
};

struct AAudioStreamStruct {
    AAudioStreamBuilder builder;
    int actual;
    std::atomic<bool> stop{false};
    std::thread thread;
};

namespace {

constexpr int media_port = 11;
constexpr int unknown_port = 42;
constexpr int retry_port = 43;
constexpr int stall_port = 44;
std::array<std::atomic<int>, 45> rendered{};
std::atomic<int> active{0}, wrong_route_callbacks{0}, guest_pull_calls{0};
std::atomic<bool> block_open{true};
std::atomic<bool> reject_preferred{true}, stall_once{true}, disconnect_next{false}, block_close{false};

template <typename Condition>
void wait_for(Condition passed, std::chrono::milliseconds timeout = 5s) {
    const auto deadline = std::chrono::steady_clock::now() + timeout;
    while (!passed() && std::chrono::steady_clock::now() < deadline)
        std::this_thread::sleep_for(10ms);
    assert(passed());
}

void publish_route(int device) {
    std::ofstream("route.tmp") << device << '\n';
    assert(rename("route.tmp", kPlaybackRouteFile) == 0);
}

bool live_status(int expected) {
    std::ifstream file(kPlaybackStatusFile);
    std::string state;
    int device;
    int peak;
    return (file >> state >> device >> peak) && state == "live" && device == expected && peak == 500;
}

} // namespace

aaudio_result_t AAudio_createStreamBuilder(AAudioStreamBuilder** builder) {
    *builder = new AAudioStreamBuilder;
    return AAUDIO_OK;
}

aaudio_result_t AAudioStreamBuilder_delete(AAudioStreamBuilder* builder) {
    delete builder;
    return AAUDIO_OK;
}

void AAudioStreamBuilder_setDirection(AAudioStreamBuilder*, aaudio_direction_t direction) {
    assert(direction == AAUDIO_DIRECTION_OUTPUT);
}

void AAudioStreamBuilder_setDeviceId(AAudioStreamBuilder* builder, int32_t device) { builder->device = device; }
void AAudioStreamBuilder_setSampleRate(AAudioStreamBuilder* builder, int32_t rate) { builder->rate = rate; }
void AAudioStreamBuilder_setFramesPerDataCallback(AAudioStreamBuilder* builder, int32_t frames) {
    builder->frames = frames;
}

void AAudioStreamBuilder_setChannelCount(AAudioStreamBuilder*, int32_t channels) { assert(channels == 2); }
void AAudioStreamBuilder_setFormat(AAudioStreamBuilder*, aaudio_format_t format) { assert(format == AAUDIO_FORMAT_PCM_I16); }
void AAudioStreamBuilder_setSharingMode(AAudioStreamBuilder*, aaudio_sharing_mode_t sharing) {
    assert(sharing == AAUDIO_SHARING_MODE_SHARED);
}

void AAudioStreamBuilder_setPerformanceMode(AAudioStreamBuilder* builder, aaudio_performance_mode_t mode) {
    builder->performance = mode;
}

void AAudioStreamBuilder_setUsage(AAudioStreamBuilder* builder, aaudio_usage_t usage) { builder->usage = usage; }
void AAudioStreamBuilder_setContentType(AAudioStreamBuilder* builder, aaudio_content_type_t content) {
    builder->content = content;
}

void AAudioStreamBuilder_setDataCallback(AAudioStreamBuilder* builder, AAudioStream_dataCallback callback,
                                        void* user) {
    builder->data = callback;
    builder->user = user;
}

void AAudioStreamBuilder_setErrorCallback(AAudioStreamBuilder* builder, AAudioStream_errorCallback callback,
                                         void*) {
    builder->error = callback;
}

aaudio_result_t AAudioStreamBuilder_openStream(AAudioStreamBuilder* builder, AAudioStream** stream) {
    wait_for([] { return !block_open; });
    const auto voice = builder->usage == AAUDIO_USAGE_VOICE_COMMUNICATION;
    assert(builder->rate == 48000);
    assert(builder->content == (voice ? AAUDIO_CONTENT_TYPE_SPEECH : 0));
    assert(builder->frames == (voice ? 480 : 0));
    assert(builder->performance == (voice ? AAUDIO_PERFORMANCE_MODE_NONE : AAUDIO_PERFORMANCE_MODE_LOW_LATENCY));
    if (builder->device == retry_port && reject_preferred.exchange(false)) return AAUDIO_ERROR_UNAVAILABLE;
    const int actual = builder->device == unknown_port ? 0 :
        builder->device == AAUDIO_UNSPECIFIED ? media_port : builder->device;
    *stream = new AAudioStream{*builder, actual, false, {}};
    ++active;
    return AAUDIO_OK;
}

aaudio_result_t AAudioStream_requestStart(AAudioStream* stream) {
    stream->thread = std::thread([stream] {
        if (stream->actual == stall_port && stall_once.exchange(false)) return;
        const bool wrong_route = stream->builder.usage == AAUDIO_USAGE_VOICE_COMMUNICATION &&
            stream->actual == media_port;
        std::array<int16_t, 960> samples;
        while (!stream->stop) {
            std::this_thread::sleep_for(10ms);
            if (disconnect_next.exchange(false)) {
                stream->builder.error(stream, stream->builder.user, AAUDIO_ERROR_DISCONNECTED);
                return;
            }
            samples.fill(-1);
            stream->builder.data(stream, stream->builder.user, samples.data(), 480);
            if (wrong_route) {
                assert(std::all_of(samples.begin(), samples.end(), [](int16_t n) { return n == 0; }));
                ++wrong_route_callbacks;
            } else if (samples[0] == 500) {
                ++rendered[stream->actual];
            }
        }
    });
    return AAUDIO_OK;
}

aaudio_result_t AAudioStream_requestStop(AAudioStream* stream) {
    stream->stop = true;
    return AAUDIO_OK;
}

aaudio_result_t AAudioStream_close(AAudioStream* stream) {
    if (stream->thread.joinable()) stream->thread.join();
    wait_for([] { return !block_close; });
    delete stream;
    --active;
    return AAUDIO_OK;
}

int32_t AAudioStream_getDeviceId(AAudioStream* stream) { return stream->actual; }
const char* AAudio_convertResultToText(aaudio_result_t) { return "injected AAudio failure"; }

int main() {
    char dir[] = "/tmp/vine_playback_test.XXXXXX";
    assert(mkdtemp(dir));
    const int original = open(".", O_RDONLY | O_DIRECTORY);
    assert(original >= 0 && chdir(dir) == 0);
    for (const auto* text : {"0", "-4", "42 extra", "2147483648"}) {
        std::ofstream(kPlaybackRouteFile) << text;
        assert(read_playback_route() == 0);
    }
    assert(unlink(kPlaybackRouteFile) == 0);
    AAudioBackend backend([](const auto&) {});
    const SampleSpec stereo{kS16le, 2, 48000};
    const auto pull = [](uint8_t* dst, size_t bytes) {
        auto* samples = reinterpret_cast<int16_t*>(dst);
        std::fill_n(samples, bytes / sizeof(*samples), 500);
        ++guest_pull_calls;
    };

    auto stream = backend.open_output(stereo, pull);
    wait_for([] { return guest_pull_calls > 0; });
    block_open = false;
    wait_for([] { return live_status(media_port); });
    const int media_before_bt = rendered[media_port];
    publish_route(unknown_port);
    wait_for([] { return rendered[0] > 0 && live_status(0); });

    // A failed preferred open falls back to communication routing. Audio is
    // muted while that stream reports the speaker, then a pinned retry works.
    publish_route(retry_port);
    wait_for([] { return wrong_route_callbacks > 0 && live_status(retry_port); });
    const int before_disconnect = wrong_route_callbacks;
    const int before_recovery = rendered[retry_port];
    disconnect_next = true;
    wait_for([&] {
        return wrong_route_callbacks > before_disconnect && rendered[retry_port] > before_recovery &&
            live_status(retry_port);
    });

    publish_route(stall_port);
    wait_for([] { return !stall_once; });
    const int during_stall = guest_pull_calls;
    wait_for([&] { return guest_pull_calls >= during_stall + 10; });
    assert(rendered[stall_port] == 0);
    wait_for([] { return live_status(stall_port); });

    auto second = backend.open_output(stereo, pull);
    wait_for([] { return active == 2; });
    assert(unlink(kPlaybackRouteFile) == 0);
    wait_for([&] { return live_status(media_port) && rendered[media_port] > media_before_bt; });
    second.reset();
    wait_for([] { return active == 1; });
    block_close = true;
    stream.reset();
    assert(access(kPlaybackStatusFile, F_OK) != 0 && active == 1);
    block_close = false;
    wait_for([] { return active == 0; });
    assert(fchdir(original) == 0);
    close(original);
    assert(rmdir(dir) == 0);
    puts("AAudio playback route tests passed");
}
