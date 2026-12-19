#include "aaudio_backend.h"
#include "capture_control.h"
#include "record_format.h"

#include <aaudio/AAudio.h>
#include <dlfcn.h>

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <mutex>
#include <thread>

namespace vine::pa {

namespace {

using namespace std::chrono_literals;
using Clock = std::chrono::steady_clock;
using SetPreset = void (*)(AAudioStreamBuilder*, int32_t);

CaptureActivity& capture_activity() {
    static CaptureActivity activity;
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
        close_stream();
        silence_.reset();
        if (capture_active_) capture_activity().remove();
    }

    bool start() {
        if (input_) {
            capture_activity().add();
            capture_active_ = true;
            route_ = read_capture_route();
            if (!open_capture()) return false;
            supervisor_ = std::thread([this] { supervise_capture(); });
        } else {
            if (!open_stream(AAUDIO_UNSPECIFIED, nullptr)) return false;
            supervisor_ = std::thread([this] { supervise_playback(); });
        }
        return true;
    }

private:
    static aaudio_data_callback_result_t on_data(AAudioStream*, void* user, void* audio, int32_t frames) {
        auto* d = static_cast<AAudioDevice*>(user);
        if (frames <= 0) return AAUDIO_CALLBACK_RESULT_CONTINUE;
        if (d->input_ && d->ss_.format == kS32le) {
            push_mono_s32(static_cast<const int16_t*>(audio), static_cast<size_t>(frames),
                          d->ss_.channels, d->push_);
            return AAUDIO_CALLBACK_RESULT_CONTINUE;
        }
        const size_t bytes = (size_t)frames * frame_size(d->ss_);
        if (d->input_) d->push_(static_cast<const uint8_t*>(audio), bytes);
        else d->pull_(static_cast<uint8_t*>(audio), bytes);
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

    bool open_stream(int32_t device_id, SetPreset set_preset) {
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
        // Small bursts: the guest's HAL keeps only ~21 ms queued, and a
        // pull bigger than that underruns it every time
        if (!input_) AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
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
            log_(std::string("AAudio ") + (input_ ? "input" : "output") + ": " + AAudio_convertResultToText(r));
            return false;
        }
        if (device_id > 0) {
            const int32_t actual_device = AAudioStream_getDeviceId(s);
            // Some Android builds report the route asynchronously as the stream starts.
            if (actual_device > 0 && actual_device != device_id) {
                AAudioStream_requestStop(s);
                close_stream(s);
                return false;
            }
            log_("Host headset capture started with requested device " + std::to_string(device_id));
        } else if (set_preset) {
            log_("Host voice communication capture started");
        }
        stream_ = s;
        return true;
    }

    bool open_capture() {
        // Request the device's VoIP processing outside the guest's effects
        // chain. This entry point first appeared in API 28.
        static const auto set_preset = reinterpret_cast<SetPreset>(
            dlsym(RTLD_DEFAULT, "AAudioStreamBuilder_setInputPreset"));
        if (route_ > 0) {
            if (open_stream(route_, set_preset)) return true;
            log_("Host headset capture unavailable, retrying automatic device selection");
        }
        if (set_preset && (route_ != kDefaultCaptureRoute || ss_.format == kS32le)) {
            if (open_stream(AAUDIO_UNSPECIFIED, set_preset)) return true;
            log_("Host voice capture unavailable, retrying default preset");
        }
        return open_stream(AAUDIO_UNSPECIFIED, nullptr);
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
        std::unique_lock<std::mutex> lock(mu_);
        for (;;) {
            cv_.wait(lock, [this] { return quit_ || disconnected_; });
            if (quit_) return;
            disconnected_ = nullptr;
            lock.unlock();
            close_stream();
            if (!open_stream(AAUDIO_UNSPECIFIED, nullptr)) log_("cannot reopen the host audio stream");
            lock.lock();
        }
    }

    void supervise_capture() {
        constexpr auto poll_interval = 350ms;
        constexpr auto first_retry_delay = 250ms;
        auto retry_delay = first_retry_delay;
        auto opened_at = Clock::now();
        auto next_poll = opened_at + poll_interval;
        auto next_open = Clock::time_point::max();
        std::unique_lock<std::mutex> lock(mu_);
        for (;;) {
            cv_.wait_until(lock, std::min(next_poll, next_open), [this] { return quit_ || disconnected_; });
            if (quit_) return;
            const bool disconnected = stream_ && disconnected_ == stream_;
            disconnected_ = nullptr;
            lock.unlock();

            const auto now = Clock::now();
            if (now >= next_poll) {
                next_poll = now + poll_interval;
                const int32_t route = read_capture_route();
                if (route != route_) {
                    route_ = route;
                    retry_delay = first_retry_delay;
                    next_open = now;
                }
            }
            if (next_open <= now) {
                close_stream();
                silence_.reset();
                if (open_capture()) {
                    opened_at = Clock::now();
                    next_open = Clock::time_point::max();
                } else {
                    silence_ = ClockBackend{}.open_input(ss_, push_);
                    next_open = Clock::now() + retry_delay;
                    retry_delay = std::min(retry_delay * 2, 4000ms);
                }
            } else if (disconnected) {
                close_stream();
                silence_ = ClockBackend{}.open_input(ss_, push_);
                if (now - opened_at >= 5s) retry_delay = first_retry_delay;
                next_open = Clock::now() + retry_delay;
                retry_delay = std::min(retry_delay * 2, 4000ms);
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
    bool capture_active_ = false;
    int32_t route_ = kDefaultCaptureRoute;
    std::mutex mu_;
    std::condition_variable cv_;
    bool quit_ = false;
    AAudioStream* disconnected_ = nullptr;
    std::thread supervisor_;
};

} // namespace

std::unique_ptr<Device> AAudioBackend::open_output(const SampleSpec& ss, Pull pull) {
    if (aaudio_format(ss.format) != AAUDIO_FORMAT_INVALID) {
        auto d = std::make_unique<AAudioDevice>(false, ss, pull, nullptr, log_);
        if (d->start()) return d;
    } else {
        log_("no AAudio format for " + std::to_string(ss.format) + "; output dropped");
    }
    return clock_.open_output(ss, std::move(pull));
}

std::unique_ptr<Device> AAudioBackend::open_input(const SampleSpec& ss, Push push) {
    if (aaudio_format(ss.format) != AAUDIO_FORMAT_INVALID || (ss.format == kS32le && ss.channels <= 2)) {
        auto d = std::make_unique<AAudioDevice>(true, ss, nullptr, push, log_);
        if (d->start()) {
            log_(ss.format == kS32le ? "AAudio capture active: PCM16 mono to S32LE" : "AAudio capture active");
            return d;
        }
    }
    log_("capturing silence");
    return clock_.open_input(ss, std::move(push));
}

} // namespace vine::pa
