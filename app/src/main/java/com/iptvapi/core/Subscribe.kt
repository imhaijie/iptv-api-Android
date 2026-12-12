package com.iptvapi.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Port of upstream `updates/subscribe/request.py` and the fetch helper
 * `utils/requests/async_tools.py` (`fetch_first`, retries, CDN fallback).
 */
object Subscribe {
    const val MAX_RETRIES = 2

    private class FetchFailure(message: String) : Exception(message)

    /** `fetch_first`: try every candidate URL with retries; empty result after all attempts fail. */
    suspend fun fetchFirst(
        http: Http,
        candidates: List<String>,
        name: String,
        headers: Map<String, String>? = null,
        timeoutSec: Int? = null,
        asBytes: Boolean = false,
        raiseForStatus: Boolean = true,
        requireContent: Boolean = false,
        reporter: Reporter? = null
    ): ByteArray {
        val config = Env.config
        val proxy = config.httpProxy.ifEmpty { null }
        var lastError: Exception? = null
        for (attempt in 0 until MAX_RETRIES) {
            delay(1000)
            for (url in candidates) {
                try {
                    val result = http.request("GET", url, headers, (timeoutSec ?: config.requestTimeout) * 1000L, proxy = proxy)
                    if (raiseForStatus && result.code >= 400) throw IllegalStateException("HTTP ${result.code}")
                    val content = result.body
                    if (requireContent && content.isEmpty()) throw IllegalStateException("Empty response")
                    if (asBytes) return content
                    if (content.isEmpty()) throw IllegalStateException("Empty response")
                    return content
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                }
            }
            if (name.isNotEmpty() && attempt < MAX_RETRIES - 1) {
                val message = I18n.fmt(Env.t("msg.failed_retrying_count"), "name" to name, "count" to attempt + 1)
                reporter?.warning("request.retrying", message, phase = "fetch", data = mapOf("url" to name, "attempt" to attempt + 1))
            }
        }
        val cause = lastError?.let { "${it::class.simpleName}: ${it.message?.trim()}" } ?: ""
        throw FetchFailure(I18n.fmt(Env.t("msg.failed_retry_max"), "name" to name) + ": " + cause)
    }

    /** `_build_channel_item`: one parsed entry of a subscription. */
    fun buildChannelItem(item: NameValue, sourceHeaders: Map<String, String>?, inWhitelist: Boolean): ChannelData {
        val value = item.value.trim()
        val dollar = value.indexOf('$')
        val url = if (dollar >= 0) value.substring(0, dollar) else value
        val extraInfo = if (dollar >= 0) value.substring(dollar + 1) else ""
        val headers = LinkedHashMap<String, String>()
        sourceHeaders?.let { headers.putAll(it) }
        item.headers?.let { headers.putAll(it) }
        val channel = ChannelData()
        channel.url = url
        channel.host = Urls.host(url)
        channel.headers = if (headers.isEmpty()) null else headers
        channel.catchup = item.catchup.ifEmpty { null }
        channel.tvgLogo = item.tvgLogo.ifEmpty { null }
        channel.extraInfo = extraInfo
        if (inWhitelist) channel.origin = "whitelist"
        return channel
    }

    private fun channelItemKey(item: ChannelData): String {
        val catchup = item.catchup?.entries?.sortedBy { it.key }?.joinToString(",") { "${it.key}=${it.value}" } ?: ""
        return "${Ids.stableResultId(item.url, item.headers)}|$catchup|${item.tvgLogo ?: ""}|${item.extraInfo}"
    }

