#pragma once
#include <cstdint>
#include <cstddef>
#include <algorithm>

namespace vine::pa {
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
