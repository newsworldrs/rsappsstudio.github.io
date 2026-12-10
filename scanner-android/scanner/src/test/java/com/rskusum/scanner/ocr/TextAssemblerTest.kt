package com.rskusum.scanner.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextAssemblerTest {
    private fun ln(t: String, l: Float, top: Float, r: Float, b: Float, block: Int, conf: Int = 90) = OcrLine(t, l, top, r, b, conf, block)

    @Test fun twoColumnsAreReadColumnByColumn() {
        val lines = listOf(
            ln("Right one", 0.55f, 0.20f, 0.95f, 0.24f, 2), ln("Right two", 0.55f, 0.25f, 0.95f, 0.29f, 2),
            ln("TITLE", 0.05f, 0.05f, 0.95f, 0.10f, 0),
            ln("Left one", 0.05f, 0.20f, 0.45f, 0.24f, 1), ln("Left two", 0.05f, 0.25f, 0.45f, 0.29f, 1),
            ln("Footer", 0.05f, 0.90f, 0.95f, 0.94f, 3),
        )
        assertEquals("TITLE\n\nLeft one\nLeft two\n\nRight one\nRight two\n\nFooter", TextAssembler.text(lines))
    }

    @Test fun unionAddsMissedLinesButNotDuplicates() {
        val base = listOf(ln("Hello world", 0.1f, 0.1f, 0.6f, 0.15f, 0))
        val extra = listOf(
            ln("Hello world!", 0.1f, 0.1f, 0.62f, 0.15f, 0), // same place: duplicate
            ln("Faint line", 0.1f, 0.3f, 0.5f, 0.34f, 0),     // missed by the first pass
            ln("|", 0.8f, 0.5f, 0.81f, 0.6f, 1),               // noise
            ln("Unsure", 0.1f, 0.6f, 0.3f, 0.64f, 2, conf = 30), // too unsure
        )
        val u = TextAssembler.union(base, extra, minConfidence = 55)
        assertEquals(listOf("Hello world", "Faint line"), u.map { it.text })
        assertTrue(u[1].block != u[0].block)
    }

    @Test fun rowsInsideABlockReadLeftToRight() {
        val lines = listOf(ln("Total", 0.1f, 0.5f, 0.3f, 0.54f, 0), ln("Rs 1,333", 0.6f, 0.501f, 0.9f, 0.541f, 0), ln("Date", 0.1f, 0.4f, 0.3f, 0.44f, 0))
        assertEquals("Date\nTotal\nRs 1,333", TextAssembler.text(lines))
    }

    @Test fun paragraphsJoinLinesAndHyphenatedWords() {
        val lines = listOf(ln("This is a docu-", 0.1f, 0.1f, 0.9f, 0.14f, 0), ln("ment about", 0.1f, 0.15f, 0.9f, 0.19f, 0), ln("scanning.", 0.1f, 0.2f, 0.5f, 0.24f, 0))
        assertEquals("This is a document about scanning.", TextAssembler.text(lines, paragraphs = true))
        assertEquals("This is a docu-\nment about\nscanning.", TextAssembler.text(lines))
    }

    @Test fun groupBlocksMakesParagraphsFromLooseLines() {
        val g = TextAssembler.groupBlocks(listOf(
            ln("a", 0.1f, 0.10f, 0.9f, 0.14f, 0), ln("b", 0.1f, 0.15f, 0.9f, 0.19f, 0), ln("c", 0.1f, 0.50f, 0.9f, 0.54f, 0),
        ))
        assertEquals(g[0].block, g[1].block)
        assertTrue(g[2].block != g[0].block)
    }
}
