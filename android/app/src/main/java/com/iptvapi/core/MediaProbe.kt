package com.iptvapi.core

import java.io.ByteArrayOutputStream

class MediaInfo(
    val resolution: String?,
    val fps: Double?,
    val videoCodec: String?,
    val audioCodec: String?
)

/**
 * Media probe replacing upstream's `ffprobe` call. It parses the leading bytes
 * of a stream (MPEG-TS, FLV or an ISO BMFF `avcC`/`hvcC` configuration record)
 * to find the H.264 / H.265 SPS and derives resolution, frame rate and codec
 * names, which is exactly the set of fields upstream takes from ffprobe.
 */
object MediaProbe {

    private class BitReader(val data: ByteArray) {
        var bitPos = 0
        val end = data.size * 8

        fun u(n: Int): Int {
            var value = 0
            for (i in 0 until n) {
                if (bitPos >= end) throw IllegalStateException("bitstream overrun")
                val byte = data[bitPos shr 3].toInt() and 0xff
                value = (value shl 1) or ((byte shr (7 - (bitPos and 7))) and 1)
                bitPos++
            }
            return value
        }

        fun u1(): Int = u(1)

        fun ue(): Int {
            var zeros = 0
            while (u1() == 0) {
                zeros++
                if (zeros > 31) throw IllegalStateException("bad exp-golomb")
            }
            val suffix = if (zeros == 0) 0 else u(zeros)
            return ((1L shl zeros) - 1 + suffix).toInt()
        }

        fun se(): Int {
            val k = ue()
            return if (k % 2 == 0) -(k / 2) else (k + 1) / 2
        }

        fun u32(): Long = (u(16).toLong() shl 16) or u(16).toLong()
    }

    /** Remove emulation prevention bytes (00 00 03) from a NAL unit payload. */
    private fun rbsp(nal: ByteArray, start: Int, end: Int): ByteArray {
        val out = ByteArray(end - start)
        var o = 0
        var zeros = 0
        for (i in start until end) {
            val b = nal[i].toInt() and 0xff
            if (zeros >= 2 && b == 3) {
                zeros = 0
                continue
            }
            out[o++] = nal[i]
            zeros = if (b == 0) zeros + 1 else 0
        }
        return out.copyOf(o)
    }

    private fun skipH264ScalingList(br: BitReader, size: Int) {
        var lastScale = 8
        var nextScale = 8
        for (j in 0 until size) {
            if (nextScale != 0) {
                val deltaScale = br.se()
                nextScale = (lastScale + deltaScale + 256) % 256
            }
            lastScale = if (nextScale == 0) lastScale else nextScale
        }
    }

    private class SpsResult(val width: Int, val height: Int, val timingFps: Double?)

