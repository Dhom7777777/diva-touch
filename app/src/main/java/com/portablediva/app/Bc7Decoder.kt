package com.portablediva.app

object Bc7Decoder {

    private val P2 = intArrayOf(
        0xCCCC, 0x8888, 0xEEEE, 0xECC8, 0xC880, 0xFEEC, 0xFEC8, 0xEC80,
        0xC800, 0xFFEC, 0xFE80, 0xE800, 0xFFE8, 0xFF00, 0xFFF0, 0xF000,
        0xF710, 0x008E, 0x7100, 0x08CE, 0x008C, 0x7310, 0x3100, 0x8CCE,
        0x088C, 0x3110, 0x6666, 0x366C, 0x17E8, 0x0FF0, 0x718E, 0x399C,
        0xAAAA, 0xF0F0, 0x5A5A, 0x33CC, 0x3C3C, 0x55AA, 0x9696, 0xA55A,
        0x73CE, 0x13C8, 0x324C, 0x3BDC, 0x6996, 0xC33C, 0x9966, 0x0660,
        0x0272, 0x04E4, 0x4E40, 0x2720, 0xC936, 0x936C, 0x39C6, 0x639C,
        0x9336, 0x9CC6, 0x817E, 0xE718, 0xCCF0, 0x0FCC, 0x7744, 0xEE22
    )

    private val P3 = longArrayOf(
        0xAA685050L, 0x6A5A5040L, 0x5A5A4200L, 0x5450A0A8L, 0xA5A50000L, 0xA0A05050L, 0x5555A0A0L, 0x5A5A5050L,
        0xAA550000L, 0xAA555500L, 0xAAAA5500L, 0x90909090L, 0x94949494L, 0xA4A4A4A4L, 0xA9A59450L, 0x2A0A4250L,
        0xA5945040L, 0x0A425054L, 0xA5A5A500L, 0x55A0A0A0L, 0xA8A85454L, 0x6A6A4040L, 0xA4A45000L, 0x1A1A0500L,
        0x0050A4A4L, 0xAAA59090L, 0x14696914L, 0x69691400L, 0xA08585A0L, 0xAA821414L, 0x50A4A450L, 0x6A5A0200L,
        0xA9A58000L, 0x5090A0A8L, 0xA8A09050L, 0x24242424L, 0x00AA5500L, 0x24924924L, 0x24499224L, 0x50A50A50L,
        0x500AA550L, 0xAAAA4444L, 0x66660000L, 0xA5A0A5A0L, 0x50A050A0L, 0x69286928L, 0x44AAAA44L, 0x66666600L,
        0xAA444444L, 0x54A854A8L, 0x95809580L, 0x96969600L, 0xA85454A8L, 0x80959580L, 0xAA141414L, 0x96960000L,
        0xAAAA1414L, 0xA05050A0L, 0xA0A5A5A0L, 0x96000000L, 0x40804080L, 0xA9A8A9A8L, 0xAAAAAA44L, 0x2A4A5254L
    )

    private val ANCHOR2 = intArrayOf(
        15, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15,
        15,  2,  8,  2,  2,  8,  8, 15,  2,  8,  2,  2,  8,  8,  2,  2,
        15, 15,  6,  8,  2,  8, 15, 15,  2,  8,  2,  2,  2, 15, 15,  6,
         6,  2,  6,  8, 15, 15,  2,  2, 15, 15, 15, 15, 15,  2,  2, 15
    )

    private val ANCHOR3_2 = intArrayOf(
        3,  3, 15, 15,  8,  3, 15, 15,  8,  8,  6,  6,  6,  5,  3,  3,
        3,  3,  8, 15,  3,  3,  6, 10,  5,  8,  8,  6,  8,  5, 15, 15,
        8, 15,  3,  5,  6, 10,  8, 15, 15,  3, 15,  5, 15, 15, 15, 15,
        3, 15,  5,  5,  5,  8,  5, 10,  5, 10,  8, 13, 15, 12,  3,  3
    )

