package dev.nanochat.ai.wiki

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

/** Zlib compression and bounded decompression helpers for article bodies. */
object WikiCodec {
    const val MAX_DECOMPRESSED_BYTES = 8 * 1024 * 1024
    private const val BUFFER_SIZE = 8192

    fun compress(text: String): ByteArray {
        val input = text.toByteArray(StandardCharsets.UTF_8)
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        val out = ByteArrayOutputStream(minOf(input.size, 65536))
        val buffer = ByteArray(BUFFER_SIZE)
        try {
            deflater.setInput(input)
            deflater.finish()
            while (!deflater.finished()) {
                val count = deflater.deflate(buffer)
                if (count > 0) {
                    out.write(buffer, 0, count)
                } else if (deflater.needsInput()) {
                    break
                }
            }
        } finally {
            deflater.end()
        }
        return out.toByteArray()
    }

    fun decompress(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val inflater = Inflater()
        val out = ByteArrayOutputStream(minOf(bytes.size * 3, 65536))
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0
        try {
            inflater.setInput(bytes)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count > 0) {
                    total += count
                    if (total > MAX_DECOMPRESSED_BYTES) {
                        throw IllegalStateException("Decompressed article exceeds $MAX_DECOMPRESSED_BYTES bytes.")
                    }
                    out.write(buffer, 0, count)
                } else {
                    if (inflater.needsDictionary() || inflater.needsInput()) break
                }
            }
        } catch (e: DataFormatException) {
            throw IllegalStateException("Corrupt compressed article body.", e)
        } finally {
            inflater.end()
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }
}
