package com.rskusum.scanner.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class PageGeometryTest {
    @Test fun snapsNearStandardPaper() {
        assertEquals(sqrt(2.0), DocumentDetector.snapPaperRatio(1.43), 1e-9)      // A4 a little off
        assertEquals(sqrt(2.0), DocumentDetector.snapPaperRatio(1 / 1.40), 1e-9)  // portrait given as w/h
        assertEquals(11.0 / 8.5, DocumentDetector.snapPaperRatio(1.30), 1e-9)     // US Letter
        assertEquals(14.0 / 8.5, DocumentDetector.snapPaperRatio(1.66), 1e-9)     // Legal
    }

    @Test fun keepsOtherProportions() {
        assertEquals(1.55, DocumentDetector.snapPaperRatio(1.55), 1e-9)   // a book page: never forced into A4
        assertEquals(3.2, DocumentDetector.snapPaperRatio(3.2), 1e-9)     // a receipt
        assertEquals(1.0, DocumentDetector.snapPaperRatio(1.0), 1e-9)     // square note
    }

    @Test fun insetMovesEverySideOneMillimetreInward() {
        // A 1700 x 2400 px page in a 2000 x 2800 px image: short side 1700 px = 170 mm -> 10 px per mm.
        val w = 2000; val h = 2800
        val q = Quad(NPoint(150f / w, 200f / h), NPoint(1850f / w, 200f / h), NPoint(1850f / w, 2600f / h), NPoint(150f / w, 2600f / h))
        val r = DocumentDetector.insetByMm(q, w, h, mm = 1.0, shortSideMm = 170.0)
        assertEquals(160.0, (r.tl.x * w).toDouble(), 0.5)
        assertEquals(210.0, (r.tl.y * h).toDouble(), 0.5)
        assertEquals(1840.0, (r.br.x * w).toDouble(), 0.5)
        assertEquals(2590.0, (r.br.y * h).toDouble(), 0.5)
    }

    @Test fun insetWorksOnASlantedPage() {
        val q = Quad(NPoint(0.2f, 0.1f), NPoint(0.8f, 0.15f), NPoint(0.85f, 0.9f), NPoint(0.15f, 0.85f))
        val r = DocumentDetector.insetByMm(q, 3000, 4000)
        assertTrue(r.area() < q.area())
        assertTrue(r.area() > q.area() * 0.97f) // only a thin strip is removed
    }

    /** A page of [wMm] x [hMm] photographed [tiltDeg] about the horizontal axis only (two sides stay parallel). */
    private fun photographed(wMm: Double, hMm: Double, tiltDeg: Double, w: Int, h: Int, f: Double): Quad {
        val a = Math.toRadians(tiltDeg)
        fun proj(x: Double, y: Double): NPoint {
            val y1 = y * kotlin.math.cos(a); val z1 = y * kotlin.math.sin(a) + 420.0
            return NPoint(((x + 15) / z1 * f + w / 2.0).toFloat() / w, ((y1 - 10) / z1 * f + h / 2.0).toFloat() / h)
        }
        return Quad(proj(-wMm / 2, -hMm / 2), proj(wMm / 2, -hMm / 2), proj(wMm / 2, hMm / 2), proj(-wMm / 2, hMm / 2))
    }

    @Test fun exactProportionsWithLensFocalLengthWhenTiltedOneWay() {
        val w = 4000; val h = 3000; val f = 0.78 * w
        for (tilt in listOf(8.0, 20.0, 35.0)) {
            val q = photographed(210.0, 297.0, tilt, w, h, f)
            assertEquals("A4 tilted $tilt", 210.0 / 297.0, DocumentDetector.estimateAspect(q, w, h, focalPx = f), 0.003)
        }
    }
}
