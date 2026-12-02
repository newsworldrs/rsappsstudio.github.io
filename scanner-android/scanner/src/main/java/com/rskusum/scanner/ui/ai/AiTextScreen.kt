package com.rskusum.scanner.ui.ai

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rskusum.scanner.R
import com.rskusum.scanner.ScannerViewModel
import com.rskusum.scanner.data.Page
import com.rskusum.scanner.ocr.Insight
import com.rskusum.scanner.ocr.OcrLine
import com.rskusum.scanner.ui.ScanColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

/**
 * AI Text, lens style: the photo on top - a light sweeps over it while the text is read, then every
 * recognised line lights up and can be tapped to pick it - and the full, editable text below with
 * the document type and tappable key details. Everything runs on the device; when the scanner was
 * opened for text only, the photos are deleted as soon as the user finishes.
 */
@Composable
fun AiTextScreen(
    vm: ScannerViewModel,
    page: Page?,
    onBack: () -> Unit,
    onScanMore: () -> Unit,
    onDone: () -> Unit,
) {
    if (page == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val context = LocalContext.current
    // Every page read in this session, in order: the user can switch between them.
    val textPages = vm.pages.filter { it.id == page.id || it.ocrText != null || it.ocrBusy }
    var shownId by remember(page.id) { mutableStateOf(page.id) }
    val shown = textPages.firstOrNull { it.id == shownId } ?: page
    var text by remember(shown.id, shown.ocrBusy) { mutableStateOf(shown.ocrText.orEmpty()) }
    val selected = remember(shown.id, shown.ocrLines) { mutableStateListOf<Int>() }
    var expanded by remember { mutableStateOf(false) }
    val photoOnly = !vm.options.standalone && !vm.options.returnPdf && !vm.options.returnJpegs

    val allText = textPages
        .mapNotNull { p -> (if (p.id == shown.id) text else p.ocrText)?.takeIf(String::isNotBlank) }
        .joinToString("\n\n")
    val pickedText = selected.sorted().mapNotNull { shown.ocrLines.getOrNull(it)?.text }.joinToString("\n")

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        val panelHeight by animateDpAsState(maxHeight * (if (expanded) 0.68f else 0.42f), tween(320), label = "panel")
        Column(Modifier.fillMaxSize()) {
            // Top bar
            Row(
                Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.rs_scanner_back), tint = Color.White) }
                Icon(Icons.Filled.AutoAwesome, null, tint = ScanColors.AccentBright, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.rs_scanner_mode_ai_text), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                OnDeviceChip()
                if (shown.ocrText != null && !shown.ocrBusy) {
                    IconButton(onClick = { vm.extractText(shown, force = true) }) {
                        Icon(Icons.Filled.Refresh, stringResource(R.string.rs_scanner_read_again), tint = Color.White)
                    }
                }
            }

            // Photo with the recognised lines
            Box(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                PhotoWithLines(
                    page = shown,
                    selected = selected,
                    onToggle = { i -> if (i in selected) selected.remove(i) else selected.add(i) },
                )
                // Selection actions, or a hint that lines can be picked
                val ready = !shown.ocrBusy && shown.ocrLines.isNotEmpty()
                androidx.compose.animation.AnimatedVisibility(
                    visible = ready,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp),
                ) {
                    if (selected.isEmpty()) {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(ScanColors.Bar.copy(alpha = 0.85f))
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Filled.TouchApp, null, tint = ScanColors.AccentBright, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.rs_scanner_tap_lines), color = Color.White, fontSize = 13.sp)
                        }
                    } else {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(ScanColors.Bar.copy(alpha = 0.92f))
                                .border(1.dp, ScanColors.AccentBright, RoundedCornerShape(50))
                                .padding(start = 14.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                pluralStringResource(R.plurals.rs_scanner_lines_selected, selected.size, selected.size),
                                color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                            )
                            IconButton(onClick = { selected.clear(); selected.addAll(shown.ocrLines.indices) }) {
                                Icon(Icons.Filled.SelectAll, stringResource(R.string.rs_scanner_select_all), tint = Color.White, modifier = Modifier.size(20.dp))
                            }
                            IconButton(onClick = { selected.clear() }) {
                                Icon(Icons.Filled.Close, stringResource(R.string.rs_scanner_clear), tint = Color.White, modifier = Modifier.size(20.dp))
                            }
                            Button(
                                onClick = { copy(context, pickedText) },
                                colors = ButtonDefaults.buttonColors(containerColor = ScanColors.Accent, contentColor = Color.White),
                            ) {
                                Icon(Icons.Filled.ContentCopy, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.rs_scanner_copy), fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }

            // Text panel
            Column(
                Modifier
                    .fillMaxWidth()
                    .height(panelHeight)
                    .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                    .background(ScanColors.Surface),
            ) {
                // Handle: tap to show more / less of the text
                Box(
                    Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(top = 8.dp, bottom = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(width = 40.dp, height = 4.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.3f)))
                }
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    if (textPages.size > 1) {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            textPages.forEachIndexed { i, p ->
                                val on = p.id == shown.id
                                Text(
                                    stringResource(R.string.rs_scanner_page_n, i + 1),
                                    color = if (on) Color.White else ScanColors.TextDim,
                                    fontSize = 13.sp,
                                    fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(if (on) ScanColors.Accent else ScanColors.SurfaceHigh)
                                        .clickable { shownId = p.id }
                                        .padding(horizontal = 14.dp, vertical = 6.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                    Status(vm, shown)

                    val insights = shown.insights
                    if (insights != null && insights.items.isNotEmpty()) {
                        Spacer(Modifier.height(14.dp))
                        Text(stringResource(R.string.rs_scanner_key_details), color = ScanColors.TextDim, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(6.dp))
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            insights.items.forEach { item -> InsightChip(item) { act(context, item) } }
                        }
                    }

                    Spacer(Modifier.height(14.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.rs_scanner_tool_text), color = ScanColors.TextDim, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        Row(
                            Modifier.clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded }.padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(stringResource(if (expanded) R.string.rs_scanner_show_less else R.string.rs_scanner_show_more), color = ScanColors.AccentBright, fontSize = 12.sp)
                            Icon(if (expanded) Icons.Filled.ExpandMore else Icons.Filled.ExpandLess, null, tint = ScanColors.AccentBright, modifier = Modifier.size(18.dp))
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    if (shown.ocrText != null) {
                        OutlinedTextField(
                            value = text,
                            onValueChange = { text = it; vm.setOcrText(shown, it) },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 6,
                            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
                            placeholder = { Text(stringResource(R.string.rs_scanner_no_text_found), color = ScanColors.TextDim) },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                                focusedBorderColor = ScanColors.AccentBright, unfocusedBorderColor = ScanColors.SurfaceHigh,
                                cursorColor = ScanColors.AccentBright,
                            ),
                        )
                    } else if (shown.ocrBusy) {
                        // Placeholder lines while reading
                        val shimmer = rememberInfiniteTransition(label = "shimmer")
                        val a by shimmer.animateFloat(0.10f, 0.24f, infiniteRepeatable(tween(700), androidx.compose.animation.core.RepeatMode.Reverse), label = "a")
                        listOf(1f, 0.92f, 0.97f, 0.7f, 0.85f).forEach { w ->
                            Box(Modifier.fillMaxWidth(w).height(12.dp).clip(RoundedCornerShape(6.dp)).background(Color.White.copy(alpha = a)))
                            Spacer(Modifier.height(10.dp))
                        }
                    }
                    if (photoOnly) {
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Lock, null, tint = ScanColors.TextDim, modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.rs_scanner_photo_deleted_note), color = ScanColors.TextDim, fontSize = 11.5.sp)
                        }
                    }
                }

                // Actions
                Row(
                    Modifier.fillMaxWidth().background(ScanColors.Bar).padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val hasText = allText.isNotBlank()
                    ActionIcon(Icons.Filled.ContentCopy, stringResource(R.string.rs_scanner_copy_all), enabled = hasText) { copy(context, allText) }
                    ActionIcon(Icons.Filled.Share, stringResource(R.string.rs_scanner_share), enabled = hasText) {
                        runCatching {
                            context.startActivity(
                                Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, allText), context.getString(R.string.rs_scanner_share_text)),
                            )
                        }
                    }
                    ActionIcon(Icons.Filled.CameraAlt, stringResource(R.string.rs_scanner_scan_more), enabled = !shown.ocrBusy, onClick = onScanMore)
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = onDone,
                        enabled = textPages.none { it.ocrBusy },
                        colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent, contentColor = Color.White),
                        modifier = Modifier.background(ScanColors.Gradient, RoundedCornerShape(50)),
                    ) {
                        Icon(Icons.Filled.Check, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.rs_scanner_done), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

/** What is happening / what the page is. */
@Composable
private fun Status(vm: ScannerViewModel, page: Page) {
    val insights = page.insights
    when {
        page.ocrBusy -> Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp), color = ScanColors.AccentBright, strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
            Text(
                stringResource(if (vm.ocrDownloading) R.string.rs_scanner_downloading_model else R.string.rs_scanner_reading_text),
                color = Color.White, fontSize = 15.sp,
            )
        }
        page.ocrError != null -> Column {
            Text(page.ocrError.orEmpty(), color = Color(0xFFFF8A80), fontSize = 14.sp)
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = { vm.extractText(page, force = true) }) { Text(stringResource(R.string.rs_scanner_try_again)) }
        }
        insights != null -> Row(verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.rs_scanner_looks_like), color = ScanColors.TextDim, fontSize = 12.sp)
                Text(stringResource(insights.type.labelRes), color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
            Text(
                stringResource(R.string.rs_scanner_text_stats, insights.words, insights.lines, page.ocrConfidence),
                color = ScanColors.TextDim, fontSize = 12.sp,
            )
        }
    }
}