    private fun parseAvcSps(nal: ByteArray, start: Int, end: Int): SpsResult? {
        return runCatching {
            val rbsp = rbsp(nal, start, end)
            val br = BitReader(rbsp)
            val profileIdc = br.u(8)
            br.u(8)
            br.u(8) // constraint flags, level
            br.ue() // seq_parameter_set_id
            var chromaFormatIdc = 1
            if (profileIdc in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
                chromaFormatIdc = br.ue()
                if (chromaFormatIdc == 3) br.u(1)
                br.ue()
                br.ue()
                br.u(1)
                if (br.u(1) == 1) {
                    val count = if (chromaFormatIdc != 3) 8 else 12
                    for (i in 0 until count) {
                        if (br.u(1) == 1) skipH264ScalingList(br, if (i < 6) 16 else 64)
                    }
                }
            }
            br.ue() // log2_max_frame_num_minus4
            val picOrderCntType = br.ue()
            if (picOrderCntType == 0) {
                br.ue()
            } else if (picOrderCntType == 1) {
                br.u(1)
                br.se()
                br.se()
                val cycle = br.ue()
                for (i in 0 until cycle) br.se()
            }
            br.ue() // max_num_ref_frames
            br.u(1) // gaps_in_frame_num_value_allowed_flag
            val picWidthInMbs = br.ue() + 1
            val picHeightInMapUnits = br.ue() + 1
            val frameMbsOnlyFlag = br.u(1)
            if (frameMbsOnlyFlag == 0) br.u(1)
            br.u(1) // direct_8x8_inference_flag
            var cropLeft = 0
            var cropRight = 0
            var cropTop = 0
            var cropBottom = 0
            if (br.u(1) == 1) {
                cropLeft = br.ue()
                cropRight = br.ue()
                cropTop = br.ue()
                cropBottom = br.ue()
            }
            var timingFps: Double? = null
            if (br.u(1) == 1) { // vui_parameters_present_flag
                if (br.u(1) == 1) { // aspect_ratio_info_present_flag
                    if (br.u(8) == 255) {
                        br.u(16)
                        br.u(16)
                    }
                }
                if (br.u(1) == 1) br.u(1) // overscan
                if (br.u(1) == 1) { // video_signal_type_present_flag
                    br.u(3)
                    br.u(1)
                    if (br.u(1) == 1) {
                        br.u(8)
                        br.u(8)
                        br.u(8)
                    }
                }
                if (br.u(1) == 1) { // chroma_loc_info_present_flag
                    br.ue()
                    br.ue()
                }
                if (br.u(1) == 1) { // timing_info_present_flag
                    val numUnitsInTick = br.u32()
                    val timeScale = br.u32()
                    val fixedFrameRateFlag = br.u(1)
                    if (fixedFrameRateFlag == 1 && numUnitsInTick > 0 && timeScale > 0) {
                        timingFps = timeScale.toDouble() / (2.0 * numUnitsInTick)
                    }
                }
            }
            val subWC = when (chromaFormatIdc) {
                1 -> 2
                2 -> 2
                else -> 1
            }
            val subHC = when (chromaFormatIdc) {
                1 -> 2
                2 -> 1
                else -> 1
            }
            val cropUnitX = if (chromaFormatIdc == 0) 1 else subWC
            val cropUnitY = if (chromaFormatIdc == 0) (2 - frameMbsOnlyFlag) else subHC * (2 - frameMbsOnlyFlag)
            val width = picWidthInMbs * 16 - (cropLeft + cropRight) * cropUnitX
            val height = (2 - frameMbsOnlyFlag) * picHeightInMapUnits * 16 - (cropTop + cropBottom) * cropUnitY
            SpsResult(width, height, timingFps)
        }.getOrNull()
    }

    private fun skipHevcProfileTierLevel(br: BitReader, maxSubLayersMinus1: Int) {
        br.u(2)
        br.u(1)
        br.u(5)
        br.u(32)
        br.u(4)
        br.u(43 + 1)
        br.u(8)
        val profilePresent = BooleanArray(maxSubLayersMinus1)
        val levelPresent = BooleanArray(maxSubLayersMinus1)
        for (i in 0 until maxSubLayersMinus1) {
            profilePresent[i] = br.u(1) == 1
            levelPresent[i] = br.u(1) == 1
        }
        if (maxSubLayersMinus1 > 0) for (i in maxSubLayersMinus1 until 8) br.u(2)
        for (i in 0 until maxSubLayersMinus1) {
            if (profilePresent[i]) br.u(88)
            if (levelPresent[i]) br.u(8)
        }
    }

    private fun skipHevcScalingListData(br: BitReader) {
        for (sizeId in 0..3) {
            val step = if (sizeId == 3) 3 else 1
            var matrixId = 0
            while (matrixId < 6) {
                val predMode = br.u(1)
                var delta = 0
                if (predMode == 0) delta = br.ue()
                val coefNum = minOf(64, 1 shl (4 + (sizeId shl 1)))
                if (sizeId > 1) br.se()
                if (predMode == 0 && delta != 0) {
                    val refSize = (sizeId - delta).coerceAtLeast(0)
                    val refCoefNum = minOf(coefNum, minOf(64, 1 shl (4 + (refSize shl 1))))
                    for (i in 0 until refCoefNum) br.se()
                } else {
                    for (i in 0 until coefNum) br.se()
                }
                matrixId += step
            }
        }
    }

