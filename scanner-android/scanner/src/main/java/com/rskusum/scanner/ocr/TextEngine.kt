package com.rskusum.scanner.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.roundToInt

/** What the engine is doing (for the AI Text screen). */
enum class TextStage { FINDING, READING, CHECKING, DONE }

/**
 * Text read from one photo.
 * @param engine "mlkit", "mlkit+tesseract" or "tesseract".
 */
data class TextResult(val text: String, val lines: List<OcrLine>, val confidence: Int, val engine: String)

/**
 * On-device text extraction for camera photos (AI Text / Extract text). Nothing is uploaded.
 *
 * 1. **Google ML Kit Text Recognition v2** (on-device AI model, made for camera photos) reads the
 *    whole photo with BOTH its Latin and Devanagari models, always (no language setting needed);
 *    their lines are merged, so Hindi, English and mixed pages are read completely.
 * 2. Text held sideways is read at the right angle (other rotations are tried when little is found).
 * 3. A second pass on a contrast-boosted copy (CLAHE) adds lines the first pass missed - faint
 *    print, text in shadow, coloured backgrounds.
 * 4. Languages ML Kit can't read (Tamil, Bengali, Gujarati, Punjabi, Telugu, Kannada, Malayalam,
 *    Urdu, Arabic ...) are added from Tesseract where ML Kit found nothing; without Google Play
 *    services (or before its model is on the phone) Tesseract reads everything.
 * 5. Reading order follows columns ([TextAssembler]).
 *
 * The photo is only read - never stored; the caller recycles it.
 * The ML Kit models come with Google Play services: add
 * `<meta-data android:name="com.google.mlkit.vision.DEPENDENCIES" android:value="ocr,ocr_devanagari" />`
 * to the app's manifest so they are downloaded when the app is installed.
 */
object TextEngine {
    private const val TAG = "TextEngine"
    private const val MAX_SIDE = 3000

