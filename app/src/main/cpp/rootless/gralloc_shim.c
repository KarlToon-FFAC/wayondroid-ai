/* gralloc.default, replaced: the image's gralloc.default with lavapipe-aligned stride and padded height.
 *
 * gralloc.default aligns stride to 2 pixels ((w + 1) & ~1) and sizes a
 * buffer as stride * height, page rounded. The guest renders with Mesa
 * lavapipe (ANGLE over Vulkan):
 *  1) lavapipe writes whole 4x4 pixel blocks (LP_RASTER_BLOCK_SIZE = 4),
 *     so unpadded heights crash with SEGV_ACCERR on the last block row.
 *  2) When SurfaceFlinger imports an AHardwareBuffer via external memory
 *     (not VkNativeBufferANDROID), lavapipe falls back to
 *     llvmpipe_texture_layout(), which computes row_stride from
 *     align(align(w, 4) * bpp, cacheline). When the producer (CPU lock or
 *     VkNativeBufferANDROID swapchain) wrote using gralloc's 2-pixel
 *     aligned stride, any sub-width surface whose width is not a multiple
 *     of the lavapipe row alignment (e.g. Android dialogs) renders sheared.
 * Aligning the allocated width to match llvmpipe_texture_layout() makes
 * gralloc's reported *stride agree byte-for-byte with lavapipe while
 * keeping the caller's logical width and height unchanged.
 *
 * With ro.vendor.vine.gpu=1 the guest renders through gfxstream and
 * buffers are host ColorBuffers instead (gralloc_gpu.c).
 *
 * Everything else forwards to the original, moved to
 * gralloc.default_real.so, with its own module; this one carries its
 * name and version, which the hwcomposer and Mesa look at. */
#include <dlfcn.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/system_properties.h>

#include "gralloc_gpu.h"

#define PAD_ROWS 16
#define LP_RASTER_BLOCK_SIZE 4
#if defined(__x86_64__) || defined(__i386__)
#define MESA_CACHELINE 64
#else
#define MESA_CACHELINE ((int)sizeof(void*))
#endif

/* hardware/hardware.h and hardware/gralloc.h, which the NDK lacks */
struct hw_module_t;
struct hw_device_t;
typedef struct hw_module_methods_t {
    int (*open)(const struct hw_module_t*, const char* id, struct hw_device_t** device);
} hw_module_methods_t;
typedef struct hw_module_t {
    uint32_t tag;
    uint16_t module_api_version;
    uint16_t hal_api_version;
    const char* id;
    const char* name;
    const char* author;
    hw_module_methods_t* methods;
    void* dso;
    uint64_t reserved[32 - 7];
} hw_module_t;
typedef struct hw_device_t {
    uint32_t tag;
    uint32_t version;
    struct hw_module_t* module;
    uint64_t reserved[12];
    int (*close)(struct hw_device_t* device);
} hw_device_t;
typedef const void* buffer_handle_t;
typedef struct gralloc_module_t {
    hw_module_t common;
    int (*registerBuffer)(const struct gralloc_module_t*, buffer_handle_t);
    int (*unregisterBuffer)(const struct gralloc_module_t*, buffer_handle_t);
    int (*lock)(const struct gralloc_module_t*, buffer_handle_t, int, int, int, int, int, void**);
    int (*unlock)(const struct gralloc_module_t*, buffer_handle_t);
    int (*perform)(const struct gralloc_module_t*, int, ...);
    int (*lock_ycbcr)(const struct gralloc_module_t*, buffer_handle_t, int, int, int, int, int, void*);
    int (*lockAsync)(const struct gralloc_module_t*, buffer_handle_t, int, int, int, int, int, void**, int);
    int (*unlockAsync)(const struct gralloc_module_t*, buffer_handle_t, int*);
    int (*lockAsync_ycbcr)(const struct gralloc_module_t*, buffer_handle_t, int, int, int, int, int, void*, int);
    int32_t (*getTransportSize)(const struct gralloc_module_t*, buffer_handle_t, uint32_t*, uint32_t*);
    int32_t (*validateBufferSize)(const struct gralloc_module_t*, buffer_handle_t, uint32_t, uint32_t, int32_t,
                                  int, uint32_t, uint32_t);
    void* reserved_proc[1];
} gralloc_module_t;
typedef struct alloc_device_t {
    hw_device_t common;
    int (*alloc)(struct alloc_device_t*, int w, int h, int format, int usage, buffer_handle_t* handle, int* stride);
    int (*free)(struct alloc_device_t*, buffer_handle_t);
    void (*dump)(struct alloc_device_t*, char*, int);
    void* reserved_proc[7];
} alloc_device_t;