    private fun parseHevcSps(nal: ByteArray, start: Int, end: Int): SpsResult? {
        return runCatching {
            val rbsp = rbsp(nal, start, end)
            val br = BitReader(rbsp)
            br.u(4) // sps_video_parameter_set_id
            val maxSubLayersMinus1 = br.u(3)
            br.u(1)
            skipHevcProfileTierLevel(br, maxSubLayersMinus1)
            br.ue() // sps_seq_parameter_set_id
            val chromaFormatIdc = br.ue()
            if (chromaFormatIdc == 3) br.u(1)
            val picWidth = br.ue()
            val picHeight = br.ue()
            var cropLeft = 0
            var cropRight = 0
            var cropTop = 0
            var cropBottom = 0
            if (br.u(1) == 1) {
                cropLeft = br.ue()
                cropRight = br.ue()
                cropTop = br.ue()
                cropBottom = br.ue()
            }
            br.ue() // bit_depth_luma_minus8
            br.ue() // bit_depth_chroma_minus8
            val log2MaxPicOrderCntLsbMinus4 = br.ue()
            val subLayerOrderingInfoPresentFlag = br.u(1)
            var startIdx = if (subLayerOrderingInfoPresentFlag == 1) 0 else maxSubLayersMinus1
            while (startIdx <= maxSubLayersMinus1) {
                br.ue()
                br.ue()
                br.ue()
                startIdx++
            }
            br.ue() // log2_min_luma_coding_block_size_minus3
            br.ue() // log2_diff_max_min_luma_coding_block_size
            br.ue() // log2_min_transform_block_size_minus2
            br.ue() // log2_diff_max_min_transform_block_size
            br.ue() // max_transform_hierarchy_depth_inter
            br.ue() // max_transform_hierarchy_depth_intra
            if (br.u(1) == 1) { // scaling_list_enabled_flag
                if (br.u(1) == 1) skipHevcScalingListData(br)
            }
            br.u(1) // amp_enabled_flag
            br.u(1) // sample_adaptive_offset_enabled_flag
            if (br.u(1) == 1) { // pcm_enabled_flag
                br.u(4)
                br.u(4)
                br.ue()
                br.ue()
                br.u(1)
            }
            val numShortTermRefPicSets = br.ue()
            for (stRpsIdx in 0 until numShortTermRefPicSets) {
                var interRefPicSetPredictionFlag = 0
                if (stRpsIdx != 0) interRefPicSetPredictionFlag = br.u(1)
                if (interRefPicSetPredictionFlag == 1) {
                    if (stRpsIdx == numShortTermRefPicSets) br.ue()
                    br.u(1)
                    val absDeltaRpsMinus1 = br.ue()
                    // use_delta_flag is not present while parsing an SPS.
                    for (j in 0..absDeltaRpsMinus1) {
                        br.u(1)
                    }
                } else {
                    val numNegativePics = br.ue()
                    val numPositivePics = br.ue()
                    for (i in 0 until numNegativePics) {
                        br.ue()
                        br.u(1)
                    }
                    for (i in 0 until numPositivePics) {
                        br.ue()
                        br.u(1)
                    }
                }
            }
            if (br.u(1) == 1) { // long_term_ref_pics_present_flag
                val numLongTerm = br.ue()
                for (i in 0 until numLongTerm) {
                    br.u(log2MaxPicOrderCntLsbMinus4 + 4)
                    br.u(1)
                }
            }
            br.u(1) // sps_temporal_mvp_enabled_flag
            br.u(1) // strong_intra_smoothing_enabled_flag
            var timingFps: Double? = null
            if (br.u(1) == 1) { // vui_parameters_present_flag
                if (br.u(1) == 1) { // aspect_ratio_info_present_flag
                    if (br.u(8) == 255) {
                        br.u(16)
                        br.u(16)
                    }
                }
                if (br.u(1) == 1) br.u(1) // overscan
                if (br.u(1) == 1) { // video_signal_type_present_flag
                    br.u(3)
                    br.u(1)
                    if (br.u(1) == 1) {
                        br.u(8)
                        br.u(8)
                        br.u(8)
                    }
                }
                if (br.u(1) == 1) { // chroma_loc_info_present_flag
                    br.ue()
                    br.ue()
                }
                br.u(1) // neutral_chroma_indication_flag
                br.u(1) // field_seq_flag
                if (br.u(1) == 1) { // frame_field_info_present_flag
                    br.u(4)
                    br.u(2)
                }
                if (br.u(1) == 1) { // default_display_window_flag
                    br.ue()
                    br.ue()
                    br.ue()
                    br.ue()
                }
                if (br.u(1) == 1) { // vui_timing_info_present_flag
                    val numUnitsInTick = br.u32()
                    val timeScale = br.u32()
                    if (numUnitsInTick > 0 && timeScale > 0) timingFps = timeScale.toDouble() / numUnitsInTick
                }
            }
            val subWidthC = when (chromaFormatIdc) {
                1 -> 2
                2 -> 2
                else -> 1
            }
            val subHeightC = when (chromaFormatIdc) {
                1 -> 2
                2 -> 1
                else -> 1
            }
            val cropUnitX = if (chromaFormatIdc == 0) 1 else subWidthC
            val cropUnitY = if (chromaFormatIdc == 0) 1 else subHeightC
            SpsResult(
                picWidth - (cropLeft + cropRight) * cropUnitX,
                picHeight - (cropTop + cropBottom) * cropUnitY,
                timingFps
            )
        }.getOrNull()
    }

