package com.iptvapi.core

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Port of the iptv-oss addition `utils/oss_uploader.py` (+ `oss_env.py`): once
 * an update has exported its result files, upload `result.txt` / `result.m3u`
 * to Aliyun OSS with a V1 signature (HMAC-SHA1).
 *
 * Settings come from `config/oss.ini`, section `[oss]` — the same file the
 * iptv-oss container reads — so an existing oss.ini can be reused unchanged.
 * Uploads are best effort: every failure is reported through the caller's
 * reporter and never propagates, so a failed upload cannot break an update.
 */
object Oss {
    const val CONFIG_FILE = "config/oss.ini"
    const val DEFAULT_TXT_CONTENT_TYPE = "text/plain; charset=utf-8"
    const val DEFAULT_M3U_CONTENT_TYPE = "audio/x-mpegurl"

    /** Values of `config/oss.ini` with the uploader's defaults applied. */
    class Config(values: Map<String, String>) {
        val enabled = values["enabled"]?.trim()?.lowercase() in setOf("1", "true", "yes", "on")
        val accessKeyId = values["access_key_id"].orEmpty()
        val accessKeySecret = values["access_key_secret"].orEmpty()
        val bucket = values["bucket"].orEmpty()
        val endpoint = normalizeEndpoint(values["endpoint"].orEmpty())
        val prefix = values["prefix"].orEmpty().let { if (it.isNotEmpty() && !it.endsWith("/")) "$it/" else it }
        val objectName = values["object_name"].orEmpty().trim().trim('/').ifEmpty { "result" }
        /** `none` / `inherit` / `-` mean "inherit the bucket ACL" (no header is sent). */
        val acl = values["acl"].orEmpty().trim().let {
            if (it.lowercase() in setOf("none", "inherit", "-")) "" else it.ifEmpty { "public-read" }
        }
        val timeout = values["timeout"]?.trim()?.toIntOrNull() ?: 30
        val contentTypeTxt = values["content_type_txt"].orEmpty().ifEmpty { DEFAULT_TXT_CONTENT_TYPE }
        val contentTypeM3u = values["content_type_m3u"].orEmpty().ifEmpty { DEFAULT_M3U_CONTENT_TYPE }
        /** Optional override of the uploaded txt file (default: the configured result file). */
        val localTxt = values["local_txt"].orEmpty()

        /** The settings that must be present before anything can be uploaded. */
        val missing: List<String>
            get() = listOf("access_key_id", "access_key_secret", "bucket", "endpoint").filter {
                when (it) {
                    "access_key_id" -> accessKeyId.isEmpty()
                    "access_key_secret" -> accessKeySecret.isEmpty()
                    "bucket" -> bucket.isEmpty()
                    else -> endpoint.isEmpty()
                }
            }
    }

    /** Endpoint host without scheme and without trailing slash (`oss-cn-hangzhou.aliyuncs.com`). */
    fun normalizeEndpoint(raw: String): String = raw.trim().let { if (it.contains("://")) it.substringAfter("://") else it }.trimEnd('/')

    /** `config/oss.ini` → settings; the `[oss]` section, or the only section of the file. */
    fun parseConfig(text: String): Config {
        val sections = Ini.parse(text)
        val values = sections["oss"] ?: (if (sections.size == 1) sections.values.first() else null)
        return Config(values ?: emptyMap())
    }

    fun loadConfig(file: File): Config? = FileTools.readText(file)?.let { parseConfig(it) }

    fun canonicalOssHeaders(headers: Map<String, *>): String {
        val normalized = LinkedHashMap<String, String>()
        for ((key, value) in headers) normalized[key.toString().lowercase()] = value.toString()
        return normalized.filterKeys { it.startsWith("x-oss-") }.toSortedMap().entries.joinToString("") { "${it.key}:${it.value}\n" }
    }

    class Signing(val canonicalHeaders: String, val canonicalResource: String, val stringToSign: String)

