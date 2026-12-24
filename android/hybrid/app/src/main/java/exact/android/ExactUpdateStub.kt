package exact.android

import android.content.Context
import android.view.View

// R8 removes this adapter when delivery is absent.
internal class ExactUpdate {
    inline fun boot(context: Context, start: (ByteArray, ByteArray?) -> Long): Long {
        return start(context.assets.open("app.plan").use { it.readBytes() }, null)
    }

    fun attach(renderer: ExactVectorRenderer) = Unit
    fun started() = Unit
    fun stopped() = Unit
    fun rendered(view: View) = Unit
    fun close() = Unit
}
