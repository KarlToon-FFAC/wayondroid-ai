#include "aaudio_backend.h"
#include "audio_control.h"
#include "record_format.h"

#include <aaudio/AAudio.h>
#include <dlfcn.h>

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstring>
#include <mutex>
#include <thread>

namespace vine::pa {

namespace {

using namespace std::chrono_literals;
using Clock = std::chrono::steady_clock;
using SetAttribute = void (*)(AAudioStreamBuilder*, int32_t);
constexpr auto kFirstRetry = 250ms;
constexpr auto kMaxRetry = 8000ms;

enum class CaptureMode { preferred, automatic, default_input };

AudioActivity& capture_activity() {
    static AudioActivity activity(kCaptureStatusFile, kCaptureActiveFile);
    return activity;
}

AudioActivity& playback_activity() {
    static AudioActivity activity(kPlaybackStatusFile);
    return activity;
}

aaudio_format_t aaudio_format(uint8_t format) {
    switch (format) {
    case kS16le: return AAUDIO_FORMAT_PCM_I16;
    case kFloat32le: return AAUDIO_FORMAT_PCM_FLOAT;
    default: return AAUDIO_FORMAT_INVALID;
    }
}

class AAudioDevice : public Device {
public:
    AAudioDevice(bool input, const SampleSpec& ss, Backend::Pull pull, Backend::Push push,
                 std::function<void(const std::string&)> log)
        : input_(input), ss_(ss), pull_(std::move(pull)), push_(std::move(push)), log_(std::move(log)) {}

    ~AAudioDevice() override {
        {
            std::lock_guard<std::mutex> lock(mu_);
            quit_ = true;
        }
        cv_.notify_all();
        if (supervisor_.joinable()) supervisor_.join();
        health_.state.store(AudioState::opening, std::memory_order_relaxed);
        close_stream();
        silence_.reset();
        if (input_) capture_activity().remove(health_);
    }

    void start_capture() {
        capture_activity().add(health_);
        // Keep the guest's blocking reads paced even if AAudio's open or
        // close hangs, or the device starts without delivering callbacks.
        silence_ = ClockBackend{}.open_input(ss_, [this](const uint8_t* data, size_t bytes) {
            const auto last = health_.last_frame_ms.load(std::memory_order_acquire);
            if (health_.state.load(std::memory_order_relaxed) != AudioState::live ||
                last == 0 || audio_time_ms() - last > 120) push_(data, bytes);
        });
        supervisor_ = std::thread([this] { supervise_capture(); });
    }

    void start_playback(const std::shared_ptr<AAudioDevice>& self) {
        playback_activity().add(health_);
        playback_open_ms_.store(audio_time_ms(), std::memory_order_relaxed);
        silence_ = ClockBackend{}.open_output(ss_, [this](uint8_t* data, size_t bytes) {
            const auto last = health_.last_frame_ms.load(std::memory_order_acquire);
            // Keep guest writes and drains paced while the host stream is
            // unavailable. Give a new stream time to start before draining.
            if (audio_time_ms() - std::max(last, playback_open_ms_.load(std::memory_order_relaxed)) > 120)
                pull_playback(data, bytes);
        });
        std::thread([self] {
            self->supervise_playback();
            self->close_stream();
            self->silence_.reset();
        }).detach();
    }

    void stop_playback() {
        // Disarm the guest callback before its Pulse stream is destroyed. The
        // supervisor owns AAudio teardown, which can block inside the driver.
        {
            std::lock_guard<std::mutex> lock(playback_mu_);
            pull_ = nullptr;
            log_ = nullptr;
        }
        {
            std::lock_guard<std::mutex> lock(mu_);
            quit_ = true;
        }
        cv_.notify_one();
        playback_activity().remove(health_);
    }

private:
    void pull_playback(uint8_t* data, size_t bytes) {
        std::lock_guard<std::mutex> lock(playback_mu_);
        if (pull_) pull_(data, bytes);
        else memset(data, 0, bytes);
    }

