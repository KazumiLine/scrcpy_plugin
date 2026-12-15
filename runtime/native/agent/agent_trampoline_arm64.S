// Resolution (x0=ArtMethod*): passthrough to origin. Compiled (x0=this): C handler.
    .text
    .align 4
    .global agent_art_trampoline_template
    .global agent_art_trampoline_template_end
    .global agent_art_trampoline_off_art
    .global agent_art_trampoline_off_slot
    .global agent_art_trampoline_off_origin
    .global agent_art_trampoline_off_handler

agent_art_trampoline_template:
    ldr x16, 1f
    cmp x0, x16
    b.eq 3f
    sub x17, x0, x16
    cmp x17, #64
    b.lo 3f
    stp x29, x30, [sp, #-96]!
    mov x29, sp
    stp x19, x20, [sp, #16]
    stp x21, x22, [sp, #32]
    stp x23, x24, [sp, #48]
    mov x19, x0
    mov x20, x1
    mov x21, x2
    mov x22, x3
    mov x23, x4
    ldr x0, 2f
    mov x1, x19
    mov x2, x20
    mov x3, x21
    mov x4, x22
    ldr x16, 5f
    blr x16
    ldp x23, x24, [sp, #48]
    ldp x21, x22, [sp, #32]
    ldp x19, x20, [sp, #16]
    ldp x29, x30, [sp], #96
    ret
3:
    ldr x16, 4f
    br x16
    .align 3
1:  .quad 0
2:  .quad 0
4:  .quad 0
5:  .quad 0
agent_art_trampoline_template_end:

agent_art_trampoline_off_art:
    .quad 1b - agent_art_trampoline_template
agent_art_trampoline_off_slot:
    .quad 2b - agent_art_trampoline_template
agent_art_trampoline_off_origin:
    .quad 4b - agent_art_trampoline_template
agent_art_trampoline_off_handler:
    .quad 5b - agent_art_trampoline_template
