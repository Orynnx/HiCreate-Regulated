/*
 * HiCreate-Regulated brush-repair companion library.
 *
 * Scope: Adreno 730 with the exact Qualcomm driver tested on SM-X800
 * (vendor vulkan.adreno.so SHA-256 below). Nothing is patched unless both the
 * file hash and every original entry instruction match.
 *
 * The stock brush engine renders strong pencil stamps into a full-size
 * RGBA16F target with a paired D16 depth attachment. On the affected driver
 * that target family produces coloured speckles / damaged feedback blending.
 * This library expands only those two physical images by one column and the
 * framebuffers that use them, after all attachments are checked for space.
 * The logical canvas, renderArea, viewport, shaders and app code are untouched.
 */
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <link.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#define TAG "HiCreateCompat"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/* Exact vendor binary captured from SM-X800, driver 0x80267062 (512.615.98). */
#define QUALCOMM_VENDOR_PATH "/vendor/lib64/hw/vulkan.adreno.so"
#define QUALCOMM_VENDOR_SHA256 \
    "12781cd1ef0b4bc5fceacd83722d39594005b5e259d44e976b98e41324b55051"

extern void compat_hook_create_image_entry(void);
extern void compat_hook_create_view_entry(void);
extern void compat_hook_create_fb_entry(void);
extern void compat_hook_destroy_image_entry(void);
extern void compat_hook_destroy_view_entry(void);
extern void compat_hook_destroy_fb_entry(void);
extern void *g_compat_create_image_trampoline;
extern void *g_compat_create_view_trampoline;
extern void *g_compat_create_fb_trampoline;
extern void *g_compat_destroy_image_trampoline;
extern void *g_compat_destroy_view_trampoline;
extern void *g_compat_destroy_fb_trampoline;

/* ------------------------------------------------------------------------- */
/* SHA-256 (small self-contained implementation for vendor binary identity).  */
/* ------------------------------------------------------------------------- */
typedef struct {
    uint32_t state[8];
    uint64_t bitlen;
    uint8_t block[64];
    size_t used;
} sha256_ctx;

static const uint32_t SHA_K[64] = {
    0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
    0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u, 0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
    0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
    0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
    0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
    0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
    0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
    0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u
};

static inline uint32_t rotr32(uint32_t x, unsigned n) { return (x >> n) | (x << (32 - n)); }

