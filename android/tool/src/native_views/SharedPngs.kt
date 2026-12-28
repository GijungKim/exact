package exact.modules.exact_share

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/** The manifest exports nothing: Android gives the chosen app access to one address. */
class SharedPngs : ContentProvider() {
    private fun picture(uri: Uri): File {
        val name = uri.pathSegments.singleOrNull() ?: throw FileNotFoundException()
        if (!name.matches(Regex("[0-9a-f-]{36}\\.png"))) throw FileNotFoundException()
        val file = File(File(context!!.cacheDir, "exact-share"), name)
        if (!file.isFile || System.currentTimeMillis() - file.lastModified() > 3_600_000L) throw FileNotFoundException()
        return file
    }

    override fun onCreate() = true
    override fun getType(uri: Uri) = "image/png"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("The shared picture is read-only")
        return ParcelFileDescriptor.open(picture(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?,
    ): Cursor {
        val file = picture(uri)
        val row = mapOf(OpenableColumns.DISPLAY_NAME to "picture.png", OpenableColumns.SIZE to file.length())
        val columns = projection ?: row.keys.toTypedArray()
        return MatrixCursor(columns).apply { addRow(columns.map(row::get)) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, where: String?, args: Array<String>?): Int = throw UnsupportedOperationException()
}
