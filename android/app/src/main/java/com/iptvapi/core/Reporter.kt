package com.iptvapi.core

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Port of upstream `utils/reporting.py` (Reporter) and `utils/artifacts.py`
 * (ArtifactWriter): structured events for the UI/HTTP API, a rotating text
 * log (`log.log`) and a JSON Lines companion (`runtime.jsonl`).
 */
class Reporter(
    private val callback: ((Map<String, Any?>) -> Unit)? = null,
    logFile: File? = null,
    jsonlFile: File? = null
) {
    @Volatile
    var runId: String? = null

    private class ProgressState(val description: String, val total: Int, val phase: String?) {
        var completed = 0
        var lastPercent = -10
        var lastEmit = System.nanoTime()
    }

    private val lock = Any()
    private val progress = LinkedHashMap<String, ProgressState>()
    private val listeners = CopyOnWriteArrayList<(Map<String, Any?>) -> Unit>()
    private val fileSink: RuntimeFileSink? = if (logFile != null && jsonlFile != null) RuntimeFileSink(logFile, jsonlFile) else null

    fun addListener(listener: (Map<String, Any?>) -> Unit) = listeners.add(listener)
    fun removeListener(listener: (Map<String, Any?>) -> Unit) = listeners.remove(listener)

    fun bindRun(id: String?) {
        runId = id
    }

    fun emit(level: String, event: String, message: String, phase: String? = null, data: Map<String, Any?> = emptyMap()) {
        val payload = LinkedHashMap<String, Any?>()
        payload["event"] = event
        payload["message"] = redactUrlsInText(message).trim()
        payload["level"] = level.uppercase()
        payload["run_id"] = runId
        payload["phase"] = phase
        payload["timestamp"] = timestamp()
        payload["data"] = sanitize(data)
        synchronized(lock) {
            fileSink?.write(payload)
        }
        callback?.let { runCatching { it(payload) } }
        for (listener in listeners) {
            runCatching { listener(payload) }
        }
    }

    fun info(event: String, message: String, phase: String? = null, data: Map<String, Any?> = emptyMap()) =
        emit("INFO", event, message, phase, data)

    fun warning(event: String, message: String, phase: String? = null, data: Map<String, Any?> = emptyMap()) =
        emit("WARNING", event, message, phase, data)

    fun error(event: String, message: String, phase: String? = null, data: Map<String, Any?> = emptyMap()) =
        emit("ERROR", event, message, phase, data)

    fun startProgress(key: String, description: String, total: Int, phase: String? = null) {
        synchronized(lock) { progress[key] = ProgressState(description, maxOf(0, total), phase) }
        info(
            "progress.started", "$description  0/${maxOf(0, total)}", phase,
            mapOf("progress_key" to key, "current" to 0, "total" to maxOf(0, total))
        )
    }

    fun updateProgress(key: String, completed: Int, status: String = "", metrics: Map<String, Any?> = emptyMap()) {
        val data = LinkedHashMap<String, Any?>()
        val state: ProgressState
        val percent: Int
        val due: Boolean
        synchronized(lock) {
            val st = progress[key] ?: return
            st.completed = completed.coerceIn(0, st.total)
            state = st
            percent = if (st.total > 0) st.completed * 100 / st.total else 100
            val now = System.nanoTime()
            due = percent >= 100 || percent - st.lastPercent >= 10 || (now - st.lastEmit) / 1e9 >= 30
            if (due) {
                st.lastPercent = percent
                st.lastEmit = now
            }
            data["progress_key"] = key
            data["current"] = st.completed
            data["total"] = st.total
            data.putAll(metrics)
        }
        val message = "${state.description}  ${state.completed}/${state.total} ($percent%)" + (if (status.isNotEmpty()) "  $status" else "")
        // Sparse in the log files (10% / 30s), but always delivered to live listeners (UI).
        if (due) emit("INFO", "progress.updated", message, state.phase, data)
        else dispatchLive("progress.updated", message, state.phase, data)
    }

    private fun dispatchLive(event: String, message: String, phase: String?, data: Map<String, Any?>) {
        val payload = LinkedHashMap<String, Any?>()
        payload["event"] = event
        payload["message"] = message
        payload["level"] = "INFO"
        payload["run_id"] = runId
        payload["phase"] = phase
        payload["timestamp"] = timestamp()
        payload["data"] = sanitize(data)
        callback?.let { runCatching { it(payload) } }
        for (listener in listeners) {
            runCatching { listener(payload) }
        }
    }

    fun finishProgress(key: String, status: String = "", metrics: Map<String, Any?> = emptyMap()) {
        val state = synchronized(lock) { progress.remove(key) } ?: return
        val data = LinkedHashMap<String, Any?>()
        data["progress_key"] = key
        data["current"] = state.total
        data["total"] = state.total
        data["status"] = status
        data.putAll(metrics)
        emit("INFO", "progress.finished", "${state.description}  ${state.total}/${state.total}" + (if (status.isNotEmpty()) "  $status" else ""), state.phase, data)
    }

    fun summary(title: String, metrics: List<Pair<String, Any?>>, outputs: List<Pair<String, String>>? = null, phase: String? = "complete") {
        info(
            "run.summary", title, phase,
            mapOf(
                "metrics" to metrics.associate { it.first to it.second },
                "outputs" to (outputs ?: emptyList()).associate { it.first to it.second }
            )
        )
    }

    fun stopProgress() {
        synchronized(lock) { progress.clear() }
    }

    fun close() {
        stopProgress()
        synchronized(lock) { fileSink?.close() }
    }

    companion object {
        private val SENSITIVE_KEY = Regex("(?:token|auth|authorization|secret|signature|password|passwd|expires?|(?:^|[_-])key(?:$|[_-]))", RegexOption.IGNORE_CASE)
        private val URL_IN_TEXT = Regex("(?:https?|rtmp|rtsp)://[^\\s，。；）)\\]}]+", RegexOption.IGNORE_CASE)

        fun timestamp(): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
            return fmt.format(Date())
        }

        fun redactUrl(value: String?): String? {
            if (value.isNullOrEmpty()) return value
            val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return value
            val scheme = uri.scheme?.lowercase() ?: return value
            if (scheme !in setOf("http", "https", "rtmp", "rtsp") || uri.host == null) return value
            val host = if (uri.host.contains(':')) "[${uri.host}]" else uri.host
            val port = if (uri.port > 0) ":${uri.port}" else ""
            val query = uri.rawQuery?.split('&')?.joinToString("&") { pair ->
                val key = pair.substringBefore('=')
                if (SENSITIVE_KEY.containsMatchIn(key)) "$key=***" else pair
            } ?: ""
            return "$scheme://$host$port${uri.rawPath.orEmpty().ifEmpty { "/" }}" + (if (query.isNotEmpty()) "?$query" else "") +
                (uri.rawFragment?.let { "#$it" } ?: "")
        }

        fun redactUrlsInText(value: String): String = URL_IN_TEXT.replace(value) { redactUrl(it.value) ?: "" }

        fun sanitize(value: Any?, key: String = ""): Any? = when (value) {
            is Map<*, *> -> value.entries.associate { it.key.toString() to sanitize(it.value, it.key.toString()) }
            is List<*> -> value.map { sanitize(it, key) }
            is String -> if ("url" in key.lowercase() || value.startsWith("http://") || value.startsWith("https://") ||
                value.startsWith("rtmp://") || value.startsWith("rtsp://")
            ) redactUrl(value) else value
            else -> value
        }
    }
}

