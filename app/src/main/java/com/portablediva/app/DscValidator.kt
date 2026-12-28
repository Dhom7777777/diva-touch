package com.portablediva.app

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object DscValidator {
    private val declinedHeaders = intArrayOf(
        0x10011502,
        0x02150110,
        0x11062015,
        0x15200611,
        0x43535650,
        0x50565343,
        0x41564944,
        0x44495641
    )

    private val ftOpcodeParams = intArrayOf(
        0, 1, 4, 2, 2, 2, 7, 4, 2, 6, 2, 1, 6, 2, 1, 1, 3, 2, 3, 5, 5, 4, 4, 5, 2, 0, 2, 4, 2, 2, 1, 21, 0, 3, 2, 5, 1, 1, 7, 1, 1, 2, 1, 2, 1, 2, 3, 3, 1, 2, 2, 3, 6, 6, 1, 1, 2, 3, 1, 2, 2, 4, 4, 1, 2, 1, 2, 1, 1, 3, 3, 3, 2, 1, 9, 3, 2, 4, 2, 3, 2, 24, 1, 2, 1, 3, 1, 3, 4, 1, 2, 6, 3, 2, 3, 3, 4, 1, 1, 3, 3, 4, 2, 3, 3, 8, 2
    )

    private fun isValidArcadeFtTargetType(t: Int): Boolean {
        return (t in 0..7) || t == 12 || t == 13 || t == 15 || t == 16 || (t in 18..21) || t == 23 || t == 24
    }

    private fun paramCountFor(op: Int, isF: Boolean): Int {
        if (isF) {
            if (op == 6) return 11
            if (op == 93) return 6
            if (op == 102) return 1
        }
        return ftOpcodeParams[op]
    }

    fun isDeclinedHeader(sig: Int): Boolean {
        if (declinedHeaders.contains(sig)) return true
        return sig.toUInt() < 0x10000000u
    }

    fun isValidFtChart(file: File): Boolean {
        if (!file.isFile || file.length() < 16 || file.length() > 8 * 1024 * 1024) return false
        if ((file.length() and 3L) != 0L) return false
        val bytes = try {
            file.readBytes()
        } catch (_: Exception) {
            return false
        }
        return isValidFtBytes(bytes)
    }

    fun isValidFtBytes(bytes: ByteArray): Boolean = validateError(bytes) == null

    fun isGenuineArcadeFtChart(file: File): Boolean {
        if (!file.isFile || file.length() < 16 || file.length() > 8 * 1024 * 1024) return false
        if ((file.length() and 3L) != 0L) return false
        val bytes = try {
            file.readBytes()
        } catch (_: Exception) {
            return false
        }
        return isGenuineArcadeFtBytes(bytes)
    }

    fun isGenuineArcadeFtBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 16 || (bytes.size and 3) != 0) return false
        val leBuf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val sig = leBuf.getInt(0)
        if (sig == 0x43535650 || sig == 0x50565343 || sig == 0x41564944 || sig == 0x44495641) return false
        val isFHeader = (sig == 0x12020220 || sig == 0x20020212)
        if (!isFHeader && (sig == 0x10011502 || sig == 0x02150110 || sig == 0x11062015 || sig == 0x15200611 || sig.toUInt() < 0x10000000u)) {
            return false
        }
        val buf = if (sig == 0x20020212) {
            ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        } else {
            leBuf
        }
        val wordCount = bytes.size / 4
        var idx = 1
        var targets = 0
        var nonFtTargets = 0
        while (idx < wordCount) {
            val op = buf.getInt(idx * 4)
            idx++
            if (op < 0 || op >= ftOpcodeParams.size) return false
            val pcnt = ftOpcodeParams[op]
            if (idx + pcnt > wordCount) return false
            if (op == 6) {
                val targetType = buf.getInt(idx * 4)
                if (targetType < 0 || targetType > 43) return false
                targets++
                if (!isValidArcadeFtTargetType(targetType)) nonFtTargets++
            }
            idx += pcnt
            if (op == 0) break
        }
        return targets > 0 && nonFtTargets == 0
    }

    fun validateError(bytes: ByteArray): String? {
        if (bytes.size < 16 || (bytes.size and 3) != 0) return "Invalid .dsc file size"
        val leBuf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val sig = leBuf.getInt(0)
        if (sig == 0x43535650 || sig == 0x50565343) return "Unsupported F 2nd / X (PVSC) chart"
        if (sig == 0x41564944 || sig == 0x44495641) return "Encrypted DIVAFILE chart is not supported"
        val isF = (sig == 0x12020220 || sig == 0x20020212)
        if (!isF && (sig == 0x10011502 || sig == 0x02150110 || sig == 0x11062015 || sig == 0x15200611 || sig.toUInt() < 0x10000000u)) {
            return "Unsupported Project DIVA PSP chart"
        }

        val buf = if (sig == 0x20020212) {
            ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        } else {
            leBuf
        }

        fun validateWithMode(useF: Boolean): String? {
            val wordCount = bytes.size / 4
            var idx = 1
            var ops = 0
            while (idx < wordCount) {
                val op = buf.getInt(idx * 4)
                idx++
                val tailOk = ops > 16 && (wordCount - (idx - 1)) * 4 <= 32
                if (op < 0 || op >= ftOpcodeParams.size) {
                    if (tailOk) break
                    return "Unsupported or invalid DSC opcode: $op"
                }
                val pcnt = paramCountFor(op, useF)
                if (idx + pcnt > wordCount) {
                    if (tailOk) break
                    return "Truncated DSC command"
                }
                if (op == 6) {
                    val targetType = buf.getInt(idx * 4)
                    if (targetType < 0 || targetType > 43) {
                        return "Invalid DSC target type: $targetType"
                    }
                }
                idx += pcnt
                ops++
                if (op == 0) break
            }
            if (ops == 0) return "Empty .dsc chart"
            return null
        }

        if (isF) {
            val errFt = validateWithMode(false)
            if (errFt == null) return null
            val errF = validateWithMode(true)
            return errF
        }
        return validateWithMode(false)
    }
}