#define GRALLOC_HARDWARE_GPU0 "gpu0"

static const gralloc_module_t* real;
static int gpu;
static int (*real_alloc)(alloc_device_t*, int, int, int, int, buffer_handle_t*, int*);

static const gralloc_module_t* load(void) {
    if (real) return real;
    void* dso = dlopen("/vendor/lib64/hw/gralloc.default_real.so", RTLD_NOW);
    if (!dso) return 0;
    real = (const gralloc_module_t*)dlsym(dso, "HMI");
    return real;
}

static int align_width_for_lavapipe(int w, int format) {
    int bpp;
    switch (format) {
    case 1:    /* HAL_PIXEL_FORMAT_RGBA_8888 */
    case 2:    /* HAL_PIXEL_FORMAT_RGBX_8888 */
    case 5:    /* HAL_PIXEL_FORMAT_BGRA_8888 */
    case 0x22: /* HAL_PIXEL_FORMAT_IMPLEMENTATION_DEFINED */
    case 0x2b: /* HAL_PIXEL_FORMAT_RGBA_1010102 */
        bpp = 4;
        break;
    case 4:    /* HAL_PIXEL_FORMAT_RGB_565 */
        bpp = 2;
        break;
    case 0x16: /* HAL_PIXEL_FORMAT_RGBA_FP16 */
        bpp = 8;
        break;
    case 3:    /* HAL_PIXEL_FORMAT_RGB_888 */
        return (w + MESA_CACHELINE - 1) / MESA_CACHELINE * MESA_CACHELINE;
    case 0x38: /* HAL_PIXEL_FORMAT_R_8 */
        bpp = 1;
        break;
    default:
        return (w + LP_RASTER_BLOCK_SIZE - 1) & ~(LP_RASTER_BLOCK_SIZE - 1);
    }
    int nblocksx = (w + LP_RASTER_BLOCK_SIZE - 1) & ~(LP_RASTER_BLOCK_SIZE - 1);
    int row_bytes = (nblocksx * bpp + MESA_CACHELINE - 1) & ~(MESA_CACHELINE - 1);
    return row_bytes / bpp;
}

static int padded_alloc(alloc_device_t* dev, int w, int h, int format, int usage, buffer_handle_t* handle,
                        int* stride) {
    if (format == 0x21 /* HAL_PIXEL_FORMAT_BLOB */ || w <= 0 || h <= 0) {
        return real_alloc(dev, w, h, format, usage, handle, stride);
    }
    int aw = align_width_for_lavapipe(w, format);
    int ah = (h + PAD_ROWS - 1) / PAD_ROWS * PAD_ROWS;
    return real_alloc(dev, aw, ah, format, usage, handle, stride);
}

static int gpu_alloc(alloc_device_t* dev, int w, int h, int format, int usage, buffer_handle_t* handle,
                     int* stride) {
    (void)dev;
    return vine_gpu_alloc(w, h, format, usage, handle, stride);
}

static int gpu_free(alloc_device_t* dev, buffer_handle_t handle) {
    (void)dev;
    return vine_gpu_free(handle);
}

static int gpu_close(hw_device_t* dev) {
    free(dev);
    return 0;
}

