#include "../../audio/pulse/record_format.h"
#include <cassert>
#include <climits>
#include <vector>

int main() {
    const int16_t values[] = {INT16_MIN, -1, 0, 1, INT16_MAX};
    std::vector<int16_t> frames(1600);
    for (size_t i=0; i<frames.size(); ++i) frames[i] = values[i%5];
    for (size_t channels: {1u, 2u}) {
        size_t position = 0;
        vine::pa::push_mono_s32(frames.data(), frames.size(), channels,
            [&](const uint8_t* data, size_t bytes) {
                assert(bytes <= 2048 && bytes % (channels * sizeof(int32_t)) == 0);
                auto samples=reinterpret_cast<const int32_t*>(data);
                for (size_t i=0; i<bytes/sizeof(int32_t); ++i, ++position)
                    assert(samples[i] == static_cast<int32_t>(frames[position/channels]) * 65536);
            });
        assert(position == frames.size()*channels);
    }
}