    private class EsResult(val resolution: String?, val timingFps: Double?)

    /** Scan an Annex-B byte stream for the first SPS (H.264 type 7 / HEVC type 33). */
    private fun scanAnnexB(es: ByteArray, hevc: Boolean): EsResult {
        var i = 0
        while (i + 4 < es.size) {
            if (es[i].toInt() == 0 && es[i + 1].toInt() == 0 && es[i + 2].toInt() == 1) {
                val header = es[i + 3].toInt() and 0xff
                val nalType = if (hevc) (header shr 1) and 0x3F else header and 0x1F
                // find next start code
                var j = i + 3
                var end = es.size
                while (j + 3 < es.size) {
                    if (es[j].toInt() == 0 && es[j + 1].toInt() == 0 && es[j + 2].toInt() == 1) {
                        end = j
                        break
                    }
                    j++
                }
                if (nalType == if (hevc) 33 else 7) {
                    // Skip the NAL unit header (1 byte for H.264, 2 bytes for HEVC).
                    val sps = if (hevc) parseHevcSps(es, i + 5, end) else parseAvcSps(es, i + 4, end)
                    if (sps != null && sps.width > 0 && sps.height > 0) {
                        return EsResult("${sps.width}x${sps.height}", sps.timingFps)
                    }
                }
                i = end
                continue
            }
            i++
        }
        return EsResult(null, null)
    }

    /** Parse an AVCDecoderConfigurationRecord / HEVCDecoderConfigurationRecord starting at [offset]. */
    private fun parseConfigRecord(data: ByteArray, offset: Int, hevc: Boolean): EsResult {
        if (offset >= data.size) return EsResult(null, null)
        val nalus = ArrayList<ByteArray>()
        return runCatching {
            if (!hevc) {
                var pos = offset + 5
                val count = data[pos - 1].toInt() and 0x1F
                for (i in 0 until count) {
                    val length = ((data[pos].toInt() and 0xff) shl 8) or (data[pos + 1].toInt() and 0xff)
                    pos += 2
                    if (length <= 0 || pos + length > data.size) break
                    nalus.add(data.copyOfRange(pos, pos + length))
                    pos += length
                }
            } else {
                var pos = offset + 23
                val numArrays = data[pos - 1].toInt() and 0xff
                for (a in 0 until numArrays) {
                    pos += 1
                    val numNalus = ((data[pos].toInt() and 0xff) shl 8) or (data[pos + 1].toInt() and 0xff)
                    pos += 2
                    for (n in 0 until numNalus) {
                        val length = ((data[pos].toInt() and 0xff) shl 8) or (data[pos + 1].toInt() and 0xff)
                        pos += 2
                        if (length <= 0 || pos + length > data.size) {
                            pos = data.size
                            break
                        }
                        nalus.add(data.copyOfRange(pos, pos + length))
                        pos += length
                    }
                    if (pos >= data.size) break
                }
            }
            for (nal in nalus) {
                val sps = if (hevc) parseHevcSps(nal, 2, nal.size) else parseAvcSps(nal, 1, nal.size)
                if (sps != null && sps.width > 0 && sps.height > 0) return EsResult("${sps.width}x${sps.height}", sps.timingFps)
            }
            EsResult(null, null)
        }.getOrDefault(EsResult(null, null))
    }

    private fun be16(b: ByteArray, i: Int): Int = ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
    private fun be24(b: ByteArray, i: Int): Int = (be16(b, i) shl 8) or (b[i + 2].toInt() and 0xff)
    private fun be32(b: ByteArray, i: Int): Long =
        ((b[i].toLong() and 0xff) shl 24) or ((b[i + 1].toLong() and 0xff) shl 16) or ((b[i + 2].toLong() and 0xff) shl 8) or (b[i + 3].toLong() and 0xff)

    private fun u32(b: ByteArray, i: Int): Long = be32(b, i)

