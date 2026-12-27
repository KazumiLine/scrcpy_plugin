package io.mo.scrcpy_plugin.xposed

/**
 * 開麥／關麥事件的去重協調（純 Kotlin，可在 JVM 上測試）。
 *
 * 事件來源有兩個：
 * - Java AudioRecord hook（Telegram 等）：startRecording 送 open，stop/release 送 close。
 * - native hook（WhatsApp 等全 native OpenSL / AAudio 錄音）：poller 由 native 輸入活動推得
 *   「native 錄音中」，閒置約 1.5 秒（6 × 250ms）後視為停止。
 *
 * 規則：
 * - 任一來源開始、且目前沒有已送出的 open → 送 open。
 * - 所有來源都停止時才送 close；Java 仍在錄音時，native 閒置不會送 close。
 * - 已 open 時另一來源再開始不重送；沒有 open 時的 close 不送。
 */
class MicEventCoordinator {
    enum class Action { NONE, OPEN, CLOSE }

    private var opened = false
    private var javaActive = false
    private var nativeActive = false

    val isOpen: Boolean get() = synchronized(this) { opened }

    /** Java AudioRecord startRecording。 */
    @Synchronized
    fun onJavaStart(): Action {
        javaActive = true
        return openIfNeeded()
    }

    /**
     * Java AudioRecord stop/release。
     * @param javaStillActive 其他 Java AudioRecord session 是否仍在錄音
     * @param nativeActiveNow native 端目前是否仍有近期錄音活動
     */
    @Synchronized
    fun onJavaStop(javaStillActive: Boolean, nativeActiveNow: Boolean): Action {
        javaActive = javaStillActive
        if (nativeActiveNow) nativeActive = true
        return closeIfIdle()
    }

    /** poller 每輪呼叫：native 近期是否有輸入活動。只在狀態轉換時回傳事件。 */
    @Synchronized
    fun onNativeState(active: Boolean): Action {
        if (active == nativeActive) return Action.NONE
        nativeActive = active
        return if (active) openIfNeeded() else closeIfIdle()
    }

    private fun openIfNeeded(): Action {
        if (opened) return Action.NONE
        opened = true
        return Action.OPEN
    }

    private fun closeIfIdle(): Action {
        if (!opened || javaActive || nativeActive) return Action.NONE
        opened = false
        return Action.CLOSE
    }
}
