package com.asadwebs.pdfspeed.scan

import android.graphics.Bitmap
import android.graphics.PointF
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfFloat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** OpenCV document-quad detector — replaces the old hand-rolled 480px
 *  luminance heuristic (Imaging.detectCornersLegacy) as the primary engine
 *  for BOTH the live camera analysis and the still-image Review detection.
 *
 *  Pipeline (validated offline on synthetic photo scenes, 7/7 — see
 *  validation/detector_test.py, which mirrors these steps exactly):
 *    scale to <=800px -> gray -> Gaussian blur 5x5 -> three edge sources
 *    (median-adaptive Canny, fixed low Canny 25/75, adaptive threshold)
 *    -> per source: morph close 3x3 x2 + dilate x1 -> external contours,
 *    top 6 by area -> approxPolyDP 0.02 -> convex 4-gons only ->
 *    validity gates (area fraction 0.08..0.99, corner angles 50..130 deg)
 *    -> score = areaFrac * (0.65 + 0.35 * rectangularity) -> best wins.
 *
 *  Throws when OpenCV itself cannot load, so callers can fall back to the
 *  legacy heuristic instead of losing detection entirely on a device where
 *  the native library fails. A null return means "ran fine, no document".
 *
 *  Every Mat created here is released before returning — the live analyzer
 *  calls this several times a second and native memory is not GC-managed. */
object DocDetector {

    class Result(val corners: Array<PointF>, val coverage: Float)

    @Volatile private var initTried = false
    @Volatile private var initOk = false

    private fun ensureInit(): Boolean {
        if (!initTried) {
            synchronized(this) {
                if (!initTried) {
                    initOk = try { OpenCVLoader.initLocal() } catch (t: Throwable) { false }
                    initTried = true
                }
            }
        }
        return initOk
    }

    fun detect(src: Bitmap): Result? {
        if (src.width < 40 || src.height < 40) return null
        if (!ensureInit()) throw IllegalStateException("OpenCV failed to initialise")
        val mats = mutableListOf<Mat>()
        fun <T : Mat> T.track(): T { mats.add(this); return this }
        try {
            val full = Mat().track()
            Utils.bitmapToMat(src, full)
            val scale = min(1.0, 800.0 / max(src.width, src.height))
            val work = if (scale < 1.0) {
                val r = Mat().track()
                Imgproc.resize(full, r, Size(src.width * scale, src.height * scale))
                r
            } else full
            val w = work.cols()
            val h = work.rows()
            val gray = Mat().track()
            Imgproc.cvtColor(work, gray, Imgproc.COLOR_RGBA2GRAY)
            val blur = Mat().track()
            Imgproc.GaussianBlur(gray, blur, Size(5.0, 5.0), 0.0)

            val med = medianOfGray(blur)
            var lo = max(0.0, 0.67 * med)
            var hi = min(255.0, 1.33 * med)
            if (hi - lo < 30.0) { lo = 50.0; hi = 150.0 }

            val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0)).track()
            val cands = mutableListOf<Cand>()
            val e1 = Mat().track(); Imgproc.Canny(blur, e1, lo, hi)
            collect(e1, kernel, w, h, mats, cands)
            val e2 = Mat().track(); Imgproc.Canny(blur, e2, 25.0, 75.0)
            collect(e2, kernel, w, h, mats, cands)
            val th = Mat().track()
            Imgproc.adaptiveThreshold(blur, th, 255.0, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                Imgproc.THRESH_BINARY_INV, 51, 10.0)
            collect(th, kernel, w, h, mats, cands)

