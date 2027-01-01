package io.legado.app.help.http

import com.github.luben.zstd.ZstdInputStream
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.internal.http.promisesBody
import okio.buffer
import okio.source
import org.brotli.dec.BrotliInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

object DecompressInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val requestBuilder = request.newBuilder()

        var transparentDecompress = false
        if (request.header("Accept-Encoding") == null && request.header("Range") == null) {
            transparentDecompress = true
            requestBuilder.header("Accept-Encoding", "gzip, deflate, br")
        }

        val response = chain.proceed(requestBuilder.build())
        val body = response.body

        if (!transparentDecompress || !response.promisesBody() || body == ResponseBody.EMPTY) {
            return response
        }

        val encodings = response.headers["Content-Encoding"]
            .orEmpty()
            .lowercase()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "identity" }
            .reversed()

        if (encodings.isEmpty()) return response

        try {
            var input: InputStream = body.byteStream()
            for (enc in encodings) {
                input = when (enc) {
                    "gzip" -> GZIPInputStream(input)
                    "deflate" -> InflaterInputStream(input, Inflater(true))
                    "br" -> BrotliInputStream(input)
                    "zstd" -> ZstdInputStream(input)
                    else -> return response
                }
            }

            return response.newBuilder()
                .removeHeader("Content-Encoding")
                .removeHeader("Content-Length")
                .body(input.source().buffer().asResponseBody(body.contentType(), -1))
                .build()
        } catch (e: IOException) {
            throw IOException("Decompress failed: ${e.message}", e)
        }
    }
}