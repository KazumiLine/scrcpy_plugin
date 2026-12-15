// Executable trampoline pool in libagent (patched at runtime via mprotect on our own mapping).
    .section .text.hook_trampolines,"ax",@progbits
    .align 4
    .global hook_trampoline_pool
    .global hook_trampoline_pool_end
    .global hook_orig_bytes

hook_orig_bytes:
    .space 16, 0x1F

hook_trampoline_pool:
    .rept 8
    .space 64, 0x1F
    .endr
hook_trampoline_pool_end:
