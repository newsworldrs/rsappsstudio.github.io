package com.rskusum.scanner.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rskusum.scanner.ocr.DocInsights
import com.rskusum.scanner.ocr.OcrLine
import com.rskusum.scanner.ocr.TextStage
import java.util.UUID

/**
 * One AI Text capture: only the text read from a photo. The photo itself is never kept - it is
 * read in memory and released as soon as the text is out.
 */
class TextCapture(val id: String = UUID.randomUUID().toString()) {
    var stage by mutableStateOf(TextStage.FINDING)
    var busy by mutableStateOf(true)
    /** The text as read (editable by the user). */
    var text by mutableStateOf("")
    var lines by mutableStateOf<List<OcrLine>>(emptyList())
    var confidence by mutableIntStateOf(0)
    var insights by mutableStateOf<DocInsights?>(null)
    var error by mutableStateOf<String?>(null)
    var engine by mutableStateOf("")
}