/**
 * The page photo. While the text is read a teal light sweeps down it; then the photo dims and
 * every recognised line is highlighted. Tapping a line picks it (tap again to drop it).
 */
@Composable
private fun PhotoWithLines(page: Page, selected: List<Int>, onToggle: (Int) -> Unit) {
    val image = rememberPageImage(page)
    if (image == null) {
        CircularProgressIndicator(color = ScanColors.AccentBright)
        return
    }
    val busy = page.ocrBusy
    val lines = page.ocrLines
    val shown by animateFloatAsState(if (!busy && lines.isNotEmpty()) 1f else 0f, tween(600), label = "lines")
    val sweep = rememberInfiniteTransition(label = "read")
    val y by sweep.animateFloat(0f, 1f, infiniteRepeatable(tween(1600, easing = LinearEasing)), label = "y")
    Box(
        Modifier
            .aspectRatio(image.width.toFloat() / image.height.coerceAtLeast(1))
            .clip(RoundedCornerShape(14.dp))
            .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(14.dp)),
    ) {
        Image(image, null, contentScale = ContentScale.FillBounds, modifier = Modifier.fillMaxSize())
        Canvas(
            Modifier
                .fillMaxSize()
                .pointerInput(lines) {
                    detectTapGestures { o ->
                        val i = hitLine(lines, o.x / size.width, o.y / size.height)
                        if (i >= 0) onToggle(i)
                    }
                },
        ) {
            val w = size.width
            val h = size.height
            // Dim the photo so the text stands out (Lens style).
            drawRect(Color.Black.copy(alpha = if (busy) 0.18f else 0.42f * shown))
            if (busy) {
                val cy = h * y
                val band = h * 0.16f
                drawRect(
                    Brush.verticalGradient(listOf(Color.Transparent, ScanColors.AccentBright.copy(alpha = 0.30f)), startY = cy - band, endY = cy),
                    topLeft = Offset(0f, max(0f, cy - band)),
                    size = Size(w, cy - max(0f, cy - band)),
                )
                drawLine(ScanColors.AccentBright, Offset(0f, cy), Offset(w, cy), strokeWidth = 3.dp.toPx())
            }
            if (shown > 0f) {
                val pad = 3.dp.toPx()
                val r = CornerRadius(4.dp.toPx())
                lines.forEachIndexed { i, ln ->
                    val on = i in selected
                    val tl = Offset(ln.l * w - pad, ln.t * h - pad)
                    val sz = Size((ln.r - ln.l) * w + 2 * pad, (ln.b - ln.t) * h + 2 * pad)
                    drawRoundRect(
                        if (on) ScanColors.AccentBright.copy(alpha = 0.45f * shown) else Color.White.copy(alpha = 0.20f * shown),
                        topLeft = tl, size = sz, cornerRadius = r,
                    )
                    drawRoundRect(
                        if (on) ScanColors.AccentBright.copy(alpha = shown) else Color.White.copy(alpha = 0.55f * shown),
                        topLeft = tl, size = sz, cornerRadius = r, style = Stroke((if (on) 2 else 1).dp.toPx()),
                    )
                }
            }
        }
    }
}

