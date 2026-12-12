package com.iptvapi.core

/**
 * Port of the data building half of upstream `utils/channel.py`: reading the
 * channel template, merging whitelist / local / subscribe / history sources
 * into the per-channel candidate lists.
 */
object ChannelBuilder {
    val channelAlias = Alias()
    lateinit var ipChecker: IpChecker

    fun formatChannelData(url: String, origin: String): ChannelData {
        val dollar = url.indexOf('$')
        val pureUrl = if (dollar >= 0) url.substring(0, dollar) else url
        var info = if (dollar >= 0) url.substring(dollar + 1) else ""
        var realOrigin = origin
        if (info.isNotEmpty() && info.startsWith("!")) {
            realOrigin = "whitelist"
            info = info.substring(1)
        }
        val item = ChannelData()
        item.id = Ids.stableResultId(pureUrl, null)
        item.url = pureUrl
        item.host = Urls.host(pureUrl)
        item.origin = realOrigin
        item.ipvType = null
        item.extraInfo = info
        return item
    }

    /** First URL-like token of a text (upstream `get_channel_url`). */
    fun getChannelUrl(text: String): String? = Patterns.URL.find(text)?.value

    /** Port of `get_channel_data_from_file` (template file → candidates). */
    fun getChannelDataFromFile(
        channels: CategoryChannelData,
        lines: List<String>,
        whitelistMaps: WhitelistMaps,
        blacklist: List<String>,
        localData: Map<String, List<String>>?,
        hlsData: Map<String, List<String>>?
    ) {
        val config = Env.config
        var currentCategory = ""
        val matchedLocalNames = HashSet<String>()
        val matchedHlsNames = HashSet<String>()
        val unmatchCategory = Env.unmatchCategory

        fun appendUnmatchData(name: String, infoList: List<ChannelData>) {
            val categoryDict = channels.getOrPut(unmatchCategory) { LinkedHashMap() }
            val list = categoryDict.getOrPut(name) { ArrayList() }
            val existingUrls = list.map { it.url }.toMutableSet()
            for (item in infoList) {
                if (item.url.isEmpty() || item.url in existingUrls) continue
                list.add(item)
                existingUrls.add(item.url)
            }
        }

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.contains("#genre#")) {
                currentCategory = line.split(Regex("[，,]"), limit = 2)[0]
                continue
            }
            val nameValue = matchNameValue(line, demo = true, checkValue = false)
            if (nameValue == null) continue
            val (name, url) = nameValue
            val categoryDict = channels.getOrPut(currentCategory) { LinkedHashMap() }
            val firstTime = !categoryDict.containsKey(name)
            if (firstTime) categoryDict[name] = ArrayList()
            val channelList = categoryDict[name]!!
            val existingUrls = channelList.map { it.url }.toMutableSet()

