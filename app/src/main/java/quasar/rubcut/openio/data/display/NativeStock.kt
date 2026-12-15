package quasar.rubcut.openio.data.display

import android.content.Context
import android.util.Log
import java.io.File
import java.util.zip.ZipFile

/**
 * JNI entry point to the stock io.sdk renderers.
 *
 * Copies the firmware's libraries into the app's private code cache, where
 * Android's classloader namespace permits dlopen. The native side calls
 * `PadsSpectrogram` / `WaveSpectrogram` /
 * `BricksSpectrogram` draw functions, so the panel shows exactly what the
 * Station draws. Every call is defensive: if the library is missing or the
 * device rejects the mapping we simply fall back to the Kotlin renderer.
 */
object NativeStock {
    const val PIXELS = 25 * 16

    private var loadAttempted = false
    private var libraryLoaded = false
    @Volatile var isReady = false
        private set
    private var initAttempted = false

    @Synchronized
    fun prepare(context: Context, apkPath: String): Boolean {
        if (initAttempted) return isReady
        initAttempted = true
        val directory = runCatching {
            val cache = File(context.codeCacheDir, "stock-renderer").apply { mkdirs() }
            ZipFile(apkPath).use { zip ->
                for (name in listOf("libiconv.so", "libglib.so", "libtflite.so", "libquasar_daemons.so")) {
                    val entry = checkNotNull(zip.getEntry("lib/arm64-v8a/$name"))
                    val file = File(cache, name)
                    val stamp = File(cache, "$name.crc")
                    if (file.length() != entry.size || !stamp.exists() || stamp.readText() != entry.crc.toString()) {
                        val temporary = File(cache, "$name.tmp")
                        zip.getInputStream(entry).use { input -> temporary.outputStream().use { input.copyTo(it) } }
                        check(temporary.length() == entry.size && temporary.renameTo(file))
                        stamp.writeText(entry.crc.toString())
                    }
                }
            }
            cache.absolutePath
        }.onFailure { Log.w("QuasarNative", "Stock renderer cache unavailable", it) }.getOrNull() ?: return false
        if (!loadAttempted) {
            loadAttempted = true
            libraryLoaded = runCatching { System.loadLibrary("quasar_native") }.isSuccess
        }
        if (!libraryLoaded) return false
        isReady = runCatching { nativeStockInit(directory) }.getOrDefault(false)
        return isReady
    }

    fun render(style: Int, ip: IntArray, fp: FloatArray, levels: FloatArray, out: FloatArray): Boolean {
        if (!isReady) return false
        return runCatching { nativeStockRender(style, ip, fp, levels, out) }.getOrDefault(false)
    }

    private external fun nativeStockInit(apkPath: String): Boolean

    private external fun nativeStockRender(
        style: Int,
        ip: IntArray,
        fp: FloatArray,
        levels: FloatArray,
        out: FloatArray,
    ): Boolean
}
