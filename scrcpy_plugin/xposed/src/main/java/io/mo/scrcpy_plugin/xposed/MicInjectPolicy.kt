package io.mo.scrcpy_plugin.xposed

/**
 * 純邏輯的麥克風注入 gate 判斷（不依賴 Android API，方便 JVM 單元測試）。
 *
 * 舊邏輯只看「前景 || Java AudioRecord session」。WhatsApp 通話錄音全走 native
 * （AAudio / OpenSL），Java session 永遠是 false；一旦息屏、切背景或 PiP，
 * 前景也是 false，gate 直接關閉並清掉 PCM fd、把 decision 設回 REAL_MIC。
 * poller 內原本的 nativeRecentlyActive 自救判斷排在 gate 之後，永遠輪不到。
 *
 * 新邏輯把 native 近期活動也納入 gate：只要 native hook 在最近的視窗內看到
 * 輸入串流活動（包含 REAL_MIC 放行時的 pass-through 統計），即使在背景也維持注入。
 * native 停止超過視窗、且不在前景、沒有 Java session 時，才退回 REAL_MIC。
 */
object MicInjectPolicy {

    /** poller 週期 250ms，連續 6 次沒有 native 活動 ≈ 1.5s 後視為 native 已停止。 */
    const val NATIVE_IDLE_POLLS_LIMIT = 6

    fun nativeRecentlyActive(micOpenEmitted: Boolean, idlePolls: Int): Boolean =
        micOpenEmitted && idlePolls < NATIVE_IDLE_POLLS_LIMIT

    /**
     * @param skipped        套件在 hook 跳過名單，或是插件本身
     * @param wantsInject    目前來源是 FILE / STREAM（需要注入 PCM）
     * @param foreground     程序在前景 / 可見
     * @param javaRecording  有進行中的 Java AudioRecord session
     * @param nativeActive   native（AAudio / OpenSL / AudioRecord::read）近期有輸入活動
     */
    fun shouldInject(
        skipped: Boolean,
        wantsInject: Boolean,
        foreground: Boolean,
        javaRecording: Boolean,
        nativeActive: Boolean,
    ): Boolean {
        if (skipped) return false
        if (!wantsInject) return false
        return foreground || javaRecording || nativeActive
    }

    /**
     * 更新 native 活動狀態。每次 poll 先 drain native 統計，再呼叫本函式。
     * 回傳 Pair(micOpenEmitted, idlePolls)。
     */
    fun updateNativeActivity(
        micOpenEmitted: Boolean,
        idlePolls: Int,
        reads: Long,
        bytes: Long,
    ): Pair<Boolean, Int> {
        if (reads > 0 && bytes > 0) return Pair(true, 0)
        if (!micOpenEmitted) return Pair(false, idlePolls)
        val next = idlePolls + 1
        return if (next >= NATIVE_IDLE_POLLS_LIMIT) Pair(false, 0) else Pair(true, next)
    }
}
