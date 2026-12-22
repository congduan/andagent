package com.dc.andagent.watchface

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * Serves the watch-face package to com.heytap.accessory (OPPO Accessory Framework) over a
 * content:// URI with a temporary read grant. The framework process has no storage permission,
 * so a provider + grantUriPermission is the only way to hand it the .bin file.
 */
class WatchFaceProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.dc.andagent.watchface"
        fun uri(): Uri = Uri.parse("content://$AUTHORITY/wf")
        fun targetFile(context: Context): File = File(File(context.filesDir, "watchface"), "incoming.bin")
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "application/octet-stream"

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val ctx = context
        val f = if (ctx != null) targetFile(ctx) else File("/dev/null")
        val cursor = MatrixCursor(arrayOf("_data", "_display_name", "_size"))
        cursor.addRow(arrayOf<Any?>(f.absolutePath, "incoming.bin", f.length()))
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = context ?: throw java.io.FileNotFoundException("no context")
        val f = targetFile(ctx)
        if (!f.isFile) throw java.io.FileNotFoundException("watch face package not prepared")
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