    /** Port of `get_channels_by_subscribe_urls`. Returns formatted channel name → items. */
    suspend fun getChannels(
        http: Http,
        entries: List<SubscribeEntry>,
        names: List<String>,
        whitelist: List<String>?,
        epgUrlsOut: MutableSet<String>? = null,
        pauseWait: suspend () -> Unit = {},
        reporter: Reporter? = null,
        onProgress: ((completed: Int, total: Int) -> Unit)? = null
    ): Map<String, MutableList<ChannelData>> = coroutineScope {
        val config = Env.config
        val paths = Env.paths
        val normalizedNames = names.filter { it.isNotEmpty() }.map { ChannelBuilder.formatChannelName(it) }.toSet()
        val sortedEntries = ArrayList(entries)
        if (!whitelist.isNullOrEmpty()) {
            val indexMap = whitelist.withIndex().associate { it.value to it.index }
            sortedEntries.sortBy { indexMap[it.url] ?: whitelist.size }
        }
        val total = sortedEntries.size
        val modeName = Env.t("name.subscribe")
        reporter?.startProgress("subscribe", I18n.fmt(Env.t("pbar.getting_name"), "name" to modeName), total, phase = "fetch")
        val startTime = System.currentTimeMillis()
        val unmatchedWriter = ArtifactWriter(
            paths.unmatchLogPath, paths.unmatchJsonlPath, { record -> "${record["name"]},${record["url"]}" }
        )
        val openHeaders = config.openHeaders
        val openUnmatchCategory = config.openUnmatchCategory
        val openAutoDisable = config.openAutoDisableSource
        val openSubscribeEpg = config.openSubscribeEpg
        val disabledUrls = LinkedHashSet<String>()
        val discoveredEpgUrls = LinkedHashSet<String>()
        var unmatchedLogged = 0
        val semaphore = Semaphore(config.performanceSettings.fetchWorkers)
        var completedSources = 0
        val progressLock = Any()

        suspend fun advanceProgress() {
            synchronized(progressLock) { completedSources++ }
            val completed = synchronized(progressLock) { completedSources }
            reporter?.updateProgress("subscribe", completed, I18n.fmt(Env.t("log.remaining"), "count" to maxOf(0, total - completed)))
            onProgress?.invoke(completed, total)
        }

        suspend fun processSource(entry: SubscribeEntry): Map<String, List<ChannelData>> = coroutineScope {
            val subscribeUrl = entry.url
            val channels = LinkedHashMap<String, MutableList<ChannelData>>()
            val channelSeen = HashMap<String, HashSet<String>>()
            val inWhitelist = !whitelist.isNullOrEmpty() && subscribeUrl in whitelist
            var disableReason: String? = null
            var cancelled = false
            try {
                var content = ""
                try {
                    pauseWait()
                    semaphore.withPermit {
                        pauseWait()
                        content = withContext(Dispatchers.IO) {
                            String(fetchFirst(http, FileTools.getRequestUrlCandidates(subscribeUrl), subscribeUrl, Http.mergeHeaders(Http.defaultHeaders(), entry.headers), requireContent = true, reporter = reporter), Charsets.UTF_8)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reporter?.warning(
                        "source.request_failed",
                        I18n.fmt(Env.t("log.request_failed"), "name" to modeName, "info" to e),
                        phase = "fetch", data = mapOf("url" to subscribeUrl, "error_type" to e::class.simpleName)
                    )
                    disableReason = Env.t("msg.auto_disable_request_failed")
                }
                if (content.isNotEmpty()) {
                    runCatching { withContext(Dispatchers.IO) { FileTools.saveUrlContent("subscribe", subscribeUrl, content) } }
                    val m3uType = content.contains("#EXTM3U")
                    if (openSubscribeEpg && m3uType) discoveredEpgUrls.addAll(getM3uEpgUrls(content))
                    val data = withContext(Dispatchers.Default) {
                        getNameValue(content, m3u = m3uType, openHeaders = if (m3uType) openHeaders else false)
                    }
                    for ((index, item) in data.withIndex()) {
                        if (index % 1000 == 0) pauseWait()
                        val dataName = item.name.trim()
                        if (dataName.isEmpty() || item.value.trim().isEmpty()) continue
                        val name = ChannelBuilder.formatChannelName(dataName)
                        if (normalizedNames.isNotEmpty() && name !in normalizedNames) {
                            if (unmatchedLogged < 10000) {
                                unmatchedWriter.write(
                                    mapOf(
                                        "event" to "channel.unmatched",
                                        "run_id" to reporter?.runId,
                                        "source" to subscribeUrl,
                                        "name" to dataName,
                                        "normalized_name" to name,
                                        "url" to item.value.trim(),
                                        "reason" to "name_not_in_catalog"
                                    )
                                )
                                unmatchedLogged++
                            }
                            if (!openUnmatchCategory) continue
                        }
                        val value = buildChannelItem(item, entry.headers, inWhitelist)
                        val key = channelItemKey(value)
                        val seen = channelSeen.getOrPut(name) { HashSet() }
                        if (seen.add(key)) channels.getOrPut(name) { ArrayList() }.add(value)
                    }
                    if (channels.isEmpty() && disableReason == null) disableReason = Env.t("msg.auto_disable_no_match")
                } else if (disableReason == null) {
                    disableReason = Env.t("msg.auto_disable_empty_content")
                }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } catch (e: Exception) {
                reporter?.error(
                    "source.parse_failed",
                    I18n.fmt(Env.t("msg.error_name_info"), "name" to subscribeUrl, "info" to e),
                    phase = "fetch", data = mapOf("url" to subscribeUrl, "error_type" to e::class.simpleName)
                )
                if (disableReason == null) disableReason = Env.t("msg.auto_disable_request_failed")
            } finally {
                if (disableReason != null && openAutoDisable) {
                    disabledUrls.add(subscribeUrl)
                    reporter?.warning(
                        "source.disabled",
                        I18n.fmt(Env.t("msg.auto_disable_source"), "name" to modeName, "url" to subscribeUrl, "reason" to disableReason),
                        phase = "fetch",
                        data = mapOf("source" to modeName, "url" to subscribeUrl, "reason" to disableReason)
                    )
                }
                if (!cancelled) advanceProgress()
            }
            channels
        }

        try {
            val results = sortedEntries.map { entry -> async { processSource(entry) } }.awaitAll()
            val subscribeResults = LinkedHashMap<String, MutableList<ChannelData>>()
            val seen = HashMap<String, HashSet<String>>()
            for (channels in results) {
                for ((name, items) in channels) {
                    for (item in items) {
                        val key = channelItemKey(item)
                        val nameSeen = seen.getOrPut(name) { HashSet() }
                        if (nameSeen.add(key)) subscribeResults.getOrPut(name) { ArrayList() }.add(item)
                    }
                }
            }
            var activeCount = sortedEntries.size
            var disabledCount = 0
            if (disabledUrls.isNotEmpty()) {
                val (disabled, active) = withContext(Dispatchers.IO) { FileTools.disableUrlsInFile(Env.paths.real(Env.paths.subscribePath), disabledUrls) }
                activeCount = active
                disabledCount = disabled
            }
            reporter?.info(
                "sources.subscribe.finished",
                I18n.fmt(Env.t("msg.auto_disable_source_done"), "name" to modeName, "active_count" to activeCount, "disabled_count" to disabledCount),
                phase = "fetch",
                data = mapOf("active_count" to activeCount, "disabled_count" to disabledCount, "discovered_channels" to subscribeResults.size)
            )
            if (epgUrlsOut != null && discoveredEpgUrls.isNotEmpty()) {
                epgUrlsOut.addAll(discoveredEpgUrls)
                reporter?.info(
                    "sources.subscribe.epg_discovered",
                    I18n.fmt(Env.t("msg.subscribe_epg_found"), "count" to discoveredEpgUrls.size),
                    phase = "fetch", data = mapOf("count" to discoveredEpgUrls.size)
                )
            }
            subscribeResults
        } finally {
            reporter?.finishProgress("subscribe", I18n.fmt(Env.t("log.unmatched_count"), "count" to unmatchedLogged), mapOf("unmatched" to unmatchedLogged))
            unmatchedWriter.close()
        }
    }
}