    private fun probeFlv(data: ByteArray): MediaInfo? {
        var pos = 13 // FLV signature (9) + PreviousTagSize0 (4)
        var videoCodec: String? = null
        var audioCodec: String? = null
        var es = EsResult(null, null)
        var videoTags = 0
        var firstTs = -1L
        var lastTs = -1L
        while (pos + 11 <= data.size) {
            val tagType = data[pos].toInt() and 0xff
            val dataSize = be24(data, pos + 1)
            val ts = ((data[pos + 7].toLong() and 0xff) shl 24) or ((data[pos + 4].toLong() and 0xff) shl 16) or
                ((data[pos + 5].toLong() and 0xff) shl 8) or (data[pos + 6].toLong() and 0xff)
            val body = pos + 11
            if (dataSize < 0 || body + dataSize > data.size) break
            if (tagType == 9 && dataSize > 1) {
                videoTags++
                if (firstTs < 0) firstTs = ts
                lastTs = ts
                val first = data[body].toInt() and 0xff
                val codecId = first and 0x0F
                val isExHeader = (first and 0x80) != 0
                if (data[body + 1].toInt() == 0) { // AVC/HEVC sequence header
                    var offset = body + 5
                    val fourcc = String(data, body + 5, 4, Charsets.US_ASCII)
                    val hevc = isExHeader && (fourcc == "hvc1" || fourcc == "hev1")
                    videoCodec = when {
                        hevc -> "hevc"
                        codecId == 7 -> "h264"
                        else -> null
                    }
                    if (isExHeader) offset += 4
                    es = parseConfigRecord(data, offset, hevc)
                } else if (videoCodec == null) {
                    videoCodec = when (codecId) {
                        7 -> "h264"
                        12 -> "hevc"
                        else -> null
                    }
                }
            } else if (tagType == 8 && dataSize > 1 && audioCodec == null) {
                val soundFormat = (data[body].toInt() and 0xf0) shr 4
                audioCodec = when (soundFormat) {
                    2 -> "mp3"
                    10 -> "aac"
                    1 -> "adpcm_swf"
                    else -> null
                }
            }
            pos = body + dataSize + 4
            if (es.resolution != null && audioCodec != null) break
        }
        if (videoCodec == null && es.resolution == null) return null
        val fps = es.timingFps ?: if (videoTags >= 3 && lastTs > firstTs) (videoTags - 1) * 1000.0 / (lastTs - firstTs) else null
        return MediaInfo(es.resolution, fps, videoCodec, audioCodec)
    }

    private fun findTsOffset(data: ByteArray): Int {
        val limit = minOf(data.size - 188, 188 * 4)
        for (o in 0..limit) {
            if (data[o] != 0x47.toByte()) continue
            val ok = (o + 188 >= data.size || data[o + 188] == 0x47.toByte()) &&
                (o + 376 >= data.size || data[o + 376] == 0x47.toByte())
            if (ok) return o
        }
        return -1
    }

    private fun mpegAudioName(first: ByteArray?): String? {
        if (first == null || first.size < 4) return null
        if ((first[0].toInt() and 0xff) != 0xFF || (first[1].toInt() and 0xE0) != 0xE0) return null
        val version = (first[1].toInt() shr 3) and 0x03
        val layer = (first[1].toInt() shr 1) and 0x03
        return when (layer) {
            1 -> "mp3"
            2 -> "mp2"
            3 -> "mp1"
            else -> if (version == 3) "mp2" else "mp3"
        }
    }