/** The line under a tap (a little tolerance; the closest one when lines are tight). */
private fun hitLine(lines: List<OcrLine>, x: Float, y: Float): Int {
    var best = -1
    var bestD = Float.MAX_VALUE
    lines.forEachIndexed { i, ln ->
        val tol = (ln.b - ln.t) * 0.6f + 0.01f
        if (x >= ln.l - 0.02f && x <= ln.r + 0.02f && y >= ln.t - tol && y <= ln.b + tol) {
            val d = abs(y - (ln.t + ln.b) / 2)
            if (d < bestD) { bestD = d; best = i }
        }
    }
    return best
}

/** The finished page at screen size (decoded once per page version). */
@Composable
private fun rememberPageImage(page: Page): ImageBitmap? {
    val file = page.processedFile
    val state = produceState(page.display ?: page.thumbnail, file, page.version) {
        if (file != null) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.path, b)
                    var sample = 1
                    while (max(b.outWidth, b.outHeight) / (sample * 2) >= 1600) sample *= 2
                    BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
                }.getOrNull()
            }?.let { value = it }
        }
    }
    return state.value
}

@Composable
private fun OnDeviceChip() {
    Row(
        Modifier
            .padding(end = 4.dp)
            .clip(RoundedCornerShape(50))
            .background(ScanColors.SurfaceHigh)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Lock, null, tint = ScanColors.AccentBright, modifier = Modifier.size(12.dp))
        Spacer(Modifier.width(4.dp))
        Text(stringResource(R.string.rs_scanner_on_device), color = Color.White, fontSize = 11.sp)
    }
}