/** Rotating text log + JSON Lines sink (upstream `_RuntimeFileSink`). */
class RuntimeFileSink(private val textPath: File, private val jsonlPath: File) {
    private val lock = Any()
    private var textBytes: Long
    private var jsonlBytes: Long

    init {
        textPath.parentFile?.mkdirs()
        jsonlPath.parentFile?.mkdirs()
        textBytes = textPath.length()
        jsonlBytes = jsonlPath.length()
    }

    private fun rotate(path: File, maxSize: Long) {
        if (path.length() < maxSize) return
        for (i in 2 downTo 1) {
            val src = if (i == 1) path else File(path.path + "." + (i - 1))
            val dst = File(path.path + ".$i")
            if (src.exists()) {
                dst.delete()
                src.renameTo(dst)
            }
        }
    }

    fun write(payload: Map<String, Any?>) {
        synchronized(lock) {
            runCatching {
                rotate(textPath, 5 * 1024 * 1024)
                val suffix = buildString {
                    val parts = ArrayList<String>()
                    payload["run_id"]?.let { parts.add("run=$it") }
                    payload["phase"]?.let { parts.add("phase=$it") }
                    parts.add("event=${payload["event"]}")
                    append(" [").append(parts.joinToString(" ")).append(']')
                }
                val level = payload["level"]?.toString() ?: "INFO"
                val line = "${payload["timestamp"]} ${String.format("%-7s", level)}$suffix ${payload["message"]}\n"
                textPath.appendText(line, Charsets.UTF_8)
                rotate(jsonlPath, 10 * 1024 * 1024)
                jsonlPath.appendText(Json.write(payload) + "\n", Charsets.UTF_8)
            }
        }
    }

    fun close() = Unit
}

/**
 * Latest-run artifact writer: one human readable text file plus a JSONL
 * companion, capped at [limit] records like upstream `ArtifactWriter`.
 */
class ArtifactWriter(
    private val textPath: File,
    private val jsonlPath: File,
    private val formatter: (Map<String, Any?>) -> String,
    private val limit: Int = 10000
) {
    var count = 0
        private set
    var dropped = 0
        private set
    private val lock = Any()

    init {
        textPath.parentFile?.mkdirs()
        jsonlPath.parentFile?.mkdirs()
        textPath.writeText("", Charsets.UTF_8)
        jsonlPath.writeText("", Charsets.UTF_8)
    }

    fun write(record: Map<String, Any?>) {
        synchronized(lock) {
            if (count >= limit) {
                dropped++
                return
            }
            val payload = LinkedHashMap<String, Any?>()
            payload["timestamp"] = Reporter.timestamp()
            payload.putAll(record)
            textPath.appendText(formatter((Reporter.sanitize(payload) as? Map<String, Any?>) ?: payload).trimEnd('\n') + "\n", Charsets.UTF_8)
            jsonlPath.appendText(Json.write(Reporter.sanitize(payload)) + "\n", Charsets.UTF_8)
            count++
        }
    }

    fun close() {
        synchronized(lock) {
            if (dropped > 0) {
                val notice = LinkedHashMap<String, Any?>()
                notice["timestamp"] = Reporter.timestamp()
                notice["event"] = "artifact.truncated"
                notice["dropped"] = dropped
                notice["limit"] = limit
                textPath.appendText("… 已省略 $dropped 条记录（上限 $limit）\n", Charsets.UTF_8)
                jsonlPath.appendText(Json.write(notice) + "\n", Charsets.UTF_8)
            }
        }
    }
}
