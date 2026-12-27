package io.mo.scrcpy_plugin.xposed

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import com.bytedance.shadowhook.ShadowHook
import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.core.model.SourceType
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * AAudio 原生 hook 入口。
 *
 * 调用顺序：
 *   1. install(ctx, pkg)  ——
 *      a) ShadowHook.init（加载 libshadowhook.so）
 *      b) System.loadLibrary("scrcpy_plugin_native")
 *      c) nativeInstall 安装 AAudioStream_read hook
 *      d) 启动一个低频轮询线程，250ms 一次：
 *         - 通过 RuntimeProvider 拿当前 Decision（REAL_MIC / FILE / SILENCE）
 *         - Decision=FILE 时确保已为该 Stream 打开 PCM pipe fd，并下传给 native
 *         - 把 native 累积的劫持次数/字节通过 RuntimeProvider 上报
 *
 * 设计要点：
 * - audio thread 完全不调 Java，只读 native 端原子；避免 RT 线程跨 JNI/Binder 引发的卡顿
 * - 上报统计也走轮询线程，audio thread 只 atomic.add
 */
object NativeAAudioHook {

    private const val TAG = "ScrcpyPlugin-NativeAAudio"
    private const val PCM_SOCKET_BUFFER_BYTES = 16 * 1024
    private const val PCM_PIPE_BYTES = 16 * 1024
    private const val F_SETPIPE_SZ = 1031
    private val installed = AtomicBoolean(false)
    @Volatile private var pollerStarted = false
    // 我们 detach fd 后 PFD 句柄就没了，只能用这两个值标记"native 端已经持有过哪种配置的 fd"
    @Volatile private var pushedFdSr: Int = 0
    @Volatile private var pushedFdCh: Int = 0
    @Volatile private var hasPushedFd: Boolean = false
    @Volatile private var micOpenEmitted = false
    @Volatile private var idlePolls = 0
    @Volatile private var lastActiveSr = 0
    @Volatile private var lastActiveCh = 0
    /** Uptime deadline: do not retry openFileDescriptor before this. */
    @Volatile private var pcmRetryAfterUptimeMs: Long = 0L
    @Volatile private var pcmFailStreak: Int = 0
    @Volatile private var pcmLastFailLogUptimeMs: Long = 0L
    @Volatile private var bridgeAlive = false
    @Volatile private var pollerCallerPackage: String = ""

    fun install(ctx: Context, callerPackage: String): Boolean {
        if (!installed.compareAndSet(false, true)) return true

        // 1. shadowhook 初始化（含 dlopen 自身 .so）
        val initOk = runCatching {
            ShadowHook.init(
                ShadowHook.ConfigBuilder()
                    .setMode(ShadowHook.Mode.UNIQUE)
                    .setDebuggable(false)
                    .build()
            )
            true
        }.onFailure { android.util.Log.e(TAG, "ShadowHook.init failed: ${it.message}", it) }
            .getOrDefault(false)

        if (!initOk) {
            installed.set(false)
            return false
        }

        // 2. 加载我们自己的 native lib
        val libOk = runCatching { System.loadLibrary("scrcpy_plugin_native") }
            .onFailure { android.util.Log.e(TAG, "loadLibrary scrcpy_plugin_native failed: ${it.message}", it) }
            .isSuccess
        if (!libOk) {
            installed.set(false)
            return false
        }

        // 3. 装 hook
        val rc = runCatching { nativeInstall() }
            .onFailure { android.util.Log.e(TAG, "nativeInstall throw: ${it.message}", it) }
            .getOrDefault(-1)
        if (rc != 0) {
            installed.set(false)
            return false
        }
        android.util.Log.i(TAG, "AAudio native hook installed in $callerPackage")

        // 4. 启动轮询线程
        startPoller(ctx, callerPackage)
        return true
    }

