package com.iptvapi.core

import java.io.File

/**
 * Port of the iptv-oss addition `fourk_group.py`: append a "4K专区" group to
 * the result files for every valid interface whose measured resolution is
 * 3840x2160 or larger.
 *
 * Rules (identical to the original):
 *  - the group is additive, original groups and demo.txt are never modified;
 *  - no 4K interface → no group;
 *  - re-runs first strip a previously appended group (idempotent);
 *  - only interfaces that really exist in the current result files are added;
 *  - all failures are swallowed: grouping can never break the update.
 */
object Fourk {
    const val TXT_GROUP_HEADER = "4K专区,#genre#"
    const val M3U_GROUP = "4K专区"

    fun is4k(resolution: String?): Boolean {
        return runCatching {
            val parts = (resolution ?: "").lowercase().split("x", limit = 2)
            parts[0].trim().toInt() >= 3840 || parts[1].trim().toInt() >= 2160
        }.getOrDefault(false)
    }

    /** Valid results of the latest run with a 4K resolution: (channel name, url). */
    fun collectEntries(resultJsonl: File): List<Pair<String, String>> {
        val entries = ArrayList<Pair<String, String>>()
        val seen = HashSet<String>()
        for (line in FileTools.readText(resultJsonl)?.lineSequence() ?: emptySequence()) {
            val event = runCatching { Json.parseObject(line) }.getOrNull() ?: continue
            if (event["event"] != "speed_test.valid_result") continue
            val url = event["url"] as? String ?: ""
            if (url.isEmpty() || url in seen || !is4k(event["resolution"] as? String)) continue
            seen.add(url)
            entries.add((event["name"] as? String ?: "") to url)
        }
        return entries
    }

    fun rebuildTxt(txtPath: File, entriesIn: List<Pair<String, String>>) {
        val lines = FileTools.readText(txtPath)?.lineSequence()?.toMutableList() ?: return
        while (lines.isNotEmpty() && lines.last().isBlank()) lines.removeAt(lines.size - 1)
        val txtUrls = lines.filter { "," in it && !it.trim().endsWith("#genre#") }
            .map { it.substringAfterLast(',').trim() }.toSet()
        val entries = entriesIn.filter { it.second in txtUrls }
        val out = ArrayList<String>()
        var skipping = false
        for (line in lines) {
            if (line.trim() == TXT_GROUP_HEADER) {
                skipping = true
                continue
            }
            if (skipping) {
                if (line.trim().endsWith("#genre#")) skipping = false else continue
            }
            out.add(line)
        }
        if (entries.isNotEmpty()) {
            out.add(TXT_GROUP_HEADER)
            for ((name, url) in entries) out.add("$name,$url")
        }
        txtPath.writeText(out.joinToString("\n") + "\n", Charsets.UTF_8)
    }

    fun rebuildM3u(m3uPath: File, entriesIn: List<Pair<String, String>>) {
        val lines = FileTools.readText(m3uPath)?.lineSequence()?.toMutableList() ?: return
        val presentUrls = HashSet<String>()
        for (i in lines.indices) {
            if (lines[i].startsWith("#EXTINF") && i + 1 < lines.size) presentUrls.add(lines[i + 1].trim())
        }
        val entries = entriesIn.filter { it.second in presentUrls }
        val header = if (lines.isNotEmpty() && lines[0].startsWith("#EXTM3U")) lines[0] else null
        val body = if (header != null) lines.drop(1) else lines
        val kept = ArrayList<String>()
        var i = 0
        while (i < body.size) {
            val line = body[i]
            if (line.startsWith("#EXTINF") && "group-title=\"$M3U_GROUP\"" in line) {
                i += 2
                continue
            }
            kept.add(line)
            i++
        }
        if (entries.isNotEmpty()) {
            for ((name, url) in entries) {
                kept.add("#EXTINF:-1 tvg-name=\"$name\" group-title=\"$M3U_GROUP\",$name")
                kept.add(url)
            }
        }
        val sb = StringBuilder()
        if (header != null) sb.append(header).append('\n')
        sb.append(kept.joinToString("\n")).append('\n')
        m3uPath.writeText(sb.toString(), Charsets.UTF_8)
    }

    /** Port of `apply_fourk_group`: best effort, never throws. */
    fun apply(reporter: Reporter?): Map<String, Any?> {
        return try {
            val entries = collectEntries(Env.paths.resultJsonlPath)
            if (entries.isEmpty()) return mapOf("status" to "no_4k")
            val txtPath = Env.paths.resolve(Env.config.finalFile)
            if (txtPath.isFile) rebuildTxt(txtPath, entries)
            val m3uPath = File(txtPath.parentFile, txtPath.nameWithoutExtension + ".m3u")
            if (m3uPath.isFile) rebuildM3u(m3uPath, entries)
            reporter?.info(
                "fourk.group_applied", "4K专区 appended: ${entries.size} interface(s)", phase = "output", data = mapOf("count" to entries.size)
            )
            mapOf("status" to "ok", "count" to entries.size)
        } catch (_: Exception) {
            mapOf("status" to "error")
        }
    }
}