    private fun probeTs(data: ByteArray, start: Int): MediaInfo? {
        val pmtPids = HashSet<Int>()
        var streams = ArrayList<Pair<Int, Int>>()
        var videoPid = -1
        var videoType = -1
        var audioPid = -1
        var audioType = -1
        var es = ByteArrayOutputStream()
        var inPes = false
        val ptsList = ArrayList<Long>()
        var audioEs = ByteArrayOutputStream()
        var audioInPes = false
        var audioSamples = 0
        var found = EsResult(null, null)
        var pos = start
        var pesCount = 0
        var esResult = EsResult(null, null)
        while (pos + 188 <= data.size) {
            if (data[pos] != 0x47.toByte()) {
                pos++
                continue
            }
            val b1 = data[pos + 1].toInt() and 0xff
            val pid = ((b1 and 0x1F) shl 8) or (data[pos + 2].toInt() and 0xff)
            val pusi = b1 and 0x40
            val b3 = data[pos + 3].toInt() and 0xff
            val afc = (b3 shr 4) and 0x03
            var payloadStart = pos + 4
            if (afc == 2 || afc == 3) {
                val afLen = data[pos + 4].toInt() and 0xff
                payloadStart = pos + 5 + afLen
            }
            if (afc != 1 && afc != 3 || payloadStart >= pos + 188) {
                pos += 188
                continue
            }
            val payloadLen = pos + 188 - payloadStart
            if (pid == 0 && pusi != 0) {
                val pointer = data[payloadStart].toInt() and 0xff
                val t = payloadStart + 1 + pointer
                if (t + 12 <= data.size && (data[t].toInt() and 0xff) == 0x00) {
                    val sectionLength = ((data[t + 1].toInt() and 0x0F) shl 8) or (data[t + 2].toInt() and 0xff)
                    var p = t + 8
                    val end = t + 3 + sectionLength - 4
                    while (p + 4 <= end && p + 4 <= data.size) {
                        val program = be16(data, p)
                        val pmt = be16(data, p + 2) and 0x1FFF
                        if (program != 0 && pmt != 0) pmtPids.add(pmt)
                        p += 4
                    }
                }
            } else if (pid in pmtPids && pusi != 0 && streams.isEmpty()) {
                val pointer = data[payloadStart].toInt() and 0xff
                val t = payloadStart + 1 + pointer
                if (t + 12 <= data.size && (data[t].toInt() and 0xff) == 0x02) {
                    val sectionLength = ((data[t + 1].toInt() and 0x0F) shl 8) or (data[t + 2].toInt() and 0xff)
                    val programInfoLength = ((data[t + 10].toInt() and 0x0F) shl 8) or (data[t + 11].toInt() and 0xff)
                    var p = t + 12 + programInfoLength
                    val end = t + 3 + sectionLength - 4
                    while (p + 5 <= end && p + 5 <= data.size) {
                        val streamType = data[p].toInt() and 0xff
                        val esPid = ((data[p + 1].toInt() and 0x1F) shl 8) or (data[p + 2].toInt() and 0xff)
                        // The top 4 bits are reserved; many encoders set them, so mask them.
                        val esInfoLength = be16(data, p + 3) and 0x0FFF
                        var descriptor = 0
                        var d = p + 5
                        val dEnd = minOf(p + 5 + esInfoLength, data.size)
                        while (d + 2 <= dEnd) {
                            val tag = data[d].toInt() and 0xff
                            val len = data[d + 1].toInt() and 0xff
                            if (tag == 0x6A || tag == 0x7A || tag == 0x7B) descriptor = tag
                            d += 2 + len
                        }
                        streams.add(streamType to esPid)
                        if (videoPid < 0 && isVideoType(streamType)) {
                            videoPid = esPid
                            videoType = streamType
                        } else if (audioPid < 0 && isAudioType(streamType)) {
                            audioPid = esPid
                            audioType = streamType
                        }
                        if (descriptor != 0 && audioPid == esPid) audioType = descriptor
                        p += 5 + esInfoLength
                    }
                }
            } else if (pid == videoPid && videoPid >= 0) {
                if (pusi != 0) {
                    if (inPes && es.size() > 0 && esResult.resolution == null) {
                        esResult = scanAnnexB(es.toByteArray(), videoType == 0x24)
                        if (esResult.resolution != null) found = esResult
                    }
                    // PES start
                    if (payloadLen >= 14 && data[payloadStart].toInt() == 0 && data[payloadStart + 1].toInt() == 0 &&
                        data[payloadStart + 2].toInt() == 1
                    ) {
                        val headerLength = data[payloadStart + 8].toInt() and 0xff
                        val flags = data[payloadStart + 7].toInt() and 0xff
                        if (flags and 0x80 != 0 && payloadLen >= 14) {
                            val p0 = data[payloadStart + 9].toInt() and 0xff
                            val p1 = data[payloadStart + 10].toInt() and 0xff
                            val p2 = data[payloadStart + 11].toInt() and 0xff
                            val p3 = data[payloadStart + 12].toInt() and 0xff
                            val p4 = data[payloadStart + 13].toInt() and 0xff
                            val pts = ((p0 shr 1 and 0x07).toLong() shl 30) or ((p1 and 0xff).toLong() shl 22) or
                                ((p2 shr 1).toLong() shl 15) or ((p3 and 0xff).toLong() shl 7) or ((p4 shr 1).toLong())
                            ptsList.add(pts)
                        }
                        val dataOffset = 9 + headerLength
                        es = ByteArrayOutputStream()
                        if (dataOffset < payloadLen) es.write(data, payloadStart + dataOffset, payloadLen - dataOffset)
                        inPes = true
                        pesCount++
                    } else {
                        inPes = false
                    }
                } else if (inPes) {
                    es.write(data, payloadStart, payloadLen)
                }
            } else if (pid == audioPid && audioPid >= 0 && audioType in intArrayOf(3, 4) && audioSamples == 0) {
                if (pusi != 0) {
                    if (payloadLen >= 9 && data[payloadStart].toInt() == 0 && data[payloadStart + 2].toInt() == 1) {
                        val headerLength = data[payloadStart + 8].toInt() and 0xff
                        val dataOffset = 9 + headerLength
                        audioEs = ByteArrayOutputStream()
                        if (dataOffset < payloadLen) audioEs.write(data, payloadStart + dataOffset, payloadLen - dataOffset)
                        audioInPes = true
                    }
                } else if (audioInPes && audioEs.size() < 64) {
                    audioEs.write(data, payloadStart, payloadLen)
                }
            }
            pos += 188
        }
        if (found.resolution == null && es.size() > 0) {
            esResult = scanAnnexB(es.toByteArray(), videoType == 0x24)
            if (esResult.resolution != null) found = esResult
        }
        val videoCodec = codecName(videoType)
        var audioCodec = codecName(audioType)
        if (audioType == 3 || audioType == 4) audioCodec = mpegAudioName(audioEs.toByteArray())
        if (videoCodec == null) return null
        var fps = found.timingFps
        if (fps == null && ptsList.size >= 3) {
            // Presentation timestamps arrive in decode order (B-frames reorder them), so
            // measure the span of the sorted timestamps like ffprobe's r_frame_rate does.
            val sorted = ptsList.distinct().sorted()
            val span = sorted.last() - sorted.first()
            if (span > 0) {
                val estimated = (sorted.size - 1) * 90000.0 / span
                if (estimated in 1.0..240.0) fps = estimated
            }
        }
        return MediaInfo(found.resolution, fps, videoCodec, audioCodec)
    }

