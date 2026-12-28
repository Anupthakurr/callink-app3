package com.callmind.ai.update

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Minimal zero-AndroidX read-only ContentProvider that exposes only the verified
 * staged update APK (`filesDir/updates/gocall-update.apk`) to Android's PackageInstaller.
 */
class UpdateApkProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? =
        if (uri.path == PATH_APK) APK_MIME else null

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only provider")
        val file = resolveStagedApk(uri) ?: throw FileNotFoundException("Update APK unavailable")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val file = resolveStagedApk(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols, 1)
        val row = cols.map { col ->
            when (col) {
                OpenableColumns.DISPLAY_NAME -> RemoteConfigManager.APK_FILE_NAME
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    private fun resolveStagedApk(uri: Uri): File? {
        val ctx = context ?: return null
        if (uri.path != PATH_APK) return null
        val baseDir = File(ctx.filesDir, RemoteConfigManager.UPDATE_DIR_NAME).canonicalFile
        val target = File(baseDir, RemoteConfigManager.APK_FILE_NAME).canonicalFile
        if (target.parentFile != baseDir || !target.isFile) return null
        return target
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException()

    companion object {
        const val PATH_APK = "/apk"
        const val APK_MIME = "application/vnd.android.package-archive"

        fun contentUri(packageName: String): Uri =
            Uri.Builder()
                .scheme("content")
                .authority("$packageName.updates")
                .path(PATH_APK)
                .build()
    }
}
