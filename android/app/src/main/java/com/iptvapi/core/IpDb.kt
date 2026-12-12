package com.iptvapi.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Reader for the IPIP.net `ipdb` format used by upstream `utils/ip_checker`
 * (`ipdb.City` + qqwry.ipdb). It reads through positional file access so the
 * 40 MB database never has to be held in memory, which matters on TV boxes.
 */
class IpDbReader(file: File) {
    private val channel: java.nio.channels.FileChannel = RandomAccessFile(file, "r").channel
    private val dataOffset: Long
    private val nodeCount: Long
    private val fields: List<String>
    private val languages: Map<String, Int>

    init {
        val header = read(0, 4)
        val metaLength = be32(header, 0).toLong() and 0xffffffffL
        val meta = Json.parse(String(read(4, metaLength.toInt()), Charsets.UTF_8)) as? Map<*, *>
            ?: throw IllegalArgumentException("ipdb meta error")
        @Suppress("UNCHECKED_CAST")
        fields = (meta["fields"] as? List<*>)?.map { it.toString() } ?: emptyList()
        nodeCount = (meta["node_count"] as? Number)?.toLong() ?: 0L
        @Suppress("UNCHECKED_CAST")
        val langs = (meta["languages"] as? Map<*, *>).orEmpty()
        languages = langs.entries.associate { it.key.toString() to (it.value as Number).toInt() }
        dataOffset = 4 + metaLength
        if (languages.isEmpty() || fields.isEmpty()) throw IllegalArgumentException("database meta error")
    }

    private fun read(position: Long, length: Int): ByteArray {
        val buffer = ByteBuffer.allocate(length)
        var done = 0
        while (done < length) {
            val n = channel.read(buffer, position + done)
            if (n <= 0) break
            done += n
        }
        return if (done == length) buffer.array() else buffer.array().copyOf(done)
    }

    private fun be32(bytes: ByteArray, offset: Int): Long {
        if (offset + 4 > bytes.size) return 0L
        return ((bytes[offset].toLong() and 0xff) shl 24) or ((bytes[offset + 1].toLong() and 0xff) shl 16) or
            ((bytes[offset + 2].toLong() and 0xff) shl 8) or (bytes[offset + 3].toLong() and 0xff)
    }

    private fun readNode(node: Long, idx: Int): Long = be32(read(dataOffset + idx * 4L + node * 8L, 4), 0)

    @Volatile
    private var v4Offset: Long = 0

    private fun findNode(bytes: ByteArray, bitCount: Int): Long {
        var idx = 0
        var node: Long
        if (bitCount == 32) {
            node = v4Offset
            if (node == 0L) {
                node = 0L
                for (i in 0 until 96) node = readNode(node, if (i >= 80) 1 else 0)
                v4Offset = node
            }
        } else {
            node = 0L
        }
        while (idx < bitCount) {
            if (node > nodeCount) break
            val bit = 1 and (bytes[idx shr 3].toInt() ushr (7 - (idx % 8)))
            node = readNode(node, bit)
            idx++
        }
        return node
    }

    private fun resolve(node: Long): String? {
        // Data records are addressed by byte, relative to the end of the 8-byte node area.
        val resolved = dataOffset + node - nodeCount + nodeCount * 8L
        val sizeBytes = read(resolved, 2)
        if (sizeBytes.size < 2) return null
        val size = ((sizeBytes[0].toLong() and 0xff) shl 8) or (sizeBytes[1].toLong() and 0xff)
        if (resolved + 2 + size > channel.size()) return null
        return String(read(resolved + 2, size.toInt()), Charsets.UTF_8)
    }

    fun find(addr: String, language: String = "CN"): List<String>? {
        val offset = languages[language] ?: return null
        val bytes = ipv4Bytes(addr) ?: return null
        val node = findNode(bytes, 32)
        if (node <= nodeCount) return null
        val text = resolve(node) ?: return null
        val parts = text.split("\t")
        if (parts.size < offset + fields.size) return null
        return parts.subList(offset, offset + fields.size)
    }

    /** `ipdb.City.find_map` equivalent: field name → value. */
    fun findMap(addr: String, language: String = "CN"): Map<String, String>? {
        val values = find(addr, language) ?: return null
        val map = LinkedHashMap<String, String>()
        fields.forEachIndexed { index, name -> map[name] = values[index] }
        return map
    }

