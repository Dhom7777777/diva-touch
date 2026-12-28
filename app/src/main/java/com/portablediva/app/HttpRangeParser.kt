package com.portablediva.app

data class ByteRange(val start: Long, val end: Long) {
    val length: Long get() = end - start + 1
}

sealed class RangeParseResult {
    data class Single(val range: ByteRange) : RangeParseResult()
    object MultiRangeUnsupported : RangeParseResult()
    object Invalid : RangeParseResult()
}

object HttpRangeParser {
    fun parse(header: String?, totalLength: Long): ByteRange? {
        val res = parseResult(header, totalLength)
        return if (res is RangeParseResult.Single) res.range else null
    }

    fun parseResult(header: String?, totalLength: Long): RangeParseResult {
        if (header == null || totalLength <= 0L) return RangeParseResult.Invalid
        val trimmed = header.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return RangeParseResult.Invalid

        val rawSpec = trimmed.substring(6).trim()
        if (rawSpec.contains(',')) return RangeParseResult.MultiRangeUnsupported

        val dash = rawSpec.indexOf('-')
        if (dash < 0) return RangeParseResult.Invalid

        val startPart = rawSpec.substring(0, dash).trim()
        val endPart = rawSpec.substring(dash + 1).trim()

        if (startPart.isEmpty()) {
            val suffix = endPart.toLongOrNull() ?: return RangeParseResult.Invalid
            if (suffix <= 0L) return RangeParseResult.Invalid
            val start = (totalLength - suffix).coerceAtLeast(0L)
            return RangeParseResult.Single(ByteRange(start, totalLength - 1L))
        }

        val start = startPart.toLongOrNull() ?: return RangeParseResult.Invalid
        if (start < 0L || start >= totalLength) return RangeParseResult.Invalid

        val end = if (endPart.isEmpty()) {
            totalLength - 1L
        } else {
            val parsedEnd = endPart.toLongOrNull() ?: return RangeParseResult.Invalid
            parsedEnd.coerceAtMost(totalLength - 1L)
        }

        if (end < start) return RangeParseResult.Invalid
        return RangeParseResult.Single(ByteRange(start, end))
    }
}