static void sha256_transform(sha256_ctx *c, const uint8_t *p) {
    uint32_t w[64];
    for (int i = 0; i < 16; ++i) {
        w[i] = ((uint32_t)p[i * 4] << 24) | ((uint32_t)p[i * 4 + 1] << 16)
             | ((uint32_t)p[i * 4 + 2] << 8) | (uint32_t)p[i * 4 + 3];
    }
    for (int i = 16; i < 64; ++i) {
        uint32_t s0 = rotr32(w[i - 15], 7) ^ rotr32(w[i - 15], 18) ^ (w[i - 15] >> 3);
        uint32_t s1 = rotr32(w[i - 2], 17) ^ rotr32(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }
    uint32_t a = c->state[0], b = c->state[1], cc = c->state[2], d = c->state[3];
    uint32_t e = c->state[4], f = c->state[5], g = c->state[6], h = c->state[7];
    for (int i = 0; i < 64; ++i) {
        uint32_t s1 = rotr32(e, 6) ^ rotr32(e, 11) ^ rotr32(e, 25);
        uint32_t ch = (e & f) ^ (~e & g);
        uint32_t t1 = h + s1 + ch + SHA_K[i] + w[i];
        uint32_t s0 = rotr32(a, 2) ^ rotr32(a, 13) ^ rotr32(a, 22);
        uint32_t maj = (a & b) ^ (a & cc) ^ (b & cc);
        uint32_t t2 = s0 + maj;
        h = g; g = f; f = e; e = d + t1;
        d = cc; cc = b; b = a; a = t1 + t2;
    }
    c->state[0] += a; c->state[1] += b; c->state[2] += cc; c->state[3] += d;
    c->state[4] += e; c->state[5] += f; c->state[6] += g; c->state[7] += h;
}

static void sha256_init(sha256_ctx *c) {
    c->state[0] = 0x6a09e667u; c->state[1] = 0xbb67ae85u;
    c->state[2] = 0x3c6ef372u; c->state[3] = 0xa54ff53au;
    c->state[4] = 0x510e527fu; c->state[5] = 0x9b05688cu;
    c->state[6] = 0x1f83d9abu; c->state[7] = 0x5be0cd19u;
    c->bitlen = 0;
    c->used = 0;
}

static void sha256_update(sha256_ctx *c, const uint8_t *data, size_t len) {
    for (size_t i = 0; i < len; ++i) {
        c->block[c->used++] = data[i];
        if (c->used == 64) {
            sha256_transform(c, c->block);
            c->bitlen += 512;
            c->used = 0;
        }
    }
}

static int sha256_file(const char *path, char out[65]) {
    FILE *f = fopen(path, "rb");
    if (!f) return -1;
    sha256_ctx c;
    sha256_init(&c);
    uint8_t buf[8192];
    uint64_t bits = 0;
    size_t n;
    while ((n = fread(buf, 1, sizeof(buf), f)) > 0) {
        sha256_update(&c, buf, n);
        bits += (uint64_t)n * 8;
    }
    fclose(f);
    /* Append padding via a small helper that finishes the same context. */
    uint8_t pad[72];
    size_t padlen = (c.used < 56) ? (56 - c.used) : (120 - c.used);
    memset(pad, 0, sizeof(pad));
    pad[0] = 0x80;
    sha256_update(&c, pad, padlen);
    uint8_t lenbuf[8];
    for (int i = 0; i < 8; ++i) lenbuf[i] = (uint8_t)(bits >> (56 - i * 8));
    sha256_update(&c, lenbuf, 8);
    static const char hex[] = "0123456789abcdef";
    for (int i = 0; i < 8; ++i) {
        uint32_t v = c.state[i];
        for (int j = 0; j < 4; ++j) {
            uint8_t byte = (uint8_t)(v >> (24 - j * 8));
            out[i * 8 + j * 2] = hex[byte >> 4];
            out[i * 8 + j * 2 + 1] = hex[byte & 15];
        }
    }
    out[64] = '\0';
    return 0;
}

/* ------------------------------------------------------------------------- */
/* Narrow entry-point trampolines.                                           */
/* ------------------------------------------------------------------------- */
typedef int32_t (*create4_fn)(void *, const void *, const void *, void **);

struct app_image_info {
    uint32_t sType, pad0;
    const void *pNext;
    uint32_t flags, imageType, format, w, h, d;
    uint32_t mip, layers, samples, tiling, usage, sharing, qcount;
};

struct app_view_info {
    uint32_t sType, pad0;
    const void *pNext;
    uint32_t flags, pad1;
    void *image;
    uint32_t viewType, format, rMask, gMask, bMask, aMask;
    uint32_t aspect, baseMip, mipCount, baseLayer, layerCount;
};

struct app_fb_info {
    uint32_t sType, pad0;
    const void *pNext;
    uint32_t flags, pad1;
    void *renderPass;
    uint32_t attachmentCount, pad2;
    void *const *attachments;
    uint32_t width, height, layers;
};

typedef struct compat_img_rec {
    uint64_t handle;
    uint32_t w, h;
    uint8_t expanded;
    struct compat_img_rec *next;
} compat_img_rec;

typedef struct compat_view_rec {
    uint64_t handle, image;
    uint32_t w, h;
    uint8_t expanded;
    struct compat_view_rec *next;
} compat_view_rec;

static uintptr_t vendor_base;
static char vendor_path[512];
static uint32_t compat_lw, compat_lh;
static _Atomic int compat_active;
static _Atomic int compat_tbl_lock;
static _Atomic int compat_waiter_started;
static compat_img_rec *compat_imgs;
static compat_view_rec *compat_views;
static _Atomic uint32_t expanded_imgs, expanded_views, expanded_fbs;

static void compat_lock(void) {
    while (atomic_exchange(&compat_tbl_lock, 1)) { }
}

static void compat_unlock(void) {
    atomic_store(&compat_tbl_lock, 0);
}

static compat_img_rec *find_img_locked(uint64_t handle) {
    for (compat_img_rec *p = compat_imgs; p; p = p->next) {
        if (p->handle == handle) return p;
    }
    return NULL;
}

static compat_view_rec *find_view_locked(uint64_t handle) {
    for (compat_view_rec *p = compat_views; p; p = p->next) {
        if (p->handle == handle) return p;
    }
    return NULL;
}

static void remove_img_locked(uint64_t handle) {
    compat_img_rec **pp = &compat_imgs;
    while (*pp) {
        compat_img_rec *p = *pp;
        if (p->handle == handle) {
            *pp = p->next;
            free(p);
            return;
        }
        pp = &p->next;
    }
}

static void remove_view_locked(uint64_t handle) {
    compat_view_rec **pp = &compat_views;
    while (*pp) {
        compat_view_rec *p = *pp;
        if (p->handle == handle) {
            *pp = p->next;
            free(p);
            return;
        }
        pp = &p->next;
    }
}

static int dims_match(uint32_t w, uint32_t h) {
    if (!atomic_load(&compat_active) || compat_lw == 0 || compat_lh == 0) return 0;
    return (w == compat_lw && h == compat_lh) || (w == compat_lh && h == compat_lw);
}

static int is_repair_target(const struct app_image_info *v) {
    if (!v || !dims_match(v->w, v->h)) return 0;
    /* RGBA16F colour target (usage includes colour attachment + sampled/readback). */
    if (v->format == 97 && (v->usage & 0x97) == 0x97) return 1;
    /* Paired D16 depth attachment. */
    if (v->format == 124 && (v->usage & 0x26) == 0x26) return 1;
    return 0;
}

int32_t compat_on_create_image(void *dev, const void *info, const void *alloc, void **out) {
    const struct app_image_info *v = (const struct app_image_info *)info;
    int expand = is_repair_target(v);
    int32_t r;
    if (expand) {
        struct app_image_info local = *v; /* never write the caller's const create info */
        local.w = v->w + 1;
        r = ((create4_fn)g_compat_create_image_trampoline)(dev, &local, alloc, out);
    } else {
        r = ((create4_fn)g_compat_create_image_trampoline)(dev, info, alloc, out);
    }
    if (r == 0 && out && *out && v && atomic_load(&compat_active)) {
        uint64_t handle = (uint64_t)(uintptr_t)*out;
        compat_lock();
        remove_img_locked(handle); /* handle reuse: drop any stale record */
        compat_img_rec *rec = (compat_img_rec *)calloc(1, sizeof(*rec));
        if (rec) {
            rec->handle = handle;
            rec->w = expand ? v->w + 1 : v->w;
            rec->h = v->h;
            rec->expanded = (uint8_t)expand;
            rec->next = compat_imgs;
            compat_imgs = rec;
        } else {
            LOGE("COMPAT_TRACK_OOM image=%p", *out);
        }
        compat_unlock();
        if (expand && rec) {
            atomic_fetch_add(&expanded_imgs, 1);
            LOGI("COMPAT_EXPAND_IMAGE handle=%p format=%u logical=%ux%u physical=%ux%u usage=%#x",
                 *out, v->format, v->w, v->h, v->w + 1, v->h, v->usage);
        }
    }
    return r;
}

int32_t compat_on_create_view(void *dev, const void *info, const void *alloc, void **out) {
    int32_t r = ((create4_fn)g_compat_create_view_trampoline)(dev, info, alloc, out);
    if (r == 0 && out && *out && info && atomic_load(&compat_active)) {
        const struct app_view_info *vv = (const struct app_view_info *)info;
        uint64_t handle = (uint64_t)(uintptr_t)*out;
        compat_lock();
        remove_view_locked(handle); /* handle reuse */
        compat_img_rec *img = find_img_locked((uint64_t)(uintptr_t)vv->image);
        compat_view_rec *rec = (compat_view_rec *)calloc(1, sizeof(*rec));
        if (rec) {
            rec->handle = handle;
            rec->image = (uint64_t)(uintptr_t)vv->image;
            rec->w = img ? img->w : 0;
            rec->h = img ? img->h : 0;
            rec->expanded = (img && img->expanded) ? 1 : 0;
            rec->next = compat_views;
            compat_views = rec;
        } else {
            LOGE("COMPAT_TRACK_OOM view=%p", *out);
        }
        compat_unlock();
        if (rec && rec->expanded) {
            atomic_fetch_add(&expanded_views, 1);
            LOGI("COMPAT_EXPAND_VIEW view=%p image=%p available=%ux%u",
                 *out, vv->image, rec->w, rec->h);
        }
    }
    return r;
}

int32_t compat_on_create_fb(void *dev, const void *info, const void *alloc, void **out) {
    const struct app_fb_info *v0 = (const struct app_fb_info *)info;
    int expand = 0;
    if (v0 && atomic_load(&compat_active) && v0->attachments) {
        compat_lock();
        int any_expanded = 0;
        int all_fit = v0->attachmentCount > 0;
        int unknown = 0;
        for (uint32_t i = 0; i < v0->attachmentCount; ++i) {
            compat_view_rec *vr = find_view_locked((uint64_t)(uintptr_t)v0->attachments[i]);
            if (!vr) {
                all_fit = 0;
                ++unknown;
                continue;
            }
            if (vr->expanded) any_expanded = 1;
            if (vr->w < v0->width + 1 || vr->h < v0->height) all_fit = 0;
        }
        compat_unlock();
        expand = any_expanded && all_fit;
        if (any_expanded && !all_fit) {
            LOGI("COMPAT_FB_REFUSE fb_request=%ux%u rp=%p attachments=%u unknown=%d reason=attachment_extent_or_tracking",
                 v0->width, v0->height, v0->renderPass, v0->attachmentCount, unknown);
        }
    }
    if (expand) {
        struct app_fb_info local = *v0;
        local.width = v0->width + 1;
        int32_t r = ((create4_fn)g_compat_create_fb_trampoline)(dev, &local, alloc, out);
        if (r == 0) {
            atomic_fetch_add(&expanded_fbs, 1);
            LOGI("COMPAT_EXPAND_FB handle=%p rp=%p logical=%ux%u physical=%ux%u",
                 out ? *out : NULL, v0->renderPass, v0->width, v0->height, local.width, local.height);
        }
        return r;
    }
    return ((create4_fn)g_compat_create_fb_trampoline)(dev, info, alloc, out);
}

void compat_on_destroy_image(uint64_t dev, uint64_t image, uint64_t alloc) {
    (void)dev; (void)alloc;
    if (!atomic_load(&compat_active) || !image) return;
    compat_lock();
    compat_img_rec *img = find_img_locked(image);
    if (img && img->expanded && atomic_load(&expanded_imgs) > 0) {
        atomic_fetch_sub(&expanded_imgs, 1);
    }
    remove_img_locked(image);
    compat_view_rec **pp = &compat_views;
    while (*pp) {
        compat_view_rec *p = *pp;
        if (p->image == image) {
            if (p->expanded && atomic_load(&expanded_views) > 0) {
                atomic_fetch_sub(&expanded_views, 1);
            }
            *pp = p->next;
            free(p);
        } else {
            pp = &p->next;
        }
    }
    compat_unlock();
}

void compat_on_destroy_view(uint64_t dev, uint64_t view, uint64_t alloc) {
    (void)dev; (void)alloc;
    if (!atomic_load(&compat_active) || !view) return;
    compat_lock();
    compat_view_rec *v = find_view_locked(view);
    if (v && v->expanded && atomic_load(&expanded_views) > 0) {
        atomic_fetch_sub(&expanded_views, 1);
    }
    remove_view_locked(view);
    compat_unlock();
}

void compat_on_destroy_fb(uint64_t dev, uint64_t fb, uint64_t alloc) {
    (void)dev; (void)alloc;
    if (!atomic_load(&compat_active) || !fb) return;
    /* FBOs are not tracked as relation targets; live count is informational only. */
}

/* ------------------------------------------------------------------------- */
/* Vendor identity + entry patch table.                                      */
/* ------------------------------------------------------------------------- */
static int find_vendor(struct dl_phdr_info *info, size_t size, void *data) {
    (void)size; (void)data;
    if (info->dlpi_name && strstr(info->dlpi_name, "vulkan.adreno.so")) {
        vendor_base = (uintptr_t)info->dlpi_addr;
        strncpy(vendor_path, info->dlpi_name, sizeof(vendor_path) - 1);
        vendor_path[sizeof(vendor_path) - 1] = '\0';
    }
    return 0;
}

struct patch_site {
    uintptr_t offset;
    uint8_t expected[16];
    void *replacement;
    void **trampoline;
    const char *name;
};

static const uint8_t ENTRY_CREATE_IMAGE[16] = {0x3f,0x23,0x03,0xd5,0xfd,0x7b,0xba,0xa9,0xfc,0x6f,0x01,0xa9,0xfd,0x03,0x00,0x91};
static const uint8_t ENTRY_CREATE_VIEW[16]  = {0x3f,0x23,0x03,0xd5,0xff,0xc3,0x04,0xd1,0xfd,0x7b,0x0d,0xa9,0xfd,0x43,0x03,0x91};
static const uint8_t ENTRY_CREATE_FB[16]    = {0x3f,0x23,0x03,0xd5,0xe8,0x0f,0x19,0xfc,0xfd,0x7b,0x01,0xa9,0xfd,0x43,0x00,0x91};
static const uint8_t ENTRY_DESTROY[16]      = {0x5f,0x24,0x03,0xd5,0xa1,0x02,0x00,0xb4,0x3f,0x23,0x03,0xd5,0xff,0x43,0x01,0xd1};

static int patch_entry(const struct patch_site *site) {
    uintptr_t target = vendor_base + site->offset;
    uint8_t actual[16];
    memcpy(actual, (const void *)target, sizeof(actual));
    if (memcmp(actual, site->expected, sizeof(actual)) != 0) {
        LOGE("COMPAT_PATCH_MISMATCH site=%s offset=%#lx", site->name, (unsigned long)site->offset);
        return -3;
    }
    const size_t page = 4096;
    void *mem = mmap(NULL, page, PROT_READ | PROT_WRITE | PROT_EXEC,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (mem == MAP_FAILED) {
        mem = mmap(NULL, page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (mem == MAP_FAILED || mprotect(mem, page, PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
            LOGE("COMPAT_TRAMPOLINE_MMAP_FAILED site=%s", site->name);
            return -1;
        }
    }
    uint32_t *tr = (uint32_t *)mem;
    memcpy(tr, site->expected, 16);
    tr[4] = 0x58000050U; /* ldr x16, #8 */
    tr[5] = 0xD61F0200U; /* br x16 */
    uint64_t back = (uint64_t)(target + 16);
    memcpy(&tr[6], &back, 8);
    uintptr_t entry_page = target & ~(uintptr_t)4095;
    if (mprotect((void *)entry_page, page * 2, PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
        LOGE("COMPAT_ENTRY_MPROTECT_FAILED site=%s", site->name);
        return -2;
    }
    uint32_t code[4];
    code[0] = 0x58000050U;
    code[1] = 0xD61F0200U;
    uint64_t to = (uint64_t)(uintptr_t)site->replacement;
    memcpy(&code[2], &to, 8);
    memcpy((void *)target, code, 16);
    __builtin___clear_cache((char *)tr, (char *)(tr + 8));
    __builtin___clear_cache((char *)target, (char *)(target + 16));
    mprotect((void *)entry_page, page * 2, PROT_READ | PROT_EXEC);
    mprotect(mem, page, PROT_READ | PROT_EXEC);
    *site->trampoline = mem;
    return 0;
}

static int verify_vendor_identity(void) {
    if (!vendor_base || !vendor_path[0]) return -1;
    char digest[65];
    if (sha256_file(vendor_path, digest) != 0) {
        LOGE("COMPAT_VENDOR_READ_FAILED path=%s", vendor_path);
        return -2;
    }
    if (strcmp(digest, QUALCOMM_VENDOR_SHA256) != 0) {
        LOGE("COMPAT_VENDOR_UNSUPPORTED path=%s sha256=%s", vendor_path, digest);
        return -3;
    }
    LOGI("COMPAT_VENDOR_VERIFIED sha256=%s", digest);
    return 0;
}

static int install_compat_hooks(void) {
    if (verify_vendor_identity() != 0) return -1;
    struct patch_site sites[] = {
        {0x282be8L, {0}, (void *)compat_hook_create_image_entry, &g_compat_create_image_trampoline, "createImage"},
        {0x1cb058L, {0}, (void *)compat_hook_create_view_entry,  &g_compat_create_view_trampoline,  "createView"},
        {0x20a2f8L, {0}, (void *)compat_hook_create_fb_entry,    &g_compat_create_fb_trampoline,    "createFB"},
        {0x286060L, {0}, (void *)compat_hook_destroy_image_entry,&g_compat_destroy_image_trampoline,"destroyImage"},
        {0x2860e8L, {0}, (void *)compat_hook_destroy_view_entry, &g_compat_destroy_view_trampoline, "destroyView"},
        {0x285fd8L, {0}, (void *)compat_hook_destroy_fb_entry,   &g_compat_destroy_fb_trampoline,   "destroyFB"},
    };
    memcpy(sites[0].expected, ENTRY_CREATE_IMAGE, 16);
    memcpy(sites[1].expected, ENTRY_CREATE_VIEW, 16);
    memcpy(sites[2].expected, ENTRY_CREATE_FB, 16);
    memcpy(sites[3].expected, ENTRY_DESTROY, 16);
    memcpy(sites[4].expected, ENTRY_DESTROY, 16);
    memcpy(sites[5].expected, ENTRY_DESTROY, 16);
    /* Preflight every site so an unexpected driver is rejected before any write. */
    for (size_t i = 0; i < sizeof(sites) / sizeof(sites[0]); ++i) {
        uintptr_t target = vendor_base + sites[i].offset;
        if (memcmp((const void *)target, sites[i].expected, 16) != 0) {
            LOGE("COMPAT_PATCH_MISMATCH site=%s offset=%#lx",
                 sites[i].name, (unsigned long)sites[i].offset);
            return -3;
        }
    }
    int result[6] = {0, 0, 0, 0, 0, 0};
    int failed = 0;
    for (size_t i = 0; i < sizeof(sites) / sizeof(sites[0]); ++i) {
        result[i] = patch_entry(&sites[i]);
        if (result[i] != 0) failed = 1;
    }
    LOGI("COMPAT_HOOKS createImage=%d createView=%d createFB=%d destroyImage=%d destroyView=%d destroyFB=%d",
         result[0], result[1], result[2], result[3], result[4], result[5]);
    return failed ? -1 : 0;
}

static void *compat_waiter(void *unused) {
    (void)unused;
    for (int i = 0; i < 120000; ++i) {
        vendor_base = 0;
        dl_iterate_phdr(find_vendor, NULL);
        if (vendor_base) {
            if (install_compat_hooks() == 0) {
                LOGI("COMPAT_ARMED logical=%ux%u waited_ms=%d", compat_lw, compat_lh, i);
                return NULL;
            }
            LOGE("COMPAT_ABORT unsupported vendor after wait_ms=%d", i);
            atomic_store(&compat_active, 0);
            return NULL;
        }
        usleep(1000);
    }
    LOGE("COMPAT_WAIT_VENDOR_TIMEOUT");
    return NULL;
}

JNIEXPORT jboolean JNICALL
Java_com_orynnx_hicreatehook_support_nativepatch_NativeCompat_armCompatNative(
        JNIEnv *env, jclass cls, jint w, jint h) {
    (void)env; (void)cls;
    if (w <= 0 || h <= 0) return JNI_FALSE;
    compat_lw = (uint32_t)w;
    compat_lh = (uint32_t)h;
    atomic_store(&compat_active, 1);
    vendor_base = 0;
    vendor_path[0] = '\0';
    dl_iterate_phdr(find_vendor, NULL);
    if (vendor_base) {
        if (install_compat_hooks() == 0) {
            LOGI("COMPAT_ARMED logical=%ux%u immediate=1", compat_lw, compat_lh);
            return JNI_TRUE;
        }
        atomic_store(&compat_active, 0);
        return JNI_FALSE;
    }
    if (!atomic_exchange(&compat_waiter_started, 1)) {
        pthread_t t;
        if (pthread_create(&t, NULL, compat_waiter, NULL) == 0) pthread_detach(t);
    }
    LOGI("COMPAT_ARMED logical=%ux%u immediate=0 waiting_vendor=1", compat_lw, compat_lh);
    return JNI_TRUE;
}
