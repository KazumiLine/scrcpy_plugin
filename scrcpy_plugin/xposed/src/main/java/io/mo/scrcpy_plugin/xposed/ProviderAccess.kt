package io.mo.scrcpy_plugin.xposed

import android.content.ContentResolver
import android.content.Context
import de.robv.android.xposed.XposedHelpers

/**
 * ContentResolver helpers for cross-package provider access from Xposed hooks.
 *
 * - [appContentResolver]: use the hooked app's identity for openFileDescriptor
 *   (avoids API 31+ "calling package android does not match caller's uid").
 * - [systemContentResolver]: bypass AppsFilter when the app cannot see our authority.
 */
object ProviderAccess {

    fun appContentResolver(ctx: Context): ContentResolver {
        val app = ctx.applicationContext ?: ctx
        return app.contentResolver
    }

    fun systemContentResolver(fallback: Context): ContentResolver? {
        return runCatching {
            val at = XposedHelpers.callStaticMethod(
                Class.forName("android.app.ActivityThread"),
                "currentActivityThread"
            )
            val sysCtx = XposedHelpers.callMethod(at, "getSystemContext") as? Context
            sysCtx?.contentResolver
        }.getOrNull()
    }

    /** Prefer app identity; fall back to system context for hidden providers. */
    fun contentResolver(fallback: Context): ContentResolver {
        return systemContentResolver(fallback) ?: appContentResolver(fallback)
    }

    fun openPcmDescriptor(ctx: Context, uri: android.net.Uri): android.os.ParcelFileDescriptor? {
        val appCr = appContentResolver(ctx)
        runCatching {
            return appCr.openFileDescriptor(uri, "r")
        }.onFailure { first ->
            val sys = systemContentResolver(ctx)
            if (sys != null && sys !== appCr) {
                return runCatching { sys.openFileDescriptor(uri, "r") }
                    .onFailure { second ->
                        android.util.Log.w(
                            "ScrcpyPlugin-Provider",
                            "pcm open failed app=${first.message} system=${second.message}"
                        )
                    }
                    .getOrNull()
            }
            android.util.Log.w("ScrcpyPlugin-Provider", "pcm open failed: ${first.message}")
        }
        return null
    }
}
