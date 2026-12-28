package com.portablediva.app

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.nio.ByteOrder

object OggQuadMixer {

    private const val TAG = "DivaTouch"
    private const val IDLE_TIMEOUT_US = 200L

    fun isQuadOgg(file: File): Boolean {
        if (!file.isFile || file.length() < 64) return false
        return try {
            val head = ByteArray(512)
            val n = FileInputStream(file).use { it.read(head) }
            if (n < 40) return false
            if (head[0] != 'O'.code.toByte() || head[1] != 'g'.code.toByte() ||
                head[2] != 'g'.code.toByte() || head[3] != 'S'.code.toByte()
            ) {
                return false
            }
            for (i in 0..(n - 16)) {
                if (head[i] == 0x01.toByte() &&
                    head[i + 1] == 'v'.code.toByte() &&
                    head[i + 2] == 'o'.code.toByte() &&
                    head[i + 3] == 'r'.code.toByte() &&
                    head[i + 4] == 'b'.code.toByte() &&
                    head[i + 5] == 'i'.code.toByte() &&
                    head[i + 6] == 's'.code.toByte()
                ) {
                    val channels = head[i + 11].toInt() and 0xFF
                    return channels == 4
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    fun convertIfQuadOgg(oggFile: File): File {
        if (!isQuadOgg(oggFile)) return oggFile
        val parent = oggFile.parentFile ?: return oggFile
        val finalM4a = File(parent, "${oggFile.nameWithoutExtension}.m4a")
        val tmpM4a = File(parent, "${oggFile.nameWithoutExtension}.m4a.tmp")
        if (tmpM4a.exists()) try { tmpM4a.delete() } catch (_: Exception) {}

        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            extractor = MediaExtractor()
            extractor.setDataSource(oggFile.absolutePath)

            var audioTrackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    inputFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || inputFormat == null) return oggFile

            val inMime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return oggFile
            val sampleRate = if (inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                44100
            }
            var decodedChannels = if (inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                4
            }
            if (decodedChannels < 4) return oggFile

            extractor.selectTrack(audioTrackIndex)

            decoder = MediaCodec.createDecoderByType(inMime)
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()

            val encFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 160_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 131_072)
                setInteger(MediaFormat.KEY_COMPLEXITY, 0)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            try {
                encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (_: Exception) {
                val fallbackFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 160_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 131_072)
                }
                encoder.configure(fallbackFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            encoder.start()

            muxer = MediaMuxer(tmpM4a.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxerTrackIndex = -1

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var extractorDone = false
            var decoderDone = false
            var encoderInputDone = false
            var encoderDone = false
            var totalStereoFrames = 0L

            fun drainEncoder(waitUs: Long): Boolean {
                val enc = encoder ?: return false
                val mx = muxer ?: return false
                var didWork = false
                while (true) {
                    val outIdx = enc.dequeueOutputBuffer(encInfo, if (didWork) 0L else waitUs)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            muxerTrackIndex = mx.addTrack(enc.outputFormat)
                            mx.start()
                            muxerStarted = true
                        }
                        didWork = true
                    } else if (outIdx >= 0) {
                        val outBuf = enc.getOutputBuffer(outIdx)
                        val isConfig = (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (outBuf != null && encInfo.size > 0 && !isConfig && muxerStarted && muxerTrackIndex >= 0) {
                            outBuf.position(encInfo.offset)
                            outBuf.limit(encInfo.offset + encInfo.size)
                            mx.writeSampleData(muxerTrackIndex, outBuf, encInfo)
                        }
                        enc.releaseOutputBuffer(outIdx, false)
                        didWork = true
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderDone = true
                            break
                        }
                    }
                }
                return didWork
            }

            fun feedStereoShortsToEncoder(stereoShorts: ShortArray, shortCount: Int) {
                val enc = encoder ?: return
                var offset = 0
                while (offset < shortCount && !encoderDone) {
                    drainEncoder(0L)
                    val inIdx = enc.dequeueInputBuffer(0L).let { idx ->
                        if (idx >= 0) idx else enc.dequeueInputBuffer(IDLE_TIMEOUT_US)
                    }
                    if (inIdx >= 0) {
                        val inBuf = enc.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val maxShorts = minOf(inBuf.remaining() shr 1, shortCount - offset) and 0x7FFFFFFE
                            if (maxShorts > 0) {
                                inBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(stereoShorts, offset, maxShorts)
                                val byteLen = maxShorts shl 1
                                val ptsUs = (totalStereoFrames * 1_000_000L) / sampleRate
                                enc.queueInputBuffer(inIdx, 0, byteLen, ptsUs, 0)
                                totalStereoFrames += (maxShorts shr 1).toLong()
                                offset += maxShorts
                            } else {
                                enc.queueInputBuffer(inIdx, 0, 0, 0, 0)
                                break
                            }
                        } else {
                            enc.queueInputBuffer(inIdx, 0, 0, 0, 0)
                            break
                        }
                    }
                }
            }

            var pcmScratch = ShortArray(32768)
            var stereoScratch = ShortArray(32768)

            while (!encoderDone) {
                var progress = false

                var fedCount = 0
                while (!extractorDone && fedCount < 12) {
                    val inIdx = decoder.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    val inBuf = decoder.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            extractorDone = true
                        } else {
                            val pts = extractor.sampleTime
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, if (pts >= 0) pts else 0L, 0)
                            extractor.advance()
                        }
                        progress = true
                    }
                    fedCount++
                }

