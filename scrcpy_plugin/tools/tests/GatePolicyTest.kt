package io.mo.scrcpy_plugin.xposed

// JVM test: MicInjectPolicy
private var failures = 0
private var passed = 0

private fun check(name: String, cond: Boolean) {
    if (cond) { passed++; println("  PASS $name") } else { failures++; println("  FAIL $name") }
}

private fun bits(seq: List<Boolean>) = seq.map { if (it) 1 else 0 }.joinToString("")

/** Simulates the 250ms poller. */
private class PollerSim(val foreground: () -> Boolean, val javaRec: () -> Boolean, val nativeReads: () -> Boolean) {
    var emitted = false
    var idle = 0
    private fun update() {
        val active = nativeReads()
        val (e, i) = MicInjectPolicy.updateNativeActivity(emitted, idle, if (active) 1 else 0, if (active) 1920 else 0)
        emitted = e; idle = i
    }
    fun pollNew(): Boolean {
        update()
        val nra = MicInjectPolicy.nativeRecentlyActive(emitted, idle)
        return MicInjectPolicy.shouldInject(false, true, foreground(), javaRec(), nra)
    }
    /** Old order: gate only looks at foreground / Java session. */
    fun pollOld(): Boolean {
        val gate = MicInjectPolicy.shouldInject(false, true, foreground(), javaRec(), false)
        update()
        if (!gate) return false
        return foreground() || javaRec() || MicInjectPolicy.nativeRecentlyActive(emitted, idle)
    }
}

fun main() {
    println("[gate] WhatsApp: all-native recording, background / screen off / PiP")
    run {
        var t = 0
        val sim = PollerSim(foreground = { false }, javaRec = { false }, nativeReads = { t < 40 })
        val old = PollerSim(foreground = { false }, javaRec = { false }, nativeReads = { t < 40 })
        val results = mutableListOf<Boolean>()
        var oldInjected = 0
        for (i in 0 until 40) { t = i; results += sim.pollNew(); if (old.pollOld()) oldInjected++ }
        val newInjected = results.count { it }
        println("  new: injected polls=${newInjected}/40, first injected at poll=${results.indexOfFirst { it }}")
        println("  old: injected polls=${oldInjected}/40")
        check("WA background native call keeps injecting (new)", newInjected >= 39)
        check("WA background native call blocked by old gate", oldInjected == 0)
    }

    println("[gate] WhatsApp: native recording stops -> fall back to REAL_MIC after window")
    run {
        var t = 0
        val sim = PollerSim(foreground = { false }, javaRec = { false }, nativeReads = { t < 10 })
        val seq = mutableListOf<Boolean>()
        for (i in 0 until 20) { t = i; seq += sim.pollNew() }
        val stopIdx = seq.withIndex().first { it.index >= 10 && !it.value }.index
        println("  gate closed at poll ${stopIdx} (native stopped at poll 10), delay=${(stopIdx - 10) * 250} ms; seq=${bits(seq)}")
        check("falls back after native stops", stopIdx in 10..16)
        check("stays closed afterwards", seq.drop(stopIdx).all { !it })
    }

    println("[gate] WhatsApp: starts recording while already in background")
    run {
        var t = 0
        val sim = PollerSim(foreground = { false }, javaRec = { false }, nativeReads = { t >= 5 })
        val seq = mutableListOf<Boolean>()
        for (i in 0 until 12) { t = i; seq += sim.pollNew() }
        println("  seq=${bits(seq)}")
        check("no injection before native starts", seq.take(5).none { it })
        check("injection starts within 1 poll of native activity", seq[5] || seq[6])
        check("injection maintained", seq.drop(6).all { it })
    }

    println("[gate] Telegram: foreground / Java AudioRecord session unchanged")
    run {
        val fg = PollerSim(foreground = { true }, javaRec = { false }, nativeReads = { false })
        check("Telegram foreground, no recording yet -> inject (as before)", fg.pollNew())
        val bgJava = PollerSim(foreground = { false }, javaRec = { true }, nativeReads = { false })
        check("Telegram background with Java AudioRecord session -> inject (as before)", bgJava.pollNew())
        val bgIdle = PollerSim(foreground = { false }, javaRec = { false }, nativeReads = { false })
        check("background idle, no native activity -> no inject (as before)", !bgIdle.pollNew())
    }

    println("[gate] source / skip rules unchanged")
    check("REAL_MIC/SILENCE source never injects even with native activity",
        !MicInjectPolicy.shouldInject(false, false, true, true, true))
    check("skipped package never injects",
        !MicInjectPolicy.shouldInject(true, true, true, true, true))

    println(if (failures == 0) "RESULT: ALL PASSED (${passed})" else "RESULT: ${failures} FAILED")
    if (failures != 0) kotlin.system.exitProcess(1)
}
