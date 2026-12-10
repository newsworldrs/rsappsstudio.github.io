package com.rskusum.scanner.ui.ai

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rskusum.scanner.R
import com.rskusum.scanner.ScannerViewModel
import com.rskusum.scanner.data.TextCapture
import com.rskusum.scanner.ocr.Insight
import com.rskusum.scanner.ocr.TextAssembler
import com.rskusum.scanner.ocr.TextStage
import com.rskusum.scanner.ui.ScanColors

/**
 * AI Text: only the text. Each capture is a card - while the on-device engine works it shows the
 * reading steps; then the document type, key details (tap to call / open / mail) and the full,
 * editable text. The photos are not kept. Lines or Paragraphs switches how the text is laid out.
 */
@Composable
fun AiTextScreen(
    vm: ScannerViewModel,
    focusId: String?,
    onBack: () -> Unit,
    onScanMore: () -> Unit,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    val captures = vm.textCaptures
    if (captures.isEmpty()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    var paragraphs by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    LaunchedEffect(focusId, captures.size) {
        val i = captures.indexOfFirst { it.id == focusId }.takeIf { it >= 0 } ?: captures.lastIndex
        list.animateScrollToItem(i)
    }
    // What Copy all / Share give: every capture, in the chosen layout.
    fun shown(c: TextCapture): String = if (paragraphs && c.lines.isNotEmpty() && c.text == TextAssembler.text(c.lines)) TextAssembler.text(c.lines, paragraphs = true) else c.text
    val allText = captures.map { shown(it) }.filter { it.isNotBlank() }.joinToString("\n\n")
    val busy = captures.any { it.busy }

    Column(
        Modifier.fillMaxSize().background(ScanColors.Surface).statusBarsPadding().navigationBarsPadding(),
    ) {
        // Top bar
        Row(Modifier.fillMaxWidth().height(56.dp).background(ScanColors.Bar).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.rs_scanner_back), tint = Color.White) }
            Icon(Icons.Filled.AutoAwesome, null, tint = ScanColors.AccentBright, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.rs_scanner_mode_ai_text), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Row(
                Modifier.padding(end = 10.dp).clip(RoundedCornerShape(50)).background(ScanColors.SurfaceHigh).padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.Lock, null, tint = ScanColors.AccentBright, modifier = Modifier.size(12.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.rs_scanner_on_device), color = Color.White, fontSize = 11.sp)
            }
        }

        // Lines / Paragraphs
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(if (captures.size == 1) R.string.rs_scanner_text_one_page else R.string.rs_scanner_text_pages, captures.size),
                color = ScanColors.TextDim, fontSize = 13.sp, modifier = Modifier.weight(1f),
            )
            Segmented(
                listOf(stringResource(R.string.rs_scanner_layout_lines), stringResource(R.string.rs_scanner_layout_paragraphs)),
                selected = if (paragraphs) 1 else 0,
                onSelect = { paragraphs = it == 1 },
            )
        }

        LazyColumn(
            state = list,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            itemsIndexed(captures, key = { _, c -> c.id }) { i, c ->
                when {
                    c.busy -> ReadingCard(i + 1, c.stage, vm.ocrDownloading)
                    c.error != null || c.text.isBlank() -> NothingCard(i + 1, c.error, onRetake = { vm.removeTextCapture(c); onScanMore() })
                    else -> TextCard(
                        index = i + 1,
                        capture = c,
                        value = shown(c),
                        onEdit = { vm.setCaptureText(c, it) },
                        onCopy = { copy(context, shown(c)) },
                        onDelete = { vm.removeTextCapture(c) },
                    )
                }
            }
            item {
                Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Lock, null, tint = ScanColors.TextDim, modifier = Modifier.size(12.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.rs_scanner_photo_not_kept), color = ScanColors.TextDim, fontSize = 11.5.sp)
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
                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, allText), context.getString(R.string.rs_scanner_share_text)))
                }
            }
            ActionIcon(Icons.Filled.CameraAlt, stringResource(R.string.rs_scanner_scan_more), enabled = vm.captureAllowed, onClick = onScanMore)
            Spacer(Modifier.weight(1f))
            Button(
                onClick = onDone,
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent, contentColor = Color.White, disabledContainerColor = Color.Transparent),
                modifier = Modifier.background(ScanColors.Gradient, RoundedCornerShape(50)),
            ) {
                Icon(Icons.Filled.Check, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.rs_scanner_done), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

/** While the engine reads: the steps with live progress and lines being "written". */
@Composable
private fun ReadingCard(index: Int, stage: TextStage, downloading: Boolean) {
    val anim = rememberInfiniteTransition(label = "reading")
    val glow by anim.animateFloat(0f, 1f, infiniteRepeatable(tween(1600, easing = LinearEasing)), label = "glow")
    val shimmer by anim.animateFloat(0.08f, 0.26f, infiniteRepeatable(tween(650), RepeatMode.Reverse), label = "shimmer")
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(ScanColors.Bar)
            .drawBehind {
                // Light running round the border
                val stroke = 2.dp.toPx()
                drawRoundRect(
                    Brush.sweepGradient(
                        listOf(ScanColors.Blue, ScanColors.AccentBright, ScanColors.Purple, ScanColors.Blue),
                        center = Offset(size.width * glow, size.height * (1 - glow)),
                    ),
                    style = Stroke(stroke), cornerRadius = CornerRadius(20.dp.toPx()),
                )
            }
            .padding(18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PagePill(index)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(if (downloading) R.string.rs_scanner_downloading_model else R.string.rs_scanner_reading_text), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(14.dp))
        val steps = listOf(
            TextStage.FINDING to R.string.rs_scanner_step_finding,
            TextStage.READING to R.string.rs_scanner_step_reading,
            TextStage.CHECKING to R.string.rs_scanner_step_checking,
        )
        steps.forEach { (st, label) ->
            val done = stage.ordinal > st.ordinal
            val now = stage == st
            Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(20.dp).clip(CircleShape).background(if (done) ScanColors.Accent else if (now) ScanColors.AccentBright.copy(alpha = 0.25f + 0.5f * shimmer * 3) else ScanColors.SurfaceHigh),
                    contentAlignment = Alignment.Center,
                ) { if (done) Icon(Icons.Filled.Check, null, tint = Color.White, modifier = Modifier.size(14.dp)) }
                Spacer(Modifier.width(10.dp))
                Text(stringResource(label), color = if (done || now) Color.White else ScanColors.TextDim, fontSize = 14.sp, fontWeight = if (now) FontWeight.SemiBold else FontWeight.Normal)
            }
        }
        Spacer(Modifier.height(14.dp))
        listOf(1f, 0.93f, 0.97f, 0.62f).forEach { w ->
            Box(Modifier.fillMaxWidth(w).height(11.dp).clip(RoundedCornerShape(6.dp)).background(Color.White.copy(alpha = shimmer)))
            Spacer(Modifier.height(9.dp))
        }
    }
}

