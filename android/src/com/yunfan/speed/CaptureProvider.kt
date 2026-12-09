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
 * 极简零依赖单文件 ContentProvider：
 * - 仅向系统相机（ACTION_IMAGE_CAPTURE）临时授权写入本机私有缓存中的单张拍照图片；
 * - 无需声明 CAMERA 或任何存储权限，不向系统相册写入残留照片，识别结束后立即删除。
 */
class CaptureProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.yunfan.speed.capture"
        private const val FILE_NAME = "qr_capture.jpg"

        fun targetFile(ctx: Context): File = File(ctx.cacheDir, FILE_NAME)

        fun contentUri(): Uri = Uri.parse("content://$AUTHORITY/$FILE_NAME")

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
    }

    override fun onCreate(): Boolean = true

    private fun resolve(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("no context")
        if (uri.lastPathSegment != FILE_NAME) throw FileNotFoundException("invalid uri")
        return targetFile(ctx)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val f = resolve(uri)
        f.parentFile?.mkdirs()
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
    }

    override fun getType(uri: Uri): String = "image/jpeg"

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val f = resolve(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val c = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { i ->
            when (cols[i]) {
                OpenableColumns.DISPLAY_NAME -> FILE_NAME
                OpenableColumns.SIZE -> if (f.exists()) f.length() else 0L
                else -> null
            }
        }
        c.addRow(row)
        return c
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        val f = runCatching { resolve(uri) }.getOrNull() ?: return 0
        return if (f.delete()) 1 else 0
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
