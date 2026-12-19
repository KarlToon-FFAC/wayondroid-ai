#!/bin/sh
# PulseAudio server tests against the real libpulse client and ALSA's
# pulse plugin. Needs g++, libpulse-dev, libasound2-dev and
# libasound2-plugins.
set -e
here="$(cd "$(dirname "$0")" && pwd)"
cpp="$here/../.."
out="${VINE_TEST_OUT:-$(mktemp -d)}"
mkdir -p "$out"
g++ -std=c++17 -O1 -g -Wall -Wextra -Wshadow -fsanitize=address,undefined \
    "$here/test_capture_control.cpp" -lpthread -o "$out/test_capture_control"
"$out/test_capture_control"
if [ -n "${NDK_LLVM:-}" ]; then
    # Use the actual NDK declarations with a fake driver on the test host.
    mkdir -p "$out/include"
    ln -sfn "$NDK_LLVM/sysroot/usr/include/aaudio" "$out/include/aaudio"
    g++ -std=c++17 -O1 -g -Wall -Wextra -Wshadow -fsanitize=address,undefined \
        -D_Nonnull= -D_Nullable= '-D__INTRODUCED_IN(api)=' -I "$out/include" -rdynamic \
        "$here/test_aaudio_playback.cpp" "$cpp/audio/pulse/aaudio_backend.cpp" \
        "$cpp/audio/pulse/pa_server.cpp" "$cpp/audio/pulse/pa_wire.cpp" -ldl -lpthread \
        -o "$out/test_aaudio_playback"
    (cd "$out" && ./test_aaudio_playback)
fi
g++ -std=c++17 -O1 -g -Wall -Wextra -Wshadow -fsanitize=address,undefined \
    "$here/test_pulse.cpp" "$cpp/audio/pulse/pa_server.cpp" "$cpp/audio/pulse/pa_wire.cpp" \
    $(pkg-config --cflags --libs libpulse-simple alsa) -lpthread -o "$out/test_pulse"
"$out/test_pulse"