    private val ANCHOR3_3 = intArrayOf(
        15,  8,  8,  3, 15, 15,  3,  8, 15, 15, 15, 15, 15, 15, 15,  8,
        15,  8, 15,  3, 15,  8, 15,  8,  3, 15,  6, 10, 15, 15, 10,  8,
        15,  3, 15, 10, 10,  8,  9, 10,  6, 15,  8, 15,  3,  6,  6,  8,
        15,  3, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15,  3, 15, 15,  8
    )

    private val W2 = intArrayOf(0, 21, 43, 64)
    private val W3 = intArrayOf(0, 9, 18, 27, 37, 46, 55, 64)
    private val W4 = intArrayOf(0, 4, 9, 13, 17, 21, 26, 30, 34, 38, 43, 47, 51, 55, 60, 64)

    private val MODES = arrayOf(
        intArrayOf(3, 4, 0, 0, 4, 0, 1, 0, 3, 0),
        intArrayOf(2, 6, 0, 0, 6, 0, 0, 1, 3, 0),
        intArrayOf(3, 6, 0, 0, 5, 0, 0, 0, 2, 0),
        intArrayOf(2, 6, 0, 0, 7, 0, 1, 0, 2, 0),
        intArrayOf(1, 0, 2, 1, 5, 6, 0, 0, 2, 3),
        intArrayOf(1, 0, 2, 0, 7, 8, 0, 0, 2, 2),
        intArrayOf(1, 0, 0, 0, 7, 7, 1, 0, 4, 0),
        intArrayOf(2, 6, 0, 0, 5, 5, 1, 0, 2, 0)
    )

    private class BitReader(private val data: ByteArray, private val base: Int) {
        var pos = 0
        fun read(bits: Int): Int {
            if (bits <= 0) return 0
            var v = 0
            for (i in 0 until bits) {
                val bi = pos++
                val byteVal = data[base + (bi shr 3)].toInt() and 0xFF
                if (((byteVal ushr (bi and 7)) and 1) != 0) v = v or (1 shl i)
            }
            return v
        }
    }

    private fun unquant(v: Int, bits: Int): Int {
        val shifted = v shl (8 - bits)
        return shifted or (shifted ushr bits)
    }

    private fun interp(e0: Int, e1: Int, idx: Int, ib: Int): Int {
        val w = when (ib) {
            2 -> W2[idx]
            3 -> W3[idx]
            else -> W4[idx]
        }
        return ((64 - w) * e0 + w * e1 + 32) shr 6
    }

