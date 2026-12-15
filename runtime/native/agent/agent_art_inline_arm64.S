// Inline (oat) entry trampoline: x0=this, x1-x3=args at Java method body entry.
    .text
    .align 4
    .global agent_art_inline_template
    .global agent_art_inline_template_end
    .global agent_art_inline_off_slot
    .global agent_art_inline_off_orig
    .global agent_art_inline_off_handler

agent_art_inline_template:
    stp x29, x30, [sp, #-96]!
    mov x29, sp
    stp x19, x20, [sp, #16]
    stp x21, x22, [sp, #32]
    stp x23, x24, [sp, #48]
    stp x25, x26, [sp, #64]
    mov x19, x0
    mov x20, x1
    mov x21, x2
    mov x22, x3
    ldr x0, 1f
    mov x1, x19
    mov x2, x20
    mov x3, x21
    mov x4, x22
    ldr x16, 2f
    blr x16
    ldp x25, x26, [sp, #64]
    ldp x23, x24, [sp, #48]
    ldp x21, x22, [sp, #32]
    ldp x19, x20, [sp, #16]
    ldp x29, x30, [sp], #96
    ldr x16, 3f
    br x16
    .align 3
1:  .quad 0
2:  .quad 0
3:  .quad 0
agent_art_inline_template_end:

agent_art_inline_off_slot:
    .quad 1b - agent_art_inline_template
agent_art_inline_off_handler:
    .quad 2b - agent_art_inline_template
agent_art_inline_off_orig:
    .quad 3b - agent_art_inline_template
