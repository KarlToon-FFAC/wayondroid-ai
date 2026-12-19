#pragma once
#include <cstdint>
#include <cstddef>
#include <algorithm>
#include <cmath>

namespace vine::pa {

inline int pcm16_peak(const int16_t* samples, size_t count) {
    int peak = 0;
    for (size_t i = 0; i < count; ++i) peak = std::max(peak, std::abs(static_cast<int>(samples[i])));
    return std::min(peak, 32767);
}

inline int float_peak(const float* samples, size_t count) {
    float peak = 0;
    for (size_t i = 0; i < count; ++i) peak = std::max(peak, std::abs(samples[i]));
    if (peak == 0) return 0;
    // Reserve zero for digital silence, including when measuring float input.
    return std::max(1, static_cast<int>(std::min(peak, 1.0f) * 32767));
}

// Android devices commonly accept mono PCM16 at 16 kHz, while the
// Waydroid input HAL asks Pulse for stereo signed 32-bit little endian.
template<typename Push>
inline void push_mono_s32(const int16_t* samples, size_t frames, size_t channels, Push&& push) {
    if (!samples || channels == 0 || channels > 2) return;
    int32_t out[512];
    while (frames) {
        const size_t n = std::min(frames, size_t(512) / channels);
        for (size_t i = 0; i < n; ++i) {
            const int32_t value = static_cast<int32_t>(samples[i]) * 65536;
            out[i * channels] = value;
            if (channels == 2) out[i * channels + 1] = value;
        }
        push(reinterpret_cast<const uint8_t*>(out), n * channels * sizeof(int32_t));
        samples += n;
        frames -= n;
    }
}
}
