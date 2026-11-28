package com.asadwebs.pdfspeed.scan

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.asadwebs.pdfspeed.data.Trace
import com.asadwebs.pdfspeed.ui.Gold
import com.asadwebs.pdfspeed.ui.GoldInk
import com.asadwebs.pdfspeed.ui.Ink
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/** What is being scanned: drives the on-screen guide, the two-sided ID flow,
 *  the book-spread split, and the filter Review starts with. */
data class ScanMode(val id: String, val label: String, val guideAspect: Float? = null)

val SCAN_MODES = listOf(
    ScanMode("doc", "Document"),
    ScanMode("id", "ID Card", 1.586f),
    ScanMode("book", "Book"),
    ScanMode("receipt", "Receipt"),
    ScanMode("whiteboard", "Whiteboard"),
    ScanMode("passport", "Passport", 1.42f),
    ScanMode("card", "Card", 1.586f)
)

fun modeFilter(modeId: String): Imaging.ScanFilter = when (modeId) {
    "receipt" -> Imaging.ScanFilter.GRAY
    "passport" -> Imaging.ScanFilter.ORIGINAL
    else -> Imaging.ScanFilter.MAGIC
}

private class CapHolder {
    var capture: ImageCapture? = null
    var analysis: ImageAnalysis? = null
    var seq: Int = 0
}

private enum class AutoState { SEARCH, CLOSER, DO_NOT_MOVE }

private class BorderSnap(val pts: Array<PointF>, val coverage: Float)

/** The auto-capture brain: a small state machine over a ring of the last
 *  five detected borders (the architecture mature scanners use — see
 *  rea-study/FINDINGS.md). SEARCH looks for a border; CLOSER means the
 *  document is too small in frame to capture well; DO_NOT_MOVE means the
 *  borders agree and the shot is being timed. It replaces the old rule
 *  "one smoothed quad agrees with itself for 900ms", which fired on any
 *  steady rectangle — a table, a keyboard, a book — with no size,
 *  validity or stillness gates at all. */
private class ScanBrain {
    var lastRun: Long = 0
    var state: AutoState = AutoState.SEARCH
    var stateSince: Long = 0
    var agreeSince: Long = 0
    var searchSince: Long = 0
    var cooldownUntil: Long = 0
    var hadFound: Boolean = false
    var smooth: Array<PointF>? = null
    var miss: Int = 0
    val ring = ArrayDeque<BorderSnap?>()

    fun push(snap: BorderSnap?) {
        ring.addLast(snap)
        while (ring.size > 5) ring.removeFirst()
    }

    /** All five slots hold a border and every corner stays within 0.03
     *  (normalised) across the ring — the borders agree it is one steady
     *  document. */
    fun agreement(): Boolean {
        if (ring.size < 5) return false
        val snaps = ring.filterNotNull()
        if (snaps.size < 5) return false
        for (i in 0 until 4) {
            var minX = 1f; var maxX = 0f; var minY = 1f; var maxY = 0f
            for (sn in snaps) {
                minX = minOf(minX, sn.pts[i].x); maxX = maxOf(maxX, sn.pts[i].x)
                minY = minOf(minY, sn.pts[i].y); maxY = maxOf(maxY, sn.pts[i].y)
            }
            if (maxX - minX > 0.03f || maxY - minY > 0.03f) return false
        }
        return true
    }

    /** At least 4 of the last 5 borders are small in frame (coverage <= 0.5). */
    fun tooSmall(): Boolean {
        val snaps = ring.filterNotNull()
        if (snaps.size < 4) return false
        return snaps.count { it.coverage <= 0.5f } >= 4
    }

    fun reset(now: Long) {
        state = AutoState.SEARCH
        stateSince = now
        agreeSince = 0
        searchSince = now
        hadFound = false
        smooth = null
        miss = 0
        ring.clear()
        if (cooldownUntil < now + 1200) cooldownUntil = now + 1200
    }
}

