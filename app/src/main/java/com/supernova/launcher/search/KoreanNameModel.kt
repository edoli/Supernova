package com.supernova.launcher.search

import android.content.Context
import android.util.LruCache
import com.supernova.launcher.runLogged
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import org.tensorflow.lite.Interpreter

internal class KoreanNameModel(context: Context) {
    private val assets = context.assets
    private val cache = LruCache<String, List<String>>(CACHE_SIZE)
    private val model by lazy {
        runLogged("load Korean app name model") {
            val weights = assets.openFd(MODEL_ASSET).use { asset ->
                asset.createInputStream().use { stream ->
                    stream.channel.map(FileChannel.MapMode.READ_ONLY, asset.startOffset, asset.length)
                }
            }
            Inference(weights)
        }.getOrNull()
    }

    // The catalog calls this during its background scans. LiteRT shares the buffers.
    @Synchronized
    fun names(title: String): List<String> {
        cache.get(title)?.let { return it }
        val tokens = KoreanNameCodec.encode(title)
        val names = tokens?.let { input ->
            runLogged("generate Korean app names") { model?.transcribe(input).orEmpty() }.getOrNull()
        }.orEmpty()
        cache.put(title, names)
        return names
    }

    private class Inference(weights: ByteBuffer) {
        private val runner = Interpreter(weights, Interpreter.Options().setNumThreads(1))
        private val input = buffer(KoreanNameCodec.INPUT_SIZE).asIntBuffer()
        private val output = buffer(KoreanNameCodec.INPUT_SIZE * KoreanNameCodec.OUTPUT_WIDTH).asFloatBuffer()
        private val logits = FloatArray(output.capacity())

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
