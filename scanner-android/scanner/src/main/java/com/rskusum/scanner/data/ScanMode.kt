package com.rskusum.scanner.data

import com.rskusum.scanner.vision.DocumentDetector
import com.rskusum.scanner.vision.ScanFilter

private val A4 = Math.sqrt(2.0) // 297 / 210

enum class ScanMode(
    @androidx.annotation.StringRes val labelRes: Int,
    val defaultFilter: ScanFilter,
    /** Output page ratio (long side / short side) to enforce, or null to measure it from the photo. */
    val forcedAspect: Double? = null,
    /** Orientation of the output page ([DocumentDetector.ORIENT_AUTO] = as photographed). */
    val pageOrientation: Int = DocumentDetector.ORIENT_AUTO,
    /** Split the flattened open book into two pages. */
    val splitBook: Boolean = false,
    /** Long side / short side of the on-screen guide frame. */
    val frameRatio: Double = A4,
    /** Orientation the guide frame starts in for this mode (Free detection unless the mode needs a frame). */
    val defaultOrientation: FrameOrientation = FrameOrientation.FREE,
    /** AI Text: text areas are highlighted live and every capture is read with OCR. */
    val extractText: Boolean = false,
    /**
     * The page keeps its real, measured proportions, snapped to a standard paper size (A4/A5,
     * Letter, Legal) only when it is within a few percent of one - never stretched into A4.
     */
    val snapPaper: Boolean = false,
    /** Short side of the paper in mm, to turn the auto crop's 1 mm inset into pixels. */
    val paperShortMm: Double = 210.0,
) {
    /** Whiteboards come out as A4 landscape pages. */
    WHITEBOARD(
        com.rskusum.scanner.R.string.rs_scanner_mode_whiteboard, ScanFilter.WHITEBOARD, forcedAspect = A4, pageOrientation = DocumentDetector.ORIENT_LANDSCAPE,
        frameRatio = A4, defaultOrientation = FrameOrientation.LANDSCAPE,
    ),
    /**
     * Open book: two pages side by side. The frame uses the phone's long side (phone held across
     * the book, spine as a horizontal line); every half becomes its own page with the book's real
     * proportions (snapped to A4/A5 etc. only when the book is that size).
     */
    BOOK(com.rskusum.scanner.R.string.rs_scanner_mode_book, ScanFilter.AUTO, splitBook = true, frameRatio = A4, defaultOrientation = FrameOrientation.FREE, snapPaper = true),
    /** Front/back cover of a book, notebook or folder, as an A4 page in its original colours. */
    BOOK_COVER(com.rskusum.scanner.R.string.rs_scanner_mode_book_cover, ScanFilter.ORIGINAL, snapPaper = true),
    DOCUMENT(com.rskusum.scanner.R.string.rs_scanner_mode_document, ScanFilter.AUTO, snapPaper = true),
    ID_CARD(com.rskusum.scanner.R.string.rs_scanner_mode_id_card, ScanFilter.AUTO, forcedAspect = 85.60 / 53.98, frameRatio = 85.60 / 53.98, defaultOrientation = FrameOrientation.LANDSCAPE, paperShortMm = 53.98),
    BUSINESS_CARD(com.rskusum.scanner.R.string.rs_scanner_mode_business_card, ScanFilter.AUTO, forcedAspect = 85.0 / 55.0, frameRatio = 85.0 / 55.0, defaultOrientation = FrameOrientation.LANDSCAPE, paperShortMm = 55.0),
    /**
     * AI Text: live text highlighting in the camera; each capture is flattened, read on the device
     * (Tesseract) and opened in the AI Text screen with the text, the document type and key
     * details (links, e-mails, phone numbers, dates, amounts, ...). Page keeps its real proportions.
     */
    AI_TEXT(com.rskusum.scanner.R.string.rs_scanner_mode_ai_text, ScanFilter.AUTO, extractText = true),
}

/**
 * How the camera finds the page.
 * PORTRAIT / LANDSCAPE: a fixed guide frame; the user fits the page in it and edges are searched
 * only near the frame (reliable on any surface). FREE: find the page anywhere in view.
 */
enum class FrameOrientation { PORTRAIT, LANDSCAPE, FREE }
