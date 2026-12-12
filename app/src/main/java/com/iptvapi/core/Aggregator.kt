package com.iptvapi.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Port of upstream `utils/aggregator.py` (ResultAggregator): collects finished
 * speed-test results and re-renders the sorted result files periodically
 * (real-time output) and once more at the end of a run.
 */
class ResultAggregator(
    val baseData: CategoryChannelData,
    private val firstChannelName: String? = null,
    private val ipv6Support: Boolean = true,
    private val writeIntervalMs: Long = 10_000L,
    minItemsBeforeFlush: Int = 25,
    private val flushDebounceMs: Long = 2_000L,
    result: CategoryChannelData? = null,
    channelCatalog: CategoryChannelData? = null,
    private val reporter: Reporter? = null
) {
    @Volatile
    var result: CategoryChannelData = SpeedTest.sortChannelResult(baseData, result, ipv6Support = ipv6Support)
        private set

    /** Merged (candidate + measurement) items of this run, grouped by category/name. */
    val testResults: CategoryChannelData = newCategoryData()

    @Volatile
    var isLast: Boolean = false

    private val channelCatalog: CategoryChannelData = channelCatalog ?: newCategoryData()
    private val realtimeWrite = Env.config.openRealtimeWrite
    private val minItemsBeforeFlush = maxOf(25, minItemsBeforeFlush)
    private val stateLock = Any()
    private var dirty = false
    private var dirtyCount = 0
    @Volatile
    private var stopped = true
    private var loopJob: Job? = null
    private val flushSignal = Channel<Unit>(Channel.CONFLATED)
    private val pendingChannels = LinkedHashSet<Pair<String, String>>()
    private val finishedChannels = HashSet<Pair<String, String>>()
    private val statWriter = ArtifactWriter(
        Env.paths.statisticLogPath, Env.paths.statisticJsonlPath, SpeedTest::formatChannelStatistic
    )
    private val writeLock = Any()

    fun addItem(
        cate: String,
        name: String,
        item: ChannelData,
        isChannelLast: Boolean = false,
        isLast: Boolean = false,
        isValid: Boolean = true
    ) {
        synchronized(stateLock) {
            testResults.getOrPut(cate) { LinkedHashMap() }.getOrPut(name) { ArrayList() }.add(item)
            this.isLast = isLast
            pendingChannels.add(cate to name)
            if (isChannelLast) finishedChannels.add(cate to name)
            if (isValid && realtimeWrite) {
                dirty = true
                dirtyCount++
                if (dirtyCount < minItemsBeforeFlush) return
                dirtyCount = 0
                flushSignal.trySend(Unit)
            }
        }
    }

    /** Snapshot of the merged results (fresh lists, shared items). */
    fun snapshotTests(): CategoryChannelData {
        val copy = newCategoryData()
        synchronized(stateLock) {
            for ((cate, channels) in testResults) {
                val target = copy.getOrPut(cate) { LinkedHashMap() }
                for ((name, items) in channels) target[name] = ArrayList(items)
            }
        }
        return copy
    }

    private fun preserveUnmeasuredHistory(
        testCopy: CategoryChannelData,
        previousResult: CategoryChannelData,
        baseData: CategoryChannelData
    ): CategoryChannelData {
        val preserved = newCategoryData()
        for ((category, channels) in testCopy) {
            val target = preserved.getOrPut(category) { LinkedHashMap() }
            for ((name, items) in channels) target[name] = ArrayList(items)
        }
        for ((category, channels) in baseData) {
            for ((name, candidates) in channels) {
                val current = preserved.getOrPut(category) { LinkedHashMap() }.getOrPut(name) { ArrayList() }
                val candidateIds = candidates.filter { it.url.isNotEmpty() }.map { Ids.stableResultId(it.url, it.headers) }.toSet()
                val seen = current.filter { it.url.isNotEmpty() }.map { Ids.stableResultId(it.url, it.headers) }.toMutableSet()
                for (item in previousResult[category]?.get(name) ?: emptyList()) {
                    if (item.url.isEmpty()) continue
                    val resultId = Ids.stableResultId(item.url, item.headers)
                    if (resultId !in candidateIds || resultId in seen || Frozen.isUrlFrozen(item.url)) continue
                    current.add(item.copy())
                    seen.add(resultId)
                }
            }
        }
        return preserved
    }

    private fun writeSortedView(testCopyIn: CategoryChannelData, affected: Set<Pair<String, String>>?, finished: Set<Pair<String, String>>, isLast: Boolean) {
        val config = Env.config
        val filterHost = config.speedTestFilterHost
        var testCopy = testCopyIn
        var newSorted: CategoryChannelData
        try {
            if (affected != null) {
                val partialBase = newCategoryData()
                val partialResult = newCategoryData()
                for ((cate, name) in affected) {
                    val baseEntries = baseData[cate] ?: emptyMap()
                    if (baseEntries.containsKey(name)) {
                        partialBase.getOrPut(cate) { LinkedHashMap() }[name] = ArrayList(baseEntries[name] ?: emptyList())
                    }
                    val list = partialResult.getOrPut(cate) { LinkedHashMap() }.getOrPut(name) { ArrayList() }
                    list.addAll(testCopy[cate]?.get(name) ?: emptyList())
                    if ((cate to name) !in finished) {
                        val seen = list.filter { it.url.isNotEmpty() }.map { Ids.stableResultId(it.url, it.headers) }.toMutableSet()
                        for (item in result[cate]?.get(name) ?: emptyList()) {
                            val url = item.url
                            val resultId = Ids.stableResultId(url, item.headers)
                            if (url.isNotEmpty() && resultId !in seen && item.origin !in RETAIN_ORIGIN) {
                                list.add(item)
                                seen.add(resultId)
                            }
                        }
                    }
                }
                newSorted = if (affected.size == 1) {
                    val (singleCate, singleName) = affected.first()
                    SpeedTest.sortChannelResult(partialBase, partialResult, filterHost, ipv6Support, singleCate, singleName)
                } else {
                    SpeedTest.sortChannelResult(partialBase, partialResult, filterHost, ipv6Support)
                }
            } else {
                testCopy = preserveUnmeasuredHistory(testCopy, result, baseData)
                newSorted = SpeedTest.sortChannelResult(baseData, testCopy, filterHost, ipv6Support)
            }
        } catch (e: Exception) {
            reporter?.error("result.sort_failed", I18n.fmt(Env.t("msg.error_name_info"), "name" to "result sort", "info" to e.toString()), phase = "output")
            newSorted = newCategoryData()
        }
        val merged = newCategoryData()
        for ((cate, names) in baseData) {
            for (name in names.keys) {
                merged.getOrPut(cate) { LinkedHashMap() }[name] = ArrayList(result[cate]?.get(name) ?: emptyList())
            }
        }
        for ((cate, names) in newSorted) {
            if (!baseData.containsKey(cate)) continue
            for ((name, values) in names) {
                if (baseData[cate]?.containsKey(name) == true && values.isNotEmpty()) {
                    merged.getOrPut(cate) { LinkedHashMap() }[name] = ArrayList(values)
                }
            }
        }
        synchronized(writeLock) {
            SpeedTest.writeChannelToFile(merged, ipv6Support, firstChannelName, isLast, reporter)
        }
        result = merged
        // Snapshot of candidates + measurements + selection (used by the UI / channel list).
        runCatching {
            val snapshot = LinkedHashMap<String, Any?>()
            snapshot["run_id"] = reporter?.runId
            snapshot["updated_at"] = System.currentTimeMillis() / 1000.0
            snapshot["catalog"] = serialize(snapshotCatalog())
            snapshot["tests"] = serialize(testCopy)
            snapshot["selected"] = serialize(merged)
            val file = Env.paths.channelResultsPath
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(Json.write(snapshot), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }

    private fun snapshotCatalog(): CategoryChannelData {
        val copy = newCategoryData()
        for ((category, channelMap) in baseData) {
            val target = copy.getOrPut(category) { LinkedHashMap() }
            for ((name, items) in channelMap) target[name] = ArrayList(items)
        }
        for ((category, channelMap) in channelCatalog) {
            val target = copy.getOrPut(category) { LinkedHashMap() }
            for ((name, items) in channelMap) target[name] = ArrayList(items)
        }
        return copy
    }

    private fun serialize(data: Map<String, Map<String, List<ChannelData>>>): List<Map<String, Any?>> =
        data.map { (category, channels) ->
            mapOf(
                "category" to category,
                "channels" to channels.entries.associate { (name, items) -> name to items.map { it.toJson() } }
            )
        }

    suspend fun flushOnce(force: Boolean = false) {
        val testCopy: CategoryChannelData
        val finishedForFlush: Set<Pair<String, String>>
        val affected: Set<Pair<String, String>>?
        val isLastForFlush: Boolean
        synchronized(stateLock) {
            if (!dirty && !force) return
            val pending = LinkedHashSet(pendingChannels)
            pendingChannels.clear()
            if (force) {
                testCopy = newCategoryData()
                for ((cate, channels) in testResults) {
                    val target = testCopy.getOrPut(cate) { LinkedHashMap() }
                    for ((name, items) in channels) target[name] = ArrayList(items)
                }
                finishedForFlush = HashSet(finishedChannels)
                finishedChannels.clear()
            } else {
                testCopy = newCategoryData()
                for ((cate, name) in pending) {
                    val items = testResults[cate]?.get(name) ?: emptyList()
                    if (items.isNotEmpty()) testCopy.getOrPut(cate) { LinkedHashMap() }[name] = ArrayList(items)
                }
                finishedForFlush = finishedChannels.intersect(pending)
                finishedChannels.removeAll(finishedForFlush)
            }
            dirty = false
            dirtyCount = 0
            isLastForFlush = isLast
            affected = if (force) null else (pending.ifEmpty { null })
        }
        try {
            synchronized(writeLock) {
                writeSortedView(testCopy, affected, finishedForFlush, isLastForFlush)
            }
        } catch (e: Exception) {
            reporter?.error("output.flush_failed", I18n.fmt(Env.t("msg.write_error"), "info" to e.toString()), phase = "output")
        }
    }

    fun start(scope: CoroutineScope) {
        if (!realtimeWrite) {
            stopped = false
            return
        }
        stopped = false
        loopJob = scope.launch {
            while (isActive && !stopped) {
                val triggered = withTimeoutOrNull(writeIntervalMs) { flushSignal.receive() } != null
                if (stopped) break
                if (triggered) {
                    delay(flushDebounceMs)
                    if (stopped) break
                }
                if (dirty) flushOnce()
            }
        }
    }

    suspend fun stop(flush: Boolean = true) {
        try {
            stopped = true
            flushSignal.trySend(Unit)
            loopJob?.let { runCatching { it.cancelJoinSafely() } }
            loopJob = null
            if (flush) {
                try {
                    flushOnce(force = true)
                } catch (e: Exception) {
                    reporter?.error("output.final_flush_failed", I18n.fmt(Env.t("msg.write_error"), "info" to e.toString()), phase = "output")
                }
                var totalTested = 0
                var totalValid = 0
                var channelCount = 0
                for ((category, channels) in testResults) {
                    for ((name, values) in channels) {
                        val record = SpeedTest.buildChannelStatistic(category, name, values)
                        record["run_id"] = reporter?.runId
                        statWriter.write(record)
                        totalTested += (record["tested"] as? Int) ?: 0
                        totalValid += (record["valid"] as? Int) ?: 0
                        channelCount++
                    }
                }
                if (reporter != null && channelCount > 0) {
                    reporter.info(
                        "statistics.finished",
                        I18n.fmt(Env.t("log.statistics_finished"), "tested" to totalTested, "valid" to totalValid),
                        phase = "statistics",
                        data = mapOf("tested" to totalTested, "valid" to totalValid, "channels" to channelCount)
                    )
                }
            }
        } finally {
            statWriter.close()
        }
    }

    private suspend fun Job.cancelJoinSafely() {
        cancel()
        join()
    }
}
