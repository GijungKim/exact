package exact.android

import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.util.Log
import java.io.File
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** An image takes longer than a link. Keep later launches behind it, even across turns. */
open class ShareActivity : CaptureActivity() {
    private val waiting = ArrayDeque<() -> Unit>()
    internal var encoding = false

    internal fun inLaunchOrder(launch: () -> Unit) {
        if (encoding) waiting.addLast(launch) else launch()
    }

    internal fun finishShare() {
        encoding = false
        while (!encoding) (waiting.removeFirstOrNull() ?: break).invoke()
    }
}

private class ShareCanvas(bitmap: Bitmap) : Canvas(bitmap) {
    var complete = true
}

/** Only a missing image that would paint into the picture can spoil it. */
@Suppress("DEPRECATION")
internal fun Canvas.missingShareImage(width: Float, height: Float) {
    if (this is ShareCanvas && !quickReject(0f, 0f, width, height, Canvas.EdgeType.AA)) complete = false
}

private fun ExactCanvasView.canDraw(node: SceneNode): Boolean {
    if (node.kind == KIND_FIELD || node.kind == KIND_VIDEO || node.kind == KIND_FRAME ||
        node.kind == KIND_NATIVE_VIEW || NATIVE_CONTROLS && node.nativeControl) return false
    for (id in node.children) {
        val child = scene.nodeById(id) ?: return false
        if (!child.isDialogRoot && !child.unseen && !child.isCovered && !canDraw(child)) return false
    }
    return true
}

/** Draw this element at its own origin. No pixels from the page or its other views enter the bitmap. */
internal fun ExactCanvasView.sharePicture(node: SceneNode, remaining: Long): Bitmap {
    check(isCanvasTargetLive(scene, node.id, node.generation, renderRootOverride, released = true))
    val (x, y) = scene.origin(node)
    // The root of a long page can extend beyond the view that displays it.
    check(x * density < width && y * density < height && x + node.shownWidth > 0 && y + node.shownHeight > 0)
    check(scene.isInView(node, x, y))
    check(!scene.anyAbove(node) { gestureTransform(it.id).drawnOpacity(it.opacity) <= 0f })
    val width = node.shownWidth * density
    val height = node.shownHeight * density
    val w = width.roundToInt()
    val h = height.roundToInt()
    check(w > 0 && h > 0 && w.toLong() * h <= remaining && canDraw(node))
    val picture = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    try {
        val canvas = ShareCanvas(picture)
        withLooks {
            drawNodeBody(canvas, node, width, height, childrenCanCache = false, childCacheDepth = 1, suppressVideoPunch = true)
        }
        check(canvas.complete)
        return picture
    } catch (failure: Throwable) {
        picture.recycle()
        throw failure
    }
}

/** Use a private folder outside the three app:/ roots. No path comes from the request. */
private fun ExactActivity.savePictures(pictures: List<Bitmap>, send: Intent): List<File> {
    val folder = File(cacheDir, "exact-share")
    check(folder.mkdirs() || folder.isDirectory)
    val expired = System.currentTimeMillis() - 3_600_000L
    folder.listFiles()?.forEach { if (it.lastModified() < expired) it.delete() }
    val files = pictures.map { File(folder, "${UUID.randomUUID()}.png") }
    try {
        val streams = ArrayList<Uri>()
        for ((i, file) in files.withIndex()) {
            file.outputStream().use { check(pictures[i].compress(Bitmap.CompressFormat.PNG, 100, it)) }
            streams.add(Uri.parse("content://$packageName.exact-share/${file.name}"))
        }
        send.type = "image/png"
        if (streams.size == 1) {
            send.putExtra(Intent.EXTRA_STREAM, streams.first())
        } else {
            send.action = Intent.ACTION_SEND_MULTIPLE
            send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, streams)
        }
        val clip = ClipData("picture", arrayOf("image/png"), ClipData.Item(streams.first()))
        for (i in 1 until streams.size) clip.addItem(ClipData.Item(streams[i]))
        send.clipData = clip
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return files
    } catch (failure: Throwable) {
        files.forEach { it.delete() }
        throw failure
    }
}

private fun refused() = Log.w("Exact", "Share refused. Choose visible elements that Android can draw together.")

internal fun ExactActivity.sharePictures(header: String, send: Intent, current: () -> Boolean) {
    val pictures = mutableListOf<Bitmap>()
    val drawn = runCatching {
        val ids = header.split(',')
        check(ids.first().toLong() == scene.revision && ids.size in 2..17)
        // At most 32 MiB of ARGB pixels for the entire request.
        var remaining = 8L * 1024 * 1024
        for (i in 1 until ids.size) {
            val node = checkNotNull(scene.nodeById(ids[i].toInt()))
            val view = dialogHost.sheetCanvasFor(node) ?: canvasView
            check(view.isShown && dialogHost.isExposed(view.renderRootOverride))
            val bitmap = view.sharePicture(node, remaining)
            pictures.add(bitmap)
            remaining -= bitmap.width.toLong() * bitmap.height
        }
    }
    if (drawn.isFailure) {
        pictures.forEach(Bitmap::recycle)
        refused()
        return
    }
    encoding = true
    thread(name = "ExactShare") {
        val saved = runCatching { savePictures(pictures, send) }
        pictures.forEach(Bitmap::recycle)
        postOwnerResult {
            if (current()) {
                if (saved.isSuccess) showShareSheet(send) else refused()
            } else if (saved.isSuccess) {
                thread(name = "ExactShareCleanup") {
                    saved.getOrThrow().forEach { it.delete() }
                    postOwnerResult { finishShare() }
                }
                return@postOwnerResult
            }
            finishShare()
        }
    }
}
