/* cc -std=c11 -O2 -Wall -Wextra -Werror test_gralloc_yuv.c -o test_gralloc_yuv */
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "../../../app/src/main/cpp/rootless/gralloc_yuv.h"

static void test_frame(uint32_t w, uint32_t h, int planar) {
    struct vine_yuv_layout layout, cpu;
    assert(!vine_yuv_layout_init(w, h, planar, 1, &layout));
    assert(!vine_yuv_layout_init(w, h, planar, 0, &cpu));
    assert(cpu.y_offset == 0 && layout.y_offset >= 4 * w * h);
    assert(cpu.size <= layout.size && (layout.size & 4095) == 0);
    assert(layout.y_stride == ((w + 15) & ~15u));
    assert(layout.c_stride == (planar ? ((layout.y_stride / 2 + 15) & ~15u) : layout.y_stride));
    uint32_t y_size = layout.y_stride * h;
    uint32_t c_size = layout.c_stride * ((h + 1) / 2);
    uint32_t yuv_size = y_size + c_size * (planar ? 2 : 1);
    assert(cpu.size >= yuv_size && layout.size >= layout.y_offset + yuv_size);

    /* Guards also catch writes into the padding separating RGBA and YUV. */
    uint8_t* mem = malloc(layout.size + 32);
    assert(mem);
    memset(mem, 0x5a, layout.size + 32);
    uint8_t* rgba = mem + 16;
    uint8_t* y = rgba + layout.y_offset;
    struct vine_ycbcr p;
    vine_yuv_planes(y, h, planar, &layout, &p);
    assert(p.y == y && p.cb == y + y_size + (planar ? c_size : 0));
    assert(p.cr == y + y_size + (planar ? 0 : 1));
    assert(p.chroma_step == (planar ? 1u : 2u));

    /* A different test color in each 2x2 chroma block, including tails. */
    static const uint8_t samples[][3] = {{16,128,128}, {235,128,128}, {81,90,240}, {41,240,110}};
    static const uint8_t colors[][4] = {{0,0,0,255}, {255,255,255,255}, {255,0,0,255}, {0,0,255,255}};
    for (uint32_t j = 0; j < h; ++j) {
        for (uint32_t i = 0; i < w; ++i) {
            const uint8_t* sample = samples[(i / 2 + j / 2) % 4];
            y[j * p.ystride + i] = sample[0];
            size_t uv = (j / 2) * p.cstride + (i / 2) * p.chroma_step;
            ((uint8_t*)p.cb)[uv] = sample[1];
            ((uint8_t*)p.cr)[uv] = sample[2];
        }
    }
    uint8_t* saved = malloc(layout.size + 32);
    assert(saved);
    memcpy(saved, mem, layout.size + 32);
    vine_yuv_to_rgba(rgba, w, h, &p);
    assert(!memcmp(mem, saved, 16));
    size_t end = 16 + 4 * w * h;
    assert(!memcmp(mem + end, saved + end, layout.size + 32 - end));
    for (uint32_t j = 0; j < h; ++j)
        for (uint32_t i = 0; i < w; ++i)
            assert(!memcmp(rgba + 4 * (j * w + i), colors[(i / 2 + j / 2) % 4], 4));
    free(saved);
    free(mem);
}

int main(void) {
    for (int planar = 0; planar <= 1; ++planar) {
        test_frame(1, 1, planar);
        test_frame(17, 5, planar);
        test_frame(49, 33, planar);
        test_frame(768, 576, planar);
        test_frame(1024, 576, planar);
        for (int texture = 0; texture <= 1; ++texture) {
            struct vine_yuv_layout l;
            assert(vine_yuv_layout_init(0, 1, planar, texture, &l) == -EINVAL);
            assert(vine_yuv_layout_init(1, 0, planar, texture, &l) == -EINVAL);
            assert(vine_yuv_layout_init(INT_MAX, 1, planar, texture, &l) == -EINVAL);
            assert(vine_yuv_layout_init(65536, 65536, planar, texture, &l) == -EOVERFLOW);
        }
        struct vine_yuv_layout l;
        assert(vine_yuv_layout_init(32768, 32768, planar, 1, &l) == -EOVERFLOW);
    }
    puts("YV12 and NV12 layouts, bounds, guard bytes and RGBA samples passed");
    return 0;
}
