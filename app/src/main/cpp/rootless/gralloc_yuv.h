/* CPU-decoded YUV images. The optional host texture is tightly packed RGBA
 * at offset zero in the shared backing. The decoder owns a separate copy
 * after it, so CPU readers never have to round-trip through the host. */
#pragma once

#include <errno.h>
#include <limits.h>
#include <stdint.h>

#include "gralloc_gpu.h"

#if defined(__aarch64__) && defined(__ARM_NEON)
#include <arm_neon.h>
#endif

struct vine_yuv_layout {
    uint32_t y_stride, c_stride, y_offset, size;
};

static inline int vine_yuv_layout_init(uint32_t w, uint32_t h, int planar, int texture,
                                       struct vine_yuv_layout* out) {
    if (!w || !h || w > INT_MAX - 15u || h > INT_MAX) return -EINVAL;
    uint64_t stride = (w + 15u) & ~15u;
    uint64_t cs = planar ? ((stride / 2 + 15) & ~UINT64_C(15)) : stride;
    uint64_t bytes = stride * h + (planar ? 2 : 1) * cs * ((h + 1) / 2);
    if (bytes > UINT32_MAX) return -EOVERFLOW;
    uint64_t offset = texture ? ((uint64_t)w * h * 4 + 15) & ~UINT64_C(15) : 0;
    if (offset + bytes > UINT32_MAX - 4095u) return -EOVERFLOW;
    *out = (struct vine_yuv_layout){(uint32_t)stride, (uint32_t)cs, (uint32_t)offset,
                                    (uint32_t)((offset + bytes + 4095) & ~UINT64_C(4095))};
    return 0;
}

static inline void vine_yuv_planes(uint8_t* y, uint32_t h, int planar,
                                   const struct vine_yuv_layout* layout, struct vine_ycbcr* out) {
    uint8_t* chroma = y + layout->y_stride * h;
    *out = (struct vine_ycbcr){
        .y = y,
        .cb = planar ? chroma + layout->c_stride * ((h + 1) / 2) : chroma,
        .cr = planar ? chroma : chroma + 1,
        .ystride = layout->y_stride,
        .cstride = layout->c_stride,
        .chroma_step = planar ? 1 : 2,
    };
}

static inline uint8_t vine_clip_channel(int v) {
    return v <= 0 ? 0 : v >= 255 * 256 ? 255 : (uint8_t)(v >> 8);
}

#if defined(__aarch64__) && defined(__ARM_NEON)
/* Round before the unsigned shift, exactly as in the scalar tail. */
static inline uint16x4x3_t vine_yuv_four(int16x4_t y, int16x4_t cb, int16x4_t cr) {
    int32x4_t l = vmull_n_s16(y, 298);
    uint16x4x3_t rgb;
    rgb.val[0] = vqrshrun_n_s32(vmlal_n_s16(l, cr, 409), 8);
    rgb.val[1] = vqrshrun_n_s32(vmlal_n_s16(vmlal_n_s16(l, cb, -100), cr, -208), 8);
    rgb.val[2] = vqrshrun_n_s32(vmlal_n_s16(l, cb, 516), 8);
    return rgb;
}

static inline int16x8_t vine_center(uint8x8_t v, uint8_t midpoint) {
    return vreinterpretq_s16_u16(vsubl_u8(v, vdup_n_u8(midpoint)));
}
#endif

/* BT.601 limited range. A shared chroma sample covers two adjacent pixels.
 * Only touch the logical dimensions, including the last column of odd sizes. */
static inline void vine_yuv_to_rgba(uint8_t* rgba, uint32_t w, uint32_t h, const struct vine_ycbcr* p) {
    for (uint32_t row = 0; row < h; ++row) {
        const uint8_t* y = (const uint8_t*)p->y + row * p->ystride;
        const uint8_t* u = (const uint8_t*)p->cb + (row / 2) * p->cstride;
        const uint8_t* v = (const uint8_t*)p->cr + (row / 2) * p->cstride;
        uint32_t x = 0;
#if defined(__aarch64__) && defined(__ARM_NEON)
        for (; x + 16 <= w; x += 16) {
            uint8x8x2_t uv;
            if (p->chroma_step == 1) {
                uv.val[0] = vld1_u8(u + x / 2);
                uv.val[1] = vld1_u8(v + x / 2);
            } else {
                uv = vld2_u8(u + x);
            }
            int16x8_t cb = vine_center(uv.val[0], 128), cr = vine_center(uv.val[1], 128);
            int16x8x2_t cb2 = vzipq_s16(cb, cb), cr2 = vzipq_s16(cr, cr);
            for (int k = 0; k < 2; ++k) {
                int16x8_t yy = vine_center(vld1_u8(y + x + 8 * k), 16);
                uint16x4x3_t lo = vine_yuv_four(vget_low_s16(yy), vget_low_s16(cb2.val[k]),
                                               vget_low_s16(cr2.val[k]));
                uint16x4x3_t hi = vine_yuv_four(vget_high_s16(yy), vget_high_s16(cb2.val[k]),
                                               vget_high_s16(cr2.val[k]));
                uint8x8x4_t pixels;
                for (int c = 0; c < 3; ++c)
                    pixels.val[c] = vqmovn_u16(vcombine_u16(lo.val[c], hi.val[c]));
                pixels.val[3] = vdup_n_u8(255);
                vst4_u8(rgba, pixels);
                rgba += 32;
            }
        }
#endif
        for (; x < w; x += 2) {
            size_t i = (x / 2) * p->chroma_step;
            int cb = u[i] - 128, cr = v[i] - 128;
            int r = 409 * cr, g = -100 * cb - 208 * cr, b = 516 * cb;
            for (uint32_t k = x; k < x + 2 && k < w; ++k) {
                int l = 298 * (y[k] - 16) + 128;
                *rgba++ = vine_clip_channel(l + r);
                *rgba++ = vine_clip_channel(l + g);
                *rgba++ = vine_clip_channel(l + b);
                *rgba++ = 255;
            }
        }
    }
}
