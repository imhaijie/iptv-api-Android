package com.iptvapi.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Snapshot of a run for the UI, the HTTP API and the notification. */
data class RunStatus(
    val status: String = "idle",
    val phase: String? = null,
    val message: String = "",
    val percent: Int = 0,
    val channel: String? = null,
    val category: String? = null,
    val total: Int = 0,
    val completed: Int = 0,
    val valid: Int = 0,
    val invalid: Int = 0,
    val startedAt: Long = 0L,
    val finishedAt: Long = 0L,
    val ipv6: Boolean = false,
    val runId: String? = null,
    val reason: String? = null,
    val durationSeconds: Double? = null
)

data class RunRecord(
    val runId: String,
    val status: String,
    val startedAt: Long,
    val durationSeconds: Double,
    val channels: Int,
    val reason: String?
)

/** `output/data/run_state.json` (upstream `utils/run_state.py`). */
object RunState {
    fun read(file: File): Map<String, Any?> = Json.parseObject(FileTools.readText(file) ?: "")

    fun write(file: File, status: String, vararg data: Pair<String, Any?>) {
        runCatching {
            file.parentFile?.mkdirs()
            val state = LinkedHashMap<String, Any?>()
            state["status"] = status
            state["updated_at"] = System.currentTimeMillis() / 1000.0
            for ((key, value) in data) state[key] = value
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(Json.write(state), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }
}

/**
 * Port of upstream `main.py` (UpdateSource): one update run = prepare → fetch
 * subscriptions + EPG → aggregate candidates → speed test → sort / export.
 *
 * Hooks registered with [addAfterRunHook] run after a successful export, which
 * is where the iptv-oss post-processing (4K group, cloud upload) belongs.
 */
class UpdateSource(
    private val scope: CoroutineScope,
    val reporter: Reporter,
    private val sourceHttp: Http,
    private val speedHttp: Http,
    private val ipv6Checker: suspend () -> Boolean
) {
    @Volatile
    var ipv6Support = false
        private set

    private var whitelistMaps: WhitelistMaps = WhitelistMaps(emptyMap(), emptyMap())
    private var blacklist: List<String> = emptyList()
    private var channelItems: CategoryChannelData = newCategoryData()

    @Volatile
    var channelNames: List<String> = emptyList()
        private set

    @Volatile
    var channelData: CategoryChannelData = newCategoryData()
        private set

    @Volatile
    var aggregator: ResultAggregator? = null
        private set

    @Volatile
    var total: Int = 0
        private set

    val runMetrics = LinkedHashMap<String, Any?>()
    val sourceMetrics = LinkedHashMap<String, Any?>()
    private var startTime = 0L
    private var speedStartTime = 0L

    @Volatile
    var runOutcome: Map<String, Any?>? = null
        private set

    @Volatile
    var paused = false
        private set

    @Volatile
    var currentJob: Job? = null
        private set

    @Volatile
    var status: RunStatus = RunStatus()
        private set

    val runHistory = CopyOnWriteArrayList<RunRecord>()

    private val afterRunHooks = CopyOnWriteArrayList<suspend (Reporter) -> Unit>()

    private val statusListeners = CopyOnWriteArrayList<(RunStatus) -> Unit>()

    /** Primary status callback (kept for compatibility); extra listeners use [addStatusListener]. */
    var onStatus: ((RunStatus) -> Unit)? = null
        set(value) {
            field?.let { statusListeners.remove(it) }
            field = value
            value?.let { statusListeners.add(it) }
        }

    fun addStatusListener(listener: (RunStatus) -> Unit) {
        statusListeners.add(listener)
        listener(status)
    }

    fun removeStatusListener(listener: (RunStatus) -> Unit) {
        statusListeners.remove(listener)
    }

    fun addAfterRunHook(hook: suspend (Reporter) -> Unit) = afterRunHooks.add(hook)

    private var lastTests: CategoryChannelData = newCategoryData()
    private var lastResult: CategoryChannelData = newCategoryData()

    /**
     * Re-test the interfaces of a single channel and re-render the result files
     * (the desktop GUI's "重新测速" action). All other channels keep their
     * latest measurements.
     */
    fun retestChannel(category: String, name: String): Boolean {
        if (currentJob?.isActive == true) return false
        val candidates = channelData[category]?.get(name) ?: return false
        currentJob = scope.launch {
            try {
                val config = Env.config
                val aggregator = ResultAggregator(
                    channelData, channelNames.firstOrNull(), ipv6Support, result = lastResult, channelCatalog = channelItems, reporter = reporter
                )
                for ((cate, channels) in lastTests) {
                    for ((n, items) in channels) {
                        aggregator.testResults.getOrPut(cate) { LinkedHashMap() }[n] = ArrayList(items)
                    }
                }
                aggregator.testResults[category]?.remove(name)
                this@UpdateSource.aggregator = aggregator
                aggregator.start(scope)
                val testData = newCategoryData()
                testData[category] = LinkedHashMap(mapOf(name to ArrayList(candidates.map { it.copy() })))
                val perf = config.performanceSettings
                val ctx = SpeedContext(speedHttp, perf.speedTestConcurrency, perf.probeConcurrency)
                SpeedTest.run(
                    testData, ctx, ipv6Support, ::waitIfPaused,
                    { c, n, item, channelLast, isLast, valid -> aggregator.addItem(c, n, item, channelLast, isLast, valid) },
                    reporter
                )
                aggregator.isLast = true
                aggregator.stop(flush = true)
                this@UpdateSource.aggregator = null
                lastTests = aggregator.snapshotTests()
                lastResult = aggregator.result
                for (hook in afterRunHooks) {
                    try {
                        hook(reporter)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
            } finally {
                currentJob = null
            }
        }
        return true
    }

    val isRunning: Boolean get() = currentJob?.isActive == true

    fun publish(status: RunStatus) {
        this.status = status
        for (listener in statusListeners) {
            runCatching { listener(status) }
        }
    }

    // ------------------------------------------------------------------
    // pause / resume / stop
    // ------------------------------------------------------------------

    fun pause() {
        if (currentJob?.isActive != true) return
        paused = true
        reporter.info("run.paused", "更新已暂停", phase = currentStatus().phase)
        publish(currentStatus().copy(status = "paused"))
    }

    fun resume() {
        if (!paused) return
        paused = false
        reporter.info("run.resumed", "已恢复，继续更新", phase = currentStatus().phase)
        publish(currentStatus().copy(status = "running"))
    }

    fun stop() {
        resume()
        currentJob?.let { job ->
            reporter.info("run.stopping", "正在停止更新…", phase = currentStatus().phase)
            job.cancel()
        }
    }

    private fun currentStatus(): RunStatus = status

    private suspend fun waitIfPaused() {
        while (paused) delay(250)
    }

    // ------------------------------------------------------------------
    // entry points
    // ------------------------------------------------------------------

    /** Start one run in [scope]; ignored while another run is active. */
    fun start(): Boolean {
        if (!Env.ready) return false
        if (currentJob?.isActive == true) return false
        currentJob = scope.launch {
            try {
                runOnce()
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                reporter.error("run.failed", "${Env.t("name.error")}: $e", phase = "complete")
            } finally {
                currentJob = null
            }
        }
        return true
    }

    /** Port of `run_once()`. */
    suspend fun runOnce() {
        val config = Env.config
        if (!config.openUpdate) {
            reporter.warning("run.disabled", Env.t("msg.update_disabled"))
            publish(RunStatus(status = "disabled", message = Env.t("msg.update_disabled")))
            return
        }
        publish(RunStatus(status = "running", phase = "prepare", message = Env.t("msg.check_ipv6_support")))
        ipv6Support = config.ipv6Support || ipv6Checker()
        main()
    }

    /** Port of `main()` (one full update). */
    private suspend fun main() {
        val config = Env.config
        val paths = Env.paths
        val runId = UUID.randomUUID().toString().take(8)
        val startMillis = System.currentTimeMillis()
        reporter.bindRun(runId)
        RunState.write(paths.runStatePath, "running", "run_id" to runId, "started_at" to startMillis / 1000.0)
        runMetrics.clear()
        runOutcome = null
        var runStatus = "failed"
        var runError: String? = null
        try {
            val performance = config.performanceSettings
            reporter.info(
                "run.started",
                I18n.fmt(
                    Env.t("msg.performance_settings"), "mode" to performance.requestedMode, "resolved" to performance.resolvedMode,
                    "cpu" to performance.cpuCount, "memory" to performance.memoryGb, "speed" to performance.speedTestConcurrency,
                    "probe" to performance.probeConcurrency, "fetch" to performance.fetchWorkers
                ),
                phase = "prepare",
                data = mapOf(
                    "performance_mode" to performance.requestedMode, "resolved_mode" to performance.resolvedMode,
                    "cpu" to performance.cpuCount, "memory_gb" to performance.memoryGb,
                    "speed_concurrency" to performance.speedTestConcurrency, "probe_concurrency" to performance.probeConcurrency,
                    "fetch_workers" to performance.fetchWorkers
                )
            )

            prepareChannelData()
            waitIfPaused()
            publish(RunStatus(status = "running", phase = "prepare", runId = runId, startedAt = startMillis, ipv6 = ipv6Support))

            if (channelNames.isEmpty()) {
                setEmptyOutcome("template_empty")
                reporter.warning(
                    "run.finished", Env.t("msg.update_completed_empty"), phase = "complete",
                    data = mapOf("status" to "success", "outcome" to "empty", "reason" to "template_empty")
                )
                runStatus = "success"
                return
            }

            visitPage(channelNames)
            waitIfPaused()
            writeEpgFiles()

            channelData = newCategoryData()
            withContext(Dispatchers.Default) {
                ChannelBuilder.appendTotalData(
                    channelItems.entries.map { it.key to it.value }, channelData, subscribeResult, whitelistMaps, blacklist, reporter
                )
            }
            diagnoseAggregatedData()
            publish(
                RunStatus(
                    status = "running", phase = "aggregate", runId = runId, startedAt = startMillis, ipv6 = ipv6Support,
                    message = I18n.fmt(
                        Env.t("log.channels_aggregated"), "channels" to channelNames.size,
                        "total" to getUrlsLen(channelData), "ipv4" to 0, "ipv6" to 0
                    )
                )
            )

            val cache = ChannelBuilder.loadCache(paths.cachePath)
            val aggregator = ResultAggregator(
                channelData, channelNames.firstOrNull(), ipv6Support,
                minItemsBeforeFlush = maxOf(25, config.outputUrlsLimit), result = cache, channelCatalog = channelItems, reporter = reporter
            )
            this.aggregator = aggregator
            aggregator.start(scope)
            try {
                if (config.speedTestMode != "manual") {
                    Speed.clearCache()
                    runSpeedTest()
                } else {
                    aggregator.testResults.clear()
                    aggregator.isLast = true
                    var completedChannels = 0
                    val channelTotal = countChannels(channelData)
                    for ((category, channels) in channelData) {
                        for ((name, _) in channels) {
                            waitIfPaused()
                            completedChannels++
                            publish(
                                RunStatus(
                                    status = "running", phase = "manual", runId = runId, startedAt = startMillis, ipv6 = ipv6Support,
                                    channel = name, category = category, total = channelTotal, completed = completedChannels,
                                    percent = if (channelTotal > 0) completedChannels * 100 / channelTotal else 100,
                                    message = "仅刷新候选池：$name"
                                )
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                aggregator.stop(flush = false)
                this.aggregator = null
                throw e
            } catch (e: Exception) {
                aggregator.stop(flush = false)
                this.aggregator = null
                throw e
            }
            aggregator.stop(flush = true)
            this.aggregator = null
            val finalResult = aggregator.result
            lastTests = aggregator.snapshotTests()
            lastResult = finalResult
            sourceMetrics["output_items"] = countExportedItems(finalResult)
            for (hook in afterRunHooks) {
                try {
                    hook(reporter)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reporter.warning("run.hook_failed", "收尾处理出错：$e", phase = "output")
                }
            }
            if (runOutcome == null && (sourceMetrics["aggregated_items"] as? Int ?: 0) > 0 && (sourceMetrics["output_items"] as? Int ?: 0) <= 0) {
                setEmptyOutcome("all_results_filtered")
            }
            if (config.openHistory) {
                withContext(Dispatchers.IO) {
                    ChannelBuilder.saveCache(paths.cachePath, finalResult)
                    Frozen.save(paths.frozenPath)
                }
            }

            val completedMessage = if (runOutcome != null) Env.t("msg.update_completed_empty") else
                I18n.fmt(Env.t("msg.update_completed"), "time" to formatInterval((System.currentTimeMillis() - startTime) / 1000.0), "service_tip" to "")
            reporter.stopProgress()
            val summaryMetrics: List<Pair<String, Any?>> = if (config.speedTestMode != "manual") {
                val counts = runMetrics["status_counts"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
                listOf(
                    Env.t("summary.channels") to (runMetrics["channels"] ?: channelNames.size),
                    Env.t("summary.planned") to (runMetrics["planned"] ?: 0),
                    Env.t("summary.completed") to (runMetrics["completed"] ?: 0),
                    Env.t("summary.valid") to (runMetrics["valid"] ?: 0),
                    Env.t("summary.invalid") to (runMetrics["invalid"] ?: 0),
                    Env.t("summary.timeouts") to (counts["timeout"] ?: 0),
                    Env.t("summary.filtered") to (((counts["filtered_speed"] as? Int) ?: 0) + ((counts["filtered_resolution"] as? Int) ?: 0)),
                    Env.t("summary.skipped") to (runMetrics["skipped"] ?: 0),
                    Env.t("summary.duration") to formatInterval((System.currentTimeMillis() - startTime) / 1000.0)
                )
            } else {
                listOf(
                    Env.t("summary.channels") to channelNames.size,
                    Env.t("summary.retained") to getUrlsLen(channelData),
                    Env.t("summary.speed_test") to Env.t("summary.disabled"),
                    Env.t("summary.duration") to formatInterval((System.currentTimeMillis() - startTime) / 1000.0)
                )
            }
            reporter.summary(
                Env.t("summary.title"), summaryMetrics,
                listOf(
                    Env.t("summary.result_file") to config.finalFile,
                    Env.t("summary.speed_log") to paths.speedTestLogPath.path,
                    Env.t("summary.statistic_log") to paths.statisticLogPath.path
                )
            )
            val duration = (System.currentTimeMillis() - startTime) / 1000.0
            val finishData = mapOf(
                "status" to "success", "outcome" to (if (runOutcome != null) "empty" else "success"),
                "duration_seconds" to Math.round(duration * 1000) / 100.0, "channels" to channelNames.size
            )
            if (runOutcome != null) {
                reporter.warning(
                    "run.finished", completedMessage, phase = "complete",
                    data = finishData + mapOf("reason" to runOutcome!!["reason"])
                )
            } else {
                reporter.info("run.finished", completedMessage, phase = "complete", data = finishData)
            }
            runStatus = "success"
        } catch (e: CancellationException) {
            runStatus = "cancelled"
            reporter.stopProgress()
            reporter.warning("run.cancelled", Env.t("msg.update_cancelled"), phase = "complete")
            throw e
        } catch (e: Exception) {
            runError = e.toString()
            reporter.stopProgress()
            reporter.error("run.failed", "${Env.t("name.error")}: $e", phase = "complete")
            throw e
        } finally {
            // Same state mapping as upstream: success → completed (completed_empty when nothing was exported).
            val state = if (runStatus == "success" && runOutcome != null) "completed_empty"
            else when (runStatus) {
                "success" -> "completed"
                "cancelled" -> "cancelled"
                else -> "failed"
            }
            val stateData = ArrayList<Pair<String, Any?>>()
            stateData.add("run_id" to runId)
            runOutcome?.let {
                stateData.add("reason" to it["reason"])
                stateData.add("message" to it["message"])
            }
            if (runError != null) stateData.add("error" to runError)
            RunState.write(paths.runStatePath, state, *stateData.toTypedArray())
            // Keep the counters of the last running status so the UI does not show "0 %" after a finished run.
            val last = status
            val finished = RunStatus(
                status = state, phase = "complete", runId = runId, startedAt = startMillis, finishedAt = System.currentTimeMillis(),
                ipv6 = ipv6Support, reason = runOutcome?.get("reason") as? String,
                durationSeconds = (System.currentTimeMillis() - startMillis) / 1000.0,
                total = total, completed = last.completed, valid = last.valid, invalid = last.invalid,
                channel = last.channel, category = last.category, percent = if (state == "completed") 100 else last.percent
            )
            publish(finished)
            runHistory.add(
                RunRecord(
                    runId, state, startMillis, (System.currentTimeMillis() - startMillis) / 1000.0, channelNames.size,
                    runOutcome?.get("reason") as? String
                )
            )
            while (runHistory.size > 50) runHistory.removeAt(0)
            RunHistoryStore.save(Env.paths, runHistory.toList())
        }
    }

    private fun prepareChannelData() {
        val config = Env.config
        val paths = Env.paths
        ChannelBuilder.channelAlias.reload()
        runOutcome = null
        whitelistMaps = WhitelistMaps.load(paths.real(paths.whitelistPath))
        blacklist = FileTools.getUrlsFromFile(paths.real(paths.blacklistPath), patternSearch = false)
        channelItems = ChannelBuilder.getChannelItems(whitelistMaps, blacklist, reporter)
        channelData = newCategoryData()
        channelNames = channelItems.values.flatMap { it.keys.toList() }
        sourceMetrics.clear()
        sourceMetrics["template_channels"] = channelNames.size
        sourceMetrics["prepared_items"] = getUrlsLen(channelItems)
        sourceMetrics["subscription_urls"] = 0
        sourceMetrics["subscription_channels"] = 0
        sourceMetrics["subscription_items"] = 0
        sourceMetrics["aggregated_items"] = 0
        sourceMetrics["output_items"] = 0
        if (config.openHistory && paths.frozenPath.isFile) Frozen.load(paths.frozenPath)
    }

    private fun setEmptyOutcome(reason: String, phase: String = "prepare") {
        if (runOutcome != null) return
        val metrics = LinkedHashMap(sourceMetrics)
        val messageKey = when (reason) {
            "template_empty" -> "msg.empty_template_diagnostic"
            "no_source_configured" -> "msg.empty_no_source_configured"
            "sources_unavailable" -> "msg.empty_sources_unavailable"
            "no_matching_channels" -> "msg.empty_no_matching_channels"
            "all_results_filtered" -> "msg.empty_all_results_filtered"
            else -> "msg.empty_no_usable_data"
        }
        val message = I18n.fmt(
            Env.t(messageKey), "channels" to (metrics["template_channels"] ?: 0), "prepared" to (metrics["prepared_items"] ?: 0),
            "subscriptions" to (metrics["subscription_urls"] ?: 0), "discovered" to (metrics["subscription_items"] ?: 0),
            "aggregated" to (metrics["aggregated_items"] ?: 0)
        )
        val guidance = if (reason == "template_empty") {
            I18n.fmt(Env.t("msg.empty_template_guidance"), "template_file" to Env.config.sourceFile, "docs_url" to Env.t("msg.empty_data_docs_url"))
        } else {
            I18n.fmt(
                Env.t("msg.empty_data_guidance"), "subscribe_file" to "config/subscribe.txt",
                "local_file" to "config/local.txt", "docs_url" to Env.t("msg.empty_data_docs_url")
            )
        }
        val outcome = LinkedHashMap<String, Any?>()
        outcome["status"] = "empty"
        outcome["reason"] = reason
        outcome["message"] = message
        outcome["guidance"] = guidance
        outcome.putAll(metrics)
        runOutcome = outcome
        val data = LinkedHashMap<String, Any?>()
        data["outcome"] = "empty"
        data["reason"] = reason
        data.putAll(metrics)
        reporter.warning("run.empty_data", "$message\n$guidance", phase = phase, data = data)
    }

    private fun diagnoseAggregatedData() {
        val aggregated = getUrlsLen(channelData)
        sourceMetrics["aggregated_items"] = aggregated
        if (aggregated > 0) return
        val prepared = sourceMetrics["prepared_items"] as? Int ?: 0
        val subscriptions = sourceMetrics["subscription_urls"] as? Int ?: 0
        val discovered = sourceMetrics["subscription_items"] as? Int ?: 0
        val reason = when {
            prepared == 0 && subscriptions == 0 -> "no_source_configured"
            subscriptions > 0 && discovered == 0 && prepared == 0 -> "sources_unavailable"
            discovered > 0 -> "no_matching_channels"
            else -> "no_usable_data"
        }
        setEmptyOutcome(reason, "aggregate")
    }

    // ------------------------------------------------------------------
    // stage 2: fetch subscribe / epg
    // ------------------------------------------------------------------

    private var subscribeResult: Map<String, List<ChannelData>> = emptyMap()
    private var epgResult: Map<String, List<EpgProgramme>> = emptyMap()

    private suspend fun fetchSubscribe(channelNames: List<String>, epgUrlsOut: MutableSet<String>? = null): Map<String, List<ChannelData>> {
        val paths = Env.paths
        val (whitelistEntries, defaultEntries) = withContext(Dispatchers.IO) { FileTools.getSubscribeEntries(paths.real(paths.subscribePath)) }
        val disabledCount = withContext(Dispatchers.IO) { FileTools.countDisabledUrls(paths.real(paths.subscribePath)) }
        val seen = HashSet<String>()
        val entries = ArrayList<SubscribeEntry>()
        for (entry in whitelistEntries + defaultEntries) {
            if (!seen.add(entry.url)) continue
            entries.add(entry)
        }
        reporter.info(
            "sources.subscribe.summary",
            I18n.fmt(
                Env.t("msg.subscribe_urls_whitelist_total"), "default_count" to defaultEntries.size,
                "whitelist_count" to whitelistEntries.size, "disabled_count" to disabledCount, "total" to entries.size
            ),
            phase = "fetch",
            data = mapOf(
                "default_count" to defaultEntries.size, "whitelist_count" to whitelistEntries.size,
                "disabled_count" to disabledCount, "total" to entries.size
            )
        )
        sourceMetrics["subscription_urls"] = entries.size
        if (entries.isEmpty()) {
            reporter.warning("sources.subscribe.empty", I18n.fmt(Env.t("msg.no_subscribe_urls"), "file" to "config/subscribe.txt"), phase = "fetch")
            return emptyMap()
        }
        val whitelistUrls = whitelistEntries.map { it.url }
        val result = Subscribe.getChannels(sourceHttp, entries, channelNames, whitelistUrls, epgUrlsOut, ::waitIfPaused, reporter) { completed, total ->
            publish(status.copy(phase = "fetch", message = "订阅源 $completed/$total", percent = if (total > 0) completed * 100 / total else 0))
        }
        sourceMetrics["subscription_channels"] = result.size
        sourceMetrics["subscription_items"] = result.values.sumOf { it.size }
        return result
    }

    private suspend fun visitPage(channelNames: List<String>) {
        val config = Env.config
        val openSubscribe = config.openSubscribe
        val openEpg = config.openEpg
        if (openSubscribe && openEpg && config.openSubscribeEpg) {
            val discoveredEpgUrls = LinkedHashSet<String>()
            try {
                subscribeResult = fetchSubscribe(channelNames, discoveredEpgUrls)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reporter.error("sources.subscribe.failed", I18n.fmt(Env.t("log.source_process_failed"), "name" to Env.t("name.subscribe"), "info" to e), phase = "fetch")
                subscribeResult = emptyMap()
            }
            try {
                epgResult = Epg.getEpg(sourceHttp, channelNames, discoveredEpgUrls.sorted(), ::waitIfPaused, reporter)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reporter.error("sources.epg.failed", I18n.fmt(Env.t("log.source_process_failed"), "name" to Env.t("name.epg"), "info" to e), phase = "fetch")
                epgResult = emptyMap()
            }
            return
        }
        coroutineScope {
            val subscribeJob = if (openSubscribe) async { runCatching { fetchSubscribe(channelNames) } } else null
            val epgJob = if (openEpg) async { runCatching { Epg.getEpg(sourceHttp, channelNames, null, ::waitIfPaused, reporter) } } else null
            // Cancellation must propagate even though results are wrapped.
            subscribeJob?.let { job ->
                val result = job.await()
                result.fold({ subscribeResult = it }, {
                    if (it is CancellationException) throw it
                    reporter.error("sources.subscribe.failed", I18n.fmt(Env.t("log.source_process_failed"), "name" to "subscribe_result", "info" to it), phase = "fetch")
                    subscribeResult = emptyMap()
                })
            }
            epgJob?.let { job ->
                val result = job.await()
                result.fold({ epgResult = it }, {
                    if (it is CancellationException) throw it
                    reporter.error("sources.epg.failed", I18n.fmt(Env.t("log.source_process_failed"), "name" to "epg_result", "info" to it), phase = "fetch")
                    epgResult = emptyMap()
                })
            }
        }
    }

    private suspend fun writeEpgFiles() {
        if (epgResult.isEmpty()) return
        withContext(Dispatchers.IO) {
            Epg.writeEpgXml(epgResult, Env.paths.epgResultPath)
            Epg.gzipFile(Env.paths.epgResultPath, Env.paths.epgGzResultPath)
        }
    }

    private fun countExportedItems(data: CategoryChannelData): Int {
        val config = Env.config
        var ipvTypePrefer = config.ipvTypePrefer
        if (ipvTypePrefer.any { it == "auto" }) ipvTypePrefer = listOf("ipv4", "ipv6")
        var total = 0
        val unmatchCategory = Env.unmatchCategory
        for ((category, channels) in data) {
            for (items in channels.values) {
                total += Selection.getTotalUrls(items, ipvTypePrefer, config.originTypePrefer, applyLimit = category != unmatchCategory).size
            }
        }
        return total
    }

    // ------------------------------------------------------------------
    // stage 4: speed test
    // ------------------------------------------------------------------

    private suspend fun runSpeedTest() {
        val config = Env.config
        val paths = Env.paths
        val testData = newCategoryData()
        for ((category, items) in channelData) {
            if (category == Env.unmatchCategory) continue
            val copied = LinkedHashMap<String, MutableList<ChannelData>>()
            for ((name, list) in items) copied[name] = ArrayList(list.map { it.copy() })
            testData[category] = copied
        }
        val urlsTotal = getUrlsLen(testData)
        val seen = HashSet<String>()
        Selection.processNestedDict(testData, seen, config.speedTestFilterHost, ipv6Support)
        total = getUrlsLen(testData)
        reporter.info(
            "speed_test.planned",
            I18n.fmt(Env.t("msg.total_urls_need_test_speed"), "total" to urlsTotal, "speed_total" to total),
            phase = "speed_test", data = mapOf("discovered" to urlsTotal, "total" to total)
        )
        if (total <= 0) {
            aggregator?.isLast = true
            return
        }
        publish(
            status.copy(
                phase = "speed_test", message = I18n.fmt(Env.t("msg.progress_speed_test"), "total" to urlsTotal, "speed_total" to total),
                total = total, completed = 0, valid = 0, invalid = 0, percent = 0
            )
        )
        speedStartTime = System.currentTimeMillis()
        startTime = speedStartTime
        val completedItems = java.util.concurrent.atomic.AtomicInteger(0)
        val invalidItems = java.util.concurrent.atomic.AtomicInteger(0)
        val statusCounts = LinkedHashMap<String, Int>()
        val validCounts = HashMap<Pair<String, String>, Int>()
        val performance = config.performanceSettings
        val ctx = SpeedContext(speedHttp, performance.speedTestConcurrency, performance.probeConcurrency)
        val lock = Any()

        val handleTaskComplete: (String, String, ChannelData, Boolean, Boolean, Boolean) -> Unit = { cate, name, item, isChannelLast, isLast, isValid ->
            aggregator?.addItem(cate, name, item, isChannelLast, isLast, isValid)
            val completed = completedItems.incrementAndGet()
            val key = cate to name
            var validTotal: Int
            synchronized(lock) {
                if (isValid) validCounts[key] = (validCounts[key] ?: 0) + 1 else invalidItems.incrementAndGet()
                val testStatus = SpeedTest.getSpeedTestStatus(item, isValid)
                statusCounts[testStatus] = (statusCounts[testStatus] ?: 0) + 1
                validTotal = validCounts.values.sum()
            }
            val invalidTotal = invalidItems.get()
            val percent = if (total > 0) completed * 100 / total else 0
            if (!paused) {
                publish(
                    status.copy(
                        phase = "speed_test", channel = name, category = cate, completed = completed, total = total,
                        valid = validTotal, invalid = invalidTotal, percent = percent.coerceIn(0, 100), startedAt = startOfRun,
                        message = I18n.fmt(Env.t("log.speed_progress_status"), "valid" to validTotal, "invalid" to invalidTotal, "channel" to "  $name")
                    )
                )
            }
            reporter.updateProgress(
                "speed_test", completed,
                I18n.fmt(Env.t("log.speed_progress_status"), "valid" to validTotal, "invalid" to invalidTotal, "channel" to "  $name"),
                mapOf("valid" to validTotal, "invalid" to invalidTotal, "channel" to name, "category" to cate)
            )
        }
        reporter.startProgress("speed_test", Env.t("pbar.speed_test"), phase = "speed_test", total = total)
        try {
            SpeedTest.run(testData, ctx, ipv6Support, ::waitIfPaused, handleTaskComplete, reporter)
            aggregator?.isLast = true
        } finally {
            runMetrics.clear()
            runMetrics["channels"] = channelNames.size
            runMetrics["planned"] = total
            runMetrics["completed"] = completedItems.get()
            runMetrics["valid"] = validCounts.values.sum()
            runMetrics["invalid"] = invalidItems.get()
            runMetrics["skipped"] = maxOf(0, total - completedItems.get())
            runMetrics["status_counts"] = LinkedHashMap(statusCounts)
            reporter.finishProgress(
                "speed_test",
                I18n.fmt(Env.t("log.speed_progress_status"), "valid" to validCounts.values.sum(), "invalid" to invalidItems.get(), "channel" to "")
            )
        }
    }

    private val startOfRun: Long get() = speedStartTime
}

/** Last runs, persisted to `output/data/run_history.json`. */
object RunHistoryStore {
    private val FILE = "data/run_history.json"

    fun load(paths: AppPaths): List<RunRecord> {
        val root = Json.parseObject(FileTools.readText(paths.output(FILE)) ?: "")
        val runs = root["runs"] as? List<*> ?: return emptyList()
        return runs.mapNotNull { entry ->
            val map = entry as? Map<*, *> ?: return@mapNotNull null
            RunRecord(
                map["run_id"]?.toString() ?: return@mapNotNull null,
                map["status"]?.toString() ?: "failed",
                (map["started_at"] as? Number)?.toLong() ?: 0L,
                (map["duration_seconds"] as? Number)?.toDouble() ?: 0.0,
                (map["channels"] as? Number)?.toInt() ?: 0,
                map["reason"]?.toString()
            )
        }
    }

    fun save(paths: AppPaths, records: List<RunRecord>) {
        runCatching {
            paths.output(FILE).parentFile?.mkdirs()
            val list = records.takeLast(50).map { record ->
                mapOf(
                    "run_id" to record.runId, "status" to record.status, "started_at" to record.startedAt,
                    "duration_seconds" to record.durationSeconds, "channels" to record.channels, "reason" to record.reason
                )
            }
            paths.output(FILE).writeText(Json.write(mapOf("runs" to list)), Charsets.UTF_8)
        }
    }
}