    fun buildStringToSign(
        method: String,
        contentMd5: String,
        contentType: String,
        date: String,
        ossHeaders: Map<String, *>,
        bucket: String,
        key: String
    ): Signing {
        val canonicalHeaders = canonicalOssHeaders(ossHeaders)
        val canonicalResource = "/$bucket/$key"
        val stringToSign = listOf(method, contentMd5, contentType, date).joinToString("\n") + "\n" + canonicalHeaders + canonicalResource
        return Signing(canonicalHeaders, canonicalResource, stringToSign)
    }

    /** OSS V1 signature: Base64(HMAC-SHA1(secret, string_to_sign)). */
    fun signString(secret: String, stringToSign: String): String {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA1"))
        return okio.ByteString.of(*mac.doFinal(stringToSign.toByteArray(Charsets.UTF_8))).base64()
    }

    /** Python `urllib.parse.quote(key, safe='/')`. */
    fun quoteKey(key: String): String {
        val sb = StringBuilder()
        for (b in key.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xff
            val ch = c.toChar()
            val plain = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '.' || ch == '-' || ch == '~' || ch == '/'
            if (plain) sb.append(ch) else sb.append('%').append(String.format(Locale.US, "%02X", c))
        }
        return sb.toString()
    }

    /** Public base URL of the bucket (virtual hosted style). */
    fun publicBaseUrl(config: Config): String = "https://${config.bucket}.${config.endpoint}/"

    /** Where objects are uploaded to; tests point this at a local server. */
    internal var uploadUrl: (Config) -> String = { publicBaseUrl(it) }