    private fun startPoller(ctx: Context, callerPackage: String) {
        if (pollerStarted) return
        pollerStarted = true
        thread(name = "ScrcpyPlugin-AAudioPoller", isDaemon = true, priority = Thread.MIN_PRIORITY) {
            val pollIntervalMs = 250L
            pollerCallerPackage = callerPackage
            while (true) {
                try {
                    val pkg = pollerCallerPackage

                    // 先 drain native 統計並更新 native 活動狀態，再判斷 gate。
                    // 舊順序是先查 gate：背景 + 全 native 錄音（WhatsApp）時 gate 直接關閉，
                    // 下面的 nativeRecentlyActive 永遠輪不到。
                    val stats = nativeDrainStats()  // [reads, bytes, sr, ch]
                    if (stats != null && stats.size >= 4) {
                        val reads = stats[0]
                        val bytes = stats[1]
                        val sr = stats[2].toInt()
                        val ch = stats[3].toInt()
                        val (emitted, idle) = MicInjectPolicy.updateNativeActivity(
                            micOpenEmitted, idlePolls, reads, bytes
                        )
                        micOpenEmitted = emitted
                        idlePolls = idle
                        if (reads > 0 && bytes > 0) {
                            XBridge.reportInterceptBatch(
                                ctx, pkg,
                                deltaReads = reads.toInt(),
                                deltaBytes = bytes,
                                sampleRate = sr, channels = ch
                            )
                            lastActiveSr = sr
                            lastActiveCh = ch
                        }
                    }
                    val nativeRecentlyActive =
                        MicInjectPolicy.nativeRecentlyActive(micOpenEmitted, idlePolls)

                    if (!MicInjectGate.shouldInject(ctx, pkg, nativeRecentlyActive)) {
                        if (hasPushedFd) clearPushedFdIfNeeded()
                        pcmFailStreak = 0
                        pcmRetryAfterUptimeMs = 0L
                        nativeSetDecision(0)
                    } else {
                    // 4.1 决策
                    val src = XBridge.resolveSource(ctx, pkg)
                    val decisionCode = when (src) {
                        SourceType.REAL_MIC -> 0
                        // FILE / TTS / STREAM 都是"注入 PCM"（app 侧已归一为 FILE，这里仅为穷尽分支兜底）
                        SourceType.FILE, SourceType.STREAM -> 1
                        SourceType.SILENCE  -> 2
                    }
                    nativeSetDecision(decisionCode)

                    // 4.2 PCM fd — only while this process is interactive.
                    // Eager fanout from every hooked package (wallpaper/GMS/…)
                    // flooded the publisher and contributed to emulator OOM.
                    val wantPcm = src == SourceType.FILE || src == SourceType.STREAM
                    val foreground = io.mo.scrcpy_plugin.xposed.camera.CameraInjectGate
                        .isProcessForeground(ctx)
                    val recording = MicSessionTracker.hasActiveSession()
                    if (wantPcm && (foreground || recording || nativeRecentlyActive)) {
                        ensurePcmFd(ctx)
                    } else if (hasPushedFd) {
                        clearPushedFdIfNeeded()
                        pcmFailStreak = 0
                        pcmRetryAfterUptimeMs = 0L
                    }
                    }
                    // 4.3 统计已在本轮开头 drain 並更新 native 活動狀態。
                    // native（OpenSL / AAudio）錄音的開麥／關麥事件：native 由閒置轉為有活動送 open，
                    // 閒置約 1.5s 送 close。MicEventCoordinator 與 Java AudioRecord 事件去重：
                    // Java 已送 open 不重送；Java 仍在錄音時 native 閒置不送 close。
                    MicEventRelay.onNativeState(
                        ctx, pkg, nativeRecentlyActive,
                        sampleRate = lastActiveSr, channels = lastActiveCh
                    )
                } catch (t: Throwable) {
                    android.util.Log.w(TAG, "poller iter error: ${t.message}")
                }

                try {
                    Thread.sleep(pollIntervalMs)
                } catch (_: InterruptedException) {
                    return@thread
                }
            }
        }
    }

    private fun ensurePcmFd(ctx: Context) {
        // 默认请求 48000Hz mono——publisher 端按 consumer 采样率从 currentSource 读取
        val wantSr = 48000
        val wantCh = 1
        if (hasPushedFd && bridgeAlive && pushedFdSr == wantSr && pushedFdCh == wantCh) return
        if (hasPushedFd && !bridgeAlive) clearPushedFdIfNeeded()

        val now = SystemClock.uptimeMillis()
        if (now < pcmRetryAfterUptimeMs) return

        val fd = if (MicInjectGate.canUseTcpFanout(ctx)) {
            openPcmFanoutFd(wantSr, wantCh)
        } else {
            null
        } ?: openPcmProviderFd(ctx, wantSr, wantCh)
        if (fd == null || fd < 0) {
            clearPushedFdIfNeeded()
            schedulePcmBackoff("fanout+provider open failed")
            return
        }
        nativeSetPcmFd(fd, wantSr, wantCh)
        hasPushedFd = true
        bridgeAlive = true
        pushedFdSr = wantSr
        pushedFdCh = wantCh
        pcmFailStreak = 0
        pcmRetryAfterUptimeMs = 0L
        android.util.Log.i(TAG, "pcm fd opened: fd=$fd sr=$wantSr ch=$wantCh")
    }