    private fun isVideoType(type: Int): Boolean = type in intArrayOf(0x1B, 0x24, 0x02, 0x10, 0x01)
    private fun isAudioType(type: Int): Boolean = type in intArrayOf(0x03, 0x04, 0x0F, 0x11, 0x06, 0x81, 0x82, 0x83, 0x87)

    private fun codecName(type: Int): String? = when (type) {
        0x1B -> "h264"
        0x24 -> "hevc"
        0x02 -> "mpeg2video"
        0x10 -> "mpeg4"
        0x0F, 0x11 -> "aac"
        0x81 -> "ac3"
        0x82 -> "dts"
        0x83 -> "eac3"
        0x87 -> "eac3"
        0x6A -> "ac3"
        0x7A -> "eac3"
        0x7B -> "dts"
        else -> null
    }

    fun probe(sample: ByteArray): MediaInfo? {
        if (sample.size < 16) return null
        return runCatching {
            if (sample.size >= 3 && sample[0] == 'F'.code.toByte() && sample[1] == 'L'.code.toByte() && sample[2] == 'V'.code.toByte()) {
                probeFlv(sample)
            } else {
                val tsOffset = findTsOffset(sample)
                if (tsOffset >= 0) {
                    probeTs(sample, tsOffset)
                } else {
                    // Fall back to an ISO BMFF configuration record (fMP4 init segment).
                    val avcIdx = indexOf(sample, "avcC".toByteArray(Charsets.US_ASCII))
                    val hvcIdx = indexOf(sample, "hvcC".toByteArray(Charsets.US_ASCII))
                    val hevc = hvcIdx >= 0 && (avcIdx < 0 || hvcIdx < avcIdx)
                    val idx = if (hevc) hvcIdx else avcIdx
                    if (idx >= 0) {
                        val es = parseConfigRecord(sample, idx + 4, hevc)
                        if (es.resolution != null) MediaInfo(es.resolution, es.timingFps, if (hevc) "hevc" else "h264", null) else null
                    } else null
                }
            }
        }.getOrNull()
    }

    private fun indexOf(data: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..data.size - needle.size) {
            for (j in needle.indices) {
                if (data[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
