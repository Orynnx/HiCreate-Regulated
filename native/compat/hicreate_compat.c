/*
 * HiCreate-Regulated brush-repair companion library.
 *
 * Loaded whenever the user's status-page switch is enabled. It performs no
 * GPU-model, device-list, vendor-file hash or entry-instruction validation:
 * it locates the loaded vulkan.adreno.so image and installs six AArch64 entry
 * trampolines at this build's assembly offsets.
 *
 * The stock brush engine renders strong pencil stamps into a full-size
 * RGBA16F target with a paired D16 depth attachment. This library expands
 * only those physical images by one column and the framebuffers that use them,
 * after all attachments are checked for space. The logical canvas,
 * renderArea, viewport, shaders and app code are untouched.
 */
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <link.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#define TAG "HiCreateCompat"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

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
/* Loaded-image lookup + entry patch table.                                  */
/* ------------------------------------------------------------------------- */
static int find_vendor(struct dl_phdr_info *info, size_t size, void *data) {
    (void)size; (void)data;
    if (info->dlpi_name && strstr(info->dlpi_name, "vulkan.adreno.so")) {
        vendor_base = (uintptr_t)info->dlpi_addr;
    }
    return 0;
}

struct patch_site {
    uintptr_t offset;
    void *replacement;
    void **trampoline;
    const char *name;
};

static int patch_entry(const struct patch_site *site) {
    uintptr_t target = vendor_base + site->offset;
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
    /* Keep whatever instructions are actually at the target for return. */
    memcpy(tr, (const void *)target, 16);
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

static int install_compat_hooks(void) {
    struct patch_site sites[] = {
        {0x282be8L, (void *)compat_hook_create_image_entry, &g_compat_create_image_trampoline, "createImage"},
        {0x1cb058L, (void *)compat_hook_create_view_entry,  &g_compat_create_view_trampoline,  "createView"},
        {0x20a2f8L, (void *)compat_hook_create_fb_entry,    &g_compat_create_fb_trampoline,    "createFB"},
        {0x286060L, (void *)compat_hook_destroy_image_entry,&g_compat_destroy_image_trampoline,"destroyImage"},
        {0x2860e8L, (void *)compat_hook_destroy_view_entry, &g_compat_destroy_view_trampoline, "destroyView"},
        {0x285fd8L, (void *)compat_hook_destroy_fb_entry,   &g_compat_destroy_fb_trampoline,   "destroyFB"},
    };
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
            LOGE("COMPAT_ABORT patch failed after wait_ms=%d", i);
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
