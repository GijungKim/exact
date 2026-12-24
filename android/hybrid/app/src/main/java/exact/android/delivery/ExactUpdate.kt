package exact.android

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import android.view.View
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val TAG = "ExactDelivery"
private const val FIRST_PIXEL = 1
private const val HEALTHY = 2
private const val SUSPEND = 3
private const val RESUME = 4
private const val CLEAN_EXIT = 5
private const val ABNORMAL_EXIT = 6
private const val METADATA_LIMIT = 1_048_576
private const val BUNDLE_LIMIT = 16_777_216

private object UpdateNative {
    @JvmStatic external fun open(config: ByteArray, path: ByteArray, inventory: ByteArray): Long
    @JvmStatic external fun status(handle: Long): Boolean
    @JvmStatic external fun asset(handle: Long, plan: Boolean): ByteArray
    @JvmStatic external fun catalogue(handle: Long, fonts: ByteArray, hasVectors: Boolean): ByteArray
    @JvmStatic external fun reject(handle: Long)
    @JvmStatic external fun lifecycle(handle: Long, event: Int, elapsed: Long)
    @JvmStatic external fun metadata(handle: Long, bytes: ByteArray): ByteArray
    @JvmStatic external fun blob(handle: Long, id: ByteArray, hash: ByteArray, bytes: ByteArray)
    @JvmStatic external fun activate(handle: Long, id: ByteArray)
    @JvmStatic external fun close(handle: Long)
}

// All handle operations, including teardown, use one serial executor. Only the
// session constructor runs on the rendering owner's thread. It claims both
// files from one pinned release, or retries a quarantined release's fallback.
internal class ExactUpdate {
    private val worker = ScheduledThreadPoolExecutor(1) { task -> Thread(task, "ExactDeliveryHost") }.apply {
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        removeOnCancelPolicy = true
    }
    @Volatile private var vectors: ByteArray? = null
    private var handle = 0L

    fun attach(renderer: ExactVectorRenderer) {
        renderer.activeCatalogue = { vectors }
    }

    // Android calls this handler before killing the process for an uncaught
    // Java exception. Bound the wait and always chain to the system handler.
    private var hook: Thread.UncaughtExceptionHandler? = null
    private var original: Thread.UncaughtExceptionHandler? = null

