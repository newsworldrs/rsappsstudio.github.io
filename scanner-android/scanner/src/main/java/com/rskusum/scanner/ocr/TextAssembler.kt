package com.rskusum.scanner.ocr

import kotlin.math.max
import kotlin.math.min

/**
 * Turns recognised lines (from one or more passes / engines) into clean text:
 * - [union]: adds lines a later pass found that the earlier ones missed, never the same line twice;
 * - [order]: reading order that respects columns (recursive XY-cut over text blocks), so a
 *   two-column page is read column by column and side notes don't cut into sentences;
 * - [text]: blocks separated by a blank line, lines by a line break - or joined into paragraphs.
 * Pure Kotlin (no Android), unit-tested.
 */
object TextAssembler {

    /** Share of the smaller box covered by the other one. */
    internal fun overlap(a: OcrLine, b: OcrLine): Float {
        val w = min(a.r, b.r) - max(a.l, b.l)
        val h = min(a.b, b.b) - max(a.t, b.t)
        if (w <= 0f || h <= 0f) return 0f
        val small = min((a.r - a.l) * (a.b - a.t), (b.r - b.l) * (b.b - b.t))
        return if (small <= 0f) 0f else (w * h) / small
    }

    /**
     * [base] plus the lines of [extra] (at least [minConfidence]) that don't cover a base line.
     * Extra lines keep their own block grouping, under new block numbers.
     */
    fun union(base: List<OcrLine>, extra: List<OcrLine>, minConfidence: Int = 0): List<OcrLine> {
        val nextBlock = (base.maxOfOrNull { it.block } ?: -1) + 1
        val added = extra.filter { e ->
            e.confidence >= minConfidence && meaningful(e.text) && base.none { overlap(it, e) > 0.35f }
        }
        val remap = added.map { it.block }.distinct().withIndex().associate { (i, b) -> b to nextBlock + i }
        return base + added.map { it.copy(block = remap.getValue(it.block)) }
    }

    /** Lines in reading order (columns left to right, top to bottom inside each). */
    fun order(lines: List<OcrLine>): List<OcrLine> {
        val blocks = lines.groupBy { it.block }.values.map { Block(it) }
        return xyCut(blocks).flatMap { b -> b.lines.sortedWith(compareBy<OcrLine> { rowKey(it, b.lines) }.thenBy { it.l }) }
    }

    /** The text: blocks separated by a blank line; lines kept, or joined into [paragraphs]. */
    fun text(lines: List<OcrLine>, paragraphs: Boolean = false): String {
        val ordered = order(lines).filter { meaningful(it.text) }
        val out = StringBuilder()
        var lastBlock: Int? = null
        for (ln in ordered) {
            val t = ln.text.trim().replace(Regex("\\s+"), " ")
            when {
                lastBlock == null -> out.append(t)
                ln.block != lastBlock -> out.append("\n\n").append(t)
                !paragraphs -> out.append('\n').append(t)
                out.endsWith("-") && t.firstOrNull()?.isLowerCase() == true -> { out.setLength(out.length - 1); out.append(t) }
                else -> out.append(' ').append(t)
            }
            lastBlock = ln.block
        }
        return out.toString().trim()
    }

    /** Has at least one letter or digit (drops stray "|", "—", "•" from noise). */
    internal fun meaningful(s: String) = s.any { it.isLetterOrDigit() }

    /** Lines on the same row of a block (vertically overlapping) sort left to right. */
    private fun rowKey(line: OcrLine, all: List<OcrLine>): Float {
        val h = line.b - line.t
        return all.filter { o -> min(o.b, line.b) - max(o.t, line.t) > 0.5f * min(h, o.b - o.t) }.minOf { it.t }
    }

    internal class Block(val lines: List<OcrLine>) {
        val l = lines.minOf { it.l }
        val t = lines.minOf { it.t }
        val r = lines.maxOf { it.r }
        val b = lines.maxOf { it.b }
    }

    /**
     * Recursive XY-cut: split the blocks by the widest empty horizontal band (rows, top first);
     * when there is none, by an empty vertical band (columns, left first); else top-to-bottom.
     */
    internal fun xyCut(blocks: List<Block>): List<Block> {
        if (blocks.size <= 1) return blocks
        cut(blocks, horizontal = true)?.let { (a, b) -> return xyCut(a) + xyCut(b) }
        cut(blocks, horizontal = false)?.let { (a, b) -> return xyCut(a) + xyCut(b) }
        return blocks.sortedWith(compareBy<Block> { it.t }.thenBy { it.l })
    }

    /** First empty band across all blocks (by y when [horizontal], else by x); null if none. */
    private fun cut(blocks: List<Block>, horizontal: Boolean): Pair<List<Block>, List<Block>>? {
        val sorted = blocks.sortedBy { if (horizontal) it.t else it.l }
        var reach = if (horizontal) sorted.first().b else sorted.first().r
        for (i in 1 until sorted.size) {
            val start = if (horizontal) sorted[i].t else sorted[i].l
            if (start > reach) return sorted.subList(0, i) to sorted.subList(i, sorted.size)
            reach = max(reach, if (horizontal) sorted[i].b else sorted[i].r)
        }
        return null
    }

    /**
     * Groups lines without block information (Tesseract) into paragraphs: a line joins the
     * previous one's block when it starts right below it (gap under one line height) and they
     * overlap side to side.
     */
    fun groupBlocks(lines: List<OcrLine>): List<OcrLine> {
        val sorted = lines.sortedWith(compareBy<OcrLine> { it.t }.thenBy { it.l })
        val out = ArrayList<OcrLine>(sorted.size)
        var next = 0
        for (ln in sorted) {
            val h = ln.b - ln.t
            val prev = out.lastOrNull { p ->
                val gap = ln.t - p.b
                gap > -0.5f * h && gap < 1.0f * max(h, p.b - p.t) && min(p.r, ln.r) - max(p.l, ln.l) > 0f
            }
            out += ln.copy(block = prev?.block ?: next++)
        }
        return out
    }

    /** Sum of characters weighted by confidence: how much readable text a pass found. */
    fun score(lines: List<OcrLine>): Float = lines.sumOf { (it.text.count(Char::isLetterOrDigit) * it.confidence).toDouble() }.toFloat()
}
