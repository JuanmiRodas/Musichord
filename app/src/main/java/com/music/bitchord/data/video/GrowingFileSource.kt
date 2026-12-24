package com.music.bitchord.data.video

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile

/** BitChord Audio: a file played while it downloads: a read past what has arrived waits for it. */
@OptIn(UnstableApi::class)
class GrowingFileSource(private val file: ThemeFiles.Growing) : BaseDataSource(false) {
    class Factory(private val file: ThemeFiles.Growing) : DataSource.Factory {
        override fun createDataSource(): DataSource = GrowingFileSource(file)
    }

    private var uri: Uri? = null
    private var input: RandomAccessFile? = null
    private var at = 0L
    private var end = Long.MAX_VALUE

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        input = file.open()
        at = dataSpec.position
        val total = file.total
        end = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> at + dataSpec.length
            total > 0 -> total
            else -> Long.MAX_VALUE
        }
        transferStarted(dataSpec)
        return if (end == Long.MAX_VALUE) C.LENGTH_UNSET.toLong() else (end - at).coerceAtLeast(0L)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (at >= end) return C.RESULT_END_OF_INPUT
        val n = readGrowing(file, input ?: throw IOException("closed"), at, buffer, offset, minOf(length.toLong(), end - at).toInt())
        if (n < 0) return C.RESULT_END_OF_INPUT
        at += n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        val open = input ?: return
        input = null
        uri = null
        open.close()
        transferEnded()
    }
}

/** Up to [length] bytes of [file] from [at], once some have arrived; -1 at its end. */
internal fun readGrowing(file: ThemeFiles.Growing, input: RandomAccessFile, at: Long, buffer: ByteArray, offset: Int, length: Int): Int {
    while (file.got <= at) {
        // Looked at before the last bytes are counted again: they may have come in between.
        val ended = file.ended
        val failed = file.failed
        if (file.got > at) break
        if (ended) return -1
        if (failed) throw IOException("the download was cut short")
        try {
            Thread.sleep(40)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        }
    }
    input.seek(at)
    return input.read(buffer, offset, minOf(length.toLong(), file.got - at).toInt())
}
