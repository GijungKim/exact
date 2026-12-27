package exact.local.camera

import android.Manifest.permission.CAMERA
import android.app.Activity
import android.app.Application
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.os.Bundle
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.ImageView
import exact.android.ExactModule
import exact.android.ExactModuleContext
import exact.android.ExactNativeEvents
import exact.android.ExactNativeFactory
import exact.android.ExactNativeInstance

suspend fun requestCamera(context: ExactModuleContext): Boolean = context.requestPermission(CAMERA)

fun exactModule(context: ExactModuleContext): ExactModule = object : ExactModule(context) {
    override val views = mapOf(
        "camera-preview" to ExactNativeFactory { owner, props, events ->
            Finder(owner.androidContext as Activity, events).apply { setProps(props) }
        },
    )
}

private class Finder(private val activity: Activity, events: ExactNativeEvents) :
    ExactNativeInstance(events), Application.ActivityLifecycleCallbacks {
    private val preview = TextureView(activity)
    private val photo = ImageView(activity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private var front: Boolean? = null
    private var camera: Capture? = null
    private var paused = false
    private var live = false
    private var closing = false
    private var restart = false
    override val view = object : FrameLayout(activity) {
        override fun onVisibilityAggregated(visible: Boolean) {
            super.onVisibilityAggregated(visible)
            if (visible) resume() else stop()
        }
    }

    init {
        view.addView(preview, -1, -1)
        view.addView(photo, -1, -1)
        activity.registerActivityLifecycleCallbacks(this)
    }

    override fun setProps(props: Map<String, String>) {
        val facing = props["front"]?.toBooleanStrict() ?: false
        if (front == facing) return
        front = facing
        stop()
        view.post { resume() }
    }

    private fun resume() {
        val facing = front ?: return
        if (paused || !view.isShown || camera != null || photo.drawable != null) return
        // Camera2 can keep the TextureView's surface until onClosed, even after
        // close() returns. A flip or quick retake must wait for the old lens.
        if (closing) {
            restart = true
            return
        }
        if (activity.checkSelfPermission(CAMERA) != PackageManager.PERMISSION_GRANTED) {
            events.event("unavailable", "Camera unavailable")
            return
        }
        events.event("phase", "starting")
        val current = Capture(preview, facing)
        camera = current
        preview.visibility = TextureView.VISIBLE
        current.start { ok ->
            if (camera !== current) return@start
            if (ok) {
                live = true
                events.event("phase", "live")
            } else {
                stop()
                events.event("unavailable", "Camera unavailable")
            }
        }
    }

    private fun stop() {
        live = false
        restart = false
        val previous = camera ?: return
        camera = null
        closing = true
        previous.close {
            closing = false
            if (restart) resume()
        }
        preview.visibility = TextureView.INVISIBLE
    }

    override fun command(name: String, arguments: Map<String, Any?>) {
        if (paused || !view.isShown) return
        when (name) {
            "shutter" -> {
                if (!live) return
                // The bitmap stores the texture. Apply the same crop as the live view.
                val pixels = preview.bitmap
                if (pixels == null) {
                    stop()
                    events.event("unavailable", "Camera unavailable")
                    return
                }
                val image = Bitmap.createBitmap(pixels.width, pixels.height, Bitmap.Config.ARGB_8888)
                Canvas(image).drawBitmap(pixels, preview.getTransform(Matrix()), null)
                photo.setImageBitmap(image)
                stop()
                events.event("phase", "review")
            }
            "retake" -> {
                photo.setImageDrawable(null)
                resume()
            }
            else -> super.command(name, arguments)
        }
    }

    override fun onActivityPaused(activity: Activity) {
        if (activity !== this.activity) return
        paused = true
        photo.visibility = ImageView.INVISIBLE
        stop()
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity !== this.activity) return
        paused = false
        photo.visibility = ImageView.VISIBLE
        resume()
    }

    override fun destroy() {
        activity.unregisterActivityLifecycleCallbacks(this)
        front = null
        stop()
        photo.setImageDrawable(null)
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
