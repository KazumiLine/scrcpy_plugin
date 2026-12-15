package io.mo.scrcpy_plugin.xposed

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Bundle
import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.core.model.DeviceEvent
import io.mo.scrcpy_plugin.core.model.SourceType
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 注入到目标 App 进程后，通过 Scrcpy Plugin 的 ContentProvider 读取实时决策。
 *
 * API 101 不再依赖旧版 XSharedPreferences；黑白名单、首次启动、BootGate、运行态等
 * 统一由 app 进程里的 EffectiveSourceResolver 计算，Xposed 侧只缓存短时间结果。
 */
object XBridge {

    private const val CACHE_TTL_MS = 50L

    private var cachedSource: SourceType? = null
    private var cachedAt: Long = 0L
    private var cachedPkg: String = ""

    @Volatile var currentPackage: String = ""

    fun pingModuleLoaded(ctx: Context, callerPackage: String, api: Int = 101) {
        runCatching {
            val extras = Bundle().apply {
                putString("package", callerPackage)
                putLong("time", System.currentTimeMillis())
                putInt("api", api)
            }
            ProviderAccess.contentResolver(ctx).call(
                Uri.parse("content://${Constants.PROVIDER_RUNTIME}"),
                Constants.METHOD_XPOSED_PING,
                callerPackage,
                extras
            )
        }
    }

    // ============== 拦截统计累计 + 节流上报 ==============
    private const val REPORT_EVERY_READS = 50
    private const val REPORT_EVERY_MS = 1500L
    private val pendingReads = AtomicInteger(0)
    private val pendingBytes = AtomicLong(0L)
    @Volatile private var lastReportMs: Long = 0L

    /**
     * 任意一个 hook 拦截成功时调用——累计到内存计数器，
     * 达到阈值或超过节流时间后批量写到 RuntimeProvider。
     */
    fun recordInterception(ctx: Context, pkg: String, bytes: Int, sampleRate: Int, channels: Int) {
        if (bytes <= 0) return
        pendingReads.incrementAndGet()
        pendingBytes.addAndGet(bytes.toLong())
        val now = System.currentTimeMillis()
        if (pendingReads.get() >= REPORT_EVERY_READS || now - lastReportMs >= REPORT_EVERY_MS) {
            val r = pendingReads.getAndSet(0)
            val b = pendingBytes.getAndSet(0L)
            lastReportMs = now
            if (r > 0) reportInterceptStats(ctx, pkg, r, b, sampleRate, channels)
        }
    }

    /**
     * 直接批量上报——给 native AAudio hook 用：它已经在 native 侧聚合好了 deltaReads/deltaBytes，
     * 这里跳过 Java 端的节流，直接写到 ContentProvider。
     */
    fun reportInterceptBatch(
        ctx: Context,
        callerPackage: String,
        deltaReads: Int,
        deltaBytes: Long,
        sampleRate: Int,
        channels: Int
    ) {
        if (deltaReads <= 0 || deltaBytes <= 0) return
        reportInterceptStats(ctx, callerPackage, deltaReads, deltaBytes, sampleRate, channels)
    }

    private fun reportInterceptStats(
        ctx: Context,
        callerPackage: String,
        deltaReads: Int,
        deltaBytes: Long,
        sampleRate: Int,
        channels: Int
    ) {
        runCatching {
            val extras = Bundle().apply {
                putString("package", callerPackage)
                putLong("time", System.currentTimeMillis())
                putInt("delta_reads", deltaReads)
                putLong("delta_bytes", deltaBytes)
                putInt("sample_rate", sampleRate)
                putInt("channels", channels)
            }
            ProviderAccess.contentResolver(ctx).call(
                Uri.parse("content://${Constants.PROVIDER_RUNTIME}"),
                Constants.METHOD_AUDIO_INTERCEPT,
                callerPackage,
                extras
            )
        }
    }

    fun resolveSource(ctx: Context, callerPackage: String): SourceType {
        val now = System.currentTimeMillis()
        if (cachedPkg == callerPackage && cachedSource != null && now - cachedAt < CACHE_TTL_MS) {
            return cachedSource!!
        }

        val src = queryProvider(ctx, callerPackage)
        cachedSource = src
        cachedAt = now
        cachedPkg = callerPackage
        return src
    }

    /**
     * Notify PC clients that a remote app opened/closed mic or camera.
     *
     * Prefer TCP loopback ingest (works despite package visibility). Fall back to
     * ContentProvider call via [ProviderAccess] when TCP is blocked (no INTERNET).
     */
    // Camera close often runs on the UI thread; Socket would throw
    // NetworkOnMainThreadException. Always emit off the calling thread.
    private val eventExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ScrcpyPlugin-EventEmit").apply { isDaemon = true }
    }

    fun emitDeviceEvent(
        ctx: Context,
        type: String,
        action: String,
        packageName: String,
        sampleRate: Int = 0,
        channels: Int = 0,
        api: String? = null,
        cameraId: String? = null,
        detail: String? = null
    ) {
        val appCtx = ctx.applicationContext ?: ctx
        val event = DeviceEvent(
            type = type,
            action = action,
            packageName = packageName,
            sampleRate = sampleRate.takeIf { it > 0 },
            channels = channels.takeIf { it > 0 },
            api = api,
            extras = buildMap {
                if (cameraId != null) put("camera_id", cameraId)
                if (detail != null) put("detail", detail)
            }
        )
        val json = event.toJson()
        eventExecutor.execute {
            if (sendEventViaTcp(json)) return@execute
            runCatching {
                val extras = Bundle().apply {
                    putString("type", type)
                    putString("action", action)
                    putString("package", packageName)
                    putLong("time", event.ts)
                    if (sampleRate > 0) putInt("sample_rate", sampleRate)
                    if (channels > 0) putInt("channels", channels)
                    if (api != null) putString("api", api)
                    if (cameraId != null) putString("camera_id", cameraId)
                    if (detail != null) putString("detail", detail)
                }
                ProviderAccess.contentResolver(appCtx).call(
                    Uri.parse("content://${Constants.PROVIDER_RUNTIME}"),
                    Constants.METHOD_DEVICE_EVENT,
                    packageName,
                    extras
                )
            }
        }
    }

    private fun sendEventViaTcp(json: String): Boolean {
        return runCatching {
            val payload = json.toByteArray(Charsets.UTF_8)
            java.net.Socket().use { sock ->
                sock.tcpNoDelay = true
                sock.connect(
                    java.net.InetSocketAddress("127.0.0.1", Constants.SCRCPY_EVENTS_INGEST_TCP_PORT),
                    800
                )
                val out = java.io.DataOutputStream(sock.getOutputStream())
                out.writeInt(payload.size)
                out.write(payload)
                out.flush()
            }
            true
        }.getOrDefault(false)
    }

    private fun queryProvider(ctx: Context, pkg: String): SourceType {
        val uri = Uri.parse("content://${Constants.PROVIDER_RUNTIME}/resolve")
        ProviderAccess.appContentResolver(ctx).let { cr ->
            queryVia(cr, uri, pkg)?.let { return it }
        }
        ProviderAccess.systemContentResolver(ctx)?.let { cr ->
            queryVia(cr, uri, pkg)?.let { return it }
        }
        return SourceType.FILE
    }

    private fun queryVia(cr: ContentResolver, uri: Uri, pkg: String): SourceType? {
        return runCatching {
            cr.query(uri, null, null, arrayOf(pkg), null)?.use { c ->
                if (c.moveToFirst()) SourceType.valueOf(c.getString(0)) else null
            }
        }.getOrNull()
    }
}
