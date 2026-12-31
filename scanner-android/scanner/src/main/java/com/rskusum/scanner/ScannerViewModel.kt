package com.rskusum.scanner

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rskusum.scanner.camera.AutoCaptureTracker
import com.rskusum.scanner.camera.TrackerState
import com.rskusum.scanner.data.DocumentStore
import com.rskusum.scanner.data.Images
import com.rskusum.scanner.data.Page
import com.rskusum.scanner.data.SavedDocument
import com.rskusum.scanner.data.ScanMode
import com.rskusum.scanner.vision.DocumentDetector
import com.rskusum.scanner.vision.ImageEnhancer
import com.rskusum.scanner.vision.Quad
import com.rskusum.scanner.vision.ScanFilter
import com.rskusum.scanner.vision.SmartFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.imgproc.Imgproc
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ScannerViewModel(app: Application) : AndroidViewModel(app) {

    val store = DocumentStore(app)
    val tracker = AutoCaptureTracker()

    private val _camera = MutableStateFlow(TrackerState())
    val camera: StateFlow<TrackerState> = _camera
    fun postCameraState(s: TrackerState) { _camera.value = s }

    /** One-off user messages from the pipeline (e.g. duplicate capture rejected). */
    private val _messages = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: kotlinx.coroutines.flow.SharedFlow<String> = _messages

    // --- Capture settings ------------------------------------------------------------------
    var mode by mutableStateOf(ScanMode.DOCUMENT)
        private set
    var orientation by mutableStateOf(com.rskusum.scanner.data.FrameOrientation.FREE)
    var aiAssist by mutableStateOf(false)
    /** Book mode: false = top half is page 1 (default), true = bottom half is page 1. */
    var bookSwap by mutableStateOf(false)
    var autoCapture by mutableStateOf(true)

    // --- Configuration from the calling app ---------------------------------------------------
    var options by mutableStateOf(ScannerOptions())
        private set
    private var configured = false

    /** Applies the caller's [ScannerOptions] once per scanner session. */
    fun configure(o: ScannerOptions) {
        if (configured) return
        configured = true
        options = o
        autoCapture = o.autoCapture
        pdfQuality = o.pdfQuality
        orientation = o.startMode.defaultOrientation
        mode = o.startMode
        hdMode = o.startHd
    }

    /** Finished scans for the calling app (embedded mode). */
    private val _results = kotlinx.coroutines.flow.MutableSharedFlow<ScanResult>(extraBufferCapacity = 1)
    val results: kotlinx.coroutines.flow.SharedFlow<ScanResult> = _results

    /** True when [ScannerOptions.pageLimit] pages have been scanned. */
    val pageLimitReached: Boolean get() = options.pageLimit > 0 && pages.size + textCaptures.size >= options.pageLimit

    fun selectMode(m: ScanMode) {
        if (m != mode) resetIdCard()
        mode = m
        if (orientation != com.rskusum.scanner.data.FrameOrientation.FREE) orientation = m.defaultOrientation
    }

    // --- ID card: front, then back, both on one page ---------------------------------------
    enum class IdStep { FRONT, BACK, DONE }

    /**
     * ID card being scanned: its group and the sides already taken (0 front, 1 back). A side is
     * claimed the moment its photo is taken, not when its processing ends, so a back captured
     * while the front is still being processed still joins the same card (one A4 page).
     */
    private var idGroup: String? = null
    private val idSides = HashSet<Int>()
    var idStep by mutableStateOf(IdStep.FRONT)
        private set

    private fun resetIdCard() {
        idGroup = null
        idSides.clear()
        idStep = IdStep.FRONT
    }

    private fun updateIdStep() {
        idStep = when {
            idSides.size >= 2 -> IdStep.DONE
            idSides.isEmpty() -> IdStep.FRONT
            else -> IdStep.BACK
        }
    }

    /** False when the current mode must not take more photos (ID card already has both sides). */
    val captureAllowed: Boolean get() = !(mode == ScanMode.ID_CARD && idStep == IdStep.DONE) && !limitReachedWithPending

    /** The page limit counts photos still being processed too, so no extra photo is taken meanwhile. */
    private val limitReachedWithPending: Boolean
        get() = options.pageLimit > 0 && pages.size + textCaptures.size + processingCaptures + shutterShots >= options.pageLimit

    /** Fingerprints of all pages in this session, for live duplicate prevention in the camera. */
    val sessionFingerprints: List<FloatArray>
        get() = pages.mapNotNull { it.fingerprint }

    /** Signatures of every page in this session (newest first), for duplicate prevention. */
    val sessionSignatures: List<com.rskusum.scanner.vision.PageSignature>
        get() = pages.reversed().mapNotNull { it.signature }.distinct()

    /**
     * Live signatures of photos taken but still being processed. Without them the camera would not
     * know the page is already scanned until its processing ends, and auto capture would take the
     * same page again meanwhile.
     */
    private val pendingSignatures = java.util.concurrent.CopyOnWriteArrayList<com.rskusum.scanner.vision.PageSignature>()

    /** Pages the camera must not auto-capture again: scanned ones and ones still being processed. */
    val knownSignatures: List<com.rskusum.scanner.vision.PageSignature>
        get() = sessionSignatures + pendingSignatures

    /**
     * True while the user is leaving the camera (gallery import, opening the editor): auto capture
     * stops at once, so no photo is taken in the background.
     */
    var captureHold by mutableStateOf(false)
    /** The gallery picker is open (Import): the camera takes no photos at all until it closes. */
    @Volatile var galleryOpen = false

    /** How long finding the page in the last photo took (ms): one part of [lastReadyMs]. */
    var lastCaptureMs by mutableStateOf(0L)
        private set

    /**
     * How long the last photo took, start to finish, until it was ready to view and save: from
     * the shutter to the page's editor image and thumbnail both being in hand (detection, then
     * the quick render - orientation, filter and enhancement). Shown in the camera's status line;
     * this is the number that matches what the user is waiting for when they tap the thumbnail.
     */
    var lastReadyMs by mutableStateOf(0L)
        private set

    /**
     * The phone is held upright (not sideways) - set by the camera from the phone's orientation.
     * The scanner screen itself always stays portrait, so an open book is framed to match how the
     * phone is held: phone upright = the spread lies across the screen (wide frame, spine
     * vertical, pages left / right); phone sideways = along it (tall frame, spine horizontal).
     */
    var phoneUpright by mutableStateOf(false)

    /**
     * How the phone is held: 0 upright, 90 turned clockwise (top pointing right), 180 upside
     * down, 270 turned counter-clockwise (top pointing left). Set by the camera.
     */
    var phoneTurn by mutableIntStateOf(270)

    /** Open book framed across the screen (phone upright): spine vertical, pages left / right. */
    val bookAcross: Boolean get() = mode == ScanMode.BOOK && phoneUpright

    /** The on-screen guide frame (normalized), or null in free-detection mode. */
    val guideFrame: Quad?
        get() = when {
            orientation == com.rskusum.scanner.data.FrameOrientation.FREE -> null
            // Book mode has no frame: one dotted line across the screen for the spine, and the
            // open book itself is found and split on the photo.
            mode == ScanMode.BOOK -> null
            orientation == com.rskusum.scanner.data.FrameOrientation.PORTRAIT -> DocumentDetector.guideFrame(1 / mode.frameRatio)
            else -> DocumentDetector.guideFrame(mode.frameRatio)
        }

    // --- Current scan session --------------------------------------------------------------
    val pages = mutableStateListOf<Page>()
    var documentName by mutableStateOf(defaultName())
    var processingCaptures by mutableStateOf(0)
        private set

    /** Photos the camera is still taking (shutter fired, picture not delivered yet). */
    var shutterShots by mutableStateOf(0)

    /**
     * Thumbnail straight from the live preview [snapshot] at the shutter, cut out with [quad]
     * (normalized, same frame as the outline drawn on the preview). [snapshot] is recycled.
     */
    fun showShutterPreview(snapshot: Bitmap, quad: Quad?) {
        viewModelScope.launch {
            withContext(Dispatchers.Default) {
                runCatching { previewOf(snapshot, quad) }.getOrNull().also { snapshot.recycle() }
            }?.let { pendingPreview = it }
        }
    }

    /** A shot that was dropped before it became a page: its instant thumbnail goes too. */
    fun clearShutterPreview() {
        if (processingCaptures == 0) pendingPreview = null
    }

    var importing by mutableStateOf(false)
        private set
    /** Gallery pictures picked but not started yet. */
    var importRemaining by mutableIntStateOf(0)
        private set
    /** Pages not visible yet (a page whose screen-size version is shown no longer counts). */
    val pendingPages: Int get() = importRemaining + processingCaptures + pages.count { it.rendering && !it.refining }

    var documents by mutableStateOf<List<SavedDocument>>(emptyList())
        private set

    private val sessionDir = File(app.filesDir, "session").apply { mkdirs() }
    // Rendered pages live next to the photos (not in the cache, which Android may clear), so an
    // interrupted batch comes back complete.
    private val renderDir = File(app.filesDir, "session_rendered").apply { mkdirs() }
    private val sessionStore = com.rskusum.scanner.data.SessionStore(sessionDir)
    /** Full-resolution rendering is memory heavy: one page at a time. */
    // Two renders at a time: phones have several cores; more would only cost memory.
    private val renderGate = Semaphore(2)

    /** Full-resolution renders run one at a time, so they never hold up the quick ones. */
    private val fullRenderGate = Semaphore(1)
    // At most two photos are analysed at a time; more captures wait their turn (bounded memory).
    private val createGate = Semaphore(2)

    /** Writes page photos in the background while the page outline is being found. */
    private val photoSaver = java.util.concurrent.Executors.newFixedThreadPool(2)

    override fun onCleared() {
        photoSaver.shutdown()
        super.onCleared()
    }

    /** HD scan: full sensor resolution, larger pages and a better-quality PDF (limited count). */
    var hdMode by mutableStateOf(false)
        private set
    val hdPages: Int get() = pages.count { it.hd }

    /** Turns HD on / off; returns false when HD can't be turned on (limit reached). */
    fun toggleHd(): Boolean {
        if (!hdMode && hdPages >= HD_LIMIT) {
            _messages.tryEmit(str(R.string.rs_scanner_hd_limit, HD_LIMIT))
            return false
        }
        hdMode = !hdMode
        return true
    }

    /** Longest side photos are decoded at (HD keeps more of the sensor's detail). */
    val photoSide: Int get() = if (hdMode) HD_PHOTO_SIDE else MAX_PHOTO_SIDE
    /** Back camera's focal length / sensor long side (set by the camera screen), for exact page proportions. */
    @Volatile var focalRatio: Double? = null

    init {
        // Load (and self-check) both on-device models in the background right away, so neither
        // the camera nor the first page waits for them.
        viewModelScope.launch(Dispatchers.Default) {
            com.rskusum.scanner.vision.EdgeModel.get(getApplication())
            com.rskusum.scanner.vision.CornerModel.get(getApplication())
            com.rskusum.scanner.vision.OrientationModel.get(getApplication())
        }
        refreshDocuments()
        restoreSession()
        // Keep the on-disk manifest of the batch up to date (paths and edit settings only).
        viewModelScope.launch {
            androidx.compose.runtime.snapshotFlow {
                documentName to pages.map { p ->
                    listOf(p.quad, p.filter, p.removeShadow, p.rotation, p.processedFile, p.erasures.size, p.smartLabel, p.ocrText)
                }
            }.collectLatest {
                kotlinx.coroutines.delay(300)
                val snapshot = pages.toList()
                val name = documentName
                withContext(Dispatchers.IO) {
                    if (snapshot.isEmpty()) sessionStore.clear() else sessionStore.save(name, snapshot)
                }
            }
        }
    }

    /**
     * Brings back a batch that was interrupted (app killed, phone restarted): its pages are read
     * from the saved photos / rendered files; pages that were not finished are rendered again.
     */
    private fun restoreSession() {
        val restored = sessionStore.restore() ?: return
        restored.name?.let { documentName = it }
        pages.addAll(restored.pages)
        for (p in restored.pages) {
            val done = p.processedFile
            if (done != null) {
                p.rendering = false
                viewModelScope.launch {
                    p.thumbnail = withContext(Dispatchers.IO) {
                        Images.decodeFile(done, 560)?.let { Images.thumbnail(it).asImageBitmap() }
                    }
                }
            } else {
                launchRender(p)
            }
        }
        viewModelScope.launch {
            kotlinx.coroutines.delay(800) // let the camera screen start listening
            val n = restored.pages.size
            _messages.tryEmit(getApplication<Application>().resources.getQuantityString(R.plurals.rs_scanner_session_restored, n, n))
        }
    }

    // --- Pipeline --------------------------------------------------------------------------

    /**
     * Entry point for both camera captures and gallery imports.
     * [hint] is the live-preview quad, used if the still photo is ambiguous.
     */
    /**
     * @param deviceRotation physical phone orientation at capture (OrientationEventListener
     *   degrees snapped to 0/90/180/270); used to turn book pages upright.
     */
    /** New file for a camera photo in this session (see [Images.saveCameraJpeg]). */
    fun newPhotoFile(): File = File(sessionDir, "${System.currentTimeMillis()}_${(0..9999).random()}.jpg")

    /**
     * Small flattened preview of the photo being processed, shown in the camera's thumbnail the
     * moment the shutter closes (the finished page replaces it a moment later).
     */
    var pendingPreview by mutableStateOf<ImageBitmap?>(null)
        private set

    /**
     * @param manual the user pressed the shutter: the photo is always kept (never refused as
     *   "already scanned" - only auto capture is checked for repeats).
     */
    fun addPhoto(
        photo: Bitmap, hint: Quad?, frame: Quad? = null, deviceRotation: Int = 0, imported: Boolean = false,
        rotationSure: Boolean = false,
        manual: Boolean = false,
        liveSignature: com.rskusum.scanner.vision.PageSignature? = null,
    ): kotlinx.coroutines.Job? {
        if (!captureAllowed) {
            photo.recycle()
            _messages.tryEmit(
                if (pageLimitReached) str(R.string.rs_scanner_page_limit_reached, options.pageLimit)
                else str(R.string.rs_scanner_id_complete_review)
            )
            return null
        }
        // AI Text: the photo goes straight to the text engine (no page, nothing stored).
        if (mode.extractText) return readText(photo, if (rotationSure) deviceRotation else 0)
        val hd = hdMode
        if (hd && hdPages >= HD_LIMIT) {
            photo.recycle()
            _messages.tryEmit(str(R.string.rs_scanner_hd_limit, HD_LIMIT))
            return null
        }
        processingCaptures++
        val mode = mode
        val smart = aiAssist
        val started = SystemClock.elapsedRealtime()
        // Same page as a photo still being processed? Compared against those, not against itself.
        val othersPending = pendingSignatures.toList()
        liveSignature?.let { pendingSignatures.add(it) }
        // ID card: claim the side now (see idSides).
        val isId = mode == ScanMode.ID_CARD
        val idSide = if (isId) (if (0 !in idSides) 0 else 1) else -1
        val cardGroup = if (isId) (idGroup ?: java.util.UUID.randomUUID().toString().also { idGroup = it }) else null
        if (isId) {
            idSides += idSide
            updateIdStep()
            _messages.tryEmit(str(if (idStep == IdStep.DONE) R.string.rs_scanner_id_complete else R.string.rs_scanner_id_front_captured))
        }
        var idKept = false
        return viewModelScope.launch {
            try {
                // Instant feedback in the camera's own thumbnail slot while the shutter is still
                // closing, ready in a few milliseconds - not the page's thumbnail: that one stays
                // null (shown as a spinner) until the page is genuinely processed, so it never
                // looks finished before the editor actually is.
                val preview = withContext(Dispatchers.Default) { runCatching { previewOf(photo, hint ?: frame) }.getOrNull() }
                preview?.let { pendingPreview = it }
                val created = createGate.withPermit {
                    withContext(Dispatchers.Default) {
                        createPages(
                            photo, hint, mode, frame, cardGroup, idSide, deviceRotation, bookSwap, rotationSure, imported,
                            checkRepeat = !manual && !imported, othersPending = othersPending,
                        )
                    }
                }
                created.forEach { it.hd = hd }
                if (isId && created.size == 1) {
                    // Front and back stay separate pages (each can be cropped/edited); they are
                    // placed together on one A4 page only when the PDF is created.
                    // Front before back, whichever finished processing first.
                    val at = if (idSide == 0) pages.indexOfFirst { it.idGroup == cardGroup && it.idSide == 1 } else -1
                    if (at >= 0) pages.add(at, created[0]) else pages.add(created[0])
                    idKept = true
                    launchRender(created[0], startedAt = started)
                    return@launch
                }
                // Respect the caller's page limit (a book spread may bring two pages at once).
                val room = if (options.pageLimit > 0) (options.pageLimit - pages.size).coerceAtLeast(0) else created.size
                val kept = created.take(room)
                created.drop(room).forEach { deletePage(it) }
                pages.addAll(kept)
                kept.forEach { p -> launchRender(p, pickSmartFilter = smart, startedAt = started) }
            } catch (r: Rejected) {
                _messages.tryEmit(r.message ?: str(R.string.rs_scanner_capture_rejected))
            } catch (t: Throwable) {
                Log.e(TAG, "capture processing failed", t)
            } finally {
                liveSignature?.let { pendingSignatures.remove(it) }
                if (isId && !idKept && cardGroup == idGroup) {
                    // That side was not kept (no card found): it can be taken again.
                    idSides -= idSide
                    updateIdStep()
                }
                lastCaptureMs = SystemClock.elapsedRealtime() - started
                processingCaptures--
                if (processingCaptures == 0) pendingPreview = null
            }
        }
    }

    fun importFromGallery(uris: List<Uri>) {
        importing = true
        importRemaining += uris.size
        viewModelScope.launch {
            try {
                for (uri in uris) {
                    importRemaining = (importRemaining - 1).coerceAtLeast(0)
                    val bmp = withContext(Dispatchers.IO) {
                        runCatching { Images.decodeUri(getApplication(), uri, photoSide) }.getOrNull()
                    } ?: continue
                    // One picture at a time, in the chosen order: only one full-size photo in
                    // memory; its render overlaps with the next picture's detection.
                    addPhoto(bmp, null, imported = true)?.join()
                }
            } finally {
                importing = false
            }
        }
    }

    /** Thrown when a capture is rejected (duplicate / nothing to scan); message is shown to the user. */
    private class Rejected(message: String) : Exception(message)

    private fun createPages(
        photo: Bitmap, hint: Quad?, mode: ScanMode, frame: Quad?,
        idGroup: String? = null, idSide: Int = -1, deviceRotation: Int = 0, swap: Boolean = false, rotationSure: Boolean = false,
        imported: Boolean = false, checkRepeat: Boolean = true,
        othersPending: List<com.rskusum.scanner.vision.PageSignature> = emptyList(),
    ): List<Page> {
        val photoW = photo.width
        val photoH = photo.height
        // The page photo is written in the background while the page is being found, but this
        // function still waits for that write before returning (see the finally block below) -
        // the quick render reads this same file moments later, so the real wait is unavoidable.
        // Quality 90 instead of 95: a real cut to the encode time (and to the two later decodes
        // of this same file, for the quick and full renders) for a difference invisible on a
        // document; this file is never the exported page image, only the source re-rendered
        // through the enhancer, which is saved at its own quality.
        val file = newPhotoFile()
        val saving = photoSaver.submit { Images.saveJpeg(photo, file, 90) }
        // Two resolutions, from one decode: the wide search (every candidate outline, scored many
        // times over) works on a 1600 px copy - shrinking once instead of in each of ~20 steps is
        // what makes this fast. But at 1600 px a corner is only placed to within a few px of its
        // true position (worse once that fraction is scaled back up to the full photo), which is
        // what made auto crop - and book mode's split, which cuts exactly on the spread's edges -
        // land a little off. grayHi is a second, sharper copy used only for the one or two final
        // refine() calls once the search above has already picked the outline, so the real cost
        // (the search itself) doesn't change.
        val fullGray = Images.toGrayMat(photo)
        val gray = shrinkTo(fullGray, DETECT_SIDE)
        val grayHi = shrinkTo(fullGray, REFINE_SIDE)
        fullGray.release()
        try {
            var sidesFound = 4
            var aspect = mode.forcedAspect
            // The corner model clearly saw a whole page (all four corners): that is a document.
            var modelSawPage = false
            val rawQuad = when {
                imported -> {
                    // Gallery picture: usually already cropped - the picture borders are the page
                    // unless a real page lying on a surface is found (see detectImported).
                    val prob = edgeProbability(photo)
                    val r = try { DocumentDetector.detectImported(gray, prob) } finally { prob?.release() }
                    if (r.wholeImage) aspect = null // keep the picture's own proportions
                    r.quad
                }
                frame != null -> {
                    // Guided frame: edges are searched near the frame sides on the full-res photo.
                    val snap = DocumentDetector.snapToQuad(gray, frame)
                    sidesFound = snap.sidesFound
                    val snapped = DocumentDetector.refine(gray, snap.quad)
                    val snappedScore = DocumentDetector.scoreQuad(gray, snapped)
                    if (snap.sidesFound >= 4 && snappedScore >= 0.6) {
                        snapped
                    } else {
                        // The page doesn't sit on the frame all round (smaller, larger or shifted):
                        // search the page itself - the learned edge model, the classic detector and
                        // the live outline compete; the frame is only a starting hint.
                        val prob = edgeProbability(photo)
                        val alt = try {
                            DocumentDetector.autoDetect(gray, prob, listOfNotNull(hint, frame))
                        } finally {
                            prob?.release()
                        }
                        val fx0 = frame.points.minOf { it.x } - 0.1f; val fx1 = frame.points.maxOf { it.x } + 0.1f
                        val fy0 = frame.points.minOf { it.y } - 0.1f; val fy1 = frame.points.maxOf { it.y } + 0.1f
                        val cands = listOfNotNull(hint?.let { DocumentDetector.refine(gray, it) }, alt).filter { c ->
                            val cx = c.points.map { it.x }.average().toFloat(); val cy = c.points.map { it.y }.average().toFloat()
                            // Only outlines about the size of the frame: an inner box, table or
                            // picture on the page must never replace the page the user framed.
                            cx in fx0..fx1 && cy in fy0..fy1 && c.area() > frame.area() * 0.5f
                        }
                        // Sides that fell back to the frame have no edge under them: no bonus then.
                        var best = snapped
                        var bestScore = snappedScore + if (snap.sidesFound >= 4) 0.03 else 0.0
                        for (c in cands) {
                            val sc = DocumentDetector.scoreQuad(gray, c)
                            if (sc > bestScore) { best = c; bestScore = sc }
                        }
                        if (best !== snapped && bestScore >= 0.45) sidesFound = maxOf(sidesFound, 3)
                        best
                    }
                }
                else -> {
                    // Fast path: the live outline (tracked steadily before the shutter) refined on the
                    // full photo. Taken only when all four sides lie on clear edges (0.8: one weak
                    // side - e.g. a side on the table instead of the page edge - scored about 0.65
                    // and used to slip through at 0.6); otherwise every detector competes below.
                    val fast = hint?.let { h ->
                        val q = DocumentDetector.refine(gray, h)
                        q.takeIf { it.distanceTo(h) < 0.08f && DocumentDetector.scoreQuad(gray, it) >= FAST_PATH_SCORE }
                    }
                    // Otherwise the learned edge model, the classic detector (two scales) and the
                    // live outline all compete; each is refined on the full photo and ranked by how
                    // well its four sides lie on real edges.
                    val best = fast ?: run {
                        val prob = edgeProbability(photo)
                        try {
                            // Book mode: the lighter search (one band width, one scale) - the
                            // spread is searched again and each page traced below anyway.
                            DocumentDetector.autoDetect(gray, prob, listOfNotNull(hint), fast = mode.splitBook)
                        } finally {
                            prob?.release()
                        }
                    }?.let { b ->
                        // What you see is what you get: the outline shown on the page at the
                        // shutter is fine-tuned on the photo, never replaced by a smaller box
                        // inside it (a framed picture or table on the page has sharper edges
                        // than a page lying on a patterned cloth).
                        if (hint != null && DocumentDetector.shrinksInside(b, hint, 1.25f)) DocumentDetector.refine(gray, hint) else b
                    }
                    var noEdges = false
                    val edge = when {
                        best != null -> best
                        else -> {
                            val detected = DocumentDetector.detect(gray, 640, prev = hint) ?: DocumentDetector.detect(gray, 1000, prev = hint)
                            when {
                                detected != null -> DocumentDetector.refine(gray, detected)
                                hint != null -> DocumentDetector.refine(gray, hint)
                                else -> { noEdges = true; Quad.FULL }
                            }
                        }
                    }
                    // The paper's own colour outline competes (10-20 ms): on a patterned cloth or
                    // next to a cover as bright as the page the edge detectors lock onto the wrong
                    // lines - the outline that follows the paper's border by colour wins.
                    // Book mode only: there the colour outline finds a book on a patterned cloth. In
                    // Document mode it wrapped an open book's two white pages (or a page and the
                    // sheet beside it) into one outline, so the edge outline is kept there.
                    // Document mode: the learned corner model sees the page as a whole and
                    // overrides the edge outline when they disagree (a bold title line, a table
                    // row or the facing page of an open book no longer cut or widen the crop).
                    val chosen = if (!mode.splitBook) {
                        val corners = cornerCorners(photo)
                        modelSawPage = corners?.quad != null && corners.corners == 4 && corners.confidence >= 0.35f
                        DocumentDetector.chooseOutline(gray, if (noEdges) null else edge, corners)
                    } else {
                        val small = smallRgb(photo, 800)
                        try {
                            DocumentDetector.preferPaper(small, gray, if (noEdges) null else edge)
                        } finally {
                            small.release()
                        }
                    }
                    if (chosen == null || (noEdges && chosen === Quad.FULL)) { sidesFound = 0; Quad.FULL } else chosen
                }
            }
            // Second pass on the sharper copy: the search above only had to land close, this one
            // places the corners precisely - without it the crop was off by a visible margin,
            // worst on a page that fills most of the frame (where a 1600 px search misses the most).
            // (Book mode refines its spread below instead.)
            val quad = if (!imported && sidesFound > 0 && !mode.splitBook) {
                // A corner with no edge under it (finger, curled corner) is redrawn from the other three.
                DocumentDetector.completeMissingCorner(grayHi, DocumentDetector.refine(grayHi, rawQuad, maxDim = REFINE_SIDE))
            } else rawQuad
            val lens = if (imported) null else focalRatio

            // Duplicate / empty-surface check against the most recent page.
            val fp = DocumentDetector.fingerprint(gray, quad)
            val blank = DocumentDetector.isBlank(fp)
            // In frame mode a real document shows at least two of its edges near the frame.
            val noDocument = if (imported || mode.extractText) false else if (frame != null) sidesFound == 0 || (sidesFound <= 1 && blank) else sidesFound == 0 && blank
            if (noDocument) throw Rejected(str(R.string.rs_scanner_no_document))
            // Auto capture (no guide frame): the photo itself must show a real page - by its
            // edges, or by its paper colour with a page's shape and plain areas. A photo of cloth,
            // lace or a table that slipped past the live check is dropped, never kept as a page.
            if (checkRepeat && !imported && frame == null && !mode.extractText && !modelSawPage && !DocumentDetector.isPlausibleDocument(gray, quad)) {
                val small = smallRgb(photo, 800)
                val paperOk = try {
                    DocumentDetector.detectPaper(small)?.let { DocumentDetector.isPaperDocument(it, gray, quad) } ?: false
                } finally { small.release() }
                if (!paperOk) throw Rejected(str(R.string.rs_scanner_no_document))
            }
            // Duplicate check against every page already scanned in this session.
            // Same page as one already in this session? Layout + feature matching: works whatever the
            // crop, tilt, lighting, or if the page was turned sideways / upside down.
            val sig = if (blank) null else com.rskusum.scanner.vision.PageMatcher.signature(gray, quad)
            val duplicate = if (!checkRepeat) {
                false
            } else if (sig == null) {
                sessionFingerprints.any { DocumentDetector.fingerprintSimilarity(fp, it) >= DUPLICATE_SIMILARITY }
            } else {
                (sessionSignatures + othersPending).any { com.rskusum.scanner.vision.PageMatcher.isSamePage(sig, it) }
            }
            if (duplicate) {
                throw Rejected(str(R.string.rs_scanner_already_scanned))
            }

            if (mode.splitBook) {
                // Two pages or one? Text lines of an open book run across the spine. When the
                // outline looks like one page, try to complete the open book from it.
                var spread = quad
                // Book mode's guide line runs across the picture: the spine lies along it, one page
                // above and one below. An outline wider than tall against the line is ONE of those
                // pages (the other one fainter, e.g. greyer paper): the book is completed across
                // the line - such an outline is never cut down its middle.
                val pageAtLine = frame == null && !imported && DocumentDetector.isPageAtLine(quad, photoW, photoH)
                val completed = if (pageAtLine) DocumentDetector.completeSpreadAtLine(gray, quad) else null
                if (completed != null) spread = completed
                var twoPages = if (completed != null) true else if (pageAtLine) false else DocumentDetector.isTwoPageSpread(gray, quad)
                if (pageAtLine) {
                    // The live outline held the whole open book (both pages across the line): it wins.
                    val live = hint?.let { DocumentDetector.refine(gray, it) }
                    if (live != null && live.area() > quad.area() * 1.4f && DocumentDetector.isTallSpread(live, photoW, photoH)) {
                        spread = live; twoPages = true
                    }
                } else if (twoPages != true && hint != null) {
                    // The live outline showed the whole open book: use it when it really holds two pages.
                    val live = DocumentDetector.refine(gray, hint)
                    if (live.area() > quad.area() * 1.4f && DocumentDetector.isTwoPageSpread(gray, live) == true) {
                        spread = live; twoPages = true
                    }
                }
                if (twoPages != true && !pageAtLine) {
                    val expanded = DocumentDetector.expandToSpread(gray, quad)
                    if (expanded !== quad) { spread = expanded; twoPages = true }
                }
                if (twoPages == false && frame != null && quad.area() < frame.area() * 0.7f &&
                    DocumentDetector.isTwoPageSpread(gray, frame) != false
                ) {
                    // The book is lined up with the frame but the edges found belong to one page.
                    spread = frame; twoPages = true
                }
                if (twoPages == false && frame != null) {
                    // Book frame on screen: the user lined up an open book with it. When the outline
                    // fills the frame, or has the open book's shape (wider than tall along the
                    // frame, about two pages side by side), it IS the spread - split it, whatever
                    // the text-line test said (pictures, tables or short text can fool it).
                    val (sw0, sh0) = DocumentDetector.naiveSize(spread, photoW, photoH)
                    val frameTall = DocumentDetector.isTallSpread(frame, photoW, photoH)
                    val bookShaped = if (frameTall) sh0 > sw0 * 1.15 else sw0 > sh0 * 1.15
                    if (spread.area() >= frame.area() * 0.7f || bookShaped) twoPages = true
                }
                if (twoPages == false && frame == null && !imported && DocumentDetector.isTallSpread(spread, photoW, photoH)) {
                    // Book mode's guide is one line across the middle of the picture, which the
                    // user lines up with the spine. When that line runs through the middle part
                    // of the outline, the outline is the open book, whatever the text-line test
                    // said (pictures, tables or short text can fool it).
                    val top = (spread.tl.y + spread.tr.y) / 2
                    val bottom = (spread.br.y + spread.bl.y) / 2
                    if (bottom > top && (0.5f - top) / (bottom - top) in 0.35f..0.65f) twoPages = true
                }
                if (twoPages == false) {
                    // Only one page is in the picture: keep it whole instead of cutting it in half.
                    _messages.tryEmit(str(R.string.rs_scanner_book_single_page))
                    return listOf(
                        Page(file, insetCrop(quad, photoW, photoH, 170.0), mode.defaultFilter, mode.forcedAspect, frame = frame, fingerprint = fp)
                            .also {
                                it.signature = sig; it.uprightPending = true; it.snapPaper = mode.snapPaper; it.focalRatio = lens
                                it.cameraPhoto = !imported; it.phoneTurn = if (!imported && rotationSure) deviceRotation else null
                            }
                    )
                }
                // Whichever path found it, the spread's own outer edges are re-fit on the sharper
                // copy before the cut: splitSpread works purely from these four corners, so a
                // corner a few px off on the 1600 px search copy skewed the whole spine line.
                spread = DocumentDetector.refine(grayHi, spread, maxDim = REFINE_SIDE)
                // All four corners of the open book: one that wasn't found (a finger holding the
                // page, a curled corner) is drawn from the other three - the book is a rectangle.
                spread = DocumentDetector.completeMissingCorner(grayHi, spread)
                // Open book: two independent A4 pages, each with its own crop outline so they can be
                // cropped/edited separately. With the phone held across the book (spread taller than
                // wide in the photo) each half is turned upright using the phone's orientation.
                // Cut at the real spine (gutter shadow / blank band), not just the geometric middle.
                val spine = DocumentDetector.findSpine(grayHi, spread)
                val (a, b) = DocumentDetector.splitSpread(spread, photoW, photoH, spine)
                val (sw, sh) = DocumentDetector.naiveSize(spread, photoW, photoH)
                val acrossBook = sh > sw
                // How the phone was held decides both the turn that makes the pages upright and
                // which half is the book's left page (page 1):
                //  - sideways, top pointing left (270): top half = left page, turn 270;
                //  - sideways, top pointing right (90): top half = RIGHT page, turn 90;
                //  - upright (0): left half = left page, no turn;
                //  - upside down (180): left half = RIGHT page, turn 180.
                val turn: Int
                val reversed: Boolean
                val held: Boolean // the phone's position fits the spread's shape
                if (acrossBook) {
                    reversed = deviceRotation == 90
                    turn = if (deviceRotation == 90) 90 else 270
                    held = deviceRotation == 90 || deviceRotation == 270
                } else {
                    reversed = deviceRotation == 180
                    turn = if (deviceRotation == 180) 180 else 0
                    held = deviceRotation == 0 || deviceRotation == 180
                }
                // Page 1 = the book's left page, unless the user swapped the order.
                val firstIsA = reversed == swap
                val first = if (firstIsA) a else b
                val second = if (firstIsA) b else a
                // A reliable reading of the phone's position is trusted for the page orientation
                // (the text check is unreliable on handwriting); otherwise the text check decides.
                val trustTurn = rotationSure && held
                // Detach the pages: each gets its OWN upright image cut at the spine, so crop,
                // filters and eraser only ever see that one page. Book pages are always portrait.
                val photoRgb = Images.toRgbMat(photo)
                val pagesOut = try {
                    val parts = listOf(first, second).mapIndexed { i, q ->
                        // The page's own edges and spine are traced while it is flattened.
                        val spineAt = if (acrossBook) (if (q === a) 2 else 0) else (if (q === a) 1 else 3)
                        detachBookPage(photoRgb, grayHi, q, spineAt, turn, i)
                    }
                    // The book may lie either way round (top of the pages toward the phone's top or
                    // its bottom). When the text of BOTH pages reads upside down, the book was
                    // photographed top side down: both pages are turned and their order swapped, so
                    // page 1 is still the book's left page. One page alone never decides (a picture
                    // or a blank page can mislead the text check).
                    val flip = parts.all { it.vote == 180 }
                    (if (flip) parts.reversed() else parts).map { part ->
                        Page(
                            part.file, part.quad, mode.defaultFilter, null,
                            forcedOrientation = DocumentDetector.ORIENT_PORTRAIT, fingerprint = fp,
                        ).also {
                            it.signature = sig
                            it.snapPaper = mode.snapPaper
                            if (flip) it.rotation = 180
                            // Decided here already, or the phone's position is reliable: no second
                            // check. (A 0 reading can also mean "not sure", so it never skips it.)
                            it.uprightPending = !(flip || trustTurn)
                        }
                    }
                } finally {
                    photoRgb.release()
                }
                runCatching { saving.get() }
                file.delete() // the full spread photo is no longer needed
                return pagesOut
            }
            // Auto crop 1 mm inside the found edges (the edges themselves are found as before), so
            // no sliver of the surface around the page is left to crop away by hand.
            val cropQuad = if (sidesFound > 0 && quad != Quad.FULL) insetCrop(quad, photoW, photoH, mode.paperShortMm) else quad
            return listOf(
                Page(
                    file, cropQuad, mode.defaultFilter, aspect, forcedOrientation = pageOrientationFor(mode, aspect, frame, imported),
                    frame = frame, fingerprint = fp, idGroup = idGroup, idSide = idSide,
                ).also {
                    it.signature = sig; it.uprightPending = true
                    // A gallery picture kept whole keeps its own proportions exactly.
                    it.snapPaper = mode.snapPaper && !(imported && quad == Quad.FULL)
                    it.focalRatio = lens
                    it.cameraPhoto = !imported
                    it.phoneTurn = if (!imported && rotationSure) deviceRotation else null
                }
            )
        } catch (r: Rejected) {
            runCatching { saving.get() }
            file.delete()
            throw r
        } finally {
            // The photo must be fully written before it is recycled (and before the page renders).
            runCatching { saving.get() }
            gray.release()
            grayHi.release()
            photo.recycle()
        }
    }

    /** The auto crop [quad] moved 1 mm inside the paper's edges ([shortMm] = the paper's short side). */
    private fun insetCrop(quad: Quad, imgW: Int, imgH: Int, shortMm: Double): Quad =
        DocumentDetector.insetByMm(quad, imgW, imgH, mm = 1.0, shortSideMm = shortMm)

    /** [photo] as an RGB Mat with its longer side at most [side]. */
    private fun smallRgb(photo: Bitmap, side: Int): Mat {
        val f = minOf(1f, side.toFloat() / maxOf(photo.width, photo.height))
        val small = if (f < 1f) Bitmap.createScaledBitmap(photo, maxOf(1, (photo.width * f).toInt()), maxOf(1, (photo.height * f).toInt()), true) else photo
        val m = Images.toRgbMat(small)
        if (small !== photo) small.recycle()
        return m
    }

    /** [full] resized so its longer side is at most [side] (a clone, never the same Mat as [full]). */
    private fun shrinkTo(full: Mat, side: Int): Mat {
        val f = side.toDouble() / maxOf(full.cols(), full.rows())
        return if (f >= 1.0) full.clone() else Mat().also { small ->
            Imgproc.resize(full, small, org.opencv.core.Size(full.cols() * f, full.rows() * f), 0.0, 0.0, Imgproc.INTER_AREA)
        }
    }

    /**
     * Page shape for a new page. With the guide frame on screen the user has framed the page
     * upright or across, so the frame decides (an upright frame never gives a sideways page, and
     * the text check may then only fix upside down). Free mode and gallery pictures keep the
     * automatic choice, including quarter turns.
     */
    private fun pageOrientationFor(mode: ScanMode, aspect: Double?, frame: Quad?, imported: Boolean): Int = when {
        aspect == null && !mode.snapPaper -> DocumentDetector.ORIENT_AUTO
        mode.pageOrientation != DocumentDetector.ORIENT_AUTO -> mode.pageOrientation
        frame != null && !imported -> {
            val w = (frame.tr.x - frame.tl.x) * 3f // guide frames live in a 3:4 portrait preview
            val h = (frame.bl.y - frame.tl.y) * 4f
            if (h >= w) DocumentDetector.ORIENT_PORTRAIT else DocumentDetector.ORIENT_LANDSCAPE
        }
        else -> mode.pageOrientation
    }

    /** Small flattened preview (~300 px) of [photo] cut out with [quad] (the whole photo when null). */
    private fun previewOf(photo: Bitmap, quad: Quad?): ImageBitmap {
        val f = minOf(1f, 600f / maxOf(photo.width, photo.height))
        val small = Bitmap.createScaledBitmap(photo, maxOf(1, (photo.width * f).toInt()), maxOf(1, (photo.height * f).toInt()), true)
        if (quad == null) return Images.thumbnail(if (small === photo) small.copy(Bitmap.Config.ARGB_8888, false) else small).asImageBitmap()
        val rgb = Images.toRgbMat(small)
        if (small !== photo) small.recycle()
        val flat = DocumentDetector.warp(rgb, quad, null, maxSide = 300)
        rgb.release()
        val out = Images.toBitmap(flat)
        flat.release()
        return Images.thumbnail(out).asImageBitmap()
    }

    /** Page-edge probability map of the learned edge model (null when the model is unavailable). */
    /** Learned page corners on a small copy of [photo] (null when the model is unavailable). */
    private fun cornerCorners(photo: Bitmap): com.rskusum.scanner.vision.CornerModel.Result? =
        com.rskusum.scanner.vision.CornerModel.get(getApplication())?.let { model ->
            val rgb = smallRgb(photo, 512)
            try { model.run(rgb) } finally { rgb.release() }
        }

    private fun edgeProbability(photo: Bitmap): Mat? =
        com.rskusum.scanner.vision.EdgeModel.get(getApplication())?.let { model ->
            // The model sees 256x256: convert a small copy, not the full photo.
            val f = minOf(1f, 768f / maxOf(photo.width, photo.height))
            val small = Bitmap.createScaledBitmap(photo, maxOf(1, (photo.width * f).toInt()), maxOf(1, (photo.height * f).toInt()), true)
            val rgb = Images.toRgbMat(small)
            if (small !== photo) small.recycle()
            model.run(rgb).also { rgb.release() }
        }

    /**
     * Reads the text direction of the flattened page (text lines for any script, headlines, the
     * on-device orientation model) and returns the rotation that turns it upright, or null to
     * keep it. Modes with a fixed page orientation (ID card, whiteboard, book pages) only get the
     * 180 degree fix. Runs inside the first render, on the page that is flattened anyway.
     */
    private fun uprightTurn(page: Page, flat: Mat): Int? {
        return try {
            val model = com.rskusum.scanner.vision.OrientationModel.get(getApplication())
            val s = minOf(1.0, 1600.0 / maxOf(flat.cols(), flat.rows()))
            val small = Mat()
            Imgproc.resize(flat, small, org.opencv.core.Size(flat.cols() * s, flat.rows() * s), 0.0, 0.0, Imgproc.INTER_AREA)
            val fixedOrientation = page.forcedOrientation != DocumentDetector.ORIENT_AUTO
            // Camera photo: the phone's position decides quarter turns (held in portrait = no
            // quarter turn); the text then only fixes upside down, or a quarter turn when its lines
            // clearly run sideways in the picture.
            val base = if (page.cameraPhoto) (page.phoneTurn ?: 0) else 0
            val look = if (base == 0) small else Mat().also { r ->
                Core.rotate(small, r, when (base) { 90 -> Core.ROTATE_90_CLOCKWISE; 180 -> Core.ROTATE_180; else -> Core.ROTATE_90_COUNTERCLOCKWISE })
            }
            val turn = com.rskusum.scanner.vision.TextOrientation.uprightRotation(
                look, model, allowQuarter = !fixedOrientation, strictQuarter = page.cameraPhoto,
            )
            if (look !== small) look.release()
            small.release()
            val extra = if (turn == 180 || (!fixedOrientation && turn != 0)) turn else 0
            val total = (base + extra) % 360
            if (total != 0) total else null
        } catch (t: Throwable) {
            Log.e(TAG, "auto orientation failed", t)
            null
        }
    }

    /**
     * Cuts one page of an open book out of the spread photo and flattens it (see
     * [DocumentDetector.flattenBookPage]: the page's curved edges are followed, so no background
     * is left beside a page that doesn't lie flat and its lines come out straight), then turns
     * it upright by [turn] degrees (clockwise). Returns the new image file and the page outline
     * in its coordinates.
     */
    private class BookPart(val file: File, val quad: Quad, val vote: Int?)

    private fun detachBookPage(photoRgb: Mat, gray: Mat, q: Quad, spine: Int, turn: Int, index: Int): BookPart {
        val flat = DocumentDetector.flattenBookPage(photoRgb, gray, q, spine)
        var crop = Images.toBitmap(flat.image)
        flat.image.release()
        var pts = flat.quad.points
        if (turn % 360 != 0) {
            crop = Images.rotate(crop, turn)
            pts = pts.map { p ->
                when (turn) {
                    90 -> com.rskusum.scanner.vision.NPoint(1f - p.y, p.x)        // clockwise
                    180 -> com.rskusum.scanner.vision.NPoint(1f - p.x, 1f - p.y)  // upside down
                    else -> com.rskusum.scanner.vision.NPoint(p.y, 1f - p.x)      // 270 = counter-clockwise
                }
            }
        }
        val small = smallRgb(crop, 900)
        // Text direction of this page as it now stands (0 upright, 180 upside down), read on the
        // small copy - a few tens of ms. Null when it can't be read.
        val vote = runCatching {
            com.rskusum.scanner.vision.TextOrientation.uprightRotation(
                small, com.rskusum.scanner.vision.OrientationModel.get(getApplication()), allowQuarter = false,
            )
        }.getOrNull()
        // The page's own paper edges (cloth, table or cover beside it cut away, a slightly turned
        // page made straight) - the spine side is kept - then the crop sits 1 mm inside them, so no
        // sliver of the surface or the neighbouring page shows along any side.
        val spineNow = (spine + turn / 90) and 3 // the image was turned clockwise by [turn]
        val trimmed = runCatching { DocumentDetector.trimToPaper(small, orderQuad(pts), spineNow) }.getOrDefault(orderQuad(pts))
        small.release()
        val quad = DocumentDetector.insetByMm(trimmed, crop.width, crop.height, mm = 1.0)
        val file = File(sessionDir, "book_${System.currentTimeMillis()}_$index.jpg")
        Images.saveJpeg(crop, file, 95)
        crop.recycle()
        return BookPart(file, quad, vote)
    }

    private fun orderQuad(p: List<com.rskusum.scanner.vision.NPoint>): Quad {
        val cx = p.map { it.x }.average(); val cy = p.map { it.y }.average()
        val sorted = p.sortedBy { kotlin.math.atan2(it.y - cy, it.x - cx) }
        val start = sorted.indices.minBy { sorted[it].x + sorted[it].y }
        val o = List(4) { sorted[(start + it) % 4] }
        return Quad(o[0], o[1], o[2], o[3])
    }

    /**
     * PDF page for an ID card: the edited (rendered) front and back placed on one A4 page at
     * 300 dpi, front above back, each 10% larger than the real 85.6 x 54 mm card.
     */
    private fun composeIdPage(sides: List<Page>, keepOrder: Boolean = false): File? {
        val a4w = 2480; val a4h = 3508
        val cardW = (1011 * 1.1).toInt(); val cardH = (638 * 1.1).toInt()
        val gap = 260
        val canvas = Mat(a4h, a4w, org.opencv.core.CvType.CV_8UC3, org.opencv.core.Scalar(255.0, 255.0, 255.0))
        var top = (a4h - (cardH * 2 + gap)) / 3 // a little above centre, like a photocopy
        var placed = 0
        for (page in if (keepOrder) sides else sides.sortedBy { it.idSide }) {
            val f = page.processedFile ?: continue
            val bmp = Images.decodeFile(f, MAX_PHOTO_SIDE) ?: continue
            var card = Images.toRgbMat(bmp)
            bmp.recycle()
            if (card.rows() > card.cols()) { val r = Mat(); Core.rotate(card, r, Core.ROTATE_90_COUNTERCLOCKWISE); card.release(); card = r }
            val sized = Mat()
            Imgproc.resize(card, sized, org.opencv.core.Size(cardW.toDouble(), cardH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            card.release()
            sized.copyTo(canvas.submat(Rect((a4w - cardW) / 2, top, cardW, cardH)))
            sized.release()
            top += cardH + gap
            placed++
        }
        if (placed == 0) { canvas.release(); return null }
        val file = File(renderDir, "idpage_${System.nanoTime()}.jpg")
        val out = Images.toBitmap(canvas)
        canvas.release()
        Images.saveJpeg(out, file, 95)
        out.recycle()
        return file
    }

    /** Page images for the PDF, in order; ID card sides are merged onto one page. */
    /** PDF pages in order: (rendered file, HD). ID card sides are combined on one page. */
    private fun pdfPageFiles(): List<Pair<File, Boolean>> {
        val out = ArrayList<Pair<File, Boolean>>()
        val doneGroups = HashSet<String>()
        // A card with only one side, followed by another lone side: front and back of the same
        // card (from older sessions), so they share one page too.
        val lone = pages.filter { p -> p.idGroup != null && pages.count { it.idGroup == p.idGroup } == 1 }
        val partner = HashMap<Page, Page>()
        lone.chunked(2).filter { it.size == 2 }.forEach { (a, b) -> partner[a] = b; partner[b] = a }
        for (p in pages) {
            val g = p.idGroup
            if (g == null) { p.processedFile?.let { out += it to p.hd }; continue }
            if (!doneGroups.add(g)) continue
            val mate = partner[p]
            if (mate != null) {
                mate.idGroup?.let { doneGroups += it }
                composeIdPage(listOf(p, mate), keepOrder = true)?.let { out += it to false }
            } else {
                composeIdPage(pages.filter { it.idGroup == g })?.let { out += it to false }
            }
        }
        return out
    }

    /**
     * Prepares a page in two steps so it appears fast:
     *  1. a screen-size render (~1600 px, a fraction of the work): the page shows in the editor
     *     and the thumbnail within moments, the filter / Smart pick and upright turn are decided;
     *  2. the full-resolution render for the PDF, in the background.
     * A newer render of the same page (filter changed, crop edited...) makes older ones stop.
     */
    private fun launchRender(page: Page, pickSmartFilter: Boolean = false, startedAt: Long = SystemClock.elapsedRealtime()) {
        page.rendering = true
        val gen = ++page.renderGen
        viewModelScope.launch {
            try {
                // No preliminary thumbnail: the page's thumbnail stays null (shown as "still
                // processing") until this step below actually finishes, so a thumbnail never looks
                // ready before it is - the same moment the editor itself stops waiting.
                // Step 1: screen-size page (also turns it upright and picks the Smart filter).
                val quick = withContext(Dispatchers.Default) {
                    renderGate.withPermit { if (gen == page.renderGen) render(page, pickSmartFilter, QUICK_RENDER_SIDE) else null }
                }
                if (gen != page.renderGen) { quick?.file?.delete(); return@launch }
                if (quick != null) {
                    applyRender(page, quick, pickSmartFilter)
                    page.refining = true // shown and editable now; full resolution follows
                    // This is the moment the user's tap on the thumbnail stops waiting (the editor
                    // has an image and a file to save): the real end-to-end number to chase.
                    if (gen == page.renderGen) lastReadyMs = SystemClock.elapsedRealtime() - startedAt
                }
                // Step 2: full resolution for the PDF (same filter, now decided).
                val full = withContext(Dispatchers.Default) {
                    fullRenderGate.withPermit { if (gen == page.renderGen) render(page, false) else null }
                }
                if (gen != page.renderGen) { full?.file?.delete(); return@launch }
                if (full != null) applyRender(page, full, announce = false)
            } catch (t: Throwable) {
                Log.e(TAG, "render failed", t)
            } finally {
                if (gen == page.renderGen) { page.rendering = false; page.refining = false }
            }
        }
    }

    /** A finished render: page file, strip thumbnail, filter used, and (screen-size step) the editor image. */
    private class RenderResult(val file: File, val thumb: ImageBitmap, val pick: com.rskusum.scanner.vision.SmartPick, val display: ImageBitmap?)

    /** Pages whose editor image is held in memory, oldest first (see [keepDisplay]). */
    private val displayed = ArrayDeque<Page>()

    /**
     * Keeps [image] ready for the editor, so tapping the thumbnail shows the finished page at
     * once - no decoding, no placeholder. Only the most recent pages are kept in memory (each is
     * a few MB); older ones are read from their file when they are viewed.
     */
    private fun keepDisplay(page: Page, image: ImageBitmap) {
        displayed.removeAll { it !in pages } // pages deleted or saved meanwhile
        page.display = image
        displayed.remove(page)
        displayed.addLast(page)
        while (displayed.size > DISPLAY_CACHE) displayed.removeFirst().display = null
    }

    private fun applyRender(page: Page, result: RenderResult, announce: Boolean) {
        val file = result.file
        val thumb = result.thumb
        val pick = result.pick
        result.display?.let { keepDisplay(page, it) }
        page.processedFile?.takeIf { it != file }?.delete()
        page.filter = pick.filter
        page.removeShadow = pick.removeShadow
        if (announce) {
            page.smartLabel = pick.label(getApplication())
            _messages.tryEmit(str(R.string.rs_scanner_smart_message, page.smartLabel!!))
        }
        page.processedFile = file
        page.thumbnail = thumb
        page.version++
    }

    /** Warps + enhances the original. Returns (file, thumbnail, filter + shadow setting used). */
    /** @param maxSide null = full print resolution; otherwise a smaller, much faster render. */
    private fun render(page: Page, pickSmartFilter: Boolean, maxSide: Int? = null): RenderResult? {
        val decodeSide = if (maxSide != null) (maxSide * 5 / 4) else if (page.hd) HD_PHOTO_SIDE else MAX_PHOTO_SIDE
        val bmp = Images.decodeFile(page.originalFile, decodeSide) ?: return null
        val rgb = Images.toRgbMat(bmp)
        bmp.recycle()
        val outSide = maxSide ?: if (page.hd) HD_RENDER_MAX_SIDE else RENDER_MAX_SIDE
        var flat = DocumentDetector.warp(rgb, page.quad, page.forcedAspect, maxSide = outSide, forcedOrientation = page.forcedOrientation, snapPaper = page.snapPaper, focalRatio = page.focalRatio)
        rgb.release()
        if (page.uprightPending) {
            page.uprightPending = false
            uprightTurn(page, flat)?.let { page.rotation = it }
        }
        if (page.bookHalf >= 0) {
            val half = flat.cols() / 2
            val roi = if (page.bookHalf == 0) Rect(0, 0, half, flat.rows()) else Rect(half, 0, flat.cols() - half, flat.rows())
            val sub = Mat(flat, roi).clone()
            flat.release()
            flat = sub
        }
        rotate(flat, page.rotation)?.let { flat.release(); flat = it }
        val pick = if (pickSmartFilter) SmartFilter.pick(flat) else com.rskusum.scanner.vision.SmartPick(page.filter, page.removeShadow)
        val enhanced = ImageEnhancer.apply(flat, pick.filter, pick.removeShadow)
        flat.release()
        com.rskusum.scanner.vision.Eraser.apply(enhanced, page.erasures.toList())
        val out = Images.toBitmap(enhanced)
        enhanced.release()
        val file = File(renderDir, "${page.id}_${System.nanoTime()}.jpg")
        Images.saveJpeg(out, file, if (maxSide != null) 90 else 95)
        // Screen-size step: keep the page itself ready for the editor (RGB_565 = half the memory).
        val display = if (maxSide != null) out.copy(Bitmap.Config.RGB_565, false)?.asImageBitmap() else null
        val thumb = Images.thumbnail(out).asImageBitmap() // recycles out

        return RenderResult(file, thumb, pick, display)
    }

    /** Small previews of every filter for the filter strip. */
    suspend fun filterPreviews(page: Page): Map<ScanFilter, ImageBitmap> = withContext(Dispatchers.Default) {
        val bmp = Images.decodeFile(page.originalFile, 900) ?: return@withContext emptyMap()
        val rgb = Images.toRgbMat(bmp)
        bmp.recycle()
        var flat = DocumentDetector.warp(rgb, page.quad, page.forcedAspect, maxSide = 320, forcedOrientation = page.forcedOrientation, snapPaper = page.snapPaper, focalRatio = page.focalRatio)
        rgb.release()
        if (page.bookHalf >= 0) {
            val half = flat.cols() / 2
            val roi = if (page.bookHalf == 0) Rect(0, 0, half, flat.rows()) else Rect(half, 0, flat.cols() - half, flat.rows())
            val sub = Mat(flat, roi).clone(); flat.release(); flat = sub
        }
        rotate(flat, page.rotation)?.let { flat.release(); flat = it }
        val map = ScanFilter.choices.associateWith { f ->
            val m = ImageEnhancer.apply(flat, f, page.removeShadow)
            val b = Images.toBitmap(m).asImageBitmap()
            m.release()
            b
        }
        flat.release()
        map
    }

    private fun rotate(m: Mat, degrees: Int): Mat? {
        val code = when (((degrees % 360) + 360) % 360) {
            90 -> Core.ROTATE_90_CLOCKWISE
            180 -> Core.ROTATE_180
            270 -> Core.ROTATE_90_COUNTERCLOCKWISE
            else -> return null
        }
        return Mat().also { Core.rotate(m, it, code) }
    }

    // --- AI Text (on-device OCR) --------------------------------------------------------------

    /** AI Text captures of this session: only their text (the photos are never kept). */
    val textCaptures = androidx.compose.runtime.mutableStateListOf<com.rskusum.scanner.data.TextCapture>()

    /** Show the AI Text screen (the flow navigates when a request arrives). */
    private val _aiRequests = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 4)
    val aiRequests: kotlinx.coroutines.flow.SharedFlow<String> = _aiRequests

    /** Opens the AI Text screen on the latest capture (camera thumbnail in AI Text mode). */
    fun showAiText() {
        textCaptures.lastOrNull()?.let { _aiRequests.tryEmit(it.id) }
    }

    /**
     * AI Text capture: reads [photo] with the on-device text engine (ML Kit + Tesseract, see
     * [com.rskusum.scanner.ocr.TextEngine]) and opens the AI Text screen right away, which shows
     * the reading progress and then the text. The photo is released as soon as it has been read.
     */
    private fun readText(photo: Bitmap, rotation: Int): kotlinx.coroutines.Job {
        processingCaptures++
        val capture = com.rskusum.scanner.data.TextCapture()
        textCaptures.add(capture)
        _aiRequests.tryEmit(capture.id)
        return viewModelScope.launch {
            try {
                runEngine(capture, photo, rotation)
            } finally {
                photo.recycle()
                processingCaptures--
            }
        }
    }

    private suspend fun runEngine(capture: com.rskusum.scanner.data.TextCapture, photo: Bitmap, rotation: Int) {
        capture.busy = true
        capture.error = null
        try {
            val result = com.rskusum.scanner.ocr.TextEngine.read(getApplication(), photo, rotation, options.ocrLanguages) { st ->
                viewModelScope.launch(Dispatchers.Main) { capture.stage = st }
            }
            capture.text = result.text
            capture.lines = result.lines
            capture.confidence = result.confidence
            capture.engine = result.engine
            capture.insights = withContext(Dispatchers.Default) { com.rskusum.scanner.ocr.TextInsights.analyze(result.text) }
        } catch (t: Throwable) {
            Log.e(TAG, "text extraction failed", t)
            capture.error = t.message ?: str(R.string.rs_scanner_ocr_failed)
        } finally {
            capture.stage = com.rskusum.scanner.ocr.TextStage.DONE
            capture.busy = false
        }
    }

    /** The user edited a capture's text. */
    fun setCaptureText(capture: com.rskusum.scanner.data.TextCapture, text: String) {
        capture.text = text
        capture.insights = com.rskusum.scanner.ocr.TextInsights.analyze(text)
    }

    fun removeTextCapture(capture: com.rskusum.scanner.data.TextCapture) {
        textCaptures.remove(capture)
    }

    /** All text of this session, in order (what Copy all / Share / Done give). */
    val allText: String
        get() {
            val captured = textCaptures.map { it.text }
            return (captured + pages.mapNotNull { it.ocrText }.filter { it !in captured })
                .filter { it.isNotBlank() }.joinToString("\n\n")
        }

    init {
        // AI Text: have Google Play services fetch the text models before the first capture.
        viewModelScope.launch {
            androidx.compose.runtime.snapshotFlow { options.modes.any { it.extractText } }.first { it }
            com.rskusum.scanner.ocr.TextEngine.prepare(getApplication())
        }
    }

    /** True while the OCR language model is being downloaded (first use only). */
    var ocrDownloading by mutableStateOf(false)
        private set

    /**
     * Text of a scanned page (Review screen › Text): read with the same engine from the finished
     * page and shown in the AI Text screen; the page itself stays in the scan.
     */
    fun openAiText(page: Page) {
        processingCaptures++
        val capture = com.rskusum.scanner.data.TextCapture()
        textCaptures.add(capture)
        _aiRequests.tryEmit(capture.id)
        viewModelScope.launch {
            try {
                androidx.compose.runtime.snapshotFlow { page.rendering }.first { !it }
                val file = page.processedFile
                val bmp = file?.let { withContext(Dispatchers.IO) { Images.decodeFile(it, 3000) } }
                if (bmp == null) {
                    capture.error = str(R.string.rs_scanner_page_not_ready)
                    capture.busy = false
                } else {
                    try { runEngine(capture, bmp, 0) } finally { bmp.recycle() }
                    page.ocrText = capture.text
                    page.ocrConfidence = capture.confidence
                    page.insights = capture.insights
                }
            } finally {
                processingCaptures--
            }
        }
    }

    /**
     * Runs OCR on the finished page (waits for its render), then works out the document type and
     * key details. Results land in [Page.ocrText] / [Page.insights].
     */
    fun extractText(page: Page, force: Boolean = false) {
        if (page.ocrBusy || (!force && page.ocrText != null)) return
        page.ocrBusy = true
        page.ocrError = null
        viewModelScope.launch {
            try {
                // Wait for the flattened, cleaned page.
                androidx.compose.runtime.snapshotFlow { page.rendering }.first { !it }
                val file = page.processedFile ?: error(str(R.string.rs_scanner_page_not_ready))
                val langs = options.ocrLanguages
                if (!com.rskusum.scanner.ocr.RsOcr.isReady(getApplication(), langs)) {
                    ocrDownloading = true
                    com.rskusum.scanner.ocr.RsOcr.prepare(getApplication(), langs)
                    ocrDownloading = false
                }
                val result = com.rskusum.scanner.ocr.RsOcr.recognize(getApplication(), Uri.fromFile(file), langs)
                page.ocrText = result.text
                page.ocrConfidence = result.confidence
                page.ocrLines = result.lines
                page.insights = withContext(Dispatchers.Default) { com.rskusum.scanner.ocr.TextInsights.analyze(result.text) }
            } catch (t: Throwable) {
                Log.e(TAG, "OCR failed", t)
                page.ocrError = if (ocrDownloading) {
                    str(R.string.rs_scanner_model_download_failed)
                } else {
                    t.message ?: str(R.string.rs_scanner_ocr_failed)
                }
            } finally {
                ocrDownloading = false
                page.ocrBusy = false
            }
        }
    }

    /** The user edited the recognised text. */
    fun setOcrText(page: Page, text: String) {
        page.ocrText = text
        page.insights = com.rskusum.scanner.ocr.TextInsights.analyze(text)
    }

    // --- Page editing ----------------------------------------------------------------------

    @Suppress("DEPRECATION")
    fun setFilter(page: Page, filter: ScanFilter) {
        // The old "No shadow" filter = Auto colour with shadow removal switched on.
        if (filter == ScanFilter.NO_SHADOW) {
            setFilter(page, ScanFilter.AUTO); setRemoveShadow(page, true); return
        }
        if (page.filter == filter) return
        page.filter = filter
        page.smartLabel = null
        launchRender(page)
    }

    /** Shadow removal on/off for [page]; kept together with whatever filter is selected. */
    fun setRemoveShadow(page: Page, on: Boolean) {
        if (page.removeShadow == on) return
        page.removeShadow = on
        page.smartLabel = null
        launchRender(page)
    }

    /** Same filter (and shadow-removal setting) on every page of the scan. */
    fun applyFilterToAll(filter: ScanFilter, removeShadow: Boolean? = null) {
        pages.forEach { p ->
            val changed = p.filter != filter || (removeShadow != null && p.removeShadow != removeShadow)
            p.filter = filter
            if (removeShadow != null) p.removeShadow = removeShadow
            if (changed) { p.smartLabel = null; launchRender(p) }
        }
    }

    fun rotate(page: Page) {
        page.rotation = (page.rotation + 90) % 360
        // Eraser strokes live on the finished page: turn them with it.
        val turned = page.erasures.map { it.rotatedCw() }
        page.erasures.clear(); page.erasures.addAll(turned)
        launchRender(page)
    }

    fun setQuad(page: Page, quad: Quad) {
        if (quad != page.quad) page.erasures.clear() // strokes no longer line up with a new crop
        page.quad = quad
        launchRender(page)
    }

    /**
     * Eraser screen base image: the finished page (crop, rotation, filter) at preview size,
     * WITHOUT any eraser strokes, so every stroke can be re-applied live on top of it.
     */
    suspend fun eraserBase(page: Page, maxSide: Int = 1600): Bitmap? = withContext(Dispatchers.Default) {
        val bmp = Images.decodeFile(page.originalFile, maxSide * 2) ?: return@withContext null
        val rgb = Images.toRgbMat(bmp)
        bmp.recycle()
        var flat = DocumentDetector.warp(rgb, page.quad, page.forcedAspect, maxSide = maxSide, forcedOrientation = page.forcedOrientation, snapPaper = page.snapPaper, focalRatio = page.focalRatio)
        rgb.release()
        rotate(flat, page.rotation)?.let { flat.release(); flat = it }
        val enhanced = ImageEnhancer.apply(flat, page.filter, page.removeShadow)
        flat.release()
        Images.toBitmap(enhanced).also { enhanced.release() }
    }

    /** Live eraser preview: [strokes] applied to a copy of [base] (same algorithm as the final render). */
    suspend fun eraserPreview(base: Bitmap, strokes: List<com.rskusum.scanner.vision.EraseStroke>): Bitmap =
        withContext(Dispatchers.Default) {
            val rgb = Images.toRgbMat(base)
            com.rskusum.scanner.vision.Eraser.apply(rgb, strokes)
            Images.toBitmap(rgb).also { rgb.release() }
        }

    /** Eraser screen "Done": store the strokes and re-render the page. */
    fun setErasures(page: Page, strokes: List<com.rskusum.scanner.vision.EraseStroke>) {
        page.erasures.clear()
        page.erasures.addAll(strokes)
        launchRender(page)
    }

    /**
     * Crop screen "Auto detect": multi-candidate search on the original photo. Priors are the
     * user's current outline, the guide frame used at capture and the stored crop; plus the
     * learned edge model and classic detector. Best candidate by edge evidence wins.
     */
    suspend fun autoDetect(page: Page, current: Quad?): Quad? = withContext(Dispatchers.Default) {
        val bmp = Images.decodeFile(page.originalFile, 2000) ?: return@withContext null
        val bw = bmp.width; val bh = bmp.height
        val gray = Images.toGrayMat(bmp)
        val edgeMap = com.rskusum.scanner.vision.EdgeModel.get(getApplication())?.let { model ->
            val rgb = Images.toRgbMat(bmp)
            model.run(rgb).also { rgb.release() }
        }
        // Book pages keep the edge search (each half is a page of a spread, not a whole sheet).
        val corners = if (page.bookHalf >= 0) null else com.rskusum.scanner.vision.CornerModel.get(getApplication())?.let { model ->
            val rgb = Images.toRgbMat(bmp)
            try { model.run(rgb) } finally { rgb.release() }
        }
        bmp.recycle()
        try {
            val priors = listOfNotNull(current, page.frame, page.quad).distinct()
            // 1 mm inside the found edges, like the capture's auto crop (cards: their real 54-55 mm).
            val shortMm = if (page.forcedAspect != null && page.forcedAspect in 1.5..1.62) 54.0 else 210.0
            // Never a smaller box inside the page's crop (a framed picture or table on the page).
            val edge = DocumentDetector.autoDetect(gray, edgeMap, priors)?.let { e ->
                val q = page.quad
                if (q != null && DocumentDetector.shrinksInside(e, q, 1.25f)) DocumentDetector.refine(gray, q) else e
            }
            val found = if (corners == null) edge else DocumentDetector.chooseOutline(gray, edge, corners)?.let {
                if (it === edge) it else DocumentDetector.refine(gray, it)
            }
            found?.let { insetCrop(it, bw, bh, shortMm) }
        } finally {
            gray.release()
            edgeMap?.release()
        }
    }

    fun deletePage(page: Page) {
        if (page.idGroup != null && page.idGroup == idGroup && page in pages) {
            // That side of the card can be scanned again.
            idSides -= page.idSide
            updateIdStep()
        }
        displayed.remove(page); page.display = null
        pages.remove(page)
        page.processedFile?.delete()
        if (pages.none { it.originalFile == page.originalFile }) page.originalFile.delete()
    }

    fun movePage(from: Int, to: Int) {
        if (from !in pages.indices || to !in pages.indices) return
        pages.add(to, pages.removeAt(from))
    }

    fun discardSession() {
        textCaptures.clear()
        pages.toList().forEach { deletePage(it) }
        sessionDir.listFiles()?.forEach { it.delete() }
        renderDir.listFiles()?.forEach { it.delete() }
        sessionStore.clear()
        documentName = defaultName()
        tracker.reset()
        resetIdCard()
    }

    val isRendering: Boolean get() = processingCaptures > 0 || importing || pages.any { it.rendering }

    // --- Saving ----------------------------------------------------------------------------

    /** Saves the session as a PDF in the library and in Downloads. Returns a user message. */
    var pdfQuality by mutableStateOf(com.rskusum.scanner.data.PdfQuality.BALANCED)

    suspend fun savePdf(): Result<String> = withContext(Dispatchers.IO) {
        if (!options.standalone) return@withContext finishForCaller()
        runCatching {
            val files = pdfPageFiles()
            require(files.isNotEmpty()) { str(R.string.rs_scanner_nothing_to_save) }
            val pdf = store.savePdf(documentName, files, pdfQuality)
            val where = store.exportToDownloads(pdf)
            withContext(Dispatchers.Main) {
                discardSession()
                refreshDocuments()
            }
            str(R.string.rs_scanner_saved_to, where)
        }
    }

    /**
     * Embedded mode: writes the PDF and/or page JPEGs into `files/rsscanner/<scan>/` and hands a
     * [ScanResult] to the calling app through [results].
     */
    private suspend fun finishForCaller(): Result<String> = runCatching {
        if (pages.isEmpty() && textCaptures.isNotEmpty()) {
            // AI Text: only the text goes back (no photos were kept).
            val result = ScanResult(documentName, null, emptyList(), textCaptures.size, allText.ifEmpty { null })
            withContext(Dispatchers.Main) {
                discardSession()
                _results.tryEmit(result)
            }
            return@runCatching str(R.string.rs_scanner_done)
        }
        val pageFiles = pages.mapNotNull { it.processedFile }
        require(pageFiles.isNotEmpty()) { str(R.string.rs_scanner_nothing_to_save) }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outDir = File(getApplication<Application>().filesDir, "rsscanner/scan_$stamp").apply { mkdirs() }
        val pdfUri = if (options.returnPdf) {
            store.uriFor(store.savePdf(documentName, pdfPageFiles(), pdfQuality, into = outDir))
        } else {
            null
        }
        val jpegUris = if (options.returnJpegs) {
            pageFiles.mapIndexed { i, f ->
                val target = File(outDir, "page_${i + 1}.jpg")
                f.copyTo(target, overwrite = true)
                store.uriFor(target)
            }
        } else {
            emptyList()
        }
        val text = allText.ifEmpty { null }
        val result = ScanResult(documentName, pdfUri, jpegUris, pageFiles.size, text)
        withContext(Dispatchers.Main) {
            discardSession()
            _results.tryEmit(result)
        }
        str(R.string.rs_scanner_done)
    }

    suspend fun saveJpegs(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val files = pages.mapNotNull { it.processedFile }
            require(files.isNotEmpty()) { str(R.string.rs_scanner_nothing_to_save) }
            getApplication<Application>().resources.getQuantityString(R.plurals.rs_scanner_saved_images, files.size, files.size, store.exportJpegs(documentName, files))
        }
    }

    fun sessionShareIntent() = store.shareIntent(pages.mapNotNull { it.processedFile }, "image/jpeg")

    fun refreshDocuments() {
        viewModelScope.launch { documents = withContext(Dispatchers.IO) { store.list() } }
    }

    fun deleteDocument(doc: SavedDocument) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.delete(doc) }
            refreshDocuments()
        }
    }

    fun renameDocument(doc: SavedDocument, name: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.rename(doc, name) }
            refreshDocuments()
        }
    }

    private fun str(@androidx.annotation.StringRes id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)

    private fun defaultName() = str(R.string.rs_scanner_default_name) + " " + SimpleDateFormat("dd MMM yyyy HH.mm", Locale.getDefault()).format(Date())

    companion object {
        const val TAG = "ScannerVM"
        const val MAX_PHOTO_SIDE = 4000
        /** Longest side of the gray copy used to find the page in a photo. */
        private const val DETECT_SIDE = 1600
        /** Longest side of the sharper gray copy used only for the final corner refine() passes. */
        private const val REFINE_SIDE = 3000
        /** Edge score the live outline needs on the photo to be used without the full search. */
        private const val FAST_PATH_SCORE = 0.8
        /** HD: photos up to 6000 px (a 108 MB bitmap at most, never the full 50-200 MP). */
        const val HD_PHOTO_SIDE = 6000
        private const val HD_RENDER_MAX_SIDE = 5000
        /** HD pages per scan. */
        const val HD_LIMIT = 5
        /** Rendered page size: the largest PDF quality (HIGH) uses 3300 px, the viewer 3000 px. */
        private const val RENDER_MAX_SIDE = 3300
        /** First, screen-size render of a new or edited page (see launchRender). */
        private const val QUICK_RENDER_SIDE = 1600
        /** Pages whose editor image stays in memory (~7 MB each). */
        private const val DISPLAY_CACHE = 6
        /** Fingerprint correlation above which a capture counts as the same page (tested: same >= 0.976, different <= 0.75). */
        const val DUPLICATE_SIMILARITY = 0.88
    }
}
