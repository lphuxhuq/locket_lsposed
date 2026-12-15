package com.locketx.module.update

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Exposes exactly the downloaded update APKs to the system package installer.
 *
 * The installer runs in another process and Android 8+ refuses `file://` intents, so the
 * file is served through this non-exported provider and the URI permission is granted with
 * the install intent. Only files inside the cache `updates/` directory can be opened.
 */
class UpdateFileProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = APK_MIME

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val context = getContext() ?: throw FileNotFoundException("provider has no context")
        val directory = File(context.cacheDir, DIRECTORY).canonicalFile
        val name = uri.lastPathSegment ?: throw FileNotFoundException("missing file name")
        val file = File(directory, name).canonicalFile
        if (!file.path.startsWith(directory.path + File.separator) || !file.isFile) {
            throw FileNotFoundException(file.path)
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        const val DIRECTORY = "updates"
        const val APK_MIME = "application/vnd.android.package-archive"

        /** Authority declared in AndroidManifest as `${'$'}{applicationId}.updates`. */
        fun uriFor(context: Context, file: File): Uri = Uri.Builder()
            .scheme("content")
            .authority(context.packageName + ".updates")
            .appendPath(file.name)
            .build()
    }
}