@Composable
private fun InsightChip(item: Insight, onClick: () -> Unit) {
    Column(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(ScanColors.SurfaceHigh)
            .border(1.dp, ScanColors.Accent.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(stringResource(item.kind.labelRes), color = ScanColors.Marigold, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Text(item.value, color = Color.White, fontSize = 14.sp, maxLines = 1)
    }
}

@Composable
private fun ActionIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    Column(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val c = if (enabled) Color.White else Color.White.copy(alpha = 0.35f)
        Icon(icon, label, tint = c, modifier = Modifier.size(22.dp))
        Text(label, color = c, fontSize = 11.sp)
    }
}

/** Tap on a key detail: open links, write e-mails, dial numbers; anything else is copied. */
private fun act(context: Context, item: Insight) {
    val intent = when (item.kind) {
        Insight.Kind.LINK -> Intent(Intent.ACTION_VIEW, Uri.parse(if (item.value.startsWith("http", true)) item.value else "https://${item.value}"))
        Insight.Kind.EMAIL -> Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${item.value}"))
        Insight.Kind.PHONE -> Intent(Intent.ACTION_DIAL, Uri.parse("tel:${item.value.filter { it.isDigit() || it == '+' }}"))
        else -> null
    }
    if (intent == null || runCatching { context.startActivity(intent) }.isFailure) copy(context, item.value)
}

private fun copy(context: Context, text: String) {
    if (text.isBlank()) return
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.rs_scanner_scanned_text), text))
    Toast.makeText(context, context.getString(R.string.rs_scanner_copied), Toast.LENGTH_SHORT).show()
}
