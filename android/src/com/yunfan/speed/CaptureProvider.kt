package com.yunfan.speed

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * 极简零依赖私有缓存 ContentProvider（白名单双文件，零存储权限）：
 * - qr_capture.jpg：向系统相机（ACTION_IMAGE_CAPTURE）临时授权写入单张拍照图片，识别后立即删除；
 * - update.apk：向系统安装器（ACTION_VIEW）只读授权应用内经 VPN 下载并验签的升级安装包，升级后自动清理。
 */
class CaptureProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.yunfan.speed.capture"
        private const val CAPTURE_FILE = "qr_capture.jpg"
        private const val UPDATE_FILE = "update.apk"

        fun targetFile(ctx: Context): File = File(ctx.cacheDir, CAPTURE_FILE)
        fun contentUri(): Uri = Uri.parse("content://$AUTHORITY/$CAPTURE_FILE")

        fun updateFile(ctx: Context): File = File(ctx.cacheDir, UPDATE_FILE)
        fun updateUri(): Uri = Uri.parse("content://$AUTHORITY/$UPDATE_FILE")

        fun prepareFile(ctx: Context): File {
            val f = targetFile(ctx)
            f.parentFile?.mkdirs()
            if (f.exists()) f.delete()
            f.createNewFile()
            return f
        }

        fun cleanup(ctx: Context) {
            runCatching { targetFile(ctx).delete() }
        }

        fun cleanupUpdate(ctx: Context) {
            runCatching { updateFile(ctx).delete() }
            runCatching { File(ctx.cacheDir, "$UPDATE_FILE.dl").delete() }
        }
    }

    override fun onCreate(): Boolean = true

    private fun resolve(uri: Uri): Pair<File, String> {
        val ctx = context ?: throw FileNotFoundException("no context")
        return when (uri.lastPathSegment) {
            CAPTURE_FILE -> targetFile(ctx) to CAPTURE_FILE
            UPDATE_FILE -> updateFile(ctx) to UPDATE_FILE
            else -> throw FileNotFoundException("invalid uri")
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val (f, name) = resolve(uri)
        if (name == UPDATE_FILE) {
            if (!mode.equals("r", true)) throw SecurityException("read-only update apk")
            if (!f.exists()) throw FileNotFoundException("update apk not found")
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        f.parentFile?.mkdirs()
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
    }

    override fun getType(uri: Uri): String = when (uri.lastPathSegment) {
        UPDATE_FILE -> "application/vnd.android.package-archive"
        else -> "image/jpeg"
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val (f, name) = resolve(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val c = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { i ->
            when (cols[i]) {
                OpenableColumns.DISPLAY_NAME -> name
                OpenableColumns.SIZE -> if (f.exists()) f.length() else 0L
                else -> null
            }
        }
        c.addRow(row)
        return c
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        val (f, name) = runCatching { resolve(uri) }.getOrNull() ?: return 0
        if (name == UPDATE_FILE) return 0
        return if (f.delete()) 1 else 0
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
