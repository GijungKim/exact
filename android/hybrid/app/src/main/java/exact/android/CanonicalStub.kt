@file:Suppress("UNUSED_PARAMETER")
package exact.android

import android.graphics.Canvas

// SceneState always calls the factory. Inline it because the packager drops this file.
internal const val CANONICAL = false
internal typealias CanonicalPage = Unit

internal inline fun canonicalPage() {}
internal fun CanonicalPage.join(session: Long) {}
internal fun CanonicalPage.close() {}
internal fun CanonicalPage.draw(view: ExactCanvasView, canvas: Canvas, ground: Int) = false
