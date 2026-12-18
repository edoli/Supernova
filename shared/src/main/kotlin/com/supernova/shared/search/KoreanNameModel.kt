package com.supernova.shared.search

import android.content.Context
import android.util.LruCache
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.coroutines.cancellation.CancellationException
import org.tensorflow.lite.Interpreter

internal interface KoreanNameSource : Closeable {
    fun names(title: String): List<String>
}

internal class KoreanNameModel(context: Context, private val report: (String, Throwable) -> Unit = { _, _ -> }) :
    KoreanNameSource {
    private val assets = context.assets
    private val cache = LruCache<String, List<String>>(CACHE_SIZE)
    private var model: Lazy<Inference?>? = lazy {
        attempt("load Korean app name model") {
            val weights = assets.openFd(MODEL_ASSET).use { asset ->
                asset.createInputStream().use { stream ->
                    stream.channel.map(FileChannel.MapMode.READ_ONLY, asset.startOffset, asset.length)
                }
            }
            Inference(weights)
        }
    }

    private inline fun <T> attempt(action: String, operation: () -> T): T? =
        runCatching(operation).onFailure {
            if (it is CancellationException) throw it
            report(action, it)
        }.getOrNull()

    // The catalog calls this during its background scans. LiteRT shares the buffers.
    @Synchronized
    override fun names(title: String): List<String> {
        val current = checkNotNull(model) { "Korean name model is closed" }
        cache.get(title)?.let { return it }
        val tokens = KoreanNameCodec.encode(title)
        val names = tokens?.let { input ->
            attempt("generate Korean app names") { current.value?.transcribe(input).orEmpty() }
        }.orEmpty()
        cache.put(title, names)
        return names
    }

    // Drop the buffers too. Closing an unused model must not initialize LiteRT.
    @Synchronized
    override fun close() {
        val current = model ?: return
        model = null
        cache.evictAll()
        if (current.isInitialized()) current.value?.close()
    }

    private class Inference(weights: ByteBuffer) : Closeable {
        private val input = buffer(KoreanNameCodec.INPUT_SIZE).asIntBuffer()
        private val output = buffer(KoreanNameCodec.INPUT_SIZE * KoreanNameCodec.OUTPUT_WIDTH).asFloatBuffer()
        private val logits = FloatArray(output.capacity())
        private val runner = Interpreter(weights, Interpreter.Options().setNumThreads(1))

        override fun close() = runner.close()

        fun transcribe(tokens: IntArray): List<String> {
            input.clear()
            input.put(tokens)
            while (input.hasRemaining()) input.put(0)
            input.rewind()
            output.clear()
            runner.run(input, output)
            output.rewind()
            output.get(logits, 0, tokens.size * KoreanNameCodec.OUTPUT_WIDTH)
            return KoreanNameCodec.decode(logits, tokens.size)
        }

        private fun buffer(size: Int): ByteBuffer =
            ByteBuffer.allocateDirect(size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
    }

    private companion object {
        const val CACHE_SIZE = 1024
        const val MODEL_ASSET = "english_to_korean.tflite"
    }
}