    private fun armCrashMarker() {
        val upstream = Thread.getDefaultUncaughtExceptionHandler() ?: return
        original = upstream
        val observer = Thread.UncaughtExceptionHandler { thread, failure ->
            try {
                worker.submit {
                    if (handle != 0L && !healthy && !suspended) event(ABNORMAL_EXIT)
                }.get(350, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                // Never replace an application failure with a delivery failure.
            } finally {
                upstream.uncaughtException(thread, failure)
            }
        }
        hook = observer
        Thread.setDefaultUncaughtExceptionHandler(observer)
    }

    private fun disarmCrashMarker() {
        if (hook != null && Thread.getDefaultUncaughtExceptionHandler() === hook) {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
        hook = null
        original = null
    }
    private var origin: URL? = null
    private var selected: Pair<ByteArray, ByteArray?>? = null
    private var windows = 0
    private val foreground get() = windows > 0
    private var suspended = false
    private var presented = false
    private var healthy = false
    private var fetched = false
    private var stability: ScheduledFuture<*>? = null

    private fun <T> call(block: () -> T): T {
        try {
            return worker.submit<T> { block() }.get()
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
    }

    private fun open(context: Context) {
        val config = context.assets.open("delivery.json").use { it.readBytes() }
        val inventory = context.assets.open("delivery-assets.json").use { it.readBytes() }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(config)
        val key = android.util.Base64.encodeToString(digest.digest(inventory),
            android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING)
        val dir = File(context.noBackupFilesDir, "exact-delivery/$key")
        val embedded = File(dir, "embedded")
        check(embedded.isDirectory || embedded.mkdirs())
        for (name in listOf("app.plan", "app.ibc")) {
            val file = AtomicFile(File(embedded, name))
            if (file.baseFile.isFile) continue
            val out = file.startWrite()
            try {
                context.assets.open(name).use { it.copyTo(out) }
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
        }
        val url = URL(JSONObject(config.decodeToString()).getString("origin"))
        handle = UpdateNative.open(config, dir.absolutePath.toByteArray(), inventory)
        check(handle != 0L)
        origin = url
    }

    @Synchronized
    fun boot(context: Context, start: (ByteArray, ByteArray?) -> Long): Long {
        val host = context as? ExactApplication ?: error("Android delivery requires ExactApplication")
        selected?.let { return start(it.first, it.second) }
        try {
            call { open(context) }
            while (call { UpdateNative.status(handle) }) {
                try {
                    val (plan, code) = call {
                        val assets = context.assets.list("").orEmpty()
                        val fonts = if ("font-stacks.json" in assets) {
                            context.assets.open("font-stacks.json").use { it.readBytes() }
                        } else ByteArray(0)
                        vectors = UpdateNative.catalogue(handle, fonts, "vectors.bin" in assets)
                        UpdateNative.asset(handle, true) to UpdateNative.asset(handle, false)
                    }
                    val session = start(plan, code)
                    check(session != 0L) { "Plan admission refused" }
                    selected = plan to code
                    call { armCrashMarker() }
                    Log.i(TAG, "Started verified update")
                    return session
                } catch (failure: Exception) {
                    Log.w(TAG, "Rejecting incompatible launch", failure)
                    vectors = null
                    host.discardRefusedLaunch()
                    call { UpdateNative.reject(handle) }
                }
            }
        } catch (failure: Exception) {
            Log.w(TAG, "Using bundled release", failure)
            call { release() }
        }
        val bytes = context.assets.open("app.plan").use { it.readBytes() }
        return start(bytes, null).also { if (it != 0L) selected = bytes to null }
    }

    private fun release() {
        disarmCrashMarker()
        val previous = handle
        handle = 0
        if (previous != 0L) UpdateNative.close(previous)
    }

    private fun event(code: Int): Boolean = try {
        UpdateNative.lifecycle(handle, code, SystemClock.elapsedRealtime())
        true
    } catch (e: IllegalStateException) {
        Log.w(TAG, "Lifecycle transition refused: $code", e)
        false
    }

    private fun arm() {
        if (!presented || !foreground || healthy || suspended || handle == 0L || stability != null) return
        if (!UpdateNative.status(handle)) fetch()
        stability = worker.schedule({
            stability = null
            if (foreground && !suspended && handle != 0L && event(HEALTHY)) {
                healthy = true
                disarmCrashMarker()
                if (UpdateNative.status(handle)) Log.i(TAG, "Healthy after stability window")
                fetch()
            }
        }, 31, TimeUnit.SECONDS)
    }

    fun rendered(view: View) {
        view.postOnAnimation {
            if (!worker.isShutdown) worker.execute {
                if (!presented && handle != 0L && !suspended) {
                    presented = event(FIRST_PIXEL)
                    arm()
                }
            }
        }
    }

    fun started() {
        worker.execute {
            windows++
            if (suspended && handle != 0L && event(RESUME)) suspended = false
            arm()
        }
    }

    fun stopped() {
        worker.execute {
            windows = (windows - 1).coerceAtLeast(0)
            if (foreground) return@execute
            stability?.cancel(false)
            stability = null
            if (handle != 0L && presented && !suspended) suspended = event(SUSPEND)
        }
    }

    fun close() {
        worker.execute {
            if (handle != 0L) {
                if (presented && !suspended) event(CLEAN_EXIT)
                release()
            }
        }
        worker.shutdown()
    }

    // No unverified URL from metadata is ever followed. Fetch only the
    // embedded origin and the verified digests requested by exact-delivery.
    private fun fetch() {
        val url = origin ?: return
        if (fetched) return
        fetched = true
        thread(name = "ExactDeliveryDownload") {
            try {
                val metadata = read(url, METADATA_LIMIT)
                val reply = call {
                    check(handle != 0L && foreground)
                    UpdateNative.metadata(handle, metadata)
                }
                val info = JSONObject(reply.decodeToString())
                val id = JSONObject().put("sequence", info.getLong("sequence"))
                    .put("manifest_sha256", info.getString("manifest_sha256"))
                    .toString().toByteArray()
                val missing = info.getJSONArray("missing_blobs")
                check(missing.length() <= 3) // Plan, app.ibc and the signed evolution.json for exact push.
                var left = BUNDLE_LIMIT
                for (i in 0 until missing.length()) {
                    val blob = missing.getJSONObject(i)
                    val hash = blob.getString("sha256")
                    val count = blob.getLong("bytes")
                    check(count in 1..left.toLong() && hash.matches(Regex("[0-9a-f]{64}")))
                    val bytes = read(URL(url, "blobs/$hash"), count.toInt())
                    check(bytes.size.toLong() == count)
                    left -= bytes.size
                    call {
                        check(handle != 0L && foreground)
                        UpdateNative.blob(handle, id, hash.toByteArray(), bytes)
                    }
                }
                call {
                    check(handle != 0L && foreground)
                    UpdateNative.activate(handle, id)
                }
                Log.i(TAG, "Ready on relaunch: release ${info.getLong("sequence")}")
            } catch (e: Exception) {
                Log.i(TAG, "Update unavailable: ${e.javaClass.simpleName} ${e.message?.take(120)}")
            }
        }
    }

    private fun read(url: URL, limit: Int): ByteArray {
        val http = url.openConnection() as HttpURLConnection
        try {
            http.connectTimeout = 5_000
            http.readTimeout = 10_000
            http.instanceFollowRedirects = false
            http.useCaches = false
            http.setRequestProperty("Accept-Encoding", "identity")
            check(http.responseCode == 200 && http.contentLengthLong <= limit)
            return http.inputStream.use { input ->
                val buffer = ByteArray(16_384)
                val result = ByteArrayOutputStream()
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    check(n <= limit - result.size())
                    result.write(buffer, 0, n)
                }
                result.toByteArray()
            }
        } finally {
            http.disconnect()
        }
    }
}
