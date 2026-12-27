// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.http.ContentStreamProvider
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import java.io.IOException
import java.io.InputStream

/**
 * A value that the S3 client may read until [takeBack].
 *
 * When the store answers with an error, the client reads that answer with an XML parser that each thread keeps. The
 * parser still knows the answer, and through it the request with its body, long after the move has ended. So the body
 * must not know the value for ever: two such threads filled the heap.
 */
internal class LentValue(
    value: ByteArray,
) : ContentStreamProvider {
    @Volatile
    private var value: ByteArray? = value

    fun takeBack() {
        value = null
    }

    /** From the start each time: the client asks again when it repeats the request. */
    override fun newStream(): InputStream =
        object : InputStream() {
            private var next = 0

            private fun lent() = value ?: throw IOException("the move has ended, its value is no longer here")

            override fun read(): Int = lent().let { if (next < it.size) it[next++].toInt() and 0xff else -1 }

            override fun read(
                into: ByteArray,
                offset: Int,
                length: Int,
            ): Int {
                if (length == 0) return 0
                val from = lent()
                val count = minOf(length, from.size - next)
                if (count <= 0) return -1
                from.copyInto(into, offset, next, next + count)
                next += count
                return count
            }

            override fun available(): Int = value?.let { it.size - next } ?: 0
        }
}

/** Stores [value], and lets it go when the call has ended, whatever its end was. */
internal fun S3Client.putValue(
    request: PutObjectRequest,
    value: ByteArray,
) {
    val lent = LentValue(value)
    try {
        putObject(request, RequestBody.fromContentProvider(lent, value.size.toLong(), request.contentType()))
    } finally {
        lent.takeBack()
    }
}
