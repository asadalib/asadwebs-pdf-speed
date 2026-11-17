package com.asadwebs.pdfspeed.scan

import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.asadwebs.pdfspeed.data.Trace
import com.asadwebs.pdfspeed.ui.Gold
import com.asadwebs.pdfspeed.ui.GoldInk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private sealed interface AnnotEl {
    data class StrokeEl(val color: Color, val widthFrac: Float, val highlight: Boolean, val points: List<Offset>) : AnnotEl
    data class NoteEl(val text: String, val pos: Offset, val color: Color) : AnnotEl
}

private enum class AnnotTool { PEN, HIGHLIGHT, TEXT }

/** Small annotation pack for one scanned page: a pen (3 ink colours), a
 *  translucent highlighter and tappable text notes. Marks are kept in
 *  page-relative coordinates while editing and baked into a new JPEG on
 *  Save, so the annotated page exports and prints exactly as it looks. */
@Composable
fun AnnotateScreen(imagePath: String, onSave: (File) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val inkBlack = Color(0xFF1B1815)
    val inkRed = Color(0xFFC0392B)
    val inkBlue = Color(0xFF2456A6)
    val marker = Color(0xFFFFD94D)
    val penColors = listOf(inkBlack, inkRed, inkBlue)

    var bmp by remember { mutableStateOf<Bitmap?>(null) }
    var elements by remember { mutableStateOf<List<AnnotEl>>(emptyList()) }
    var current by remember { mutableStateOf<AnnotEl.StrokeEl?>(null) }
    var tool by remember { mutableStateOf(AnnotTool.PEN) }
    var penColor by remember { mutableStateOf(inkRed) }
    var notePos by remember { mutableStateOf<Offset?>(null) }
    var noteText by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(imagePath) {
        withContext(Dispatchers.IO) {
            val raw = Imaging.loadOriented(File(imagePath))
            val m = Imaging.downscaleTo(raw, 1400)
            if (m !== raw) raw.recycle()
            bmp = m
        }
    }

    fun bake(): File {
        val src = Imaging.loadOriented(File(imagePath))
        val big = Imaging.downscaleTo(src, 2000)
        val out = big.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = android.graphics.Canvas(out)
        val w = out.width.toFloat(); val h = out.height.toFloat()
        elements.forEach { el ->
            when (el) {
                is AnnotEl.StrokeEl -> {
                    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                        style = android.graphics.Paint.Style.STROKE
                        strokeCap = android.graphics.Paint.Cap.ROUND
                        strokeJoin = android.graphics.Paint.Join.ROUND
                        strokeWidth = el.widthFrac * w
                        color = (if (el.highlight) el.color.copy(alpha = 0.38f) else el.color).toArgb()
                    }
                    if (el.points.size == 1) {
                        paint.style = android.graphics.Paint.Style.FILL
                        canvas.drawCircle(el.points[0].x * w, el.points[0].y * h, el.widthFrac * w / 2f, paint)
                    } else {
                        val path = android.graphics.Path()
                        el.points.forEachIndexed { i, p ->
                            if (i == 0) path.moveTo(p.x * w, p.y * h) else path.lineTo(p.x * w, p.y * h)
                        }
                        canvas.drawPath(path, paint)
                    }
                }
                is AnnotEl.NoteEl -> {
                    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                        color = el.color.toArgb()
                        textSize = 0.042f * w
                        isFakeBoldText = true
                    }
                    canvas.drawText(el.text, el.pos.x * w, el.pos.y * h, paint)
                }
            }
        }
        val f = File(context.cacheDir, "annotated_${System.currentTimeMillis()}.jpg")
        Imaging.saveJpeg(out, f)
        return f
    }

    Column(Modifier.fillMaxSize().background(Color(0xFF141210))) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onCancel, enabled = !busy) { Text("✕ Cancel", color = Color.White) }
            Text("Annotate page", color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (busy) CircularProgressIndicator(color = Gold, modifier = Modifier.size(20.dp))
            else Button(
                onClick = {
                    busy = true
                    scope.launch {
                        val f = try { withContext(Dispatchers.IO) { bake() } }
                        catch (t: Throwable) { Trace.log("annotate bake FAILED: ${t.message}"); null }
                        busy = false
                        if (f != null) onSave(f)
                        else Toast.makeText(context, "The annotated page could not be saved.", Toast.LENGTH_LONG).show()
                    }
                },
                shape = RoundedCornerShape(999.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = GoldInk)
            ) { Text("Save", fontWeight = FontWeight.SemiBold) }
        }

        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf(AnnotTool.PEN to "✎ Pen", AnnotTool.HIGHLIGHT to "▬ Highlight", AnnotTool.TEXT to "T Text").forEach { (t, label) ->
                FilterChip(
                    selected = tool == t,
                    onClick = { tool = t },
                    label = { Text(label, fontSize = 12.5.sp) },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Gold, selectedLabelColor = GoldInk, containerColor = Color(0xFF262019), labelColor = Color(0xFFE8E2D4)),
                    border = FilterChipDefaults.filterChipBorder(enabled = true, selected = tool == t, selectedBorderColor = Gold, borderColor = Color(0xFF4A4234), selectedBorderWidth = 1.dp, borderWidth = 1.dp)
                )
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { elements = elements.dropLast(1) }, enabled = elements.isNotEmpty()) { Text("Undo", color = Color.White) }
            TextButton(onClick = { elements = emptyList() }, enabled = elements.isNotEmpty()) { Text("Clear", color = Color.White) }
        }
        if (tool == AnnotTool.PEN) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Ink:", color = Color(0xFFCFC8BA), fontSize = 12.5.sp)
                penColors.forEach { c ->
                    Box(
                        Modifier.size(26.dp).clip(CircleShape).background(c)
                            .then(if (penColor == c) Modifier.border(2.dp, Color.White, CircleShape) else Modifier)
                            .clickable { penColor = c }
                    )
                }
            }
        } else {
            Spacer(Modifier.height(8.dp))
            Text(
                when (tool) {
                    AnnotTool.HIGHLIGHT -> "Drag across the lines you want to mark."
                    AnnotTool.TEXT -> "Tap the page where the note should go."
                    else -> ""
                },
                color = Color(0xFFCFC8BA), fontSize = 12.5.sp,
                modifier = Modifier.padding(horizontal = 18.dp)
            )
            Spacer(Modifier.height(4.dp))
        }

        Box(Modifier.fillMaxWidth().weight(1f).padding(14.dp), contentAlignment = Alignment.Center) {
            val b = bmp
            if (b == null) {
                CircularProgressIndicator(color = Gold)
            } else {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val boxW = maxWidth.value; val boxH = maxHeight.value
                    val scale = minOf(boxW / b.width, boxH / b.height)
                    val dispW = b.width * scale; val dispH = b.height * scale
                    val offX = (boxW - dispW) / 2; val offY = (boxH - dispH) / 2
                    Image(b.asImageBitmap(), contentDescription = null,
                        modifier = Modifier.offset(x = offX.dp, y = offY.dp).size(dispW.dp, dispH.dp),
                        contentScale = ContentScale.FillBounds)
                    Canvas(
                        Modifier.offset(x = offX.dp, y = offY.dp).size(dispW.dp, dispH.dp)
                            .pointerInput(tool) {
                                fun norm(pos: Offset) = Offset(
                                    (pos.x / size.width).coerceIn(0f, 1f),
                                    (pos.y / size.height).coerceIn(0f, 1f)
                                )
                                if (tool == AnnotTool.TEXT) {
                                    detectTapGestures { pos -> notePos = norm(pos); noteText = "" }
                                } else {
                                    detectDragGestures(
                                        onDragStart = { pos ->
                                            current = AnnotEl.StrokeEl(
                                                color = if (tool == AnnotTool.HIGHLIGHT) marker else penColor,
                                                widthFrac = if (tool == AnnotTool.HIGHLIGHT) 0.045f else 0.008f,
                                                highlight = tool == AnnotTool.HIGHLIGHT,
                                                points = listOf(norm(pos))
                                            )
                                        },
                                        onDragEnd = { current?.let { elements = elements + it }; current = null },
                                        onDragCancel = { current = null }
                                    ) { change, _ ->
                                        change.consume()
                                        val c = current ?: return@detectDragGestures
                                        current = c.copy(points = c.points + norm(change.position))
                                    }
                                }
                            }
                    ) {
                        val all = if (current != null) elements + current!! else elements
                        all.forEach { el ->
                            when (el) {
                                is AnnotEl.StrokeEl -> {
                                    val drawColor = if (el.highlight) el.color.copy(alpha = 0.38f) else el.color
                                    if (el.points.size == 1) {
                                        drawCircle(drawColor, el.widthFrac * size.width / 2f, Offset(el.points[0].x * size.width, el.points[0].y * size.height))
                                    } else {
                                        val path = Path()
                                        el.points.forEachIndexed { i, p ->
                                            if (i == 0) path.moveTo(p.x * size.width, p.y * size.height)
                                            else path.lineTo(p.x * size.width, p.y * size.height)
                                        }
                                        drawPath(path, color = drawColor, style = Stroke(width = el.widthFrac * size.width, cap = StrokeCap.Round, join = StrokeJoin.Round))
                                    }
                                }
                                is AnnotEl.NoteEl -> {
                                    drawContext.canvas.nativeCanvas.apply {
                                        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                            color = el.color.toArgb()
                                            textSize = 0.042f * size.width
                                            isFakeBoldText = true
                                        }
                                        drawText(el.text, el.pos.x * size.width, el.pos.y * size.height, paint)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (notePos != null) {
        AlertDialog(
            onDismissRequest = { notePos = null },
            title = { Text("Add a note") },
            text = {
                OutlinedTextField(value = noteText, onValueChange = { noteText = it }, singleLine = true, placeholder = { Text("Type the note…") })
            },
            confirmButton = {
                TextButton(onClick = {
                    val t = noteText.trim()
                    val p = notePos
                    if (t.isNotEmpty() && p != null) elements = elements + AnnotEl.NoteEl(t, p, penColor)
                    notePos = null
                }) { Text("Add") }
            },
            dismissButton = { TextButton(onClick = { notePos = null }) { Text("Cancel") } }
        )
    }
}