    fun close() {
        runCatching { channel.close() }
    }

    companion object {
        fun ipv4Bytes(addr: String): ByteArray? {
            val parts = addr.trim().split('.')
            if (parts.size != 4) return null
            val bytes = ByteArray(4)
            for (i in 0 until 4) {
                val value = parts[i].toIntOrNull() ?: return null
                if (value !in 0..255) return null
                bytes[i] = value.toByte()
            }
            return bytes
        }

        fun isIpv6(addr: String): Boolean = addr.contains(':') && !addr.contains('.')
    }
}

/**
 * Port of upstream `IPChecker`: resolve hosts (preferring AAAA like the
 * Python `getaddrinfo` order) and map the IP to location / ISP via ipdb.
 */
class IpChecker(private val dbPath: File) {
    private var db: IpDbReader? = null
    private val urlHost = HashMap<String, String>()
    private val hostIp = HashMap<String, String?>()
    private val hostIpvType = HashMap<String, String>()
    private val lock = Any()

    private fun database(): IpDbReader? {
        db?.let { return it }
        synchronized(lock) {
            db?.let { return it }
            if (!dbPath.isFile) return null
            db = runCatching { IpDbReader(dbPath) }.getOrNull()
            return db
        }
    }

    fun getHost(url: String): String {
        synchronized(lock) {
            urlHost[url]?.let { return it }
            val host = extractHost(url)
            urlHost[url] = host
            return host
        }
    }

    private fun extractHost(url: String): String {
        // urlparse(url).hostname or url
        val schemeEnd = url.indexOf("://")
        val rest = if (schemeEnd >= 0) url.substring(schemeEnd + 3) else url
        var end = rest.length
        for (i in rest.indices) {
            val c = rest[i]
            if (c == '/' || c == '?' || c == '#') {
                end = i
                break
            }
        }
        var authority = rest.substring(0, end)
        val at = authority.lastIndexOf('@')
        if (at >= 0) authority = authority.substring(at + 1)
        // strip port, keeping IPv6 brackets handled below
        val hostname: String? = if (authority.startsWith("[")) {
            val closing = authority.indexOf(']')
            if (closing > 0) authority.substring(1, closing) else authority
        } else {
            val colon = authority.indexOf(':')
            if (colon >= 0) authority.substring(0, colon) else authority
        }
        return hostname?.lowercase() ?: url
    }

    fun getIpvType(url: String): String {
        val host = getHost(url)
        synchronized(lock) {
            hostIpvType[host]?.let { return it }
        }
        var ip: String? = null
        var ipvType = "ipv4"
        try {
            val addresses = java.net.InetAddress.getAllByName(host)
            ip = addresses.firstOrNull { it is java.net.Inet6Address }?.hostAddress
                ?: addresses.firstOrNull { it is java.net.Inet4Address }?.hostAddress
            ipvType = if (addresses.any { it is java.net.Inet6Address }) "ipv6" else "ipv4"
        } catch (_: Exception) {
            ip = null
            ipvType = "ipv4"
        }
        synchronized(lock) {
            hostIp[host] = ip
            hostIpvType[host] = ipvType
        }
        return ipvType
    }

    fun getIp(url: String): String? {
        val host = getHost(url)
        synchronized(lock) {
            if (hostIp.containsKey(host)) return hostIp[host]
        }
        getIpvType(url)
        synchronized(lock) { return hostIp[host] }
    }

    fun findMap(ip: String): Pair<String?, String?>? {
        val result = database()?.findMap(ip, "CN") ?: return null
        val locationParts = listOfNotNull(
            result["country_name"]?.takeIf { it.isNotEmpty() },
            result["region_name"]?.takeIf { it.isNotEmpty() },
            result["city_name"]?.takeIf { it.isNotEmpty() }
        )
        return locationParts.joinToString("-") to result["isp_domain"]
    }

    fun available(): Boolean = database() != null

    /** Resolve many hosts concurrently so later per-item lookups are cache hits. */
    suspend fun prefetch(hosts: Collection<String>) = coroutineScope {
        for (chunk in hosts.filter { it.isNotEmpty() }.chunked(16)) {
            val jobs = chunk.map { host ->
                async(Dispatchers.IO) {
                    runCatching { getIpvType("http://$host/") }
                }
            }
            jobs.forEach { it.await() }
        }
    }
}