    private val latin: TextRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val devanagari: TextRecognizer by lazy { TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build()) }

    private val DEVANAGARI_LANGS = setOf("hin", "mar", "nep", "san", "mai", "bho", "kok")
    /** Tesseract languages ML Kit reads itself (Latin-script languages and Devanagari). */
    private val MLKIT_LANGS = DEVANAGARI_LANGS + setOf(
        "eng", "fra", "deu", "spa", "ita", "por", "nld", "swe", "dan", "nor", "fin", "pol", "ces", "slk", "hun", "ron",
        "tur", "ind", "msa", "vie", "tgl", "cat", "hrv", "slv", "est", "lav", "lit", "afr", "swa", "eus", "glg", "isl", "gle", "lat",
    )

    /**
     * Asks Google Play services to download the text models now (Latin + Devanagari, one time,
     * a few MB) so the first AI Text capture doesn't wait. Safe to call often.
     */
    fun prepare(context: Context) {
        runCatching {
            val client = com.google.android.gms.common.moduleinstall.ModuleInstall.getClient(context.applicationContext)
            val request = com.google.android.gms.common.moduleinstall.ModuleInstallRequest.newBuilder()
                .addApi(latin).addApi(devanagari).build()
            client.installModules(request)
                .addOnSuccessListener { Log.i(TAG, "text models ready (already installed: ${it.areModulesAlreadyInstalled()})") }
                .addOnFailureListener { Log.w(TAG, "text model download not started", it) }
        }.onFailure { Log.w(TAG, "module install unavailable", it) }
    }

    /**
     * Reads the text in [photo] (not recycled here). [rotation] is the clockwise turn that makes
     * the photo upright, as far as the phone knows (0, 90, 180, 270). [languages] like "eng+hin".
     */
    suspend fun read(
        context: Context,
        photo: Bitmap,
        rotation: Int = 0,
        languages: String = "eng",
        onStage: (TextStage) -> Unit = {},
    ): TextResult = withContext(Dispatchers.Default) {
        onStage(TextStage.FINDING)
        val src = fit(photo)
        try {
            val langs = languages.split('+').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("eng") }
            val otherLangs = langs.filter { it !in MLKIT_LANGS }

            val ml: Pair<Int, MlRead>? = try {
                onStage(TextStage.READING)
                readMlBest(src, norm(rotation))
            } catch (e: Exception) {
                Log.w(TAG, "ML Kit unavailable, using Tesseract", e)
                if (e is MlKitException && e.errorCode == MlKitException.UNAVAILABLE) Log.i(TAG, "ML Kit text model not downloaded yet")
                null
            }

            if (ml != null) {
                val (rot, first) = ml
                onStage(TextStage.CHECKING)
                var lines = first.lines
                // Contrast-boosted second pass: faint text, shadows, coloured backgrounds.
                runCatching {
                    val boosted = boost(src)
                    try { lines = TextAssembler.union(lines, readMl(boosted, rot).lines, minConfidence = 55) } finally { boosted.recycle() }
                }.onFailure { Log.w(TAG, "boosted pass failed", it) }
                var engine = "mlkit"
                // Hindi model not on the phone yet (Google Play services is still downloading it):
                // Tesseract reads the Devanagari meanwhile.
                val tessLangs = (otherLangs + (if (first.devanagariMissing) listOf("hin") else emptyList())).distinct()
                if (tessLangs.isNotEmpty()) {
                    runCatching {
                        val extra = tesseract(context, src, rot, (tessLangs + "eng").distinct().joinToString("+"))
                        val before = lines.size
                        lines = TextAssembler.union(lines, extra, minConfidence = 60)
                        if (lines.size > before) engine = "mlkit+tesseract"
                    }.onFailure { Log.w(TAG, "Tesseract pass failed", it) }
                }
                finish(lines, engine, onStage)
            } else {
                // No ML Kit (no Google Play services / model not on the phone yet): Tesseract only.
                val all = (langs + "eng" + "hin").distinct().joinToString("+")
                onStage(TextStage.CHECKING)
                finish(tesseract(context, src, norm(rotation), all), "tesseract", onStage)
            }
        } finally {
            if (src !== photo) src.recycle()
        }
    }

    private fun finish(lines: List<OcrLine>, engine: String, onStage: (TextStage) -> Unit): TextResult {
        val kept = lines.filter { TextAssembler.meaningful(it.text) }
        val chars = kept.sumOf { it.text.length }.coerceAtLeast(1)
        val conf = (kept.sumOf { it.confidence * it.text.length } / chars)
        onStage(TextStage.DONE)
        return TextResult(TextAssembler.text(kept), TextAssembler.order(kept), conf, engine)
    }

    // --- ML Kit ---------------------------------------------------------------------------------

    /** One ML Kit reading; [devanagariMissing] = the Hindi model isn't on the phone yet. */
    private class MlRead(val lines: List<OcrLine>, val devanagariMissing: Boolean)

    /** The best rotation: the phone's guess first; the others only when it found little. */
    private suspend fun readMlBest(src: Bitmap, hint: Int): Pair<Int, MlRead> {
        var bestRot = hint
        var best = readMl(src, hint)
        var bestScore = TextAssembler.score(best.lines)
        val chars = best.lines.sumOf { it.text.count(Char::isLetterOrDigit) }
        val weak = chars < 40 || best.lines.map { it.confidence }.average().let { it.isNaN() || it < 60 }
        if (weak) {
            for (r in listOf(0, 90, 270, 180).filter { it != hint }) {
                val cand = readMl(src, r)
                val s = TextAssembler.score(cand.lines)
                if (s > bestScore * 1.2f) { best = cand; bestScore = s; bestRot = r }
            }
        }
        return bestRot to best
    }

    /**
     * Both models, always: Latin (English and other Latin-script languages) and Devanagari (Hindi,
     * Marathi, Nepali, Sanskrit - it also reads Latin), so a Hindi or mixed page needs no setting.
     * For each line the stronger reading wins. Throws only when neither model can run.
     */
    private suspend fun readMl(bmp: Bitmap, rotation: Int): MlRead {
        val image = InputImage.fromBitmap(bmp, rotation)
        val (w, h) = if (rotation % 180 == 0) bmp.width to bmp.height else bmp.height to bmp.width
        val a = runCatching { lines(latin.process(image).await(), w, h, blockBase = 0) }
        val d = runCatching { lines(devanagari.process(image).await(), w, h, blockBase = 10_000) }
        if (a.isFailure && d.isFailure) throw a.exceptionOrNull() ?: IllegalStateException("ML Kit unavailable")
        d.exceptionOrNull()?.let { Log.w(TAG, "Devanagari model unavailable", it) }
        val la = a.getOrDefault(emptyList())
        val ld = d.getOrDefault(emptyList())
        val merged = if (TextAssembler.score(ld) >= TextAssembler.score(la)) TextAssembler.union(ld, la) else TextAssembler.union(la, ld)
        return MlRead(merged, devanagariMissing = d.isFailure)
    }

    private fun lines(text: Text, w: Int, h: Int, blockBase: Int): List<OcrLine> = text.textBlocks.flatMapIndexed { bi, block ->
        block.lines.mapNotNull { line ->
            val r = line.boundingBox ?: return@mapNotNull null
            val conf = line.confidence.takeIf { it > 0f } ?: line.elements.map { it.confidence }.average().toFloat().takeIf { !it.isNaN() } ?: 0.8f
            OcrLine(
                line.text, r.left.toFloat() / w, r.top.toFloat() / h, r.right.toFloat() / w, r.bottom.toFloat() / h,
                (conf * 100).roundToInt().coerceIn(0, 100), block = blockBase + bi,
            )
        }
    }

    // --- Tesseract ------------------------------------------------------------------------------

    private suspend fun tesseract(context: Context, src: Bitmap, rotation: Int, langs: String): List<OcrLine> {
        val upright = rotate(src, rotation)
        try {
            return TextAssembler.groupBlocks(RsOcr.recognize(context, upright, langs).lines)
        } finally {
            if (upright !== src) upright.recycle()
        }
    }

    // --- images ---------------------------------------------------------------------------------

    private fun norm(r: Int) = ((r % 360) + 360) % 360 / 90 * 90

    /** Big enough for small print, not so big that it is slow. */
    private fun fit(b: Bitmap): Bitmap {
        val long = max(b.width, b.height)
        if (long <= MAX_SIDE && b.config == Bitmap.Config.ARGB_8888) return b
        val s = minOf(1f, MAX_SIDE.toFloat() / long)
        val out = Bitmap.createScaledBitmap(b, (b.width * s).roundToInt().coerceAtLeast(1), (b.height * s).roundToInt().coerceAtLeast(1), true)
        return if (out.config == Bitmap.Config.ARGB_8888) out else out.copy(Bitmap.Config.ARGB_8888, false).also { out.recycle() }
    }

    private fun rotate(b: Bitmap, deg: Int): Bitmap =
        if (deg == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)

    /** Grey with local contrast evened out (CLAHE): faint or shaded text becomes clear. */
    private fun boost(b: Bitmap): Bitmap {
        val rgba = Mat()
        val gray = Mat()
        val out = Mat()
        try {
            Utils.bitmapToMat(b, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            Imgproc.createCLAHE(2.5, Size(8.0, 8.0)).apply(gray, out)
            Imgproc.cvtColor(out, rgba, Imgproc.COLOR_GRAY2RGBA)
            val bmp = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(rgba, bmp)
            return bmp
        } finally {
            rgba.release(); gray.release(); out.release()
        }
    }

    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { cont.resume(it) }
        addOnFailureListener { cont.resumeWithException(it) }
        addOnCanceledListener { cont.cancel() }
    }
}