    /**
     * Connect to plugin PCM fanout and bridge socket → pipe so native owns a
     * plain readable fd (avoids Socket/PFD double-close issues).
     */
    private fun openPcmFanoutFd(sampleRate: Int, channels: Int): Int? {
        return runCatching {
            val sock = java.net.Socket()
            sock.tcpNoDelay = true
            // 限制接收緩衝，避免本程序沒在錄音時 socket 堆積數秒舊音訊。
            runCatching { sock.receiveBufferSize = PCM_SOCKET_BUFFER_BYTES }
            sock.connect(
                java.net.InetSocketAddress("127.0.0.1", Constants.SCRCPY_PCM_FANOUT_TCP_PORT),
                1_500
            )
            java.io.DataOutputStream(sock.getOutputStream()).apply {
                writeInt(sampleRate)
                writeInt(channels)
                flush()
            }
            val pipe = android.os.ParcelFileDescriptor.createPipe()
            shrinkPipe(pipe[0])
            val readPfd = pipe[0]
            val writePfd = pipe[1]
            thread(name = "scrcpy-pcm-bridge", isDaemon = true) {
                try {
                    sock.getInputStream().use { input ->
                        java.io.FileOutputStream(writePfd.fileDescriptor).use { output ->
                            val buf = ByteArray(4096)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n > 0) output.write(buf, 0, n)
                            }
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    bridgeAlive = false
                    runCatching { writePfd.close() }
                    runCatching { sock.close() }
                }
            }
            val fd = detachOrDup(readPfd)
            if (fd < 0) {
                runCatching { writePfd.close() }
                runCatching { sock.close() }
            }
            fd.takeIf { it >= 0 }
        }.onFailure {
            android.util.Log.w(TAG, "pcm fanout connect failed: ${it.message}")
        }.getOrNull()
    }

    private fun openPcmProviderFd(ctx: Context, sampleRate: Int, channels: Int): Int? {
        val uri = Uri.parse(
            "content://${Constants.PROVIDER_PCM}/stream?sr=$sampleRate&ch=$channels"
        )
        val pfd = ProviderAccess.openPcmDescriptor(ctx, uri) ?: return null
        val fd = detachOrDup(pfd)
        if (fd < 0) runCatching { pfd.close() }
        return fd.takeIf { it >= 0 }
    }

    private fun detachOrDup(pfd: android.os.ParcelFileDescriptor): Int {
        return if (Build.VERSION.SDK_INT >= 33) {
            runCatching { pfd.detachFd() }.getOrDefault(-1)
        } else {
            runCatching {
                nativeDupFd(pfd.fileDescriptor).also { runCatching { pfd.close() } }
            }.getOrDefault(-1)
        }
    }

    /** native 端近期是否有輸入活動（供 mic 事件去重判斷）。 */
    fun isNativeRecentlyActive(): Boolean =
        MicInjectPolicy.nativeRecentlyActive(micOpenEmitted, idlePolls)

    /** 把 bridge pipe 容量縮到約 16KB，限制可堆積的舊資料。 */
    private fun shrinkPipe(readEnd: android.os.ParcelFileDescriptor) {
        runCatching {
            android.system.Os.fcntlInt(readEnd.fileDescriptor, F_SETPIPE_SZ, PCM_PIPE_BYTES)
        }
    }

    private fun clearPushedFdIfNeeded() {
        if (!hasPushedFd) return
        bridgeAlive = false
        nativeSetPcmFd(-1, 0, 0)
        hasPushedFd = false
        pushedFdSr = 0
        pushedFdCh = 0
    }

    /**
     * Exponential backoff after PCM pipe open failures (1s → 2s → … → 60s).
     * Prevents 4Hz Binder spam that contributed to emulator LMK thrashing.
     */
    private fun schedulePcmBackoff(reason: String) {
        pcmFailStreak = (pcmFailStreak + 1).coerceAtMost(8)
        val shift = (pcmFailStreak - 1).coerceIn(0, 6)
        val delayMs = (1_000L shl shift).coerceAtMost(60_000L)
        val now = SystemClock.uptimeMillis()
        pcmRetryAfterUptimeMs = now + delayMs
        // Log at most once per 10s while failing (not every backoff step).
        if (now - pcmLastFailLogUptimeMs >= 10_000L) {
            pcmLastFailLogUptimeMs = now
            android.util.Log.w(
                TAG,
                "open pcm pipe failed: $reason; backoff ${delayMs}ms (streak=$pcmFailStreak)"
            )
        }
    }

    // =================== JNI ===================
    @JvmStatic private external fun nativeInstall(): Int
    @JvmStatic private external fun nativeSetDecision(decision: Int)
    @JvmStatic private external fun nativeSetPcmFd(fd: Int, sampleRate: Int, channels: Int)
    @JvmStatic private external fun nativeDrainStats(): LongArray?
    @JvmStatic private external fun nativeDupFd(fd: java.io.FileDescriptor): Int
}