    private fun gmtDate(): String =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }.format(Date())

    class Reply(val code: Int, val body: String)

    /** PUT one object with the OSS V1 `Authorization` header. Throws on network errors. */
    fun putObject(
        client: OkHttpClient,
        baseUrl: String,
        bucket: String,
        key: String,
        content: ByteArray,
        contentType: String,
        accessKeyId: String,
        accessKeySecret: String,
        acl: String,
        timeoutSec: Int
    ): Reply {
        val date = gmtDate()
        val ossHeaders = LinkedHashMap<String, String>()
        if (acl.isNotEmpty()) ossHeaders["x-oss-object-acl"] = acl
        val signature = signString(accessKeySecret, buildStringToSign("PUT", "", contentType, date, ossHeaders, bucket, key).stringToSign)
        val request = Request.Builder().url(baseUrl + quoteKey(key))
            .header("Date", date)
            .header("Content-Type", contentType)
            .header("Authorization", "OSS $accessKeyId:$signature")
            .apply { ossHeaders.forEach { (name, value) -> header(name, value) } }
            .put(content.toRequestBody(contentType.toMediaTypeOrNull()))
            .build()
        val call = client.newBuilder()
            .callTimeout(timeoutSec.coerceAtLeast(1).toLong(), TimeUnit.SECONDS)
            .readTimeout(timeoutSec.coerceAtLeast(1).toLong(), TimeUnit.SECONDS)
            .build()
            .newCall(request)
        call.execute().use { response -> return Reply(response.code, response.body?.string().orEmpty()) }
    }

    fun parseError(text: String): Pair<String, String> {
        val code = Regex("<Code>([^<]*)</Code>").find(text)?.groupValues?.get(1) ?: ""
        val message = Regex("<Message>([^<]*)</Message>").find(text)?.groupValues?.get(1) ?: ""
        return code to message
    }

    private fun report(reporter: Reporter?, level: String, event: String, message: String, data: Map<String, Any?>) {
        when (level) {
            "warning" -> reporter?.warning(event, message, phase = "output", data = data)
            "error" -> reporter?.error(event, message, phase = "output", data = data)
            else -> reporter?.info(event, message, phase = "output", data = data)
        }
    }

    /**
     * Upload the result txt / m3u. Returns the same status map as the
     * original: `disabled`, `config_incomplete`, `ok`, `partial`, `failed`.
     */
    fun uploadResults(
        config: Config,
        reporter: Reporter?,
        client: OkHttpClient,
        resultTxt: File,
        baseUrl: String = uploadUrl(config)
    ): Map<String, Any?> {
        if (!config.enabled) return mapOf("status" to "disabled")
        val missing = config.missing
        if (missing.isNotEmpty()) {
            report(reporter, "warning", "oss.config_incomplete", "OSS upload skipped, missing config: ${missing.joinToString(", ")}", mapOf("missing" to missing))
            return mapOf("status" to "config_incomplete", "missing" to missing)
        }
        val txtPath = config.localTxt.takeIf { it.isNotEmpty() }?.let { Env.paths.resolve(it) } ?: resultTxt
        val m3uPath = File(txtPath.parentFile, txtPath.nameWithoutExtension + ".m3u")
        val uploads = listOf(
            Triple(txtPath, "${config.prefix}${config.objectName}.txt", config.contentTypeTxt),
            Triple(m3uPath, "${config.prefix}${config.objectName}.m3u", config.contentTypeM3u)
        )
        val uploaded = ArrayList<String>()
        val failed = ArrayList<String>()
        for ((localPath, key, contentType) in uploads) {
            if (!localPath.isFile) {
                report(reporter, "warning", "oss.local_file_missing", "OSS upload skipped, file not found: ${localPath.path}", mapOf("path" to localPath.path))
                failed.add(key)
                continue
            }
            val payload = try {
                localPath.readBytes()
            } catch (e: Exception) {
                report(
                    reporter, "error", "oss.local_read_failed", "OSS upload failed, cannot read ${localPath.path}: $e",
                    mapOf("path" to localPath.path, "error_type" to e::class.simpleName)
                )
                failed.add(key)
                continue
            }
            try {
                val reply = putObject(
                    client, baseUrl, config.bucket, key, payload, contentType,
                    config.accessKeyId, config.accessKeySecret, config.acl, config.timeout
                )
                if (reply.code == 200) {
                    uploaded.add(key)
                    report(
                        reporter, "info", "oss.uploaded", "OSS uploaded $key (${payload.size} bytes)",
                        mapOf("object" to key, "bucket" to config.bucket, "endpoint" to config.endpoint, "size" to payload.size)
                    )
                } else {
                    val (code, message) = parseError(reply.body)
                    val detail = listOf(reply.code.toString(), code, message).filter { it.isNotEmpty() }.joinToString(" ")
                    report(
                        reporter, "error", "oss.upload_rejected", "OSS upload rejected for $key: $detail",
                        mapOf("object" to key, "status_code" to reply.code, "error_code" to code)
                    )
                    failed.add(key)
                }
            } catch (e: Exception) {
                report(
                    reporter, "error", "oss.upload_exception", "OSS upload failed for $key: $e",
                    mapOf("object" to key, "error_type" to e::class.simpleName)
                )
                failed.add(key)
            }
        }
        val status = when {
            failed.isNotEmpty() && uploaded.isNotEmpty() -> "partial"
            failed.isNotEmpty() -> "failed"
            else -> "ok"
        }
        return mapOf("status" to status, "uploaded" to uploaded, "failed" to failed)
    }

    /** After-run hook: read `config/oss.ini` and upload. Best effort, never throws. */
    fun upload(reporter: Reporter?, client: OkHttpClient): Map<String, Any?> = try {
        val config = loadConfig(Env.paths.resolve(CONFIG_FILE)) ?: Config(emptyMap())
        uploadResults(config, reporter, client, Env.paths.resolve(Env.config.finalFile))
    } catch (_: Exception) {
        mapOf("status" to "error")
    }

    /** `{enabled, txt_url, m3u_url}` for the dashboard (same shape as the iptv-oss `/api/status`). */
    fun statusInfo(config: Config?): Map<String, Any?> {
        val active = config?.takeIf { it.enabled && it.bucket.isNotEmpty() && it.endpoint.isNotEmpty() }
        val base = active?.let { publicBaseUrl(it) } ?: ""
        fun url(extension: String) = if (active == null) "" else "$base${active.prefix}${active.objectName}$extension"
        return mapOf("enabled" to base.isNotEmpty(), "txt_url" to url(".txt"), "m3u_url" to url(".m3u"))
    }
}
