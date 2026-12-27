import io.mo.scrcpy_plugin.xposed.MicEventCoordinator
import io.mo.scrcpy_plugin.xposed.MicEventCoordinator.Action

var fails = 0
var passes = 0
fun check(name: String, cond: Boolean) {
    if (cond) { passes++; println("  PASS $name") } else { fails++; println("  FAIL $name") }
}

fun main() {
    println("[mic-event] WhatsApp: all-native OpenSL recording")
    run {
        val c = MicEventCoordinator()
        check("idle poll -> none", c.onNativeState(false) == Action.NONE)
        check("native starts -> OPEN", c.onNativeState(true) == Action.OPEN)
        check("native continues -> none", c.onNativeState(true) == Action.NONE)
        check("native idle ~1.5s -> CLOSE", c.onNativeState(false) == Action.CLOSE)
        check("still idle -> none", c.onNativeState(false) == Action.NONE)
        check("second recording -> OPEN again", c.onNativeState(true) == Action.OPEN)
        check("second stop -> CLOSE again", c.onNativeState(false) == Action.CLOSE)
    }

    println("[mic-event] Telegram: Java AudioRecord, native sees same reads")
    run {
        val c = MicEventCoordinator()
        check("startRecording -> OPEN", c.onJavaStart() == Action.OPEN)
        check("native activity after Java open -> no duplicate OPEN", c.onNativeState(true) == Action.NONE)
        check("stop while native tail still recent -> hold (no premature CLOSE)", c.onJavaStop(false, true) == Action.NONE)
        check("native idle ~1.5s later -> CLOSE once", c.onNativeState(false) == Action.CLOSE)
        check("idle again -> no duplicate CLOSE", c.onNativeState(false) == Action.NONE)
        check("next startRecording -> OPEN", c.onJavaStart() == Action.OPEN)
        check("release without native activity -> CLOSE", c.onJavaStop(false, false) == Action.CLOSE)
    }

    println("[mic-event] Telegram: native goes idle while Java still recording")
    run {
        val c = MicEventCoordinator()
        c.onJavaStart()
        c.onNativeState(true)
        check("native idle but Java recording -> no CLOSE", c.onNativeState(false) == Action.NONE)
        check("Java stop afterwards -> CLOSE", c.onJavaStop(false, false) == Action.CLOSE)
    }

    println("[mic-event] Java + native coexistence")
    run {
        val c = MicEventCoordinator()
        check("native starts first -> OPEN", c.onNativeState(true) == Action.OPEN)
        check("Java starts while native open -> no duplicate", c.onJavaStart() == Action.NONE)
        check("native idle while Java active -> no CLOSE", c.onNativeState(false) == Action.NONE)
        check("Java stop -> CLOSE", c.onJavaStop(false, false) == Action.CLOSE)
    }
    run {
        val c = MicEventCoordinator()
        check("Java starts first -> OPEN", c.onJavaStart() == Action.OPEN)
        c.onNativeState(true)
        check("Java stop while native active -> no CLOSE yet", c.onJavaStop(false, true) == Action.NONE)
        check("native still active -> none", c.onNativeState(true) == Action.NONE)
        check("native idle -> CLOSE", c.onNativeState(false) == Action.CLOSE)
    }
    run {
        val c = MicEventCoordinator()
        c.onJavaStart()
        c.onJavaStart()
        check("one of two Java sessions stops -> no CLOSE", c.onJavaStop(true, false) == Action.NONE)
        check("last Java session stops -> CLOSE", c.onJavaStop(false, false) == Action.CLOSE)
        check("stop with nothing open -> no CLOSE", c.onJavaStop(false, false) == Action.NONE)
    }

    println(if (fails == 0) "RESULT: ALL PASSED ($passes)" else "RESULT: $fails FAILED")
    if (fails != 0) kotlin.system.exitProcess(1)
}