                if (!decoderDone) {
                    var drainedCount = 0
                    while (!decoderDone && drainedCount < 16) {
                        val outIdx = decoder.dequeueOutputBuffer(decInfo, if (drainedCount == 0 && !progress) IDLE_TIMEOUT_US else 0L)
                        if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                            break
                        } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            val fmt = decoder.outputFormat
                            if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                decodedChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }
                            progress = true
                        } else if (outIdx >= 0) {
                            val outBuf = decoder.getOutputBuffer(outIdx)
                            if (outBuf != null && decInfo.size > 0) {
                                outBuf.position(decInfo.offset)
                                outBuf.limit(decInfo.offset + decInfo.size)
                                val ch = decodedChannels.coerceAtLeast(2)
                                val frameBytes = ch shl 1
                                val frameCount = decInfo.size / frameBytes
                                val totalSamples = frameCount * ch
                                val stereoShortCount = frameCount shl 1
                                if (pcmScratch.size < totalSamples) {
                                    pcmScratch = ShortArray(totalSamples)
                                }
                                if (stereoScratch.size < stereoShortCount) {
                                    stereoScratch = ShortArray(stereoShortCount)
                                }
                                outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcmScratch, 0, totalSamples)
                                var dstPos = 0
                                if (ch >= 4) {
                                    var base = 0
                                    for (f in 0 until frameCount) {
                                        var l = ((pcmScratch[base].toInt() + pcmScratch[base + 2].toInt()) * 218) shr 8
                                        if (l > 32767) l = 32767 else if (l < -32768) l = -32768
                                        var r = ((pcmScratch[base + 1].toInt() + pcmScratch[base + 3].toInt()) * 218) shr 8
                                        if (r > 32767) r = 32767 else if (r < -32768) r = -32768
                                        stereoScratch[dstPos] = l.toShort()
                                        stereoScratch[dstPos + 1] = r.toShort()
                                        dstPos += 2
                                        base += ch
                                    }
                                } else {
                                    var base = 0
                                    for (f in 0 until frameCount) {
                                        stereoScratch[dstPos] = pcmScratch[base]
                                        stereoScratch[dstPos + 1] = pcmScratch[base + 1]
                                        dstPos += 2
                                        base += ch
                                    }
                                }
                                if (stereoShortCount > 0) {
                                    feedStereoShortsToEncoder(stereoScratch, stereoShortCount)
                                }
                            }
                            decoder.releaseOutputBuffer(outIdx, false)
                            progress = true
                            drainedCount++
                            if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                decoderDone = true
                            }
                        }
                    }
                } else if (!encoderInputDone) {
                    val inIdx = encoder.dequeueInputBuffer(IDLE_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val ptsUs = (totalStereoFrames * 1_000_000L) / sampleRate
                        encoder.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        encoderInputDone = true
                        progress = true
                    }
                }

                if (drainEncoder(if (encoderInputDone || !progress) IDLE_TIMEOUT_US else 0L)) {
                    progress = true
                }
            }

            try { muxer.stop() } catch (_: Exception) {}
            muxer.release()
            muxer = null

            if (muxerStarted && tmpM4a.isFile && tmpM4a.length() > 4096) {
                if (finalM4a.exists()) try { finalM4a.delete() } catch (_: Exception) {}
                if (tmpM4a.renameTo(finalM4a)) {
                    try { oggFile.delete() } catch (_: Exception) {}
                    Log.i(TAG, "Mixed 4-ch quad OGG -> stereo M4A: ${finalM4a.name} (${finalM4a.length()} bytes)")
                    return finalM4a
                }
            }
            try { tmpM4a.delete() } catch (_: Exception) {}
            return oggFile
        } catch (e: Throwable) {
            Log.w(TAG, "Quad OGG mix failed, keeping original ${oggFile.name}", e)
            try { tmpM4a.delete() } catch (_: Exception) {}
            return oggFile
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { extractor?.release() } catch (_: Exception) {}
        }
    }
}