    fun decode(data: ByteArray, off: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        val bw = (w + 3) / 4
        val bh = (h + 3) / 4
        var p = off
        val r = IntArray(6)
        val g = IntArray(6)
        val b = IntArray(6)
        val a = IntArray(6)
        val idx0 = IntArray(16)
        val idx1 = IntArray(16)

        for (by in 0 until bh) {
            for (bx in 0 until bw) {
                if (p + 16 > data.size) break
                val br = BitReader(data, p)
                p += 16

                var mode = 0
                while (mode < 8 && br.read(1) == 0) mode++
                if (mode >= 8) {
                    continue
                }

                val m = MODES[mode]
                val ns = m[0]; val pb = m[1]; val rb = m[2]; val isb = m[3]
                val cb = m[4]; val ab = m[5]; val epb = m[6]; val spb = m[7]
                val ib = m[8]; val ib2 = m[9]

                val part = br.read(pb)
                val rot = br.read(rb)
                val idxSel = br.read(isb)
                val epCount = ns * 2

                for (i in 0 until epCount) r[i] = br.read(cb)
                for (i in 0 until epCount) g[i] = br.read(cb)
                for (i in 0 until epCount) b[i] = br.read(cb)
                if (ab > 0) {
                    for (i in 0 until epCount) a[i] = br.read(ab)
                } else {
                    for (i in 0 until epCount) a[i] = 255
                }

                val cBits = cb + epb + spb
                val aBits = if (ab > 0) ab + epb + spb else 0

                if (epb > 0) {
                    for (i in 0 until epCount) {
                        val pbv = br.read(1)
                        r[i] = (r[i] shl 1) or pbv
                        g[i] = (g[i] shl 1) or pbv
                        b[i] = (b[i] shl 1) or pbv
                        if (ab > 0) a[i] = (a[i] shl 1) or pbv
                    }
                } else if (spb > 0) {
                    for (s in 0 until ns) {
                        val pbv = br.read(1)
                        val i0 = s * 2; val i1 = i0 + 1
                        r[i0] = (r[i0] shl 1) or pbv; r[i1] = (r[i1] shl 1) or pbv
                        g[i0] = (g[i0] shl 1) or pbv; g[i1] = (g[i1] shl 1) or pbv
                        b[i0] = (b[i0] shl 1) or pbv; b[i1] = (b[i1] shl 1) or pbv
                    }
                }

                for (i in 0 until epCount) {
                    r[i] = unquant(r[i], cBits)
                    g[i] = unquant(g[i], cBits)
                    b[i] = unquant(b[i], cBits)
                    if (ab > 0) a[i] = unquant(a[i], aBits)
                }

                val a2 = if (ns == 2) ANCHOR2[part] else if (ns == 3) ANCHOR3_2[part] else -1
                val a3 = if (ns == 3) ANCHOR3_3[part] else -1

                for (i in 0 until 16) {
                    val isAnchor = (i == 0 || i == a2 || i == a3)
                    idx0[i] = br.read(if (isAnchor) ib - 1 else ib)
                }
                if (ib2 > 0) {
                    for (i in 0 until 16) {
                        idx1[i] = br.read(if (i == 0) ib2 - 1 else ib2)
                    }
                }

                for (py in 0 until 4) {
                    val oy = by * 4 + py
                    if (oy >= h) continue
                    for (px in 0 until 4) {
                        val ox = bx * 4 + px
                        if (ox >= w) continue
                        val i = py * 4 + px
                        val sub = when (ns) {
                            1 -> 0
                            2 -> (P2[part] ushr i) and 1
                            else -> ((P3[part] ushr (i * 2)) and 3L).toInt()
                        }
                        val e0 = sub * 2
                        val e1 = e0 + 1

                        var cr: Int; var cg: Int; var cbv: Int; var ca: Int
                        if (ib2 == 0) {
                            val id = idx0[i]
                            cr = interp(r[e0], r[e1], id, ib)
                            cg = interp(g[e0], g[e1], id, ib)
                            cbv = interp(b[e0], b[e1], id, ib)
                            ca = if (ab > 0) interp(a[e0], a[e1], id, ib) else 255
                        } else {
                            val cIdx = if (idxSel == 0) idx0[i] else idx1[i]
                            val aIdx = if (idxSel == 0) idx1[i] else idx0[i]
                            val cIb = if (idxSel == 0) ib else ib2
                            val aIb = if (idxSel == 0) ib2 else ib
                            cr = interp(r[e0], r[e1], cIdx, cIb)
                            cg = interp(g[e0], g[e1], cIdx, cIb)
                            cbv = interp(b[e0], b[e1], cIdx, cIb)
                            ca = interp(a[e0], a[e1], aIdx, aIb)
                        }

                        when (rot) {
                            1 -> { val t = ca; ca = cr; cr = t }
                            2 -> { val t = ca; ca = cg; cg = t }
                            3 -> { val t = ca; ca = cbv; cbv = t }
                        }
                        out[oy * w + ox] = ((ca and 0xFF) shl 24) or ((cr and 0xFF) shl 16) or ((cg and 0xFF) shl 8) or (cbv and 0xFF)
                    }
                }
            }
        }
        return out
    }
}
