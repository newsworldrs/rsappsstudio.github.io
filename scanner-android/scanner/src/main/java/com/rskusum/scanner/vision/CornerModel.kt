package com.rskusum.scanner.vision

import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.dnn.Net
import org.opencv.imgproc.Imgproc

/**
 * Learned page-corner detector (DocAligner LCNet-100 heatmap model by DocsaidLab, Apache-2.0,
 * see assets/models/NOTICE.txt). It looks at the whole picture and points at the four
 * corners of the *page* - so a bold title line, a table row, the other page of an open book or a
 * cluttered table do not pull the outline the way a pure edge search can.
 *
 * Input: RGB 256x256 stretched, float 0..1, NCHW. Output: 4 heatmaps 128x128 (TL, TR, BR, BL).
 * About 15-30 ms on a phone.
 */
class CornerModel internal constructor(private val net: Net) {

    /**
     * @param quad page outline (one missing corner is completed as a parallelogram), or null.
     * @param corners how many corners the model saw.
     * @param confidence weakest peak among the corners it saw (0..1).
     * @param missing index (0 TL, 1 TR, 2 BR, 3 BL) of the corner that was completed, or -1.
     */
    data class Result(val quad: Quad?, val corners: Int, val confidence: Float, val missing: Int = -1)

    private val pixels = ByteArray(SIZE * SIZE * 3)
    private val values = FloatArray(SIZE * SIZE * 3)
    private val heat = FloatArray(4 * OUT * OUT)

    /** @param rgb upright 8UC3 RGB picture of any size. */
    @Synchronized
    fun run(rgb: Mat): Result {
        val small = Mat()
        Imgproc.resize(rgb, small, Size(SIZE.toDouble(), SIZE.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        small.get(0, 0, pixels)
        small.release()
        // HWC bytes -> CHW floats 0..1
        val plane = SIZE * SIZE
        for (i in 0 until plane) {
            values[i] = (pixels[i * 3].toInt() and 0xFF) / 255f
            values[plane + i] = (pixels[i * 3 + 1].toInt() and 0xFF) / 255f
            values[2 * plane + i] = (pixels[i * 3 + 2].toInt() and 0xFF) / 255f
        }
        val input = Mat(intArrayOf(1, 3, SIZE, SIZE), CvType.CV_32F)
        input.put(intArrayOf(0, 0, 0, 0), values)
        net.setInput(input)
        val y = net.forward()
        input.release()
        y.get(IntArray(y.dims()), heat)
        y.release()
        return decode(heat)
    }

    companion object {
        const val SIZE = 256
        const val OUT = 128
        const val ASSET = "models/docaligner_lcnet100.onnx"
        private const val THRESHOLD = 0.3f

        @Volatile private var instance: CornerModel? = null
        @Volatile var loadError: String? = null
            private set

        fun ready(): CornerModel? = instance

        fun get(context: android.content.Context): CornerModel? {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                if (loadError != null) return null
                return try {
                    CornerModel(OnnxNet.load(context, ASSET)).also { instance = it }
                } catch (t: Throwable) {
                    loadError = "Corner model: ${t.javaClass.simpleName}: ${t.message}"
                    android.util.Log.e("CornerModel", "load failed", t)
                    null
                }
            }
        }

        /**
         * Each heatmap: the largest blob above [THRESHOLD], its heat-weighted centre (sub-pixel).
         * Three corners found: the fourth is completed as a parallelogram.
         */
        fun decode(heat: FloatArray): Result {
            var missing = -1
            val pts = arrayOfNulls<NPoint>(4)
            var conf = 1f
            val mask = Mat(OUT, OUT, CvType.CV_8U)
            val labels = Mat(); val stats = Mat(); val cents = Mat()
            val mb = ByteArray(OUT * OUT)
            val lb = IntArray(OUT * OUT)
            try {
                for (k in 0 until 4) {
                    val off = k * OUT * OUT
                    var peak = 0f
                    for (i in 0 until OUT * OUT) {
                        val v = heat[off + i]
                        if (v > peak) peak = v
                        mb[i] = if (v >= THRESHOLD) 1 else 0
                    }
                    if (peak < THRESHOLD) continue
                    mask.put(0, 0, mb)
                    val n = Imgproc.connectedComponentsWithStats(mask, labels, stats, cents, 8, CvType.CV_32S)
                    if (n < 2) continue
                    var best = 1; var bestArea = -1.0
                    for (c in 1 until n) {
                        val a = stats.get(c, Imgproc.CC_STAT_AREA)[0]
                        if (a > bestArea) { bestArea = a; best = c }
                    }
                    labels.get(0, 0, lb)
                    var sw = 0.0; var sx = 0.0; var sy = 0.0
                    for (i in 0 until OUT * OUT) {
                        if (lb[i] != best) continue
                        val w = heat[off + i].toDouble()
                        sw += w; sx += w * (i % OUT + 0.5); sy += w * (i / OUT + 0.5)
                    }
                    pts[k] = NPoint((sx / sw / OUT).toFloat(), (sy / sw / OUT).toFloat())
                    conf = minOf(conf, peak)
                }
            } finally {
                mask.release(); labels.release(); stats.release(); cents.release()
            }
            val found = pts.count { it != null }
            if (found < 3) return Result(null, found, if (found == 0) 0f else conf)
            if (found == 3) {
                val m = pts.indexOfFirst { it == null }
                missing = m
                val a = pts[(m + 1) % 4]!!; val b = pts[(m + 2) % 4]!!; val c = pts[(m + 3) % 4]!!
                pts[m] = NPoint((a.x + c.x - b.x).coerceIn(0f, 1f), (a.y + c.y - b.y).coerceIn(0f, 1f))
            }
            // The model names corners by the page's own direction (its "top-left" is the text's
            // top-left), so a page lying sideways or upside down comes back turned. Re-ordered by
            // position on the picture (TL, TR, BR, BL), like every other outline.
            val ordered = byPosition(pts.map { it!! })
            val missingAt = if (missing < 0) -1 else ordered.indexOf(pts[missing]!!)
            return Result(Quad(ordered[0], ordered[1], ordered[2], ordered[3]), found, conf, missingAt)
        }

        /** Four corners sorted clockwise around their centre, starting at the top-left one. */
        fun byPosition(p: List<NPoint>): List<NPoint> {
            val cx = p.sumOf { it.x.toDouble() } / 4; val cy = p.sumOf { it.y.toDouble() } / 4
            val cw = p.sortedBy { kotlin.math.atan2(it.y - cy, it.x - cx) } // y down: clockwise
            val start = cw.indices.minBy { cw[it].x + cw[it].y }
            return List(4) { cw[(start + it) % 4] }
        }
    }
}