/** No text could be read. */
@Composable
private fun NothingCard(index: Int, error: String?, onRetake: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(ScanColors.Bar).padding(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PagePill(index)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.rs_scanner_no_text_found), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(8.dp))
        Text(error ?: stringResource(R.string.rs_scanner_no_text_tips), color = ScanColors.TextDim, fontSize = 13.sp, lineHeight = 18.sp)
        Spacer(Modifier.height(12.dp))
        Button(onClick = onRetake, colors = ButtonDefaults.buttonColors(containerColor = ScanColors.Accent)) {
            Icon(Icons.Filled.CameraAlt, null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.rs_scanner_scan_again))
        }
    }
}

/** The text of one capture: what it is, key details, and the editable text. */
@Composable
private fun TextCard(index: Int, capture: TextCapture, value: String, onEdit: (String) -> Unit, onCopy: () -> Unit, onDelete: () -> Unit) {
    val context = LocalContext.current
    val insights = capture.insights
    Column(
        Modifier.fillMaxWidth().animateContentSize().clip(RoundedCornerShape(20.dp)).background(ScanColors.Bar)
            .border(1.dp, ScanColors.SurfaceHigh, RoundedCornerShape(20.dp)).padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PagePill(index)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                if (insights != null) {
                    Text(stringResource(insights.type.labelRes), color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text(
                        stringResource(R.string.rs_scanner_text_stats, insights.words, insights.lines, capture.confidence),
                        color = ScanColors.TextDim, fontSize = 12.sp,
                    )
                }
            }
            IconButton(onClick = onCopy) { Icon(Icons.Filled.ContentCopy, stringResource(R.string.rs_scanner_copy), tint = Color.White) }
            IconButton(onClick = onDelete) { Icon(Icons.Filled.DeleteOutline, stringResource(R.string.rs_scanner_delete), tint = ScanColors.TextDim) }
        }
        if (insights != null && insights.items.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                insights.items.forEach { item -> InsightChip(item) { act(context, item) } }
            }
        }
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = value,
            onValueChange = onEdit,
            modifier = Modifier.fillMaxWidth(),
            minLines = 4,
            textStyle = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                focusedBorderColor = ScanColors.AccentBright, unfocusedBorderColor = ScanColors.SurfaceHigh,
                cursorColor = ScanColors.AccentBright,
            ),
        )
    }
}

@Composable
private fun PagePill(index: Int) {
    Text(
        stringResource(R.string.rs_scanner_page_n, index),
        color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(ScanColors.Gradient).padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

@Composable
private fun Segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(50)).background(ScanColors.SurfaceHigh).padding(3.dp)) {
        options.forEachIndexed { i, label ->
            val on = i == selected
            Text(
                label,
                color = if (on) Color.White else ScanColors.TextDim,
                fontSize = 12.sp,
                fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .then(if (on) Modifier.background(ScanColors.Accent) else Modifier)
                    .clickable { onSelect(i) }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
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
        Modifier.clip(RoundedCornerShape(10.dp)).clickable(enabled = enabled, onClick = onClick).padding(horizontal = 8.dp, vertical = 4.dp),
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
