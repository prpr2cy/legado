package io.legado.app.help.http

import io.legado.app.utils.EncodingDetect
import io.legado.app.utils.GSON
import io.legado.app.utils.Utf8BomUtils
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

suspend fun OkHttpClient.newCallResponse(
    retry: Int = 0,
    builder: Request.Builder.() -> Unit
): Response {
    val requestBuilder = Request.Builder()
    requestBuilder.apply(builder)
    var response: Response? = null
    for (i in 0..retry) {
        response = newCall(requestBuilder.build()).await()
        if (response.isSuccessful) {
            return response
        }
    }
    return response!!
}

suspend fun OkHttpClient.newCallResponseBody(
    retry: Int = 0,
    builder: Request.Builder.() -> Unit
): ResponseBody {
    return newCallResponse(retry, builder).let {
        it.body ?: throw IOException(it.message)
    }
}

suspend fun OkHttpClient.newCallStrResponse(
    retry: Int = 0,
    builder: Request.Builder.() -> Unit
): StrResponse {
    return newCallResponse(retry, builder).let {
        StrResponse(it, it.body?.text() ?: it.message)
    }
}

suspend fun Call.await(): Response = suspendCancellableCoroutine { block ->

    block.invokeOnCancellation {
        cancel()
    }

    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            block.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            block.resume(response)
        }
    })
}

fun ResponseBody.text(encode: String? = null): String {
    return unCompress {
        val responseBytes = Utf8BomUtils.removeUTF8BOM(it.readBytes())
        var charsetName: String? = encode

        charsetName?.let {
            return@unCompress String(responseBytes, Charset.forName(charsetName))
        }

        contentType()?.charset()?.let { charset ->
            return@unCompress String(responseBytes, charset)
        }

        charsetName = EncodingDetect.getHtmlEncode(responseBytes)
        return@unCompress String(responseBytes, Charset.forName(charsetName))
    }
}

fun <T> ResponseBody.unCompress(success: (inputStream: InputStream) -> T): T {
    if (contentType() == "application/zip".toMediaType()) {
        return byteStream().use { byteStream ->
            ZipInputStream(byteStream).use {
                it.nextEntry ?: throw IOException("Empty ZIP archive")
                success(it)
            }
        }
    }
    return byteStream().use(success)
}

fun Request.Builder.addHeaders(headers: Map<String, String>) {
    headers.forEach {
        addHeader(it.key, it.value)
    }
}

fun Request.Builder.get(url: String, queryMap: Map<String, String>, encoded: Boolean = false) {
    val httpBuilder = url.toHttpUrl().newBuilder()
    queryMap.forEach {
        if (encoded) {
            httpBuilder.addEncodedQueryParameter(it.key, it.value)
        } else {
            httpBuilder.addQueryParameter(it.key, it.value)
        }
    }
    url(httpBuilder.build())
}

fun Request.Builder.postForm(form: Map<String, String>, encoded: Boolean = false) {
    val formBody = FormBody.Builder()
    form.forEach {
        if (encoded) {
            formBody.addEncoded(it.key, it.value)
        } else {
            formBody.add(it.key, it.value)
        }
    }
    post(formBody.build())
}

fun Request.Builder.postMultipart(type: String?, form: Map<String, Any>) {
    val multipartBody = MultipartBody.Builder()
    type?.let {
        multipartBody.setType(type.toMediaType())
    }
    form.forEach {
        when (val value = it.value) {
            is Map<*, *> -> {
                val fileName = value["fileName"] as String
                val file = value["file"]
                val mediaType = (value["contentType"] as? String)?.toMediaType()
                val requestBody = when (file) {
                    is File -> file.asRequestBody(mediaType)
                    is ByteArray -> file.toRequestBody(mediaType)
                    is String -> file.toRequestBody(mediaType)
                    else -> GSON.toJson(file).toRequestBody(mediaType)
                }
                multipartBody.addFormDataPart(it.key, fileName, requestBody)
            }

            else -> multipartBody.addFormDataPart(it.key, it.value.toString())
        }
    }
    post(multipartBody.build())
}

private val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()
private val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()

fun Request.Builder.get(url: String, query: String? = null, encoded: Boolean = true) {
    val httpBuilder = url.toHttpUrl().newBuilder()
    if (!query.isNullOrEmpty()) {
        if (encoded) {
            httpBuilder.encodedQuery(query)
        } else {
            httpBuilder.query(query)
        }
    }
    url(httpBuilder.build())
    get()
}

fun Request.Builder.head(url: String, query: String? = null, encoded: Boolean = true) {
    val httpBuilder = url.toHttpUrl().newBuilder()
    if (!query.isNullOrEmpty()) {
        if (encoded) {
            httpBuilder.encodedQuery(query)
        } else {
            httpBuilder.query(query)
        }
    }
    url(httpBuilder.build())
    head()
}

fun Request.Builder.delete(url: String, query: String? = null, encoded: Boolean = true) {
    val httpBuilder = url.toHttpUrl().newBuilder()
    if (!query.isNullOrEmpty()) {
        if (encoded) {
            httpBuilder.encodedQuery(query)
        } else {
            httpBuilder.query(query)
        }
    }
    url(httpBuilder.build())
    delete()
}

fun Request.Builder.postForm(form: String?, encoded: Boolean = true) {
    post((form ?: "").toRequestBody(FORM_MEDIA_TYPE))
}

fun Request.Builder.putForm(form: String?, encoded: Boolean = true) {
    put((form ?: "").toRequestBody(FORM_MEDIA_TYPE))
}

fun Request.Builder.patchForm(form: String?, encoded: Boolean = true) {
    patch((form ?: "").toRequestBody(FORM_MEDIA_TYPE))
}

fun Request.Builder.deleteForm(form: String?, encoded: Boolean = true) {
    delete((form ?: "").toRequestBody(FORM_MEDIA_TYPE))
}

fun Request.Builder.postJson(json: String?) {
    json?.let { post(it.toRequestBody(JSON_MEDIA_TYPE)) }
}

fun Request.Builder.putJson(json: String?) {
    json?.let { put(it.toRequestBody(JSON_MEDIA_TYPE)) }
}

fun Request.Builder.patchJson(json: String?) {
    json?.let { patch(it.toRequestBody(JSON_MEDIA_TYPE)) }
}

fun Request.Builder.deleteJson(json: String?) {
    json?.let { delete(it.toRequestBody(JSON_MEDIA_TYPE)) }
}