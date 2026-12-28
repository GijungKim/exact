package exact.android

import android.content.Intent
import android.util.Log

typealias ShareActivity = CaptureActivity
internal inline fun ExactActivity.inLaunchOrder(launch: () -> Unit) = launch()

@Suppress("UNUSED_PARAMETER")
internal inline fun ExactActivity.sharePictures(pictures: String, send: Intent, current: () -> Boolean) {
    Log.w("Exact", "Share refused. This app shares text and links only.")
}

@Suppress("UNUSED_PARAMETER")
internal inline fun android.graphics.Canvas.missingShareImage(width: Float, height: Float) {}
