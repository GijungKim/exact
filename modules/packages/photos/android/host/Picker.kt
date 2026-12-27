package exact.modules.exact_photos

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.ext.SdkExtensions
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import exact.android.ExactModuleContext
import java.io.File
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.suspendCoroutine

internal suspend fun pickMedia(context: ExactModuleContext): List<PhotoAsset> {
    val policy = ExactPhotoPickPolicy()
    val choice = context.present(request(policy.boundedMaxCount))
    val data = choice.data
    check(choice.resultCode == Activity.RESULT_OK && data != null) { "Cancelled" }
    val clip = data.clipData
    val uris = if (clip != null) {
        require(clip.itemCount <= policy.boundedMaxCount) { "Too many items" }
        List(clip.itemCount) { requireNotNull(clip.getItemAt(it).uri) }
    } else {
        listOfNotNull(data.data)
    }
    check(uris.isNotEmpty()) { "Cancelled" }
    val session = context.service(PickedFiles::class.java) { PickedFiles() }
    val retired = AtomicBoolean()
    context.onStop { retired.set(true) }
    return session.pick(checkNotNull(context.androidContext), policy, uris, retired)
}

private fun request(limit: Int): Intent {
    if (Build.VERSION.SDK_INT >= 33 ||
        Build.VERSION.SDK_INT >= 30 && SdkExtensions.getExtensionVersion(30) >= 2
    ) {
        val count = minOf(limit, MediaStore.getPickImagesMaxLimit())
        return Intent(MediaStore.ACTION_PICK_IMAGES).apply {
            if (count > 1) putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, count)
        }
    }
    // Older galleries can return one MediaStore item. Apply the same URI checks to both paths.
    return Intent(Intent.ACTION_PICK).setType("*/*")
        .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
}

/** The host can read app:/tmp URLs. Only the selected files live until the session ends. */
private class PickedFiles : AutoCloseable {
    private val worker = ThreadPoolExecutor(0, 1, 10L, TimeUnit.SECONDS, SynchronousQueue())
    private val files = mutableListOf<File>()

    suspend fun pick(
        context: Context,
        policy: ExactPhotoPickPolicy,
        uris: List<Uri>,
        retired: AtomicBoolean,
    ): List<PhotoAsset> = suspendCoroutine { reply ->
        worker.execute {
            reply.resumeWith(runCatching { stage(context, policy, uris, retired) })
        }
    }

    private fun stage(
        context: Context,
        policy: ExactPhotoPickPolicy,
        uris: List<Uri>,
        retired: AtomicBoolean,
    ): List<PhotoAsset> {
        fun current() = !retired.get() && !worker.isShutdown
        val selection = PhotoSelection(context.contentResolver, policy)
        val folder = File(context.cacheDir, "tmp")
        folder.mkdirs()
        val batch = mutableListOf<File>()
        try {
            val assets = uris.map { uri ->
                check(current()) { "Cancelled" }
                val (mime, kind) = selection.inspect(uri)
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"
                val file = File.createTempFile("picked-", ".$ext", folder)
                batch.add(file)
                selection.copyBounded(uri, file, ::current)
                PhotoAsset(id = "app:/tmp/${file.name}", kind = kind)
            }
            synchronized(files) {
                check(current()) { "Cancelled" }
                files.addAll(batch)
            }
            return assets
        } catch (error: Throwable) {
            batch.forEach { it.delete() }
            throw error
        }
    }

    override fun close() {
        worker.shutdownNow()
        synchronized(files) {
            files.forEach { it.delete() }
            files.clear()
        }
    }
}