            if (firstTime) {
                for (whitelistUrl in whitelistMaps.getWhitelistUrls(name)) {
                    val formatted = formatChannelData(whitelistUrl, "whitelist")
                    if (formatted.url !in existingUrls) {
                        channelList.add(formatted)
                        existingUrls.add(formatted.url)
                    }
                }
                if (hlsData != null && name in hlsData) {
                    matchedHlsNames.add(name)
                    for (hlsUrl in hlsData[name] ?: emptyList()) {
                        val formatted = formatChannelData(hlsUrl, "hls")
                        if (formatted.url !in existingUrls) {
                            channelList.add(formatted)
                            existingUrls.add(formatted.url)
                        }
                    }
                }
                if (config.openLocal && localData != null) {
                    val aliasNames = LinkedHashSet<String>()
                    aliasNames.addAll(channelAlias.get(name))
                    aliasNames.add(name)
                    aliasNames.add(Names.format(name))
                    for (aliasName in aliasNames) {
                        if (localData.containsKey(aliasName)) {
                            matchedLocalNames.add(aliasName)
                            for (localUrl in localData[aliasName] ?: emptyList()) {
                                if (FileTools.checkUrlByKeywords(localUrl, blacklist)) continue
                                val origin = if (whitelistMaps.isUrlWhitelisted(localUrl, name)) "whitelist" else "local"
                                val formatted = formatChannelData(localUrl, origin)
                                if (formatted.url !in existingUrls) {
                                    channelList.add(formatted)
                                    existingUrls.add(formatted.url)
                                }
                            }
                        } else if (aliasName.startsWith("re:")) {
                            val pattern = runCatching { Regex(aliasName.substring(3)) }.getOrNull() ?: continue
                            for ((localName, localUrls) in localData) {
                                if (!pattern.containsMatchIn(localName)) continue
                                matchedLocalNames.add(localName)
                                for (localUrl in localUrls) {
                                    if (FileTools.checkUrlByKeywords(localUrl, blacklist)) continue
                                    val origin = if (whitelistMaps.isUrlWhitelisted(localUrl, name)) "whitelist" else "local"
                                    val formatted = formatChannelData(localUrl, origin)
                                    if (formatted.url !in existingUrls) {
                                        channelList.add(formatted)
                                        existingUrls.add(formatted.url)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (url.isNotEmpty()) {
                if (whitelistMaps.isUrlWhitelisted(url, name)) {
                    val formatted = formatChannelData(url, "whitelist")
                    if (formatted.url !in existingUrls) {
                        channelList.add(formatted)
                        existingUrls.add(formatted.url)
                    }
                } else if (config.openLocal && !FileTools.checkUrlByKeywords(url, blacklist)) {
                    val formatted = formatChannelData(url, "local")
                    if (formatted.url !in existingUrls) {
                        channelList.add(formatted)
                        existingUrls.add(formatted.url)
                    }
                }
            }
        }

        if (config.openUnmatchCategory) {
            if (config.openLocal && localData != null) {
                for ((localName, localUrls) in localData) {
                    if (localName in matchedLocalNames) continue
                    val unmatch = localUrls
                        .filter { !FileTools.checkUrlByKeywords(it, blacklist) }
                        .map { formatChannelData(it, if (whitelistMaps.isUrlWhitelisted(it, localName)) "whitelist" else "local") }
                    if (unmatch.isNotEmpty()) appendUnmatchData(localName, unmatch)
                }
            }
            if (hlsData != null && config.rtmpAvailable) {
                for ((hlsName, hlsUrls) in hlsData) {
                    if (hlsName in matchedHlsNames) continue
                    val unmatch = hlsUrls.map { formatChannelData(it, "hls") }
                    if (unmatch.isNotEmpty()) appendUnmatchData(hlsName, unmatch)
                }
            }
        }
    }

    fun formatChannelName(name: String): String = channelAlias.getPrimary(name)

    /** Port of `get_channel_items` (template + local sources + enabled history). */
    fun getChannelItems(whitelistMaps: WhitelistMaps, blacklist: List<String>, reporter: Reporter?): CategoryChannelData {
        val config = Env.config
        val paths = Env.paths
        val sourceFile = paths.real(paths.resolve(config.sourceFile))
        val channels = newCategoryData()
        val hlsData = if (config.rtmpAvailable) FileTools.getNameUriFromDir(paths.real(paths.hlsPath)) else null
        val localPaths = FileTools.buildPathList(paths.real(paths.localDirPath))
        val localData = FileTools.getNameUrlsFromFile(listOf(paths.real(paths.localPath)) + localPaths)
        val whitelistCount = whitelistMaps.totalCount()
        val blacklistCount = blacklist.size
        val logoCount = FileTools.countFilesByExt(paths.real(paths.channelLogoPath), listOf(config.logoType))
        reporter?.info(
            "channels.catalog_loaded",
            I18n.fmt(Env.t("log.channels_catalog_loaded"), "whitelist" to whitelistCount, "blacklist" to blacklistCount, "logos" to logoCount),
            phase = "prepare",
            data = mapOf("whitelist" to whitelistCount, "blacklist" to blacklistCount, "logos" to logoCount)
        )

        if (sourceFile.isFile) {
            getChannelDataFromFile(
                channels,
                (FileTools.readText(sourceFile) ?: "").lines(),
                whitelistMaps,
                blacklist,
                localData,
                hlsData
            )
        }

        val sourceNameTargets = HashMap<String, MutableList<Pair<String, String>>>()
        for ((cate, data) in channels) {
            for (name in data.keys) {
                sourceNameTargets.getOrPut(formatChannelName(name)) { ArrayList() }.add(cate to name)
            }
        }

        if (config.openHistory && paths.cachePath.isFile) {
            val unmatchedHistory = LinkedHashMap<String, MutableList<ChannelData>>()
            val oldResult = loadCache(paths.cachePath)
            if (oldResult != null) {
                for ((_, data) in oldResult) {
                    for ((name, infoList) in data) {
                        val targets = sourceNameTargets[formatChannelName(name)]
                        if (targets != null) {
                            for ((targetCate, targetName) in targets) {
                                val channelData = channels.getOrPut(targetCate) { LinkedHashMap() }.getOrPut(targetName) { ArrayList() }
                                appendHistoryItems(channelData, infoList, blacklist)
                                if (channelData.isEmpty()) {
                                    for (info in infoList) {
                                        val oldResultUrl = info.url
                                        if (info.origin !in RETAIN_ORIGIN && oldResultUrl.isNotEmpty() &&
                                            !FileTools.checkUrlByKeywords(oldResultUrl, blacklist)
                                        ) {
                                            channelData.add(info)
                                        }
                                    }
                                }
                            }
                        } else {
                            unmatchedHistory.getOrPut(name) { ArrayList() }.addAll(infoList)
                        }
                    }
                }
            } else if (paths.cachePath.length() > 0) {
                reporter?.warning("cache.load_failed", Env.t("msg.error_load_cache", "加载缓存文件出错"), phase = "prepare")
            }
            if (unmatchedHistory.isNotEmpty() && config.openUnmatchCategory) {
                val unmatchCategory = Env.unmatchCategory
                for ((name, infoList) in unmatchedHistory) {
                    appendDataToInfoData(
                        channels, unmatchCategory, name, infoList,
                        whitelistMaps = whitelistMaps, blacklist = blacklist, skipValidation = true
                    )
                }
            }
        }
        return channels
    }

    private fun appendHistoryItems(channelData: MutableList<ChannelData>, infoList: List<ChannelData>, blacklist: List<String>) {
        val urls = channelData.map { it.url }.toMutableSet()
        for (info in infoList) {
            val infoUrl = info.url
            if (info.origin in RETAIN_ORIGIN || FileTools.checkUrlByKeywords(infoUrl, blacklist)) continue
            if (Quality.checkChannelNeedFrozen(info)) {
                Frozen.markUrlBad(infoUrl, initial = true)
                continue
            }
            if (infoUrl.isNotEmpty() && infoUrl !in urls) {
                channelData.add(info)
                urls.add(infoUrl)
            }
        }
    }

    fun loadCache(path: java.io.File): CategoryChannelData? {
        if (!path.isFile) return null
        return runCatching {
            java.util.zip.GZIPInputStream(path.inputStream().buffered()).use { input ->
                val root = Json.parse(input.readBytes().toString(Charsets.UTF_8)) as? List<*> ?: return null
                val result = newCategoryData()
                for (categoryEntry in root) {
                    val category = categoryEntry as? Map<*, *> ?: continue
                    val cate = category["category"] as? String ?: continue
                    val names = category["channels"] as? Map<*, *> ?: continue
                    val channels = result.getOrPut(cate) { LinkedHashMap() }
                    for ((name, items) in names) {
                        val list = channels.getOrPut(name.toString()) { ArrayList() }
                        for (item in items as? List<*> ?: emptyList<Any?>()) {
                            @Suppress("UNCHECKED_CAST")
                            (item as? Map<String, Any?>)?.let { list.add(ChannelData.fromJson(it)) }
                        }
                    }
                }
                result
            }
        }.getOrNull()
    }

    fun saveCache(path: java.io.File, data: CategoryChannelData) {
        runCatching {
            path.parentFile?.mkdirs()
            val root = ArrayList<Map<String, Any?>>()
            for ((category, channels) in data) {
                val serialized = LinkedHashMap<String, Any?>()
                for ((name, items) in channels) {
                    serialized[name] = items.map { it.toJson() }
                }
                root.add(mapOf("category" to category, "channels" to serialized))
            }
            java.util.zip.GZIPOutputStream(path.outputStream().buffered()).use { output ->
                output.write(Json.write(root).toByteArray(Charsets.UTF_8))
            }
        }
    }

    /**
     * Port of `append_data_to_info_data`: add candidates to a channel with
     * deduplication, freezing, blacklist and location / ISP validation.
     */
    fun appendDataToInfoData(
        infoData: CategoryChannelData,
        category: String,
        name: String,
        data: List<ChannelData>,
        origin: String? = null,
        whitelistMaps: WhitelistMaps? = null,
        blacklist: List<String>? = null,
        ipvTypeData: MutableMap<String, String>? = null,
        skipValidation: Boolean = false
    ) {
        val config = Env.config
        val channelList = infoData.getOrPut(category) { LinkedHashMap() }.getOrPut(name) { ArrayList() }
        val existingMap = HashMap<String, Int>()
        for ((idx, info) in channelList.withIndex()) {
            if (info.url.isNotEmpty()) existingMap[Ids.stableResultId(info.url, info.headers)] = idx
        }
        val locationList = config.location
        val ispList = config.isp
        val openSupply = config.openSupply
        for (item in data) {
            try {
                val rawUrl = item.url
                var host = item.host ?: Urls.host(rawUrl)
                var urlOrigin = item.origin.ifEmpty { origin ?: "" }
                var ipvType = item.ipvType
                var location = item.location
                var isp = item.isp
                val headers = item.headers
                val date = item.date
                val delay = item.delay
                val speed = item.speed
                val resolution = item.resolution
                val catchup = item.catchup
                val tvgLogo = item.tvgLogo
                val extraInfo = item.extraInfo
                if (rawUrl.isEmpty()) continue
                var normalizedUrl = rawUrl
                if (urlOrigin !in RETAIN_ORIGIN) {
                    normalizedUrl = getChannelUrl(rawUrl) ?: continue
                    if (Frozen.isUrlFrozen(normalizedUrl)) continue
                    if (FileTools.checkUrlByKeywords(normalizedUrl, blacklist)) continue
                }
                val channelId = Ids.stableResultId(normalizedUrl, headers)
                if (urlOrigin != "whitelist" && whitelistMaps != null &&
                    whitelistMaps.isUrlWhitelisted(normalizedUrl, name)
                ) {
                    urlOrigin = "whitelist"
                }
                if (skipValidation && urlOrigin !in RETAIN_ORIGIN && ipvType == null) {
                    val hostKey = host ?: ""
                    ipvType = ipvTypeData?.get(hostKey) ?: FileTools.fastGetIpvType(host)
                    if (ipvTypeData != null && hostKey.isNotEmpty()) ipvTypeData[hostKey] = ipvType ?: "ipv4"
                }
                if (channelId in existingMap) {
                    val existingIdx = existingMap[channelId]!!
                    val existingOrigin = channelList[existingIdx].origin
                    if (existingOrigin != "whitelist" && urlOrigin == "whitelist") {
                        channelList[existingIdx] = item.copy().also {
                            it.id = channelId
                            it.url = normalizedUrl
                            it.host = host ?: Urls.host(normalizedUrl)
                            it.origin = urlOrigin
                            it.ipvType = ipvType
                            it.extraInfo = extraInfo
                        }
                    }
                    continue
                }
                var supply = false
                if (urlOrigin !in RETAIN_ORIGIN && !skipValidation) {
                    if (ipvType == null) {
                        val hostKey = host ?: ""
                        val cachedType = ipvTypeData?.get(hostKey)
                        ipvType = if (cachedType != null) {
                            cachedType
                        } else {
                            val resolved = ipChecker.getIpvType(normalizedUrl)
                            if (ipvTypeData != null && hostKey.isNotEmpty()) ipvTypeData[hostKey] = resolved
                            resolved
                        }
                    }
                    if (!FileTools.checkIpvTypeMatch(ipvType)) continue
                    if (location.isNullOrEmpty() || isp.isNullOrEmpty()) {
                        val ip = ipChecker.getIp(normalizedUrl)
                        if (ip != null) {
                            val found = ipChecker.findMap(ip)
                            location = found?.first
                            isp = found?.second
                        }
                    }
                    if (!location.isNullOrEmpty() && locationList.isNotEmpty() && locationList.none { it in location }) {
                        if (!openSupply) continue
                        supply = true
                    }
                    if (!isp.isNullOrEmpty() && ispList.isNotEmpty() && ispList.none { it in isp }) {
                        if (!openSupply) continue
                        supply = true
                    }
                    host = host ?: Urls.host(normalizedUrl)
                }
                val newItem = item.copy()
                newItem.id = channelId
                newItem.url = normalizedUrl
                newItem.host = host ?: Urls.host(normalizedUrl)
                newItem.origin = urlOrigin
                newItem.ipvType = ipvType
                newItem.location = location
                newItem.isp = isp
                newItem.supply = supply
                channelList.add(newItem)
                existingMap[channelId] = channelList.size - 1
            } catch (_: Exception) {
                continue
            }
        }
    }

    private fun appendOldDataToInfoData(
        infoData: CategoryChannelData,
        cate: String,
        name: String,
        data: List<ChannelData>,
        whitelistMaps: WhitelistMaps?,
        blacklist: List<String>?,
        ipvTypeData: MutableMap<String, String>?
    ) {
        val config = Env.config
        fun appendAndCount(items: List<ChannelData>, origin: String?) {
            if (items.isNotEmpty()) {
                appendDataToInfoData(infoData, cate, name, items, origin, whitelistMaps, blacklist, ipvTypeData)
            }
        }
        appendAndCount(data.filter { it.origin == "whitelist" }, "whitelist")
        if (config.openLocal) appendAndCount(data.filter { it.origin == "local" }, "local")
        if (config.rtmpAvailable) appendAndCount(data.filter { it.origin == "hls" }, null)
        if (config.openHistory) appendAndCount(data.filter { it.origin !in listOf("hls", "local", "whitelist") }, null)
    }

    /** Port of `append_total_data` (candidates from every source for every template channel). */
    suspend fun appendTotalData(
        items: List<Pair<String, LinkedHashMap<String, MutableList<ChannelData>>>>,
        data: CategoryChannelData,
        subscribeResult: Map<String, List<ChannelData>>?,
        whitelistMaps: WhitelistMaps?,
        blacklist: List<String>?,
        reporter: Reporter?
    ) {
        val config = Env.config
        val unmatchCategory = Env.unmatchCategory
        val sourceNames = HashSet<String>()
        for ((cate, channelObj) in items) {
            if (cate == unmatchCategory) continue
            for (name in channelObj.keys) sourceNames.add(formatChannelName(name))
        }
        val urlHostsIpvType = LinkedHashMap<String, String>()
        for (obj in data.values) {
            for (valueList in obj.values) {
                for (value in valueList) {
                    val valueIpvType = value.ipvType
                    if (valueIpvType != null) urlHostsIpvType[Urls.host(value.url) ?: ""] = valueIpvType
                }
            }
        }
        // Resolve DNS for all subscription hosts up front (in parallel) so the
        // per-item IPv type lookup below is instantaneous.
        val hosts = subscribeResult?.values?.flatten()?.mapNotNull { Urls.host(it.url) }?.toSet() ?: emptySet()
        if (hosts.isNotEmpty()) ipChecker.prefetch(hosts)
        for ((cate, channelObj) in items) {
            if (cate == unmatchCategory) {
                for ((name, oldInfoList) in channelObj) {
                    if (oldInfoList.isNotEmpty()) {
                        appendDataToInfoData(
                            data, cate, name, oldInfoList, null, whitelistMaps, blacklist, urlHostsIpvType, skipValidation = true
                        )
                    }
                }
                continue
            }
            for ((name, oldInfoList) in channelObj) {
                if (oldInfoList.isNotEmpty()) {
                    appendOldDataToInfoData(data, cate, name, oldInfoList, whitelistMaps, blacklist, urlHostsIpvType)
                }
                if (config.openSubscribe) {
                    val nameResults = subscribeResult?.get(formatChannelName(name)) ?: emptyList()
                    appendDataToInfoData(data, cate, name, nameResults, "subscribe", whitelistMaps, blacklist, urlHostsIpvType)
                }
            }
        }
        if (config.openUnmatchCategory && subscribeResult != null) {
            for ((name, infoList) in subscribeResult) {
                if (name in sourceNames) continue
                appendDataToInfoData(
                    data, unmatchCategory, name, infoList, "subscribe", whitelistMaps, blacklist, urlHostsIpvType, skipValidation = true
                )
            }
        }
        var ipv4Count = 0
        var ipv6Count = 0
        var totalCount = 0
        for (channelObj in data.values) {
            for (infoList in channelObj.values) {
                for (item in infoList) {
                    when (item.ipvType) {
                        "ipv4" -> ipv4Count++
                        "ipv6" -> ipv6Count++
                    }
                }
                totalCount += infoList.size
            }
        }
        reporter?.info(
            "channels.aggregated",
            I18n.fmt(
                Env.t("log.channels_aggregated"), "channels" to sourceNames.size, "total" to totalCount,
                "ipv4" to ipv4Count, "ipv6" to ipv6Count
            ),
            phase = "aggregate",
            data = mapOf("channels" to sourceNames.size, "total" to totalCount, "ipv4" to ipv4Count, "ipv6" to ipv6Count)
        )
    }
}
