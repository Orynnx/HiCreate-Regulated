/*
 * Minimal AArch64 entry wrappers for hiCreateCompat.
 * Only the six vendor entry points actually used by the brush repair are
 * wrapped. Each wrapper preserves the caller-saved registers around the C
 * callback and then continues through the patched-instruction trampoline.
 */
.text
.p2align 2

.macro COMPAT_CREATE name, cfn
.global \name
.type \name,%function
\name:
    stp x29, x30, [sp, #-16]!
    bl \cfn
    ldp x29, x30, [sp], #16
    ret
.size \name, .-\name
.endm

.macro COMPAT_DESTROY name, cfn, tramp
.global \name
.type \name,%function
\name:
    stp x29, x30, [sp, #-96]!
    stp x0, x1, [sp, #16]
    stp x2, x3, [sp, #32]
    stp x4, x5, [sp, #48]
    stp x6, x7, [sp, #64]
    bl \cfn
    ldp x6, x7, [sp, #64]
    ldp x4, x5, [sp, #48]
    ldp x2, x3, [sp, #32]
    ldp x0, x1, [sp, #16]
    ldp x29, x30, [sp], #96
    adrp x16, \tramp
    ldr x16, [x16, :lo12:\tramp]
    br x16
.size \name, .-\name
.endm

COMPAT_CREATE compat_hook_create_image_entry, compat_on_create_image
COMPAT_CREATE compat_hook_create_view_entry, compat_on_create_view
COMPAT_CREATE compat_hook_create_fb_entry, compat_on_create_fb
COMPAT_DESTROY compat_hook_destroy_image_entry, compat_on_destroy_image, g_compat_destroy_image_trampoline
COMPAT_DESTROY compat_hook_destroy_view_entry, compat_on_destroy_view, g_compat_destroy_view_trampoline
COMPAT_DESTROY compat_hook_destroy_fb_entry, compat_on_destroy_fb, g_compat_destroy_fb_trampoline

.data
.p2align 3
.hidden g_compat_create_image_trampoline
.hidden g_compat_create_view_trampoline
.hidden g_compat_create_fb_trampoline
.hidden g_compat_destroy_image_trampoline
.hidden g_compat_destroy_view_trampoline
.hidden g_compat_destroy_fb_trampoline
.global g_compat_create_image_trampoline
g_compat_create_image_trampoline:
    .quad 0
.global g_compat_create_view_trampoline
g_compat_create_view_trampoline:
    .quad 0
.global g_compat_create_fb_trampoline
g_compat_create_fb_trampoline:
    .quad 0
.global g_compat_destroy_image_trampoline
g_compat_destroy_image_trampoline:
    .quad 0
.global g_compat_destroy_view_trampoline
g_compat_destroy_view_trampoline:
    .quad 0
.global g_compat_destroy_fb_trampoline
g_compat_destroy_fb_trampoline:
    .quad 0
.section .note.GNU-stack,"",%progbits