    static aaudio_data_callback_result_t on_data(AAudioStream* stream, void* user, void* audio, int32_t frames) {
        auto* d = static_cast<AAudioDevice*>(user);
        if (frames <= 0) return AAUDIO_CALLBACK_RESULT_CONTINUE;
        const auto count = static_cast<size_t>(frames);
        if (d->input_) {
            if (d->health_.state.load(std::memory_order_relaxed) != AudioState::live)
                return AAUDIO_CALLBACK_RESULT_CONTINUE;
            const auto format = d->ss_.format;
            const size_t samples = count * (format == kS32le ? 1 : d->ss_.channels);
            const int peak = format == kFloat32le
                ? float_peak(static_cast<const float*>(audio), samples)
                : pcm16_peak(static_cast<const int16_t*>(audio), samples);
            d->health_.frames(peak, audio_time_ms());
            if (format == kS32le) {
                push_mono_s32(static_cast<const int16_t*>(audio), count, d->ss_.channels, d->push_);
            } else {
                d->push_(static_cast<const uint8_t*>(audio), count * frame_size(d->ss_));
            }
        } else {
            const size_t bytes = count * frame_size(d->ss_);
            if (d->health_.state.load(std::memory_order_acquire) != AudioState::live ||
                (d->playback_route_.load(std::memory_order_relaxed) > 0 &&
                 !d->playback_device_matches(AAudioStream_getDeviceId(stream)))) {
                memset(audio, 0, bytes);
                return AAUDIO_CALLBACK_RESULT_CONTINUE;
            }
            d->pull_playback(static_cast<uint8_t*>(audio), bytes);
            const size_t samples = count * d->ss_.channels;
            const int peak = d->ss_.format == kFloat32le
                ? float_peak(static_cast<const float*>(audio), samples)
                : pcm16_peak(static_cast<const int16_t*>(audio), samples);
            d->health_.frames(peak, audio_time_ms());
        }
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    static void on_error(AAudioStream* stream, void* user, aaudio_result_t error) {
        auto* d = static_cast<AAudioDevice*>(user);
        if (error != AAUDIO_ERROR_DISCONNECTED) return;
        {
            std::lock_guard<std::mutex> lock(d->mu_);
            d->disconnected_ = stream;
        }
        d->cv_.notify_one();
    }

    bool open_stream(int32_t device_id, SetAttribute set_preset, bool voice_output = false) {
        AAudioStreamBuilder* b = nullptr;
        if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return false;
        AAudioStreamBuilder_setDirection(b, input_ ? AAUDIO_DIRECTION_INPUT : AAUDIO_DIRECTION_OUTPUT);
        if (device_id > 0) AAudioStreamBuilder_setDeviceId(b, device_id);
        AAudioStreamBuilder_setSampleRate(b, (int32_t)ss_.rate);
        const bool convert = input_ && ss_.format == kS32le;
        if (set_preset) set_preset(b, AAUDIO_INPUT_PRESET_VOICE_COMMUNICATION);
        AAudioStreamBuilder_setChannelCount(b, convert ? 1 : ss_.channels);
        AAudioStreamBuilder_setFormat(b, convert ? AAUDIO_FORMAT_PCM_I16 : aaudio_format(ss_.format));
        AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
        if (voice_output) {
            if (const auto set_usage = voice_usage()) set_usage(b, AAUDIO_USAGE_VOICE_COMMUNICATION);
            static const auto set_content = reinterpret_cast<SetAttribute>(
                dlsym(RTLD_DEFAULT, "AAudioStreamBuilder_setContentType"));
            if (set_content) set_content(b, AAUDIO_CONTENT_TYPE_SPEECH);
            // SCO and LE may need the shared mixer. Keep pulls below the
            // guest HAL's ~21 ms queue without requiring a low-latency path.
            AAudioStreamBuilder_setFramesPerDataCallback(b, std::max(ss_.rate / 100, 1u));
        } else if (!input_) {
            AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        }
        AAudioStreamBuilder_setDataCallback(b, on_data, this);
        AAudioStreamBuilder_setErrorCallback(b, on_error, this);
        AAudioStream* s = nullptr;
        aaudio_result_t r = AAudioStreamBuilder_openStream(b, &s);
        AAudioStreamBuilder_delete(b);
        if (r == AAUDIO_OK) {
            r = AAudioStream_requestStart(s);
            if (r != AAUDIO_OK) close_stream(s);
        }
        if (r != AAUDIO_OK) {
            const auto message = std::string("AAudio ") + (input_ ? "input" : "output") + ": " +
                AAudio_convertResultToText(r);
            if (input_) {
                log_(message);
            } else {
                std::lock_guard<std::mutex> lock(playback_mu_);
                if (log_) log_(message);
            }
            return false;
        }
        if (input_) {
            const auto actual_device = AAudioStream_getDeviceId(s);
            // Some Android builds report the route asynchronously as the stream starts.
            if (device_id > 0 && actual_device > 0 && actual_device != device_id) {
                AAudioStream_requestStop(s);
                close_stream(s);
                return false;
            }
            health_.device.store(std::max(actual_device, 0), std::memory_order_relaxed);
            health_.state.store(AudioState::live, std::memory_order_relaxed);
        }
        stream_ = s;
        return true;
    }

    static SetAttribute voice_preset() {
        // Request the device's VoIP processing outside the guest's effects
        // chain. This entry point first appeared in API 28.
        static const auto set_preset = reinterpret_cast<SetAttribute>(
            dlsym(RTLD_DEFAULT, "AAudioStreamBuilder_setInputPreset"));
        return set_preset;
    }

    static SetAttribute voice_usage() {
        // Usage and content type first appeared in API 28.
        static const auto set_usage = reinterpret_cast<SetAttribute>(
            dlsym(RTLD_DEFAULT, "AAudioStreamBuilder_setUsage"));
        return set_usage;
    }

    bool playback_device_matches(int32_t actual_device) const {
        const auto route = playback_route_.load(std::memory_order_relaxed);
        // Some Android builds don't report an ID. An explicit request backed
        // by the host's Bluetooth route can play, while automatic routing must
        // confirm its sink. Mute either stream when it reports a different ID.
        return route == 0 || actual_device == route ||
            (actual_device == AAUDIO_UNSPECIFIED && playback_pinned_.load(std::memory_order_relaxed));
    }

    CaptureMode first_mode(int32_t route) const {
        if (route > 0) return CaptureMode::preferred;
        if (voice_preset() && (route == 0 || ss_.format == kS32le)) return CaptureMode::automatic;
        return CaptureMode::default_input;
    }

    CaptureMode next_mode(int32_t route, CaptureMode previous) const {
        if (previous == CaptureMode::preferred && voice_preset()) return CaptureMode::automatic;
        if (previous != CaptureMode::default_input) return CaptureMode::default_input;
        return first_mode(route);
    }

    void close_stream(AAudioStream* stream) {
        AAudioStream_close(stream);
        std::lock_guard<std::mutex> lock(mu_);
        if (disconnected_ == stream) disconnected_ = nullptr;
    }

    void close_stream() {
        if (!stream_) return;
        AAudioStream_requestStop(stream_);
        close_stream(stream_);
        stream_ = nullptr;
    }

    void supervise_playback() {
        constexpr auto poll_interval = 250ms;
        auto route = read_playback_route();
        bool pinned = true;
        auto retry_delay = kFirstRetry;
        auto next_open = Clock::now();
        auto next_poll = next_open;
        int64_t opened_ms = 0;
        const auto retry = [&] {
            if (route > 0 && voice_usage()) pinned = !pinned;
            next_open = Clock::now() + retry_delay;
            retry_delay = std::min(retry_delay * 2, kMaxRetry);
        };
        std::unique_lock<std::mutex> lock(mu_);
        for (;;) {
            cv_.wait_until(lock, std::min(next_poll, next_open), [this] { return quit_ || disconnected_; });
            if (quit_) return;
            const bool disconnected = stream_ && disconnected_ == stream_;
            disconnected_ = nullptr;
            lock.unlock();

            const auto now = Clock::now();
            const auto now_ms = audio_time_ms();
            const auto latest = read_playback_route();
            next_poll = now + poll_interval;
            if (latest != route) {
                route = latest;
                pinned = true;
                retry_delay = kFirstRetry;
                next_open = now;
            } else if (stream_) {
                const auto actual = AAudioStream_getDeviceId(stream_);
                health_.device.store(std::max(actual, 0), std::memory_order_relaxed);
                const auto last = health_.last_frame_ms.load(std::memory_order_acquire);
                if (disconnected || now_ms - std::max(last, opened_ms) >= AudioHealth::stall_ms) {
                    health_.state.store(AudioState::stalled, std::memory_order_release);
                    close_stream();
                    if (last && last - opened_ms >= 5000) retry_delay = kFirstRetry;
                    retry();
                } else {
                    const auto state = playback_device_matches(actual) ? AudioState::live : AudioState::opening;
                    health_.state.store(state, std::memory_order_release);
                }
            }

            if (next_open <= now) {
                health_.state.store(AudioState::opening, std::memory_order_release);
                close_stream();
                health_.reset();
                playback_route_.store(route, std::memory_order_relaxed);
                playback_pinned_.store(pinned, std::memory_order_relaxed);
                playback_open_ms_.store(audio_time_ms(), std::memory_order_relaxed);
                if (open_stream(pinned ? route : AAUDIO_UNSPECIFIED, nullptr, route > 0)) {
                    opened_ms = audio_time_ms();
                    next_open = Clock::time_point::max();
                    // Re-read the route before letting the new stream render.
                    next_poll = Clock::now();
                } else {
                    health_.state.store(AudioState::error, std::memory_order_release);
                    retry();
                }
            }
            lock.lock();
        }
    }

    void supervise_capture() {
        constexpr auto poll_interval = 350ms;
        auto route = read_capture_route();
        auto mode = first_mode(route);
        auto retry_delay = kFirstRetry;
        auto next_open = Clock::now();
        auto next_poll = next_open + poll_interval;
        int64_t opened_ms = 0;
        bool zero_retried = false;
        std::unique_lock<std::mutex> lock(mu_);
        for (;;) {
            cv_.wait_until(lock, std::min(next_poll, next_open), [this] { return quit_ || disconnected_; });
            if (quit_) return;
            const bool disconnected = stream_ && disconnected_ == stream_;
            disconnected_ = nullptr;
            lock.unlock();

            const auto now = Clock::now();
            const auto now_ms = audio_time_ms();
            bool route_changed = false;
            if (now >= next_poll) {
                next_poll = now + poll_interval;
                const auto latest_route = read_capture_route();
                route_changed = latest_route != route;
                route = latest_route;
            }

            const auto last_frame = health_.last_frame_ms.load(std::memory_order_acquire);
            const bool stalled = stream_ && now_ms - std::max(opened_ms, last_frame) >= AudioHealth::stall_ms;
            if (route_changed) {
                mode = first_mode(route);
                zero_retried = false;
                retry_delay = kFirstRetry;
                next_open = now;
            } else if (disconnected || stalled) {
                health_.state.store(AudioState::stalled, std::memory_order_relaxed);
                close_stream();
                if (last_frame && last_frame - opened_ms >= 5000) retry_delay = kFirstRetry;
                mode = next_mode(route, mode);
                next_open = Clock::now() + retry_delay;
                retry_delay = std::min(retry_delay * 2, kMaxRetry);
            } else if (stream_) {
                health_.device.store(std::max(AAudioStream_getDeviceId(stream_), 0), std::memory_order_relaxed);
                const auto nonzero = health_.last_nonzero_ms.load(std::memory_order_relaxed);
                // One unpinned attempt per Bluetooth route can recover a stream
                // returning digital zeros. Do not cycle routes during quiet speech gaps.
                if (route >= 0 && voice_preset() && mode != CaptureMode::default_input && !zero_retried &&
                    last_frame && now_ms - std::max(opened_ms, nonzero) >= 4000) {
                    zero_retried = true;
                    mode = CaptureMode::automatic;
                    next_open = now;
                }
            }

            if (next_open <= now) {
                health_.state.store(AudioState::opening, std::memory_order_relaxed);
                close_stream();
                health_.reset();
                const int32_t id = mode == CaptureMode::preferred ? route : AAUDIO_UNSPECIFIED;
                const auto preset = mode == CaptureMode::default_input ? nullptr : voice_preset();
                if (open_stream(id, preset)) {
                    opened_ms = audio_time_ms();
                    next_open = Clock::time_point::max();
                } else {
                    health_.state.store(AudioState::error, std::memory_order_relaxed);
                    mode = next_mode(route, mode);
                    next_open = Clock::now() + retry_delay;
                    retry_delay = std::min(retry_delay * 2, kMaxRetry);
                }
            }
            lock.lock();
        }
    }

    const bool input_;
    const SampleSpec ss_;
    Backend::Pull pull_;
    Backend::Push push_;
    std::function<void(const std::string&)> log_;
    AAudioStream* stream_ = nullptr;
    std::unique_ptr<Device> silence_;
    AudioHealth health_;
    std::mutex playback_mu_;
    std::atomic<int64_t> playback_open_ms_{0};
    std::atomic<int32_t> playback_route_{0};
    std::atomic<bool> playback_pinned_{true};
    std::mutex mu_;
    std::condition_variable cv_;
    bool quit_ = false;
    AAudioStream* disconnected_ = nullptr;
    std::thread supervisor_;
};

class AAudioPlayback final : public Device {
public:
    AAudioPlayback(const SampleSpec& ss, Backend::Pull pull, const std::function<void(const std::string&)>& log)
        : stream_(std::make_shared<AAudioDevice>(false, ss, std::move(pull), nullptr, log)) {
        stream_->start_playback(stream_);
    }

    ~AAudioPlayback() override { stream_->stop_playback(); }

private:
    std::shared_ptr<AAudioDevice> stream_;
};

} // namespace

std::unique_ptr<Device> AAudioBackend::open_output(const SampleSpec& ss, Pull pull) {
    if (aaudio_format(ss.format) != AAUDIO_FORMAT_INVALID) {
        return std::make_unique<AAudioPlayback>(ss, std::move(pull), log_);
    } else {
        log_("no AAudio format for " + std::to_string(ss.format) + "; output dropped");
    }
    return clock_.open_output(ss, std::move(pull));
}

std::unique_ptr<Device> AAudioBackend::open_input(const SampleSpec& ss, Push push) {
    if (aaudio_format(ss.format) != AAUDIO_FORMAT_INVALID || (ss.format == kS32le && ss.channels <= 2)) {
        auto d = std::make_unique<AAudioDevice>(true, ss, nullptr, push, log_);
        d->start_capture();
        return d;
    }
    log_("capturing silence");
    return clock_.open_input(ss, std::move(push));
}

} // namespace vine::pa
