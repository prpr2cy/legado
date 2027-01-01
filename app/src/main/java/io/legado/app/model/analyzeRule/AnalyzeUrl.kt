package io.legado.app.model.analyzeRule

import android.annotation.SuppressLint
import android.util.Base64
import androidx.annotation.Keep
import cn.hutool.core.util.HexUtil
import com.bumptech.glide.load.model.GlideUrl
import com.script.SimpleBindings
import com.script.rhino.RhinoScriptEngine
import io.legado.app.constant.AppConst.UA_NAME
import io.legado.app.constant.AppPattern
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.CacheManager
import io.legado.app.help.ConcurrentRateLimiter
import io.legado.app.help.JsExtensions
import io.legado.app.help.config.AppConfig
import io.legado.app.help.glide.GlideHeaders
import io.legado.app.help.http.*
import io.legado.app.help.http.CookieManager.mergeCookies
import io.legado.app.utils.*
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

@Suppress("unused", "MemberVisibilityCanBePrivate")
@Keep
@SuppressLint("DefaultLocale")
class AnalyzeUrl(
    val mUrl: String,
    val key: String? = null,
    val page: Int? = null,
    val speakText: String? = null,
    val speakSpeed: Int? = null,
    var baseUrl: String = "",
    private val source: BaseSource? = null,
    private val ruleData: RuleDataInterface? = null,
    private val chapter: BookChapter? = null,
    headerMapF: Map<String, String>? = null
) : JsExtensions {
    companion object {
        val paramPattern: Pattern = Pattern.compile("\\s*,\\s*(?=\\{)")
        private val pagePattern = Pattern.compile("<(.*?)>")
        // Cronet 场景下用的 ip 缓存
        val customIp by lazy { ConcurrentHashMap<String, String>() }

        @JvmStatic
        @JvmOverloads
        fun build(
            url: String,
            source: BaseSource? = null,
            headerMap: Map<String, String>? = null
        ): AnalyzeUrl {
            return AnalyzeUrl(url, source = source, headerMapF = headerMap)
        }
    }

    var ruleUrl = ""
        private set
    var url: String = ""
        private set
    var body: String? = null
        private set
    var type: String? = null
        private set
    val headerMap = LinkedHashMap<String, String>()
    private var urlNoQuery: String = ""
    private var encodedQuery: String? = null
    private var encodedForm: String? = null
    private var charset: String? = null
    private var method = RequestMethod.GET
    private var proxy: String? = null
    private var retry: Int = 0
    private var ignoreHeader: Boolean = false
    private var useWebView: Boolean = false
    private var webJs: String? = null
    private var dnsIp: String? = null
    private var isWebUrl: Boolean = false
    private val enabledCookieJar = source?.enabledCookieJar ?: false
    private val domain: String
    private val rateLimiter = ConcurrentRateLimiter(source)

    // 服务器ID
    var serverID: Long? = null
        private set

    init {
        val urlMatcher = paramPattern.matcher(baseUrl)
        if (urlMatcher.find()) baseUrl = baseUrl.substring(0, urlMatcher.start())
        (headerMapF ?: source?.getHeaderMap(true))?.let {
            headerMap.putAll(it)
            if (it.containsKey("proxy")) {
                proxy = it["proxy"]
                headerMap.remove("proxy")
            }
        }
        initUrl()
        domain = NetworkUtils.getSubDomain(source?.getKey() ?: url)
    }

    /**
     * 处理url
     */
    fun initUrl() {
        ruleUrl = mUrl
        //执行@js,<js></js>
        analyzeJs()
        //替换参数
        replaceKeyPageJs()
        //处理URL
        analyzeUrl()
        //处理webJs的URL
        if (isWebUrl == true) {
            analyzeUrl()
            isWebUrl = false
        }
    }

    /**
     * 执行@js,<js></js>
     */
    private fun analyzeJs() {
        var start = 0
        val jsMatcher = AppPattern.JS_PATTERN.matcher(ruleUrl)
        var result = ruleUrl
        while (jsMatcher.find()) {
            if (jsMatcher.start() > start) {
                ruleUrl.substring(start, jsMatcher.start()).trim().let {
                    if (it.isNotEmpty()) {
                        result = it.replace("@result", result)
                    }
                }
            }
            result = evalJS(jsMatcher.group(2) ?: jsMatcher.group(1), result).toString()
            start = jsMatcher.end()
        }
        if (ruleUrl.length > start) {
            ruleUrl.substring(start).trim().let {
                if (it.isNotEmpty()) {
                    result = it.replace("@result", result)
                }
            }
        }
        ruleUrl = result
    }

    /**
     * 替换关键字,页数,JS
     */
    private fun replaceKeyPageJs() { //先替换内嵌规则再替换页数规则，避免内嵌规则中存在大于小于号时，规则被切错
        //js
        if (ruleUrl.contains("{{") && ruleUrl.contains("}}")) {
            val analyze = RuleAnalyzer(ruleUrl) //创建解析
            //替换所有内嵌{{js}}
            val url = analyze.innerRule("{{", "}}") {
                val jsEval = evalJS(it) ?: ""
                when {
                    jsEval is String -> jsEval
                    jsEval is Double && jsEval % 1.0 == 0.0 -> String.format("%.0f", jsEval)
                    else -> jsEval.toString()
                }
            }
            if (url.isNotEmpty()) ruleUrl = url
        }
        //page
        page?.let {
            val matcher = pagePattern.matcher(ruleUrl)
            while (matcher.find()) {
                val pages = matcher.group(1)!!.split(",")
                ruleUrl = if (page < pages.size) {
                    ruleUrl.replace(matcher.group(), pages[page - 1].trim { it <= ' ' })
                } else {
                    ruleUrl.replace(matcher.group(), pages.last().trim { it <= ' ' })
                }
            }
        }
    }

    /**
     * 解析Url
     */
    private fun analyzeUrl() {
        //replaceKeyPageJs已经替换掉额外内容，此处url是基础形式，可以直接切首个‘,’之前字符串。
        val currentUrl = if (isWebUrl == true) url else ruleUrl
        val urlMatcher = paramPattern.matcher(currentUrl)
        val urlNoOption =
            if (urlMatcher.find()) currentUrl.substring(0, urlMatcher.start()) else currentUrl
        url = NetworkUtils.getAbsoluteURL(baseUrl, urlNoOption)
        NetworkUtils.getBaseUrl(url)?.let {
            baseUrl = it
        }
        if (urlNoOption.length != currentUrl.length) {
            GSON.fromJsonObject<UrlOption>(currentUrl.substring(urlMatcher.end())).getOrNull()
                ?.let { option ->
                    ignoreHeader = option.ignoreHeader()
                    if (ignoreHeader == true) {
                        headerMap.clear()
                        headerMap[UA_NAME] = AppConfig.userAgent
                    }
                    option.getMethod()?.let {
                        method = when (it.uppercase()) {
                            "POST" -> RequestMethod.POST
                            "HEAD" -> RequestMethod.HEAD
                            "PUT" -> RequestMethod.PUT
                            "DELETE" -> RequestMethod.DELETE
                            "PATCH" -> RequestMethod.PATCH
                            else -> RequestMethod.GET
                        }
                    }
                    option.getHeaderMap()?.forEach { entry ->
                        headerMap[entry.key.toString()] = entry.value.toString()
                    }
                    option.getBody()?.let {
                        body = it
                    }
                    type = option.getType()
                    charset = option.getCharset()
                    retry = option.getRetry()
                    useWebView = option.useWebView()
                    webJs = option.getWebJs()
                    dnsIp = option.getDnsIp()
                    option.getJs()?.let { jsStr ->
                        evalJS(jsStr, url)?.toString()?.let {
                            if (it.isAbsUrl() || it.isDataUrl()) {
                                url = it
                                isWebUrl = true
                            }
                        }
                    }
                    serverID = option.getServerID()
                }
        }
        urlNoQuery = url
        when (method) {
            RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH -> {
                body?.let {
                    if (!it.isJson() && !it.isXml() && headerMap["Content-Type"].isNullOrEmpty()) {
                        analyzeFields(it)
                    }
                }
            }
            RequestMethod.DELETE -> {
                if (body == null) {
                    val pos = url.indexOf('?')
                    if (pos != -1) {
                        analyzeQuery(url.substring(pos + 1))
                        urlNoQuery = url.substring(0, pos)
                    }
                } else {
                    body?.let {
                        if (!it.isJson() && !it.isXml() && headerMap["Content-Type"].isNullOrEmpty()) {
                            analyzeFields(it)
                        }
                    }
                }
            }

            else -> {
                val pos = url.indexOf('?')
                if (pos != -1) {
                    analyzeQuery(url.substring(pos + 1))
                    urlNoQuery = url.substring(0, pos)
                }
            }
        }
    }

    /**
     * 编码 form 体（POST/PUT/PATCH/DELETE 的 body）
     */
    private fun analyzeFields(fieldsTxt: String) {
        encodedForm = encodeParams(fieldsTxt, charset, false)
    }

    /**
     * 编码 query（GET/HEAD/DELETE 的 URL query）
     */
    private fun analyzeQuery(query: String) {
        encodedQuery = encodeParams(query, charset, true)
    }

    /**
     * 逐字符扫描编码，支持：
     * - 多值：a=1&a=2
     * - 无值：b（保留无 = 号）
     * - 空值：c=（保留 = 号）
     * - 空段：a=1&&b
     */
    private fun encodeParams(
        params: String,
        charsetName: String?,
        isQuery: Boolean
    ): String {
        val checkEncoded = charsetName.isNullOrEmpty()
        val charsetObj: Charset? = when {
            charsetName.isNullOrEmpty() -> Charsets.UTF_8
            charsetName == "escape" -> null
            else -> Charset.forName(charsetName)
        }
        val len = params.length
        val sb = StringBuilder()
        var pos = 0
        while (pos <= len) {
            if (sb.isNotEmpty()) {
                sb.append("&")
            }
            var ampOffset = params.indexOf("&", pos)
            if (ampOffset == -1) {
                ampOffset = len
            }
            val eqOffset = params.indexOf("=", pos)
            val key: String
            val value: String?
            if (eqOffset == -1 || eqOffset > ampOffset) {
                key = params.substring(pos, ampOffset)
                value = null
            } else {
                key = params.substring(pos, eqOffset)
                value = params.substring(eqOffset + 1, ampOffset)
            }
            sb.appendEncoded(key, checkEncoded, charsetObj)
            if (value != null) {
                sb.append("=")
                sb.appendEncoded(value, checkEncoded, charsetObj)
            }
            pos = ampOffset + 1
        }
        return sb.toString()
            }

    private fun StringBuilder.appendEncoded(
        value: String,
        checkEncoded: Boolean,
        charset: Charset?
    ) {
        if (checkEncoded && NetworkUtils.hasUrlEncoded(value)) {
            append(value)
        } else if (charset == null) {
            append(EncoderUtils.escape(value))
        } else {
            append(urlEncode(value, charset))
        }
    }

    /**
     * URLEncoder.encode 默认保留 A-Za-z0-9-._*，空格 → "+"，其余 → "%XX"。
     * 这里把 URL 常见字符替换回原样
     * 1. "+" → "%20"（空格，先做）
     * 2. "%2B" → "+"（字面值 +，后做，避免被第 1 步吃掉）
     *
     * 故意不替换 "%25"(%)、"%"26(&)、"%3D"(=)，避免破坏 query 结构。
     */
    private fun urlEncode(value: String, charset: Charset): String {
        return URLEncoder.encode(value, charset.name())
            .replace("+", "%20")
            .replace("%2B", "+")
            .replace("%21", "!")
            .replace("%24", "$")
            .replace("%27", "'")
            .replace("%28", "(")
            .replace("%29", ")")
            .replace("%2C", ",")
            .replace("%2F", "/")
            .replace("%3A", ":")
            .replace("%3B", ";")
            .replace("%3F", "?")
            .replace("%40", "@")
            .replace("%5B", "[")
            .replace("%5D", "]")
            .replace("%5E", "^")
            .replace("%60", "`")
            .replace("%7B", "{")
            .replace("%7C", "|")
            .replace("%7D", "}")
    }

    /**
     * 手动解析 dnsIp（"1.2.3.4,5.6.7.8"）为 InetAddress 列表
     */
    private fun parseIps(dnsIp: String): List<InetAddress>? {
        return try {
            dnsIp.split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { InetAddress.getByName(it) }
                .takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        }
    }


    /**
     * 按 dnsIp 创建自定义 client
     */
    private fun getClient(): OkHttpClient {
        val client = getProxyClient(proxy)
        if (dnsIp == null) return client
        // Cronet 走 interceptor，通过 customIp 传 IP
        if (AppConfig.isCronet) {
            customIp[urlNoQuery] = dnsIp!!
        }
        val ips = parseIps(dnsIp!!)
        return client.newBuilder().run {
            dns(object: Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    return ips ?: Dns.SYSTEM.lookup(hostname)
                }
            })
            build()
        }
    }

    /**
     * 配置 HTTP 方法
     */
    private fun Request.Builder.setHttpMethod() {
        when (method) {
            RequestMethod.POST -> {
                url(urlNoQuery)
                val contentType = headerMap["Content-Type"]
                val body = body
                if (!encodedForm.isNullOrEmpty() || body.isNullOrBlank()) {
                    postForm(encodedForm ?: "")
                } else if (!contentType.isNullOrBlank()) {
                    post(body!!.toRequestBody(contentType.toMediaType()))
                } else {
                    postJson(body!!)
                }
            }

            RequestMethod.PUT -> {
                url(urlNoQuery)
                val contentType = headerMap["Content-Type"]
                val body = body
                if (!encodedForm.isNullOrEmpty() || body.isNullOrBlank()) {
                    putForm(encodedForm ?: "")
                } else if (!contentType.isNullOrBlank()) {
                    put(body!!.toRequestBody(contentType.toMediaType()))
                } else {
                    putJson(body!!)
                }
            }

            RequestMethod.PATCH -> {
                url(urlNoQuery)
                val contentType = headerMap["Content-Type"]
                val body = body
                if (!encodedForm.isNullOrEmpty() || body.isNullOrBlank()) {
                    patchForm(encodedForm ?: "")
                } else if (!contentType.isNullOrBlank()) {
                    patch(body!!.toRequestBody(contentType.toMediaType()))
                } else {
                    patchJson(body!!)
                }
            }

            RequestMethod.DELETE -> {
                val contentType = headerMap["Content-Type"]
                val body = body
                if (body == null && encodedQuery.isNullOrEmpty()) {
                    delete(urlNoQuery)
                } else if (body == null && !encodedQuery.isNullOrEmpty()) {
                    delete(urlNoQuery, encodedQuery)
                } else if (!encodedForm.isNullOrEmpty() || body.isNullOrBlank()) {
                    url(urlNoQuery)
                    deleteForm(encodedForm ?: "")
                } else if (!contentType.isNullOrBlank()) {
                    url(urlNoQuery)
                    delete(body!!.toRequestBody(contentType.toMediaType()))
                } else {
                    url(urlNoQuery)
                    deleteJson(body!!)
                }
            }

            RequestMethod.HEAD -> {
                head(urlNoQuery, encodedQuery)
            }

            else -> get(urlNoQuery, encodedQuery)
        }
    }

    /**
     * 执行JS
     */
    fun evalJS(jsStr: String, result: Any? = null): Any? {
        val bindings = SimpleBindings()
        bindings["java"] = this
        bindings["baseUrl"] = baseUrl
        bindings["cookie"] = CookieStore
        bindings["cache"] = CacheManager
        bindings["page"] = page
        bindings["key"] = key
        bindings["speakText"] = speakText
        bindings["speakSpeed"] = speakSpeed
        bindings["book"] = ruleData as? Book
        bindings["source"] = source
        bindings["result"] = result
        val context = RhinoScriptEngine.getScriptContext(bindings)
        val scope = RhinoScriptEngine.getRuntimeScope(context)
        source?.getShareScope()?.let {
            scope.prototype = it
        }
        return RhinoScriptEngine.eval(jsStr, scope)
    }

    fun put(key: String, value: String): String {
        chapter?.putVariable(key, value)
            ?: ruleData?.putVariable(key, value)
        return value
    }

    fun get(key: String): String {
        when (key) {
            "bookName" -> (ruleData as? Book)?.let {
                return it.name
            }

            "title" -> chapter?.let {
                return it.title
            }
        }
        return chapter?.getVariable(key)?.takeIf { it.isNotEmpty() }
            ?: ruleData?.getVariable(key)?.takeIf { it.isNotEmpty() }
            ?: ""
    }

    /**
     * 访问网站,返回StrResponse
     */
    suspend fun getStrResponseAwait(
        jsStr: String? = null,
        sourceRegex: String? = null,
        useWebView: Boolean = true,
        skipRateLimit: Boolean = false
    ): StrResponse {
        if (type != null) {
            return StrResponse(url, HexUtil.encodeHexStr(getByteArrayAwait()))
        }
        if (skipRateLimit) {
            return StrResponseAwait(jsStr, sourceRegex, useWebView)
        }
        rateLimiter.withLimit {
            return StrResponseAwait(jsStr, sourceRegex, useWebView)
        }
    }

    suspend fun StrResponseAwait(
        jsStr: String? = null,
        sourceRegex: String? = null,
        useWebView: Boolean = true
    ): StrResponse {
        if (ignoreHeader != true) {
            setCookie()
        }
        val startTime = System.currentTimeMillis()
        val strResponse: StrResponse
        try {
            if (this.useWebView && useWebView
                && (method == RequestMethod.GET || method == RequestMethod.POST)) {

                strResponse = when (method) {
                    RequestMethod.POST -> {
                        val res = getClient().newCallStrResponse(retry) {
                            addHeaders(headerMap)
                            url(urlNoQuery)
                            if (!encodedForm.isNullOrEmpty() || body.isNullOrBlank()) {
                                postForm(encodedForm ?: "")
                            } else {
                                postJson(body)
                            }
                        }
                        BackstageWebView(
                            url = res.url,
                            html = res.body,
                            tag = source?.getKey(),
                            javaScript = webJs ?: jsStr,
                            sourceRegex = sourceRegex,
                            headerMap = headerMap
                        ).getStrResponse()
                    }

                    else -> BackstageWebView(
                        url = url,
                        tag = source?.getKey(),
                        javaScript = webJs ?: jsStr,
                        sourceRegex = sourceRegex,
                        headerMap = headerMap
                    ).getStrResponse()
                }
            } else {
                strResponse = getClient().newCallStrResponse(retry) {
                    addHeaders(headerMap)
                    setHttpMethod()
                }.let {
                    val isXml = it.raw.body?.contentType()?.toString()
                        ?.matches(AppPattern.xmlContentTypeRegex) == true
                    if (isXml && it.body?.trim()?.startsWith("<?xml", true) == false) {
                        StrResponse(it.raw, "<?xml version=\"1.0\"?>" + it.body)
                    } else it
                }
            }
            val connectionTime = System.currentTimeMillis() - startTime
            strResponse.putCallTime(connectionTime.toInt())
            return strResponse
        } catch (e: Exception) {
            return StrResponse(url, e.message)
        }
    }

    @JvmOverloads
    fun getStrResponse(
        jsStr: String? = null,
        sourceRegex: String? = null,
        useWebView: Boolean = true
    ): StrResponse {
        return runBlocking {
            getStrResponseAwait(jsStr, sourceRegex, useWebView)
        }
    }

    /**
     * 访问网站,返回Response
     */
    suspend fun getResponseAwait(): Response {
        rateLimiter.withLimit {
            if (ignoreHeader != true) {
                setCookie()
            }
            return getClient().newCallResponse(retry) {
                addHeaders(headerMap)
                setHttpMethod()
            }
        }
    }

    fun getResponse(): Response {
        return runBlocking {
            getResponseAwait()
        }
    }

    private fun getByteArrayIfDataUri(): ByteArray? {
        @Suppress("RegExpRedundantEscape")
        val dataUriFindResult = AppPattern.dataUriRegex.find(urlNoQuery)
        if (dataUriFindResult != null) {
            val dataUriBase64 = dataUriFindResult.groupValues[1]
            return Base64.decode(dataUriBase64, Base64.DEFAULT)
        }
        return null
    }

    /**
     * 访问网站,返回ByteArray
     */
    suspend fun getByteArrayAwait(): ByteArray {
        getByteArrayIfDataUri()?.let {
            return it
        }
        return getResponseAwait().body!!.bytes()
    }

    fun getByteArray(): ByteArray {
        return runBlocking {
            getByteArrayAwait()
        }
    }

    /**
     * 访问网站,返回InputStream
     */
    suspend fun getInputStreamAwait(): InputStream {
        getByteArrayIfDataUri()?.let {
            return ByteArrayInputStream(it)
        }
        return getResponseAwait().body!!.byteStream()
    }

    fun getInputStream(): InputStream {
        return runBlocking {
            getInputStreamAwait()
        }
    }

    /**
     * 上传文件
     */
    suspend fun upload(fileName: String, file: Any, contentType: String): StrResponse {
        return getProxyClient(proxy).newCallStrResponse(retry) {
            url(urlNoQuery)
            val bodyMap = GSON.fromJsonObject<HashMap<String, Any>>(body).getOrNull()!!
            bodyMap.forEach { entry ->
                if (entry.value.toString() == "fileRequest") {
                    bodyMap[entry.key] = mapOf(
                        Pair("fileName", fileName),
                        Pair("file", file),
                        Pair("contentType", contentType)
                    )
                }
            }
            postMultipart(type, bodyMap)
        }
    }

    /**
     * 设置cookie 优先级
     * urlOption临时cookie > 数据库cookie
     */
    private fun setCookie() {
        val cookie = kotlin.run {
            /* 每次调用getXX cookieJar已经保存过了
            if (enabledCookieJar) {
                val key = "${domain}_cookieJar"
                CacheManager.getFromMemory(key)?.let {
                    return@run it
                }
            }
            */
            CookieStore.getCookie(domain)
        }
        if (cookie.isNotEmpty()) {
            mergeCookies(cookie, headerMap["Cookie"])?.let {
                headerMap.put("Cookie", it)
            }
        }
        if (enabledCookieJar) {
            headerMap[CookieManager.cookieJarHeader] = "1"
        } else {
            headerMap.remove(CookieManager.cookieJarHeader)
        }
    }

    /**
     * 保存cookieJar中的cookie在访问结束时就保存,不等到下次访问
     */
    private fun saveCookie() {
        //书源启用保存cookie时 添加内存中的cookie到数据库
        if (enabledCookieJar) {
            val key = "${domain}_cookieJar"
            CacheManager.getFromMemory(key)?.let {
                if (it is String) {
                    CookieStore.replaceCookie(domain, it)
                    CacheManager.deleteMemory(key)
                }
            }
        }
    }

    /**
     *获取处理过阅读定义的urlOption和cookie的GlideUrl
     */
    fun getGlideUrl(): GlideUrl {
        if (ignoreHeader != true) {
            setCookie()
        }
        return GlideUrl(url, GlideHeaders(headerMap))
    }

    fun getUserAgent(): String {
        return headerMap.get(UA_NAME, true) ?: AppConfig.userAgent
    }

    fun isPost(): Boolean {
        return method == RequestMethod.POST
    }

    override fun getSource(): BaseSource? {
        return source
    }

    data class UrlOption(
        private var method: String? = null,
        private var charset: String? = null,
        private var headers: Any? = null,
        private var body: Any? = null,
        /**
         * 源Url
         **/
        private var origin: String? = null,
        /**
         * 重试次数
         **/
        private var retry: Int? = null,
        /**
         * 类型
         **/
        private var type: String? = null,
        /**
        * 是否忽略 source 请求头
        **/
        private var ignore: Any? = null,
        /**
         * 是否使用webView
         **/
        private var webView: Any? = null,
        /**
         * webView中执行的js
         **/
        private var webJs: String? = null,
        /**
         * 自定义的域名ip
         **/
        private var dnsIp: String? = null,
        /**
         * 解析完url参数时执行的js
         * 执行结果会赋值给url
         */
        private var js: String? = null,
        /**
         * 服务器id
         */
        private var serverID: Long? = null
    ) {
        fun setMethod(value: String?) {
            method = if (value.isNullOrBlank()) null else value
        }

        fun getMethod(): String? = method

        fun setCharset(value: String?) {
            charset = if (value.isNullOrBlank()) null else value
        }

        fun getCharset(): String? = charset

        fun setOrigin(value: String?) {
            origin = if (value.isNullOrBlank()) null else value
        }

        fun getOrigin(): String? = origin

        fun setRetry(value: String?) {
            retry = if (value.isNullOrEmpty()) null else value.toIntOrNull()
        }

        fun getRetry(): Int = retry ?: 0

        fun setType(value: String?) {
            type = if (value.isNullOrBlank()) null else value
        }

        fun getType(): String? = type

        fun ignoreHeader(boolean: Boolean) {
            ignore = if (boolean) true else null
        }

        fun ignoreHeader(): Boolean {
            return when (ignore) {
                true, "true" -> true // 忽略 source 请求头
                else -> false
            }
        }

        fun useWebView(boolean: Boolean) {
            webView = if (boolean) true else null
        }

        fun useWebView(): Boolean {
            return when (webView) {
                true, "true" -> true
                else -> false
            }
        }

        fun setHeaders(value: String?) {
            headers = if (value.isNullOrBlank()) {
                null
            } else {
                GSON.fromJsonObject<Map<String, Any>>(value).getOrNull()
            }
        }

        fun getHeaderMap(): Map<*, *>? {
            return when (val value = headers) {
                is Map<*, *> -> value
                is String -> GSON.fromJsonObject<Map<String, Any>>(value).getOrNull()
                else -> null
            }
        }

        fun setBody(value: String?) {
            body = when {
                value.isNullOrBlank() -> null
                value.isJsonObject() -> GSON.fromJsonObject<Map<String, Any>>(value).getOrNull()
                value.isJsonArray() -> GSON.fromJsonArray<Map<String, Any>>(value).getOrNull()
                else -> value
            }
        }

        fun getBody(): String? {
            return body?.let {
                if (it is String) it else GSON.toJson(it)
            }
        }

        fun setWebJs(value: String?) {
            webJs = if (value.isNullOrBlank()) null else value
        }

        fun getWebJs(): String? = webJs

        fun setDnsIp(value: String?) {
            dnsIp = if (value.isNullOrBlank()) null else value
        }

        fun getDnsIp(): String? = dnsIp

        fun setJs(value: String?) {
            js = if (value.isNullOrBlank()) null else value
        }

        fun getJs(): String? = js

        fun setServerID(value: String?) {
            serverID = if (value.isNullOrBlank()) null else value.toLong()
        }

        fun getServerID(): Long? = serverID
    }

}