            val best = cands.maxByOrNull { it.score } ?: return null
            val inv = 1.0 / scale
            val corners = Array(4) { i ->
                PointF(
                    (best.pts[i].x * inv / src.width).toFloat(),
                    (best.pts[i].y * inv / src.height).toFloat()
                )
            }
            return Result(corners, best.coverage)
        } finally {
            for (m in mats) try { m.release() } catch (t: Throwable) { }
        }
    }

    private class Cand(val pts: Array<Point>, val score: Float, val coverage: Float)

    private fun collect(edges: Mat, kernel: Mat, w: Int, h: Int, mats: MutableList<Mat>, out: MutableList<Cand>) {
        val closed = Mat(); mats.add(closed)
        Imgproc.morphologyEx(edges, closed, Imgproc.MORPH_CLOSE, kernel,
            Point(-1.0, -1.0), 2, Core.BORDER_CONSTANT, Imgproc.morphologyDefaultBorderValue())
        val dil = Mat(); mats.add(dil)
        Imgproc.dilate(closed, dil, kernel, Point(-1.0, -1.0), 1,
            Core.BORDER_CONSTANT, Imgproc.morphologyDefaultBorderValue())
        val contours = mutableListOf<MatOfPoint>()
        val hier = Mat(); mats.add(hier)
        Imgproc.findContours(dil, contours, hier, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        val top = contours.sortedByDescending { Imgproc.contourArea(it) }.take(6)
        for (c in top) {
            val c2f = MatOfPoint2f(*c.toArray()); mats.add(c2f)
            val peri = Imgproc.arcLength(c2f, true)
            val approx = MatOfPoint2f(); mats.add(approx)
            Imgproc.approxPolyDP(c2f, approx, 0.02 * peri, true)
            val raw = approx.toArray()
            if (raw.size != 4) continue
            val q = order(raw)
            val cand = evaluate(q, Imgproc.contourArea(c), w, h) ?: continue
            out.add(cand)
        }
        for (c in contours) mats.add(c)
    }

    /** TL, TR, BR, BL by the sum/difference rule. */
    private fun order(pts: Array<Point>): Array<Point> {
        val tl = pts.minByOrNull { it.x + it.y }!!
        val br = pts.maxByOrNull { it.x + it.y }!!
        val tr = pts.maxByOrNull { it.x - it.y }!!
        val bl = pts.minByOrNull { it.x - it.y }!!
        return arrayOf(tl, tr, br, bl)
    }

    private fun quadArea(q: Array<Point>): Double {
        var a = 0.0
        for (i in 0 until 4) {
            val p = q[i]; val r = q[(i + 1) % 4]
            a += p.x * r.y - r.x * p.y
        }
        return abs(a) / 2.0
    }

    private fun evaluate(q: Array<Point>, contourArea: Double, w: Int, h: Int): Cand? {
        val af = quadArea(q) / (w * h)
        if (af < 0.08 || af > 0.99) return null
        val mp = MatOfPoint(*q); val convex = Imgproc.isContourConvex(mp); mp.release()
        if (!convex) return null
        for (i in 0 until 4) {
            val a = q[i]; val b = q[(i + 1) % 4]; val c = q[(i + 2) % 4]
            val v1x = a.x - b.x; val v1y = a.y - b.y
            val v2x = c.x - b.x; val v2y = c.y - b.y
            val denom = hypot(v1x, v1y) * hypot(v2x, v2y)
            if (denom < 1e-6) return null
            val cos = ((v1x * v2x + v1y * v2y) / denom).coerceIn(-1.0, 1.0)
            val ang = Math.toDegrees(Math.acos(cos))
            if (ang < 50.0 || ang > 130.0) return null
        }
        var minX = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE
        var minY = Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
        for (p in q) { minX = min(minX, p.x); maxX = max(maxX, p.x); minY = min(minY, p.y); maxY = max(maxY, p.y) }
        val coverage = max((maxX - minX) / w, (maxY - minY) / h).toFloat()
        val qa = quadArea(q)
        val rectangularity = if (qa > 1.0) min(1.0, contourArea / qa) else 0.0
        val score = (af * (0.65 + 0.35 * rectangularity)).toFloat()
        return Cand(q, score, coverage)
    }

    private fun medianOfGray(m: Mat): Double {
        val hist = Mat()
        try {
            Imgproc.calcHist(listOf(m), MatOfInt(0), Mat(), hist, MatOfInt(256), MatOfFloat(0f, 256f))
            val buf = FloatArray(256)
            hist.get(0, 0, buf)
            val half = m.total() / 2.0
            var acc = 0.0
            for (i in 0..255) {
                acc += buf[i]
                if (acc >= half) return i.toDouble()
            }
            return 128.0
        } finally {
            hist.release()
        }
    }
}
