package jp.kohaku.roomlink

import android.graphics.Bitmap
import android.graphics.Color
import java.nio.charset.StandardCharsets

/** Self-contained QR Code (Byte mode, EC-L, Versions 1..10) Bitmap renderer with zero extra dependencies. */
internal object QrRenderer {
    // (totalCodewords, ecPerBlock, numBlocks) for Versions 1..10 at EC Level L
    private val SPECS = arrayOf(
        intArrayOf(26, 7, 1),    // v1
        intArrayOf(44, 10, 1),   // v2
        intArrayOf(70, 15, 1),   // v3
        intArrayOf(100, 20, 1),  // v4
        intArrayOf(134, 26, 1),  // v5
        intArrayOf(172, 18, 2),  // v6
        intArrayOf(196, 20, 2),  // v7
        intArrayOf(242, 24, 2),  // v8
        intArrayOf(292, 30, 2),  // v9
        intArrayOf(346, 18, 4)   // v10
    )

    private val ALIGN = arrayOf(
        intArrayOf(), intArrayOf(6, 18), intArrayOf(6, 22), intArrayOf(6, 26), intArrayOf(6, 30),
        intArrayOf(6, 34), intArrayOf(6, 22, 38), intArrayOf(6, 24, 42), intArrayOf(6, 26, 46), intArrayOf(6, 28, 50)
    )