/** CameraX scanner with live edge detection and steady-frame auto-capture.
 *  Hosted by ScannerActivity, which keeps this composable alive underneath
 *  the crop/review overlays — so the camera binds ONCE per scan session
 *  (to the activity lifecycle) and is never rebound when the next page
 *  starts. That rebind, on the old navigation return path, was what kept
 *  killing the camera on page 2. [enabled] is false while an overlay
 *  covers the camera: detection idles and capture is gated off. Capture
 *  callbacks always run on the main executor (an earlier crash came from
 *  navigating off a background thread). */
@Composable
fun ScannerScreen(onCaptured: (File, String) -> Unit, onClose: () -> Unit, backSide: Boolean = false, enabled: Boolean = true, batchMode: Boolean = false, onBatchChange: (Boolean) -> Unit = {}, resetToken: Int = 0) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasPermission = it }
    LaunchedEffect(Unit) { if (!hasPermission) launcher.launch(Manifest.permission.CAMERA) }

    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var mode by remember { mutableStateOf(SCAN_MODES[0]) }
    var torch by remember { mutableStateOf(false) }
    var grid by remember { mutableStateOf(false) }
    var autoCap by remember { mutableStateOf(true) }
    var liveCorners by remember { mutableStateOf<Array<PointF>?>(null) }
    var busyState by remember { mutableStateOf(false) }
    var frozenState by remember { mutableStateOf(false) }
    val capHolder = remember { CapHolder() }
    var rebind by remember { mutableStateOf(0) }
    val brain = remember { ScanBrain() }
    val stability = remember { DeviceStability(context.applicationContext) }
    var autoState by remember { mutableStateOf(AutoState.SEARCH) }
    var longSearch by remember { mutableStateOf(false) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) { onDispose { analysisExecutor.shutdown() } }

    // The crop/review overlay just lifted: clear the per-capture state so
    // detection and auto-capture run again for the next page.
    LaunchedEffect(enabled, resetToken) {
        if (enabled) {
            busyState = false
            frozenState = false
            brain.reset(System.currentTimeMillis())
            autoState = AutoState.SEARCH
            longSearch = false
            liveCorners = null
            stability.start()
        } else {
            stability.stop()
        }
    }
    DisposableEffect(Unit) { onDispose { stability.stop() } }

    fun capture() {
        if (!enabled) { Trace.log("capture() ignored — scanner covered by an overlay"); return }
        val cap = capHolder.capture ?: run {
            // No live ImageCapture: never fail silently — rebind the
            // camera and tell the user what is happening.
            Trace.log("capture() with NO bound camera — rebinding")
            rebind++
            Toast.makeText(context, "Camera is restarting… tap again in a moment.", Toast.LENGTH_SHORT).show()
            return
        }
        if (busyState) { Trace.log("capture() ignored — already capturing"); return }
        busyState = true
        val mySeq = ++capHolder.seq
        Trace.log("capture() called seq=$mySeq")
        val out = File(context.cacheDir, "capture_${System.currentTimeMillis()}.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(out).build()
        // Watchdog: if CameraX never calls back, revive the button instead
        // of leaving it dead for the rest of the session.
        Handler(Looper.getMainLooper()).postDelayed({
            if (busyState && capHolder.seq == mySeq) {
                Trace.log("capture WATCHDOG seq=$mySeq — no callback in 6s, reviving button")
                busyState = false
                Toast.makeText(context, "Capture timed out — please tap again.", Toast.LENGTH_SHORT).show()
            }
        }, 6000)
        try {
            cap.takePicture(options, ContextCompat.getMainExecutor(context), object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    if (capHolder.seq != mySeq) { Trace.log("capture saved LATE seq=$mySeq — ignored"); return }
                    Trace.log("capture saved seq=$mySeq -> crop (mode=${mode.id})")
                    busyState = false
                    frozenState = true
                    onCaptured(out, mode.id)
                }
                override fun onError(exception: ImageCaptureException) {
                    if (capHolder.seq != mySeq) return
                    Trace.log("capture ERROR ${exception.imageCaptureError}: ${exception.message}")
                    busyState = false
                    Toast.makeText(context, "Capture failed: ${exception.message}", Toast.LENGTH_SHORT).show()
                }
            })
        } catch (e: Exception) {
            Trace.log("takePicture threw (${e.javaClass.simpleName}): ${e.message}")
            busyState = false
            Toast.makeText(context, "Camera is busy — one moment.", Toast.LENGTH_SHORT).show()
        }
    }

    /** Detection results land here (main thread). The displayed quad is
     *  jitter-clamped per point (a corner that leaps keeps its old spot)
     *  and exponentially smoothed; the auto-capture state machine reads a
     *  ring of the last five borders and fires only when they agree, the
     *  document fills enough of the frame, and the phone is still (the
     *  analyzer pauses detection entirely while the phone moves). */
    fun onDetection(found: DocDetector.Result?) {
        val now = System.currentTimeMillis()
        if (found == null) {
            brain.miss++
            brain.push(null)
            brain.agreeSince = 0
            if (brain.state == AutoState.DO_NOT_MOVE) {
                brain.state = AutoState.SEARCH; brain.stateSince = now; autoState = AutoState.SEARCH
            }
            if (brain.miss >= 2) {
                if (brain.hadFound) Trace.log("live detection: lost")
                brain.hadFound = false
                brain.smooth = null
                liveCorners = null
            }
            longSearch = now - brain.searchSince > 10000
            return
        }
        brain.miss = 0
        // Jitter clamp, per point: a corner that leaps more than ~0.035 of
        // the frame in one step keeps its previous position — the drawn
        // border never dances even when single frames glitch.
        val prev = brain.smooth
        val clamped = Array(4) { i ->
            val f = found.corners[i]
            val pv = prev?.get(i)
            if (pv != null && kotlin.math.hypot(f.x - pv.x, f.y - pv.y) > 0.035f) pv else f
        }
        val sm: Array<PointF> = if (prev == null) {
            Array(4) { PointF(clamped[it].x, clamped[it].y) }
        } else {
            Array(4) { PointF(prev[it].x + 0.35f * (clamped[it].x - prev[it].x), prev[it].y + 0.35f * (clamped[it].y - prev[it].y)) }
        }
        brain.smooth = sm
        liveCorners = sm
        if (!brain.hadFound) { brain.hadFound = true; Trace.log("live detection: FOUND") }
        brain.searchSince = now
        longSearch = false
        brain.push(BorderSnap(clamped, found.coverage))

        val agreed = brain.agreement()
        if (!agreed) brain.agreeSince = 0 else if (brain.agreeSince == 0L) brain.agreeSince = now

        when {
            brain.tooSmall() -> {
                if (brain.state != AutoState.CLOSER) {
                    brain.state = AutoState.CLOSER; brain.stateSince = now; autoState = AutoState.CLOSER
                }
            }
            brain.state == AutoState.DO_NOT_MOVE -> {
                if (!agreed) {
                    brain.state = AutoState.SEARCH; brain.stateSince = now; autoState = AutoState.SEARCH
                } else if (now - brain.stateSince > 800) {
                    if (autoCap && enabled && !busyState && capHolder.capture != null && now >= brain.cooldownUntil) {
                        Trace.log("auto-capture firing (borders agreed, steady, full enough)")
                        brain.cooldownUntil = now + 2000
                        brain.state = AutoState.SEARCH; brain.stateSince = now; autoState = AutoState.SEARCH
                        brain.ring.clear(); brain.agreeSince = 0
                        capture()
                    }
                }
            }
            else -> {
                if (agreed && brain.agreeSince > 0 && now - brain.agreeSince > 500) {
                    brain.state = AutoState.DO_NOT_MOVE; brain.stateSince = now; autoState = AutoState.DO_NOT_MOVE
                } else if (brain.state != AutoState.SEARCH) {
                    brain.state = AutoState.SEARCH; brain.stateSince = now; autoState = AutoState.SEARCH
                }
            }
        }
    }

    /** The phone is moving: detection is paused and any half-built
     *  agreement is thrown away, so a shaky hand can never arm a shot. */
    fun onUnstable() {
        if (!brain.hadFound && brain.ring.isEmpty() && liveCorners == null) return
        Trace.log("device moving — detection paused")
        brain.ring.clear()
        brain.smooth = null
        brain.agreeSince = 0
        brain.hadFound = false
        brain.searchSince = System.currentTimeMillis()
        if (brain.state != AutoState.SEARCH) {
            brain.state = AutoState.SEARCH; brain.stateSince = System.currentTimeMillis(); autoState = AutoState.SEARCH
        }
        liveCorners = null
    }

    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        Thread {
            try {
                val f = File(context.cacheDir, "import_${System.currentTimeMillis()}.jpg")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(f).use { input.copyTo(it) }
                } ?: throw IllegalStateException("Could not open that image")
                Handler(Looper.getMainLooper()).post { onCaptured(f, mode.id) }
            } catch (e: Exception) {
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(context, "Could not import that image.", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    DisposableEffect(previewView, hasPermission, rebind) {
        val pv = previewView
        if (pv == null || !hasPermission) return@DisposableEffect onDispose { }
        var provider: ProcessCameraProvider? = null
        fun bind() {
            val prov = provider ?: return
            try {
                val preview = Preview.Builder().build().also { it.surfaceProvider = pv.surfaceProvider }
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(ResolutionStrategy(android.util.Size(800, 600), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                            .build()
                    )
                    .build()
                capHolder.analysis = analysis
                analysis.setAnalyzer(analysisExecutor) { proxy ->
                    // Throttle FIRST: frames we are not going to use are
                    // dropped untouched. Converting every frame (a full
                    // per-pixel copy) before this check kept a CPU core
                    // saturated and starved the still-capture pipeline.
                    val now = System.currentTimeMillis()
                    if (!enabled || frozenState || now - brain.lastRun < 200) { proxy.close(); return@setAnalyzer }
                    brain.lastRun = now
                    // While the phone is moving, detection is paused —
                    // frames are dropped and any partial agreement is
                    // discarded, so motion can never arm auto-capture.
                    if (!stability.stable) {
                        proxy.close()
                        Handler(Looper.getMainLooper()).post { onUnstable() }
                        return@setAnalyzer
                    }
                    // Copy the frame out and release the proxy IMMEDIATELY —
                    // holding it open during detection starves the camera.
                    val bmp = try { Imaging.yuvToGray(proxy) } catch (e: Exception) { null } finally { proxy.close() }
                    if (bmp == null) return@setAnalyzer
                    try {
                        val found = Imaging.detectQuad(bmp)
                        Handler(Looper.getMainLooper()).post { onDetection(found) }
                    } catch (e: Exception) { /* next frame */ }
                    bmp.recycle()
                }
                prov.unbindAll()
                val cam = prov.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture, analysis)
                camera = cam
                capHolder.capture = capture
                if (torch) cam.cameraControl.enableTorch(true)
                Trace.log("camera bound OK (single bind for the whole session)")
            } catch (e: Exception) {
                Trace.log("bind FAILED (${e.javaClass.simpleName}): ${e.message}")
                Toast.makeText(context, "Camera could not start. Please close and reopen the scanner.", Toast.LENGTH_LONG).show()
            }
        }
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            provider = try { future.get() } catch (e: Exception) { null }
            bind()
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            Trace.log("scanner DISPOSED (scan session ending)")
            try { capHolder.analysis?.clearAnalyzer() } catch (e: Exception) { }
            try { provider?.unbindAll() } catch (e: Exception) { }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (hasPermission) {
            AndroidView(
                factory = { ctx ->
                    PreviewView(ctx).apply {
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                        previewView = this
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
            Canvas(Modifier.fillMaxSize()) {
                if (grid) {
                    val third = Color.White.copy(alpha = 0.3f)
                    drawLine(third, Offset(size.width / 3, 0f), Offset(size.width / 3, size.height), 1f)
                    drawLine(third, Offset(2 * size.width / 3, 0f), Offset(2 * size.width / 3, size.height), 1f)
                    drawLine(third, Offset(0f, size.height / 3), Offset(size.width, size.height / 3), 1f)
                    drawLine(third, Offset(0f, 2 * size.height / 3), Offset(size.width, 2 * size.height / 3), 1f)
                }
                mode.guideAspect?.let { aspect ->
                    var w = size.width * 0.88f
                    var h = w / aspect
                    if (h > size.height * 0.6f) { h = size.height * 0.6f; w = h * aspect }
                    val left = (size.width - w) / 2
                    val top = (size.height - h) / 2
                    drawRoundRect(Gold, Offset(left, top), Size(w, h), CornerRadius(18f, 18f), style = Stroke(width = 3f))
                }
                liveCorners?.let { c ->
                    val pts = c.map { Offset(it.x * size.width, it.y * size.height) }
                    val path = Path().apply {
                        moveTo(pts[0].x, pts[0].y)
                        for (i in 1..3) lineTo(pts[i].x, pts[i].y)
                        close()
                    }
                    drawPath(path, color = Gold.copy(alpha = 0.18f))
                    drawPath(path, color = Gold, style = Stroke(width = 3f))
                    pts.forEach { drawCircle(Color.White, 9f, it); drawCircle(Gold, 6f, it) }
                }
            }
        } else {
            Column(
                Modifier.fillMaxSize().padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Camera permission is needed to scan.", color = Color.White, fontSize = 16.sp)
                Spacer(Modifier.height(16.dp))
                Button(onClick = { launcher.launch(Manifest.permission.CAMERA) },
                    colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = GoldInk)) {
                    Text("Allow camera")
                }
            }
        }

        Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onClose) { Text("✕ Close", color = Color.White, fontWeight = FontWeight.SemiBold) }
                Spacer(Modifier.weight(1f))
                TogglePill("AUTO", autoCap) { autoCap = !autoCap }
                Spacer(Modifier.width(6.dp))
                TogglePill("⚡ Flash", torch) {
                    torch = !torch
                    camera?.cameraControl?.enableTorch(torch)
                }
                Spacer(Modifier.width(6.dp))
                TogglePill("▦ Grid", grid) { grid = !grid }
                Spacer(Modifier.width(6.dp))
                TogglePill("⇉ Batch", batchMode) { onBatchChange(!batchMode) }
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SCAN_MODES.forEach { m ->
                    FilterChip(
                        selected = mode.id == m.id,
                        onClick = { mode = m },
                        label = { Text(m.label, fontSize = 12.5.sp) },
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Gold, selectedLabelColor = GoldInk, containerColor = Color(0xCC262019), labelColor = Color(0xFFE8E2D4)),
                        border = FilterChipDefaults.filterChipBorder(enabled = true, selected = mode.id == m.id, selectedBorderColor = Gold, borderColor = Color(0xFF4A4234), selectedBorderWidth = 1.dp, borderWidth = 1.dp)
                    )
                }
            }
        }

        Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 128.dp)
            .background(Color(0x66000000), RoundedCornerShape(999.dp)).padding(horizontal = 14.dp, vertical = 6.dp)) {
            Text(
                when {
                    busyState -> "Capturing…"
                    !stability.stable -> "Hold the phone steady"
                    autoState == AutoState.CLOSER -> "Move closer — fill the frame with the document"
                    autoState == AutoState.DO_NOT_MOVE -> "Hold steady — capturing…"
                    liveCorners != null && autoCap -> "Edges found — hold steady, capturing automatically"
                    liveCorners != null -> "Edges found"
                    longSearch -> "No document found — try more light or a plainer background"
                    mode.id == "id" && backSide -> "Front saved — now scan the BACK side"
                    mode.id == "id" -> "Fill the frame with the card, front side first"
                    mode.id == "book" -> "Photograph the open spread — it splits into 2 pages"
                    else -> "Point at a document and tap capture"
                },
                color = Color.White, fontSize = 12.5.sp
            )
        }

        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 34.dp, start = 28.dp, end = 28.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = { gallery.launch("image/*") },
                shape = RoundedCornerShape(999.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
            ) { Text("🖼 Gallery") }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = { capture() },
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = GoldInk),
                modifier = Modifier.size(74.dp).clip(CircleShape)
            ) { Text("●", fontSize = 26.sp, color = Ink) }
            Spacer(Modifier.weight(1f))
            Spacer(Modifier.width(104.dp))
        }
    }
}

@Composable
private fun TogglePill(label: String, on: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(999.dp))
            .background(if (on) Gold else Color(0xCC262019))
            .clickable { onClick() }
            .padding(horizontal = 13.dp, vertical = 8.dp)
    ) {
        Text(label, color = if (on) GoldInk else Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}
