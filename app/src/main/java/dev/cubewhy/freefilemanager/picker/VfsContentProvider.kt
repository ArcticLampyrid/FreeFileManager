package dev.cubewhy.freefilemanager.picker

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import dev.cubewhy.freefilemanager.FreeFileManagerApp
import dev.cubewhy.freefilemanager.vfs.VfsUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException

class VfsContentProvider : ContentProvider() {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val vfsUri = decodeVfsUri(uri)
        val vfs = FreeFileManagerApp.container(ctx).vfsManager
        val node = runBlocking(Dispatchers.IO) { vfs.stat(vfsUri) }
            ?: throw FileNotFoundException("File not found: $vfsUri")

        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols, 1)
        val row = cursor.newRow()
        for (col in cols) {
            when (col) {
                OpenableColumns.DISPLAY_NAME -> row.add(node.name)
                OpenableColumns.SIZE -> row.add(node.size)
                else -> row.add(null)
            }
        }
        return cursor
    }

    override fun getType(uri: Uri): String {
        val vfsUri = runCatching { decodeVfsUri(uri) }.getOrNull()
            ?: return "application/octet-stream"
        val name = vfsUri.displayPath().substringAfterLast('/')
        val ext = name.substringAfterLast('.', "").lowercase()
        return if (ext.isEmpty()) {
            "application/octet-stream"
        } else {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode.contains('w')) {
            throw FileNotFoundException("Write mode is not supported")
        }
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val vfsUri = decodeVfsUri(uri)
        val vfs = FreeFileManagerApp.container(ctx).vfsManager

        if (vfsUri.scheme == VfsUri.SCHEME_LOCAL) {
            val file = File(vfsUri.path)
            if (file.exists() && file.canRead()) {
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
        }

        val pipe = ParcelFileDescriptor.createReliablePipe()
        ioScope.launch {
            try {
                vfs.openInputStream(vfsUri).use { input ->
                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                        input.copyTo(output, 64 * 1024)
                    }
                }
            } catch (e: Throwable) {
                runCatching { pipe[1].closeWithError(e.message ?: "Stream failed") }
            }
        }
        return pipe[0]
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        fun buildContentUri(context: Context, vfsUri: VfsUri): Uri {
            return Uri.Builder()
                .scheme("content")
                .authority("${context.packageName}.vfsprovider")
                .appendPath("vfs")
                .appendQueryParameter("uri", vfsUri.toUriString())
                .build()
        }

        private fun decodeVfsUri(uri: Uri): VfsUri {
            val raw = uri.getQueryParameter("uri")
                ?: throw FileNotFoundException("Missing uri parameter")
            return VfsUri.parse(raw)
        }
    }
}