    fun render(text: String, sizePx: Int = 260): Bitmap? {
        val data = text.toByteArray(StandardCharsets.UTF_8)
        var ver = -1
        for (v in 1..10) {
            val sp = SPECS[v - 1]
            val dataCap = sp[0] - sp[1] * sp[2]
            val headerBits = 4 + (if (v < 10) 8 else 16)
            if ((headerBits + data.size * 8 + 7) / 8 <= dataCap) { ver = v; break }
        }
        if (ver < 0) return null

        val sp = SPECS[ver - 1]
        val dataCap = sp[0] - sp[1] * sp[2]
        val bits = ArrayList<Int>(dataCap * 8)
        fun push(v: Int, len: Int) { for (i in len - 1 downTo 0) bits.add((v ushr i) and 1) }
        push(0b0100, 4) // Byte mode
        push(data.size, if (ver < 10) 8 else 16)
        for (b in data) push(b.toInt() and 0xFF, 8)
        val term = minOf(4, dataCap * 8 - bits.size)
        repeat(term) { bits.add(0) }
        while (bits.size % 8 != 0) bits.add(0)
        var padIdx = 0
        while (bits.size < dataCap * 8) {
            push(if (padIdx++ % 2 == 0) 0xEC else 0x11, 8)
        }
        val dataBytes = IntArray(dataCap) { i ->
            var v = 0
            for (b in 0 until 8) v = (v shl 1) or bits[i * 8 + b]
            v
        }

        val ecPerBlock = sp[1]
        val numBlocks = sp[2]
        val shortLen = dataCap / numBlocks
        val longBlocks = dataCap % numBlocks
        val dataBlocks = ArrayList<IntArray>(numBlocks)
        val ecBlocks = ArrayList<IntArray>(numBlocks)
        var pos = 0
        val genPoly = rsGenerator(ecPerBlock)
        for (b in 0 until numBlocks) {
            val len = shortLen + if (b >= numBlocks - longBlocks) 1 else 0
            val slice = dataBytes.copyOfRange(pos, pos + len)
            pos += len
            dataBlocks.add(slice)
            ecBlocks.add(rsRemainder(slice, genPoly))
        }

        val allBytes = ArrayList<Int>(sp[0])
        val maxData = shortLen + if (longBlocks > 0) 1 else 0
        for (i in 0 until maxData) for (blk in dataBlocks) if (i < blk.size) allBytes.add(blk[i])
        for (i in 0 until ecPerBlock) for (blk in ecBlocks) allBytes.add(blk[i])

        val dim = ver * 4 + 17
        val mod = Array(dim) { BooleanArray(dim) }
        val fn = Array(dim) { BooleanArray(dim) }

        fun setFn(r: Int, c: Int, dark: Boolean) {
            if (r in 0 until dim && c in 0 until dim) { mod[r][c] = dark; fn[r][c] = true }
        }
        fun finder(r: Int, c: Int) {
            for (dr in -1..7) for (dc in -1..7) {
                val rr = r + dr; val cc = c + dc
                if (rr !in 0 until dim || cc !in 0 until dim) continue
                val dark = dr in 0..6 && dc in 0..6 &&
                    (dr == 0 || dr == 6 || dc == 0 || dc == 6 || (dr in 2..4 && dc in 2..4))
                setFn(rr, cc, dark)
            }
        }
        finder(0, 0); finder(0, dim - 7); finder(dim - 7, 0)
        for (i in 8 until dim - 8) { setFn(6, i, i % 2 == 0); setFn(i, 6, i % 2 == 0) }
        val aligns = ALIGN[ver - 1]
        for (r in aligns) for (c in aligns) {
            if (fn[r][c]) continue
            for (dr in -2..2) for (dc in -2..2) {
                val dark = maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc)) != 1
                setFn(r + dr, c + dc, dark)
            }
        }
        // Reserve format info
        for (i in 0..8) { if (!fn[8][i]) setFn(8, i, false); if (!fn[i][8]) setFn(i, 8, false) }
        for (i in dim - 8 until dim) { setFn(8, i, false); setFn(i, 8, false) }
        setFn(dim - 8, 8, true)
        if (ver >= 7) {
            var rem = ver
            for (i in 0 until 12) rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25)
            val vBits = (ver shl 12) or rem
            for (i in 0 until 18) {
                val dark = ((vBits ushr i) and 1) != 0
                val a = dim - 11 + i % 3; val b = i / 3
                setFn(a, b, dark); setFn(b, a, dark)
            }
        }

        // Place data bits
        var bitIdx = 0
        var upward = true
        var col = dim - 1
        while (col > 0) {
            if (col == 6) col--
            for (i in 0 until dim) {
                val r = if (upward) dim - 1 - i else i
                for (dc in 0..1) {
                    val c = col - dc
                    if (!fn[r][c]) {
                        val b = if (bitIdx < allBytes.size * 8) {
                            ((allBytes[bitIdx / 8] ushr (7 - bitIdx % 8)) and 1) != 0
                        } else false
                        mod[r][c] = b
                        bitIdx++
                    }
                }
            }
            col -= 2
            upward = !upward
        }

        // Apply Mask 0 ((r + c) % 2 == 0) + EC-L format info
        val mask = 0
        for (r in 0 until dim) for (c in 0 until dim) {
            if (!fn[r][c] && (r + c) % 2 == 0) mod[r][c] = !mod[r][c]
        }
        val fmtData = (0b01 shl 3) or mask // EC-L = 01
        var rem = fmtData
        for (i in 0 until 10) rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
        val fmt = ((fmtData shl 10) or rem) xor 0x5412
        for (i in 0..5) mod[8][i] = ((fmt ushr (14 - i)) and 1) != 0
        mod[8][7] = ((fmt ushr 8) and 1) != 0
        mod[8][8] = ((fmt ushr 7) and 1) != 0
        mod[7][8] = ((fmt ushr 6) and 1) != 0
        for (i in 9..14) mod[14 - i][8] = ((fmt ushr (14 - i)) and 1) != 0
        for (i in 0..7) mod[dim - 1 - i][8] = ((fmt ushr i) and 1) != 0
        for (i in 8..14) mod[8][dim - 15 + i] = ((fmt ushr i) and 1) != 0

        val quiet = 4
        val total = dim + quiet * 2
        val scale = maxOf(1, sizePx / total)
        val outSize = total * scale
        val pixels = IntArray(outSize * outSize) { Color.WHITE }
        for (r in 0 until dim) for (c in 0 until dim) {
            if (!mod[r][c]) continue
            val y0 = (r + quiet) * scale
            val x0 = (c + quiet) * scale
            for (dy in 0 until scale) {
                val off = (y0 + dy) * outSize + x0
                for (dx in 0 until scale) pixels[off + dx] = Color.BLACK
            }
        }
        return Bitmap.createBitmap(pixels, outSize, outSize, Bitmap.Config.ARGB_8888)
    }

    private fun gfMul(a: Int, b: Int): Int {
        var x = a; var y = b; var r = 0
        for (i in 0 until 8) {
            if ((y and 1) != 0) r = r xor x
            val hi = (x and 0x80) != 0
            x = (x shl 1) and 0xFF
            if (hi) x = x xor 0x1D
            y = y ushr 1
        }
        return r
    }

    private fun rsGenerator(deg: Int): IntArray {
        var poly = intArrayOf(1)
        var root = 1
        for (i in 0 until deg) {
            val next = IntArray(poly.size + 1)
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], root)
            }
            poly = next
            root = gfMul(root, 2)
        }
        return poly
    }

    private fun rsRemainder(data: IntArray, gen: IntArray): IntArray {
        val rem = IntArray(gen.size - 1)
        for (b in data) {
            val factor = b xor rem[0]
            System.arraycopy(rem, 1, rem, 0, rem.size - 1)
            rem[rem.lastIndex] = 0
            for (i in rem.indices) rem[i] = rem[i] xor gfMul(gen[i + 1], factor)
        }
        return rem
    }
}
