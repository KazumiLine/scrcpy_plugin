package io.mo.scrcpy_plugin.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.mo.scrcpy_plugin.ScrcpyPluginApplication

class PcmStreamProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode == "r") { "read-only" }
        val callerPkg = callingPackage ?: "unknown"
        val sampleRate = uri.getQueryParameter("sr")?.toIntOrNull() ?: 48_000
        val channels = uri.getQueryParameter("ch")?.toIntOrNull() ?: 1
        val pipe = ParcelFileDescriptor.createPipe()
        val app = context!!.applicationContext as ScrcpyPluginApplication
        app.publisher.attachConsumer(callerPkg, sampleRate, channels, pipe[1])
        return pipe[0]
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String = "application/octet-stream"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