static int shim_open(const hw_module_t* module, const char* id, hw_device_t** device) {
    if (gpu) {
        if (strcmp(id, GRALLOC_HARDWARE_GPU0)) return -22;
        alloc_device_t* d = calloc(1, sizeof *d);
        if (!d) return -12;
        d->common.tag = 0x48574454; /* HARDWARE_DEVICE_TAG */
        d->common.module = (hw_module_t*)module;
        d->common.close = gpu_close;
        d->alloc = gpu_alloc;
        d->free = gpu_free;
        *device = &d->common;
        return 0;
    }
    if (!load()) return -19;
    int r = real->common.methods->open(&real->common, id, device);
    if (r == 0 && !strcmp(id, GRALLOC_HARDWARE_GPU0)) {
        alloc_device_t* d = (alloc_device_t*)*device;
        if (d->alloc != padded_alloc) {
            real_alloc = d->alloc;
            d->alloc = padded_alloc;
        }
    }
    return r;
}

static int shim_register(const gralloc_module_t* m, buffer_handle_t h) {
    (void)m;
    if (gpu) return vine_gpu_register(h);
    return load() ? real->registerBuffer(real, h) : -19;
}

static int shim_unregister(const gralloc_module_t* m, buffer_handle_t h) {
    (void)m;
    if (gpu) return vine_gpu_unregister(h);
    return load() ? real->unregisterBuffer(real, h) : -19;
}

static int shim_lock(const gralloc_module_t* m, buffer_handle_t h, int usage, int l, int t, int w, int hh,
                     void** vaddr) {
    (void)m;
    if (gpu) return vine_gpu_lock(h, usage, vaddr);
    return load() ? real->lock(real, h, usage, l, t, w, hh, vaddr) : -19;
}

static int shim_lock_ycbcr(const gralloc_module_t* m, buffer_handle_t h, int usage, int l, int t, int w,
                           int hh, void* ycbcr) {
    (void)m;
    (void)l;
    (void)t;
    (void)w;
    (void)hh;
    return vine_gpu_lock_ycbcr(h, usage, ycbcr);
}

static int shim_unlock(const gralloc_module_t* m, buffer_handle_t h) {
    (void)m;
    if (gpu) return vine_gpu_unlock(h);
    return load() ? real->unlock(real, h) : -19;
}

static int shim_perform(const gralloc_module_t* m, int op, ...) {
    (void)m;
    if (!load() || !real->perform) return -22;
    va_list ap;
    va_start(ap, op);
    intptr_t a[6];
    for (int i = 0; i < 6; ++i) a[i] = va_arg(ap, intptr_t);
    va_end(ap);
    return real->perform(real, op, a[0], a[1], a[2], a[3], a[4], a[5]);
}

static hw_module_methods_t shim_methods = { shim_open };

__attribute__((visibility("default"))) gralloc_module_t HMI = {
    .common = {
        .tag = 0x48574d54, /* HARDWARE_MODULE_TAG */
        .module_api_version = 1,
        .hal_api_version = 0,
        .id = "gralloc",
        .name = "Wayondroid padded gralloc",
        .author = "Wayondroid",
        .methods = &shim_methods,
    },
    .registerBuffer = shim_register,
    .unregisterBuffer = shim_unregister,
    .lock = shim_lock,
    .unlock = shim_unlock,
};

/* Offer only what gralloc.default offers: Mesa reads buffer details
 * through perform() when a module has one. */
__attribute__((constructor)) static void init(void) {
    char v[PROP_VALUE_MAX] = "";
    if (__system_property_get("ro.vendor.vine.gpu", v) > 0 && !strcmp(v, "1")) {
        gpu = 1;
        HMI.lock_ycbcr = shim_lock_ycbcr;
        return;
    }
    if (!load()) return;
    HMI.common.module_api_version = real->common.module_api_version;
    HMI.common.hal_api_version = real->common.hal_api_version;
    HMI.common.name = real->common.name;
    HMI.common.author = real->common.author;
    HMI.perform = real->perform ? shim_perform : 0;
}
