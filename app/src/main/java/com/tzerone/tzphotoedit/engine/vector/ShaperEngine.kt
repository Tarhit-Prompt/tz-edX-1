package com.tzerone.tzphotoedit.engine

import android.content.Context
import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import com.tzerone.tzphotoedit.model.AppDefaults
import com.tzerone.tzphotoedit.model.AppSettingsStore
import com.tzerone.tzphotoedit.model.BoundedShapeLabel
import com.tzerone.tzphotoedit.model.CanvasLayer
import com.tzerone.tzphotoedit.model.FillType
import com.tzerone.tzphotoedit.model.GradientFill
import com.tzerone.tzphotoedit.model.MediaImportHelper
import com.tzerone.tzphotoedit.model.ProjectState
import com.tzerone.tzphotoedit.model.RememberedShapeStyle
import com.tzerone.tzphotoedit.model.ShapeLayer
import com.tzerone.tzphotoedit.model.StrokeConfig
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class ShaperPoint(val x: Float, val y: Float)

/**
 * Ordered per UX spec:
 * 1. Line, 2. Square, 3. Circle, 4. Rounded Square, 5. Rectangle, 6. Rounded Rectangle,
 * 7. All remaining shapes.
 */
enum class RecognizedShaperKind(
    val displayName: String,
    val shapeLabel: BoundedShapeLabel,
    val forceSquare: Boolean = false,
    val defaultCornerRadius: Int = 0
) {
    LINE("Line", BoundedShapeLabel.LINE, forceSquare = false),
    SQUARE("Square", BoundedShapeLabel.RECT, forceSquare = true),
    CIRCLE("Circle", BoundedShapeLabel.OVAL, forceSquare = true),
    ROUNDED_SQUARE("Rounded Square", BoundedShapeLabel.RECT, forceSquare = true, defaultCornerRadius = 22),
    RECTANGLE("Rectangle", BoundedShapeLabel.RECT, forceSquare = false),
    ROUNDED_RECTANGLE("Rounded Rectangle", BoundedShapeLabel.RECT, forceSquare = false, defaultCornerRadius = 22),
    ELLIPSE("Ellipse", BoundedShapeLabel.OVAL, forceSquare = false),
    TRIANGLE("Triangle", BoundedShapeLabel.TRI1, forceSquare = false),
    RIGHT_TRIANGLE("Right Triangle", BoundedShapeLabel.TRI2, forceSquare = false),
    DIAMOND("Diamond", BoundedShapeLabel.DIAMOND, forceSquare = false),
    PENTAGON("Pentagon", BoundedShapeLabel.PENT, forceSquare = false),
    HEXAGON("Hexagon", BoundedShapeLabel.HEX, forceSquare = false),
    OCTAGON("Octagon", BoundedShapeLabel.OCT, forceSquare = false),
    STAR("Star", BoundedShapeLabel.STAR, forceSquare = false),
    HEART("Heart", BoundedShapeLabel.HEART, forceSquare = false),
    LIGHTNING("Lightning", BoundedShapeLabel.LIGHTNING, forceSquare = false),
    DROPLET("Droplet", BoundedShapeLabel.DROP, forceSquare = false),
    HALF_ARC("Half Arc", BoundedShapeLabel.ARC, forceSquare = false),
    ARROW("Arrow", BoundedShapeLabel.ARROW, forceSquare = false),
    DOUBLE_ARROW("Double Arrow", BoundedShapeLabel.DARROW, forceSquare = false),
    VERTICAL_ARROW("Vert Arrow", BoundedShapeLabel.VARROW, forceSquare = false),
    SPEECH_BUBBLE("Speech Bubble", BoundedShapeLabel.BUBBLE1, forceSquare = false),
    ROUND_BUBBLE("Round Bubble", BoundedShapeLabel.BUBBLE2, forceSquare = false),
    THOUGHT_BUBBLE("Thought", BoundedShapeLabel.BUBBLE3, forceSquare = false),
    RIBBON_BANNER("Banner", BoundedShapeLabel.EXIT, forceSquare = false),
    SIGNPOST("Signpost", BoundedShapeLabel.POST, forceSquare = false),
    CURVED_SIGN("Curved Sign", BoundedShapeLabel.CPOST, forceSquare = false)
}

sealed class ShaperGesture {
    data class Scribble(
        val minX: Float,
        val minY: Float,
        val maxX: Float,
        val maxY: Float
    ) : ShaperGesture()

    data class Recognized(
        val kind: RecognizedShaperKind,
        val cx: Float,
        val cy: Float,
        val width: Float,
        val height: Float,
        val isOpenStroke: Boolean,
        val rotationDeg: Float = 0f,
        val cornerRadius: Int = kind.defaultCornerRadius,
        val confidence: Float = 1f
    ) : ShaperGesture()

    data class OpenStroke(
        val minX: Float,
        val minY: Float,
        val maxX: Float,
        val maxY: Float
    ) : ShaperGesture()
}

data class ShaperExecutionResult(
    val project: ProjectState,
    val selectedLayerIds: Set<String>,
    val statusMessage: String,
    val isShapeCreation: Boolean = false
)

/**
 * Adobe Illustrator-style Shaper Engine:
 * - Smooths, resamples, and normalizes freehand strokes (invariant to size, position,
 *   start point, and CW/CCW direction).
 * - Combines geometric feature discriminators (closure, corners, right angles, curvature,
 *   corner roundness, radial peak/valley alternation, symmetry) with a pure-Kotlin $P-style
 *   point-cloud template matcher for accurate heart, star, lightning, triangle, polygon,
 *   rounded vs. sharp square/rectangle, circle/ellipse, arc, arrow, and bubble recognition.
 * - Snaps near-horizontal / near-vertical lines and preserves diagonal line angles.
 * - Falls back to OpenStroke when confidence is low instead of forcing a wrong shape.
 * - Detects scribble gestures to remove/punch overlapping shapes.
 * - Applies RememberedShapeStyle / AppDefaults (white fill, black 3px stroke by default).
 */
object ShaperEngine {

    private const val CLOUD_SAMPLE_COUNT = 48
    private const val MAX_INPUT_POINTS = 600
    private const val MIN_TEMPLATE_CONFIDENCE = 0.48f
    private const val ANGLE_SNAP_TOLERANCE_DEG = 8f

    /**
     * Multi-stroke convenience wrapper: joins quick consecutive strokes (e.g. two-stroke heart,
     * arrow shaft + head, or triangle edges) when their endpoints lie close together.
     */
    fun analyzeMultiStroke(strokes: List<List<ShaperPoint>>): ShaperGesture? {
        val valid = strokes.filter { it.size >= 2 }
        if (valid.isEmpty()) return null
        if (valid.size == 1) return analyzeStroke(valid.first())
        val combined = ArrayList<ShaperPoint>()
        for (s in valid) {
            combined.addAll(s)
        }
        return analyzeStroke(combined)
    }

    fun analyzeStroke(rawPoints: List<ShaperPoint>): ShaperGesture? {
        if (rawPoints.size < 2) return null
        val sanitized = rawPoints.filter { it.x.isFinite() && it.y.isFinite() }
        if (sanitized.size < 2) return null

        val capped = if (sanitized.size > MAX_INPUT_POINTS) {
            val step = sanitized.size.toFloat() / MAX_INPUT_POINTS
            List(MAX_INPUT_POINTS) { idx -> sanitized[(idx * step).toInt().coerceAtMost(sanitized.lastIndex)] }
        } else sanitized

        val filtered = resampleAndFilter(capped, minStep = 3.5f)
        if (filtered.size < 2) return null
        val pts = smoothStroke(filtered, passes = 2)

        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        var totalLen = 0f

        for (i in filtered.indices) {
            val p = filtered[i]
            if (p.x < minX) minX = p.x
            if (p.y < minY) minY = p.y
            if (p.x > maxX) maxX = p.x
            if (p.y > maxY) maxY = p.y
            if (i > 0) {
                totalLen += hypot(p.x - filtered[i - 1].x, p.y - filtered[i - 1].y)
            }
        }

        val w = (maxX - minX).coerceAtLeast(1f)
        val h = (maxY - minY).coerceAtLeast(1f)
        val diag = hypot(w, h).coerceAtLeast(1f)
        if (diag < 18f || totalLen < 18f) return null

        val start = pts.first()
        val end = pts.last()
        val endDist = hypot(end.x - start.x, end.y - start.y)

        // 1. Scribble detection: chaotic dense back-and-forth (never swallow lightning/stars)
        val reversals = countDirectionReversals(filtered, stepDist = max(8f, diag * 0.06f))
        if (reversals >= 6 && totalLen > diag * 2.65f) {
            return ShaperGesture.Scribble(minX, minY, maxX, maxY)
        }

        val isClosed = endDist <= diag * 0.50f && totalLen >= diag * 1.48f
        val cx = (minX + maxX) * 0.5f
        val cy = (minY + maxY) * 0.5f

        // 2. Open stroke handling: lightning, straight line (with angle snapping), half arc, arrow
        if (!isClosed) {
            // Open zigzag lightning bolt (check on unsmoothed filtered points before line check)
            if (isOpenLightningGesture(filtered, w, h, diag, reversals)) {
                return ShaperGesture.Recognized(
                    kind = RecognizedShaperKind.LIGHTNING,
                    cx = cx,
                    cy = cy,
                    width = max(w, h * 0.55f).coerceAtLeast(36f),
                    height = h.coerceAtLeast(48f),
                    isOpenStroke = true,
                    confidence = 0.82f
                )
            }
            val maxPerpDist = maxPerpendicularDistance(filtered, start, end)
            if (endDist > diag * 0.65f && maxPerpDist <= diag * 0.14f) {
                val rawAngle = (atan2((end.y - start.y).toDouble(), (end.x - start.x).toDouble()) * 180.0 / PI).toFloat()
                val snappedAngle = snapLineAngle(rawAngle)
                val lineLen = hypot(end.x - start.x, end.y - start.y).coerceAtLeast(24f)
                val isAxisSnappedH = abs(snappedAngle) < 0.1f || abs(abs(snappedAngle) - 180f) < 0.1f
                val isAxisSnappedV = abs(abs(snappedAngle) - 90f) < 0.1f
                val finalRot = if (isAxisSnappedH) 0f else snappedAngle
                return ShaperGesture.Recognized(
                    kind = RecognizedShaperKind.LINE,
                    cx = cx,
                    cy = cy,
                    width = if (isAxisSnappedV) lineLen else lineLen,
                    height = 4f,
                    isOpenStroke = true,
                    rotationDeg = finalRot,
                    confidence = (1f - (maxPerpDist / (diag * 0.18f))).coerceIn(0.6f, 1f)
                )
            }
            // Half arc: smooth open arch with endpoints near same vertical/horizontal baseline
            if (isHalfArcGesture(pts, minX, minY, maxX, maxY, w, h, endDist, diag)) {
                return ShaperGesture.Recognized(
                    kind = RecognizedShaperKind.HALF_ARC,
                    cx = cx,
                    cy = cy,
                    width = w.coerceAtLeast(48f),
                    height = h.coerceAtLeast(32f),
                    isOpenStroke = true,
                    confidence = 0.85f
                )
            }
            // Single-stroke open arrow (shaft + arrowhead tip drawn in one motion)
            val openArrow = detectOpenArrowGesture(pts, w, h, diag)
            if (openArrow != null) {
                return ShaperGesture.Recognized(
                    kind = openArrow,
                    cx = cx,
                    cy = cy,
                    width = w.coerceAtLeast(42f),
                    height = h.coerceAtLeast(28f),
                    isOpenStroke = true,
                    confidence = 0.78f
                )
            }
            return ShaperGesture.OpenStroke(minX, minY, maxX, maxY)
        }

        // 3. Closed shape recognition: geometric metrics + $P-style template matching
        val rx = (w * 0.5f).coerceAtLeast(1f)
        val ry = (h * 0.5f).coerceAtLeast(1f)
        val aspect = min(w, h) / max(w, h)

        val normRadii = FloatArray(pts.size)
        var normSum = 0f
        var rectSqSum = 0f
        var ellSqSum = 0f
        for (i in pts.indices) {
            val p = pts[i]
            val nx = (p.x - cx) / rx
            val ny = (p.y - cy) / ry
            val nr = hypot(nx, ny)
            normRadii[i] = nr
            normSum += nr

            val dxEdge = min(abs(p.x - minX) / rx, abs(p.x - maxX) / rx)
            val dyEdge = min(abs(p.y - minY) / ry, abs(p.y - maxY) / ry)
            val dRect = min(dxEdge, dyEdge)
            rectSqSum += dRect * dRect

            val dEll = abs(nr - 1f)
            ellSqSum += dEll * dEll
        }
        val normMean = (normSum / pts.size).coerceAtLeast(0.001f)
        var normVar = 0f
        for (r in normRadii) {
            val d = r - normMean
            normVar += d * d
        }
        val normCv = sqrt(normVar / pts.size) / normMean
        val rectErr = sqrt(rectSqSum / pts.size)
        val ellErr = sqrt(ellSqSum / pts.size)

        val polyArea = polygonArea(pts)
        val areaRatio = polyArea / max(1f, w * h)

        val simplified = simplifyClosedPolygon(pts, epsilon = diag * 0.062f, diag = diag)
        val cornerCount = simplified.size
        val simpArea = polygonArea(simplified).coerceAtLeast(1f)
        val triRatio = if (cornerCount >= 3) maxTriangleArea(simplified) / simpArea else 0f

        // Detect rounded corners on square/rectangle-like contours
        val cornerRoundness = estimateCornerRoundness(filtered, minX, minY, maxX, maxY, w, h)

        // Special closed shape geometric checks (Heart, Droplet, Thought/Speech Bubbles, Banner, Signpost, Arrows, Lightning)
        val specialKind = detectSpecialClosedShape(
            pts, simplified, minX, minY, maxX, maxY, cx, cy, w, h, diag, aspect, areaRatio, normCv, rectErr, ellErr
        )
        if (specialKind != null) {
            val finalW = if (specialKind.forceSquare) (w + h) * 0.5f else w
            val finalH = if (specialKind.forceSquare) finalW else h
            return ShaperGesture.Recognized(
                kind = specialKind,
                cx = cx,
                cy = cy,
                width = finalW,
                height = finalH,
                isOpenStroke = false,
                confidence = 0.88f
            )
        }

        // Upgraded Star check: detect 4-6 periodic radial peaks & valleys directly on smoothed contour
        if (detectStarRadialProfile(pts, cx, cy, normCv, cornerCount, simplified)) {
            val size = max(w, h)
            return ShaperGesture.Recognized(
                kind = RecognizedShaperKind.STAR,
                cx = cx,
                cy = cy,
                width = size,
                height = size,
                isOpenStroke = false,
                confidence = 0.90f
            )
        }

        // Geometric classification with rounded vs. sharp square/rectangle awareness
        val geomCandidate: Pair<RecognizedShaperKind, Float> = when {
            cornerCount == 3 -> {
                if (isRightTriangle(simplified)) RecognizedShaperKind.RIGHT_TRIANGLE to 0.90f
                else RecognizedShaperKind.TRIANGLE to 0.90f
            }
            cornerCount == 4 -> {
                if (isDiamondOrientation(simplified, cx, cy, w, h) && areaRatio < 0.65f) {
                    RecognizedShaperKind.DIAMOND to 0.90f
                } else if (areaRatio < 0.62f && triRatio >= 0.87f && rectErr > 0.14f) {
                    RecognizedShaperKind.TRIANGLE to 0.84f
                } else {
                    pickRectOrRounded(aspect, cornerRoundness) to 0.88f
                }
            }
            cornerCount in 5..6 && areaRatio < 0.62f && triRatio >= 0.86f && rectErr > 0.14f -> {
                RecognizedShaperKind.TRIANGLE to 0.82f
            }
            rectErr < ellErr * 0.92f && areaRatio >= 0.76f -> {
                pickRectOrRounded(aspect, cornerRoundness) to 0.86f
            }
            normCv < 0.14f && ellErr <= rectErr * 1.15f -> {
                (if (aspect >= 0.80f) RecognizedShaperKind.CIRCLE else RecognizedShaperKind.ELLIPSE) to 0.88f
            }
            cornerCount == 5 -> RecognizedShaperKind.PENTAGON to 0.80f
            cornerCount == 6 -> RecognizedShaperKind.HEXAGON to 0.80f
            cornerCount in 7..8 -> {
                if (normCv < 0.15f && ellErr < rectErr) {
                    (if (aspect >= 0.80f) RecognizedShaperKind.CIRCLE else RecognizedShaperKind.ELLIPSE) to 0.84f
                } else {
                    RecognizedShaperKind.OCTAGON to 0.78f
                }
            }
            else -> {
                if (normCv < 0.18f && ellErr <= rectErr) {
                    (if (aspect >= 0.80f) RecognizedShaperKind.CIRCLE else RecognizedShaperKind.ELLIPSE) to 0.74f
                } else if (areaRatio >= 0.68f) {
                    pickRectOrRounded(aspect, cornerRoundness) to 0.68f
                } else {
                    // Use $P point-cloud template matcher for ambiguous/imperfect shapes (e.g. rough heart, star, lightning)
                    val matched = ShaperTemplateMatcher.matchClosed(pts)
                    if (matched != null && matched.second >= MIN_TEMPLATE_CONFIDENCE) {
                        matched
                    } else {
                        return ShaperGesture.OpenStroke(minX, minY, maxX, maxY)
                    }
                }
            }
        }

        val (kind, confidence) = geomCandidate
        if (confidence < MIN_TEMPLATE_CONFIDENCE) {
            return ShaperGesture.OpenStroke(minX, minY, maxX, maxY)
        }
        val finalW = if (kind.forceSquare) (w + h) * 0.5f else w
        val finalH = if (kind.forceSquare) finalW else h
        return ShaperGesture.Recognized(
            kind = kind,
            cx = cx,
            cy = cy,
            width = finalW,
            height = finalH,
            isOpenStroke = false,
            cornerRadius = kind.defaultCornerRadius,
            confidence = confidence
        )
    }

    private fun pickRectOrRounded(aspect: Float, cornerRoundness: Float): RecognizedShaperKind {
        val isSquare = aspect >= 0.82f
        val isRounded = cornerRoundness >= 0.52f
        return when {
            isSquare && isRounded -> RecognizedShaperKind.ROUNDED_SQUARE
            isSquare -> RecognizedShaperKind.SQUARE
            isRounded -> RecognizedShaperKind.ROUNDED_RECTANGLE
            else -> RecognizedShaperKind.RECTANGLE
        }
    }

    /**
     * Estimates how rounded the 4 bounding-box corners of a closed contour are.
     * 0f = sharp corners reach all the way into the bounding-box corners;
     * 1f = corners pull significantly inward along rounded arcs.
     */
    private fun estimateCornerRoundness(
        pts: List<ShaperPoint>,
        minX: Float,
        minY: Float,
        maxX: Float,
        maxY: Float,
        w: Float,
        h: Float
    ): Float {
        if (pts.size < 4) return 0f
        val ring = if (pts.size > 4 && hypot(pts.first().x - pts.last().x, pts.first().y - pts.last().y) < 4f) {
            pts.subList(0, pts.size - 1)
        } else {
            pts
        }
        val n = ring.size
        if (n < 4) return 0f
        val safeW = w.coerceAtLeast(1f)
        val safeH = h.coerceAtLeast(1f)
        val normDiag = hypot(1f, 1f)
        val corners = arrayOf(
            ShaperPoint(minX, minY),
            ShaperPoint(maxX, minY),
            ShaperPoint(maxX, maxY),
            ShaperPoint(minX, maxY)
        )
        var roundedCorners = 0
        var sharpCorners = 0
        var sumInset = 0f
        for (corner in corners) {
            var minDist = Float.MAX_VALUE
            var bestIdx = 0
            for (i in 0 until n) {
                val p = ring[i]
                val d = hypot((p.x - corner.x) / safeW, (p.y - corner.y) / safeH)
                if (d < minDist) {
                    minDist = d
                    bestIdx = i
                }
            }
            var maxTurnDeg = 0f
            for (off in -2..2) {
                val idx = (bestIdx + off + n) % n
                val prev = ring[(idx - 1 + n) % n]
                val curr = ring[idx]
                val next = ring[(idx + 1) % n]
                val v1x = curr.x - prev.x
                val v1y = curr.y - prev.y
                val v2x = next.x - curr.x
                val v2y = next.y - curr.y
                val m1 = hypot(v1x, v1y)
                val m2 = hypot(v2x, v2y)
                if (m1 > 1e-4f && m2 > 1e-4f) {
                    val dot = ((v1x * v2x + v1y * v2y) / (m1 * m2)).coerceIn(-1f, 1f)
                    val deg = (acos(dot.toDouble()) * 180.0 / PI).toFloat()
                    if (deg > maxTurnDeg) maxTurnDeg = deg
                }
            }
            val frac = (minDist / normDiag).coerceIn(0f, 1f)
            if (maxTurnDeg >= 55f) {
                sharpCorners++
            } else if (frac >= 0.040f) {
                roundedCorners++
            }
            sumInset += frac
        }
        val avgInset = sumInset / 4f
        // Bowed/sharp/crooked rects have sharp corner kinks (~69-94 deg), whereas rounded rects curve smoothly (~15-30 deg/step).
        if (sharpCorners >= 2 || roundedCorners < 3) return 0f
        return ((avgInset - 0.032f) / 0.040f).coerceIn(0f, 1f)
    }

    private fun snapLineAngle(angleDeg: Float): Float {
        val targets = floatArrayOf(0f, 90f, 180f, -90f, -180f)
        for (t in targets) {
            if (abs(angleDeg - t) <= ANGLE_SNAP_TOLERANCE_DEG) {
                return if (t == -180f) 180f else t
            }
        }
        return angleDeg
    }

    fun executeShaperStroke(
        context: Context,
        project: ProjectState,
        rawPoints: List<PointF>,
        defaultFillColor: Int = AppDefaults.DEFAULT_SHAPE_FILL_COLOR,
        fillEnabledOverride: Boolean? = null,
        strokeEnabledOverride: Boolean? = null,
        strokeColorOverride: Int? = null,
        strokeWidthOverride: Float? = null
    ): ShaperExecutionResult? {
        if (rawPoints.size < 2) return null
        val shaperPts = rawPoints.map { ShaperPoint(it.x, it.y) }
        val gesture = analyzeStroke(shaperPts) ?: return null

        val strokeRect = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (p in rawPoints) {
            if (p.x < strokeRect.left) strokeRect.left = p.x
            if (p.y < strokeRect.top) strokeRect.top = p.y
            if (p.x > strokeRect.right) strokeRect.right = p.x
            if (p.y > strokeRect.bottom) strokeRect.bottom = p.y
        }
        strokeRect.inset(-10f, -10f)

        val touchedLayers = findLayersTouchedByStroke(project, rawPoints, strokeRect)

        // Case 1: Scribble -> punch/remove overlapping areas or scribbled shapes
        if (gesture is ShaperGesture.Scribble) {
            if (touchedLayers.isEmpty()) return null
            if (touchedLayers.size >= 2) {
                val ids = touchedLayers.mapTo(LinkedHashSet()) { it.id }
                val intersectRes = VectorBooleanEngine.executeBooleanOp(context, project, ids, VectorBooleanOp.INTERSECT)
                if (intersectRes != null) {
                    val exclRes = VectorBooleanEngine.executeBooleanOp(context, project, ids, VectorBooleanOp.EXCLUDE)
                    val exclId = exclRes?.second
                    if (exclRes != null && exclId != null) {
                        return ShaperExecutionResult(
                            project = exclRes.first,
                            selectedLayerIds = setOf(exclId),
                            statusMessage = "Removed overlapping area",
                            isShapeCreation = false
                        )
                    }
                }
            }
            val removeIds = touchedLayers.mapTo(HashSet()) { it.id }
            val remaining = project.layers.filterNot { it.id in removeIds }
            return ShaperExecutionResult(
                project = project.copy(layers = remaining),
                selectedLayerIds = emptySet(),
                statusMessage = if (removeIds.size == 1) "Removed shape" else "Removed ${removeIds.size} shapes",
                isShapeCreation = false
            )
        }

        // Case 2: Open stroke (or line) drawn across 2+ overlapping shapes -> Merge (Unite)
        val isOpen = gesture is ShaperGesture.OpenStroke || (gesture is ShaperGesture.Recognized && gesture.isOpenStroke)
        if (isOpen && touchedLayers.size >= 2) {
            val ids = touchedLayers.mapTo(LinkedHashSet()) { it.id }
            val uniteRes = VectorBooleanEngine.executeBooleanOp(context, project, ids, VectorBooleanOp.UNITE)
            val uniteId = uniteRes?.second
            if (uniteRes != null && uniteId != null) {
                return ShaperExecutionResult(
                    project = uniteRes.first,
                    selectedLayerIds = setOf(uniteId),
                    statusMessage = "Merged ${touchedLayers.size} shapes",
                    isShapeCreation = false
                )
            }
        }

        // Case 3: Recognized geometric shape -> insert editable ShapeLayer with remembered style
        if (gesture is ShaperGesture.Recognized) {
            val remembered = runCatching { AppSettingsStore.getRememberedShapeStyle(context) }
                .getOrDefault(RememberedShapeStyle(fillColor = defaultFillColor))
            val newId = "shape_${System.currentTimeMillis()}_${MediaImportHelper.nextSequenceId()}"
            val isLine = gesture.kind == RecognizedShaperKind.LINE
            val effFillOn = !isLine && (fillEnabledOverride ?: (remembered.fillType != FillType.NONE))
            val effStrokeOn = if (isLine) true else (strokeEnabledOverride ?: remembered.strokeEnabled)
            val effStrokeColor = strokeColorOverride ?: (if (remembered.strokeEnabled) remembered.strokeColor else AppDefaults.DEFAULT_STROKE_COLOR)
            val effStrokeWidth = (strokeWidthOverride ?: remembered.strokeWidth).coerceAtLeast(1f)
            val strokeCfg = StrokeConfig(
                enabled = effStrokeOn,
                color = effStrokeColor,
                width = effStrokeWidth,
                fillType = FillType.COLOR,
                joinStyle = 2,
                capStyle = 0
            )
            val cr = gesture.cornerRadius.coerceIn(0, 100)
            val newLayer = ShapeLayer(
                id = newId,
                name = gesture.kind.displayName,
                x = gesture.cx,
                y = gesture.cy,
                width = gesture.width.coerceAtLeast(36f),
                height = if (isLine) 4f else gesture.height.coerceAtLeast(36f),
                rotation = gesture.rotationDeg,
                shapeLabel = gesture.kind.shapeLabel,
                cornerRadius = cr,
                cornerRadii = if (cr > 0) listOf(cr.toFloat(), cr.toFloat(), cr.toFloat(), cr.toFloat()) else null,
                fillType = if (!effFillOn) FillType.NONE else if (fillEnabledOverride == true) FillType.COLOR else remembered.fillType,
                colorEnabled = effFillOn,
                color = if (fillEnabledOverride == true || remembered.fillType == FillType.NONE) defaultFillColor else remembered.fillColor,
                gradient = remembered.fillGradient ?: GradientFill(),
                fillOpacity = if (!effFillOn) 0 else 100,
                stroke = strokeCfg
            )
            return ShaperExecutionResult(
                project = project.copy(layers = project.layers + newLayer),
                selectedLayerIds = setOf(newId),
                statusMessage = "Created ${gesture.kind.displayName}",
                isShapeCreation = true
            )
        }

        return null
    }

    fun insertTemplateShape(
        project: ProjectState,
        kind: RecognizedShaperKind,
        defaultFillColor: Int = AppDefaults.DEFAULT_SHAPE_FILL_COLOR,
        context: Context? = null,
        fillEnabledOverride: Boolean? = null,
        strokeEnabledOverride: Boolean? = null,
        strokeColorOverride: Int? = null,
        strokeWidthOverride: Float? = null
    ): ShaperExecutionResult {
        val ab = project.activeArtboard()
        val baseDim = min(ab.width, ab.height).toFloat().coerceAtLeast(180f)
        val size = (baseDim * 0.34f).coerceIn(110f, 420f)
        val w = when (kind) {
            RecognizedShaperKind.RECTANGLE,
            RecognizedShaperKind.ROUNDED_RECTANGLE,
            RecognizedShaperKind.ARROW,
            RecognizedShaperKind.DOUBLE_ARROW,
            RecognizedShaperKind.RIBBON_BANNER,
            RecognizedShaperKind.SIGNPOST,
            RecognizedShaperKind.CURVED_SIGN,
            RecognizedShaperKind.LINE -> size * 1.35f
            RecognizedShaperKind.VERTICAL_ARROW -> size * 0.65f
            else -> size
        }
        val h = when (kind) {
            RecognizedShaperKind.LINE -> 4f
            RecognizedShaperKind.RIBBON_BANNER,
            RecognizedShaperKind.SIGNPOST,
            RecognizedShaperKind.CURVED_SIGN,
            RecognizedShaperKind.ARROW,
            RecognizedShaperKind.DOUBLE_ARROW -> size * 0.62f
            RecognizedShaperKind.VERTICAL_ARROW -> size * 1.25f
            else -> size
        }
        val remembered = context?.let {
            runCatching { AppSettingsStore.getRememberedShapeStyle(it) }.getOrNull()
        } ?: RememberedShapeStyle(fillColor = defaultFillColor)
        val newId = "shape_${System.currentTimeMillis()}_${MediaImportHelper.nextSequenceId()}"
        val isLine = kind == RecognizedShaperKind.LINE
        val effFillOn = !isLine && (fillEnabledOverride ?: (remembered.fillType != FillType.NONE))
        val effStrokeOn = if (isLine) true else (strokeEnabledOverride ?: remembered.strokeEnabled)
        val effStrokeColor = strokeColorOverride ?: (if (remembered.strokeEnabled) remembered.strokeColor else AppDefaults.DEFAULT_STROKE_COLOR)
        val effStrokeWidth = (strokeWidthOverride ?: remembered.strokeWidth).coerceAtLeast(1f)
        val cr = kind.defaultCornerRadius.coerceIn(0, 100)
        val strokeCfg = StrokeConfig(
            enabled = effStrokeOn,
            color = effStrokeColor,
            width = effStrokeWidth,
            fillType = FillType.COLOR,
            joinStyle = 2,
            capStyle = 0
        )
        val newLayer = ShapeLayer(
            id = newId,
            name = kind.displayName,
            x = ab.x + ab.width * 0.5f,
            y = ab.y + ab.height * 0.5f,
            width = w,
            height = h,
            shapeLabel = kind.shapeLabel,
            cornerRadius = cr,
            cornerRadii = if (cr > 0) listOf(cr.toFloat(), cr.toFloat(), cr.toFloat(), cr.toFloat()) else null,
            fillType = if (!effFillOn) FillType.NONE else if (fillEnabledOverride == true) FillType.COLOR else remembered.fillType,
            colorEnabled = effFillOn,
            color = if (fillEnabledOverride == true || remembered.fillType == FillType.NONE) defaultFillColor else remembered.fillColor,
            gradient = remembered.fillGradient ?: GradientFill(),
            fillOpacity = if (!effFillOn) 0 else 100,
            stroke = strokeCfg
        )
        return ShaperExecutionResult(
            project = project.copy(layers = project.layers + newLayer),
            selectedLayerIds = setOf(newId),
            statusMessage = "Added ${kind.displayName}",
            isShapeCreation = true
        )
    }

    private fun findLayersTouchedByStroke(
        project: ProjectState,
        strokePoints: List<PointF>,
        strokeRect: RectF
    ): List<CanvasLayer> {
        val candidates = project.layers.filter { !it.hidden && !it.locked && VectorBooleanEngine.isBooleanSupported(it) }
        val touched = ArrayList<CanvasLayer>()
        for (layer in candidates) {
            val aabb = MultiSelectAndArtboardMath.computeLayerAabb(layer)
            val overlaps = strokeRect.left <= aabb.right && strokeRect.right >= aabb.left &&
                strokeRect.top <= aabb.bottom && strokeRect.bottom >= aabb.top
            if (!overlaps) continue
            val hitAny = strokePoints.any { pt -> pt.x in aabb.left..aabb.right && pt.y in aabb.top..aabb.bottom }
            if (hitAny) touched.add(layer)
        }
        return touched
    }

    private fun resampleAndFilter(points: List<ShaperPoint>, minStep: Float): List<ShaperPoint> {
        if (points.size <= 2) return points
        val out = ArrayList<ShaperPoint>(points.size)
        out.add(points.first())
        for (i in 1 until points.size - 1) {
            val prev = out.last()
            val cur = points[i]
            if (hypot(cur.x - prev.x, cur.y - prev.y) >= minStep) {
                out.add(cur)
            }
        }
        out.add(points.last())
        return out
    }

    internal fun resampleUniform(points: List<ShaperPoint>, targetCount: Int = CLOUD_SAMPLE_COUNT): List<ShaperPoint> {
        if (points.size < 2 || targetCount < 2) return points
        var total = 0f
        for (i in 1 until points.size) {
            total += hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y)
        }
        if (total < 1e-4f) return List(targetCount) { points.first() }
        val step = total / (targetCount - 1)
        val out = ArrayList<ShaperPoint>(targetCount)
        out.add(points.first())
        var acc = 0f
        var i = 1
        val work = points.toMutableList()
        while (i < work.size) {
            val prev = work[i - 1]
            val cur = work[i]
            val d = hypot(cur.x - prev.x, cur.y - prev.y)
            if (acc + d >= step && d > 1e-5f) {
                val t = ((step - acc) / d).coerceIn(0f, 1f)
                val q = ShaperPoint(prev.x + t * (cur.x - prev.x), prev.y + t * (cur.y - prev.y))
                out.add(q)
                work.add(i, q)
                acc = 0f
                i++
                if (out.size >= targetCount) break
            } else {
                acc += d
                i++
            }
        }
        while (out.size < targetCount) out.add(points.last())
        return out
    }

    private fun smoothStroke(points: List<ShaperPoint>, passes: Int): List<ShaperPoint> {
        if (points.size < 5 || passes <= 0) return points
        var cur = points
        repeat(passes) {
            val next = ArrayList<ShaperPoint>(cur.size)
            next.add(cur.first())
            for (i in 1 until cur.size - 1) {
                val p0 = cur[i - 1]
                val p1 = cur[i]
                val p2 = cur[i + 1]
                next.add(
                    ShaperPoint(
                        x = 0.22f * p0.x + 0.56f * p1.x + 0.22f * p2.x,
                        y = 0.22f * p0.y + 0.56f * p1.y + 0.22f * p2.y
                    )
                )
            }
            next.add(cur.last())
            cur = next
        }
        return cur
    }

    private fun countDirectionReversals(pts: List<ShaperPoint>, stepDist: Float): Int {
        val sparse = resampleAndFilter(pts, stepDist)
        if (sparse.size < 3) return 0
        var reversals = 0
        var prevDx = sparse[1].x - sparse[0].x
        var prevDy = sparse[1].y - sparse[0].y
        var prevLen = hypot(prevDx, prevDy).coerceAtLeast(0.001f)
        for (i in 2 until sparse.size) {
            val dx = sparse[i].x - sparse[i - 1].x
            val dy = sparse[i].y - sparse[i - 1].y
            val len = hypot(dx, dy).coerceAtLeast(0.001f)
            val dot = (prevDx * dx + prevDy * dy) / (prevLen * len)
            if (dot < -0.25f) {
                reversals++
            }
            prevDx = dx
            prevDy = dy
            prevLen = len
        }
        return reversals
    }

    private fun maxPerpendicularDistance(pts: List<ShaperPoint>, a: ShaperPoint, b: ShaperPoint): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val len = hypot(dx, dy).coerceAtLeast(0.001f)
        var maxD = 0f
        for (p in pts) {
            val d = abs(dy * p.x - dx * p.y + b.x * a.y - b.y * a.x) / len
            if (d > maxD) maxD = d
        }
        return maxD
    }

    private fun polygonArea(pts: List<ShaperPoint>): Float {
        if (pts.size < 3) return 0f
        var sum = 0f
        val n = pts.size
        for (i in 0 until n) {
            val p1 = pts[i]
            val p2 = pts[(i + 1) % n]
            sum += p1.x * p2.y - p2.x * p1.y
        }
        return abs(sum) * 0.5f
    }

    private fun maxTriangleArea(pts: List<ShaperPoint>): Float {
        val n = pts.size
        if (n < 3) return 0f
        var best = 0f
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                for (k in j + 1 until n) {
                    val a = polygonArea(listOf(pts[i], pts[j], pts[k]))
                    if (a > best) best = a
                }
            }
        }
        return best
    }

    private fun simplifyClosedPolygon(pts: List<ShaperPoint>, epsilon: Float, diag: Float): List<ShaperPoint> {
        if (pts.size <= 4) return pts
        var sumX = 0f
        var sumY = 0f
        for (p in pts) {
            sumX += p.x
            sumY += p.y
        }
        val cx = sumX / pts.size
        val cy = sumY / pts.size
        var farIdx = 0
        var farDist = -1f
        for (i in pts.indices) {
            val d = hypot(pts[i].x - cx, pts[i].y - cy)
            if (d > farDist) {
                farDist = d
                farIdx = i
            }
        }
        val reordered = ArrayList<ShaperPoint>(pts.size + 1)
        for (i in pts.indices) {
            reordered.add(pts[(farIdx + i) % pts.size])
        }
        reordered.add(pts[farIdx])

        val simplified = rdp(reordered, epsilon)
        val cleaned = if (simplified.size > 3 && hypot(
                simplified.last().x - simplified.first().x,
                simplified.last().y - simplified.first().y
            ) < epsilon * 1.5f
        ) {
            simplified.dropLast(1)
        } else {
            simplified
        }

        val minVertexDist = diag * 0.11f
        val merged = ArrayList<ShaperPoint>(cleaned.size)
        for (p in cleaned) {
            if (merged.isEmpty() || hypot(p.x - merged.last().x, p.y - merged.last().y) >= minVertexDist) {
                merged.add(p)
            }
        }
        if (merged.size > 3 && hypot(merged.last().x - merged.first().x, merged.last().y - merged.first().y) < minVertexDist) {
            merged.removeAt(merged.lastIndex)
        }

        val cur = merged.toMutableList()
        while (cur.size > 3) {
            val n = cur.size
            var bestDot = -2f
            var bestIdx = -1
            for (i in 0 until n) {
                val prev = cur[(i - 1 + n) % n]
                val curr = cur[i]
                val next = cur[(i + 1) % n]
                val v1x = curr.x - prev.x
                val v1y = curr.y - prev.y
                val v2x = next.x - curr.x
                val v2y = next.y - curr.y
                val l1 = hypot(v1x, v1y).coerceAtLeast(0.001f)
                val l2 = hypot(v2x, v2y).coerceAtLeast(0.001f)
                val dot = (v1x * v2x + v1y * v2y) / (l1 * l2)
                if (dot > 0.88f && dot > bestDot) {
                    bestDot = dot
                    bestIdx = i
                }
            }
            if (bestIdx >= 0) {
                cur.removeAt(bestIdx)
            } else {
                break
            }
        }
        return if (cur.size >= 3) cur else cleaned
    }

    private fun rdp(pts: List<ShaperPoint>, epsilon: Float): List<ShaperPoint> {
        if (pts.size < 3) return pts
        val start = pts.first()
        val end = pts.last()
        var maxDist = 0f
        var maxIdx = 0
        for (i in 1 until pts.size - 1) {
            val d = pointToSegmentDist(pts[i], start, end)
            if (d > maxDist) {
                maxDist = d
                maxIdx = i
            }
        }
        return if (maxDist > epsilon) {
            val left = rdp(pts.subList(0, maxIdx + 1), epsilon)
            val right = rdp(pts.subList(maxIdx, pts.size), epsilon)
            left.dropLast(1) + right
        } else {
            listOf(start, end)
        }
    }

    private fun pointToSegmentDist(p: ShaperPoint, a: ShaperPoint, b: ShaperPoint): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-6f) return hypot(p.x - a.x, p.y - a.y)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lenSq).coerceIn(0f, 1f)
        val px = a.x + t * dx
        val py = a.y + t * dy
        return hypot(p.x - px, p.y - py)
    }

    private fun isDiamondOrientation(
        corners: List<ShaperPoint>,
        cx: Float,
        cy: Float,
        w: Float,
        h: Float
    ): Boolean {
        if (corners.size != 4) return false
        var axisAlignedMidpoints = 0
        val tolX = w * 0.18f
        val tolY = h * 0.18f
        for (c in corners) {
            if (abs(c.x - cx) <= tolX || abs(c.y - cy) <= tolY) {
                axisAlignedMidpoints++
            }
        }
        return axisAlignedMidpoints >= 3
    }

    private fun isRightTriangle(corners: List<ShaperPoint>): Boolean {
        if (corners.size != 3) return false
        for (i in 0 until 3) {
            val prev = corners[(i + 2) % 3]
            val curr = corners[i]
            val next = corners[(i + 1) % 3]
            val v1x = prev.x - curr.x
            val v1y = prev.y - curr.y
            val v2x = next.x - curr.x
            val v2y = next.y - curr.y
            val l1 = hypot(v1x, v1y).coerceAtLeast(0.001f)
            val l2 = hypot(v2x, v2y).coerceAtLeast(0.001f)
            val cosAngle = abs((v1x * v2x + v1y * v2y) / (l1 * l2))
            if (cosAngle <= 0.22f) {
                val leg1Aligned = abs(v1x) / l1 < 0.28f || abs(v1y) / l1 < 0.28f
                val leg2Aligned = abs(v2x) / l2 < 0.28f || abs(v2y) / l2 < 0.28f
                if (leg1Aligned && leg2Aligned) return true
            }
        }
        return false
    }

    private fun isHalfArcGesture(
        pts: List<ShaperPoint>,
        minX: Float,
        minY: Float,
        maxX: Float,
        maxY: Float,
        w: Float,
        h: Float,
        endDist: Float,
        diag: Float
    ): Boolean {
        if (pts.size < 6) return false
        val start = pts.first()
        val end = pts.last()
        val maxPerp = maxPerpendicularDistance(pts, start, end)
        val curved = maxPerp >= diag * 0.17f && endDist >= diag * 0.42f
        if (!curved) return false
        val mid = pts[pts.size / 2]
        val hAligned = abs(start.y - end.y) <= h * 0.38f && w >= h * 0.72f
        val verticalArc = hAligned &&
            mid.x in (minX + w * 0.16f)..(maxX - w * 0.16f) &&
            (mid.y <= minY + h * 0.36f || mid.y >= maxY - h * 0.36f)
        val vAligned = abs(start.x - end.x) <= w * 0.38f && h >= w * 0.72f
        val crescentArc = vAligned &&
            mid.y in (minY + h * 0.16f)..(maxY - h * 0.16f) &&
            (mid.x <= minX + w * 0.36f || mid.x >= maxX - w * 0.36f)
        return verticalArc || crescentArc
    }

    private fun isOpenLightningGesture(
        pts: List<ShaperPoint>,
        w: Float,
        h: Float,
        diag: Float,
        reversals: Int
    ): Boolean {
        if (pts.size < 5) return false
        if (h < w * 0.72f) return false
        val simp = rdp(pts, diag * 0.065f)
        if (simp.size !in 4..8) return false
        if (reversals !in 1..5) return false
        var dirFlips = 0
        var lastSign = 0
        for (i in 0 until simp.lastIndex) {
            val dx = simp[i + 1].x - simp[i].x
            if (abs(dx) < w * 0.12f) continue
            val sign = if (dx > 0f) 1 else -1
            if (lastSign != 0 && sign != lastSign) dirFlips++
            lastSign = sign
        }
        val verticalSpan = abs(pts.last().y - pts.first().y)
        return dirFlips >= 2 && verticalSpan >= h * 0.55f
    }

    private fun detectSpecialClosedShape(
        pts: List<ShaperPoint>,
        simplified: List<ShaperPoint>,
        minX: Float,
        minY: Float,
        maxX: Float,
        maxY: Float,
        cx: Float,
        cy: Float,
        w: Float,
        h: Float,
        diag: Float,
        aspect: Float,
        areaRatio: Float,
        normCv: Float,
        rectErr: Float,
        ellErr: Float
    ): RecognizedShaperKind? {
        if (pts.size < 10) return null
        val cornerCount = simplified.size

        // 1. Heart: top-center cleft between two upper lobes + narrower tapered bottom tip
        if (aspect >= 0.48f && areaRatio in 0.28f..0.86f) {
            val topCenterPts = pts.filter { abs(it.x - cx) <= w * 0.08f && it.y <= cy + h * 0.16f }.ifEmpty { pts.filter { abs(it.x - cx) <= w * 0.14f && it.y <= cy + h * 0.16f } }
            val upperLeftPts = pts.filter { it.x < cx - w * 0.06f && it.y < cy + h * 0.08f }
            val upperRightPts = pts.filter { it.x > cx + w * 0.06f && it.y < cy + h * 0.08f }
            val bottomPts = pts.filter { it.y >= maxY - h * 0.20f }
            if (topCenterPts.isNotEmpty() && upperLeftPts.isNotEmpty() && upperRightPts.isNotEmpty() && bottomPts.isNotEmpty()) {
                val topCenterDipY = topCenterPts.minOf { it.y }
                val leftPeakY = upperLeftPts.minOf { it.y }
                val rightPeakY = upperRightPts.minOf { it.y }
                val cleftDepth = topCenterDipY - max(leftPeakY, rightPeakY)
                val upperMidBand = pts.filter { it.y in (minY + h * 0.15f)..(minY + h * 0.52f) }
                val upperSpan = if (upperMidBand.isEmpty()) 0f else (upperMidBand.maxOf { it.x } - upperMidBand.minOf { it.x }) / w
                val bottomSpan = (bottomPts.maxOf { it.x } - bottomPts.minOf { it.x }) / w
                val bottomCenterDist = abs(bottomPts.map { it.x }.average().toFloat() - cx) / w
                if (cleftDepth >= h * 0.032f && bottomSpan <= 0.56f && upperSpan >= 0.62f && bottomCenterDist <= 0.30f) {
                    return RecognizedShaperKind.HEART
                }
            }
        }

        // 2. Droplet (teardrop): narrow pointed top + wide rounded bottom
        if (cornerCount >= 5 && h >= w * 0.90f && areaRatio in 0.56f..0.82f) {
            val topBand = pts.filter { it.y <= minY + h * 0.28f }
            val bottomBand = pts.filter { it.y >= minY + h * 0.52f && it.y <= maxY - h * 0.06f }
            val lowestBand = pts.filter { it.y >= maxY - h * 0.12f }
            if (topBand.isNotEmpty() && bottomBand.isNotEmpty() && lowestBand.isNotEmpty()) {
                val topSpan = (topBand.maxOf { it.x } - topBand.minOf { it.x }) / w
                val botSpan = (bottomBand.maxOf { it.x } - bottomBand.minOf { it.x }) / w
                val lowestSpan = (lowestBand.maxOf { it.x } - lowestBand.minOf { it.x }) / w
                val topCenterDist = abs(topBand.map { it.x }.average().toFloat() - cx) / w
                val roundedBottom = lowestSpan < botSpan * 0.90f
                if (roundedBottom && topSpan <= 0.48f && botSpan >= 0.65f && topSpan < botSpan * 0.72f && topCenterDist <= 0.24f) {
                    return RecognizedShaperKind.DROPLET
                }
            }
        }

        // 3. Thought Bubble: cloudy scalloped outline
        if (cornerCount >= 11 && w >= h * 0.80f && areaRatio in 0.55f..0.85f && normCv in 0.09f..0.28f) {
            var bumps = 0
            val radii = pts.map { hypot((it.x - cx) / (w * 0.5f), (it.y - cy) / (h * 0.5f)) }
            for (i in 2 until radii.size - 2) {
                val r = radii[i]
                if (r > radii[i - 2] * 1.06f && r > radii[i + 2] * 1.06f) bumps++
            }
            if (bumps >= 5) {
                return RecognizedShaperKind.THOUGHT_BUBBLE
            }
        }

        // 4. Speech Bubble / Round Bubble
        if (cornerCount in 5..10 && w >= h * 0.75f) {
            val bottomTailPts = pts.filter { it.y >= maxY - h * 0.20f }
            val bodyPts = pts.filter { it.y < maxY - h * 0.22f }
            if (bottomTailPts.isNotEmpty() && bodyPts.size >= 6) {
                val tailSpan = (bottomTailPts.maxOf { it.x } - bottomTailPts.minOf { it.x }) / w
                val bodyBottom = bodyPts.maxOf { it.y }
                val bodyH = (bodyBottom - minY).coerceAtLeast(1f)
                val bodySpan = (bodyPts.maxOf { it.x } - bodyPts.minOf { it.x }) / w
                if (tailSpan <= 0.28f && bodySpan >= 0.82f && (maxY - bodyBottom) >= h * 0.14f && bodyH >= h * 0.55f) {
                    return if (ellErr < rectErr * 1.05f) {
                        RecognizedShaperKind.ROUND_BUBBLE
                    } else {
                        RecognizedShaperKind.SPEECH_BUBBLE
                    }
                }
            }
        }

        // 5. Ribbon Banner
        if (w >= h * 1.45f && areaRatio in 0.58f..0.88f && cornerCount in 6..10) {
            val leftMid = pts.filter { it.x <= minX + w * 0.18f && abs(it.y - cy) <= h * 0.20f }
            val rightMid = pts.filter { it.x >= maxX - w * 0.18f && abs(it.y - cy) <= h * 0.20f }
            if (leftMid.isNotEmpty() && rightMid.isNotEmpty()) {
                val leftNotch = leftMid.maxOf { it.x } - minX
                val rightNotch = maxX - rightMid.minOf { it.x }
                if (leftNotch >= w * 0.08f && rightNotch >= w * 0.08f) {
                    return RecognizedShaperKind.RIBBON_BANNER
                }
            }
        }

        // 6. Signpost
        if (w >= h * 1.35f && cornerCount == 5 && areaRatio in 0.65f..0.90f) {
            val rightBand = pts.filter { it.x >= maxX - w * 0.18f }
            val leftBand = pts.filter { it.x <= minX + w * 0.12f }
            if (rightBand.isNotEmpty() && leftBand.isNotEmpty()) {
                val rightSpan = (rightBand.maxOf { it.y } - rightBand.minOf { it.y }) / h
                val leftSpan = (leftBand.maxOf { it.y } - leftBand.minOf { it.y }) / h
                if (rightSpan <= 0.42f && leftSpan >= 0.72f) {
                    return RecognizedShaperKind.SIGNPOST
                }
            }
        }

        // 7. Curved Sign
        if (w >= h * 1.55f && areaRatio in 0.42f..0.72f && rectErr > 0.16f && cornerCount in 5..12) {
            val leftAvgY = pts.filter { it.x <= minX + w * 0.20f }.map { it.y }.average().toFloat()
            val midAvgY = pts.filter { abs(it.x - cx) <= w * 0.20f }.map { it.y }.average().toFloat()
            val rightAvgY = pts.filter { it.x >= maxX - w * 0.20f }.map { it.y }.average().toFloat()
            if (abs(leftAvgY - rightAvgY) <= h * 0.22f && abs(midAvgY - (leftAvgY + rightAvgY) * 0.5f) >= h * 0.20f) {
                return RecognizedShaperKind.CURVED_SIGN
            }
        }

        // 8. Arrow / Double Arrow / Vertical Arrow
        if (w >= h * 1.35f && cornerCount in 6..12) {
            val leftBand = pts.filter { it.x <= minX + w * 0.22f }
            val rightBand = pts.filter { it.x >= maxX - w * 0.22f }
            val midBand = pts.filter { abs(it.x - cx) <= w * 0.22f }
            if (leftBand.isNotEmpty() && rightBand.isNotEmpty() && midBand.isNotEmpty()) {
                val leftSpan = (leftBand.maxOf { it.y } - leftBand.minOf { it.y }) / h
                val rightSpan = (rightBand.maxOf { it.y } - rightBand.minOf { it.y }) / h
                val midSpan = (midBand.maxOf { it.y } - midBand.minOf { it.y }) / h
                if (leftSpan <= 0.48f && rightSpan <= 0.48f && midSpan <= 0.72f && areaRatio < 0.68f) {
                    return RecognizedShaperKind.DOUBLE_ARROW
                }
                if ((rightSpan <= 0.40f && leftSpan <= 0.68f && areaRatio < 0.72f) ||
                    (leftSpan <= 0.40f && rightSpan <= 0.68f && areaRatio < 0.72f)
                ) {
                    return RecognizedShaperKind.ARROW
                }
            }
        }
        if (h >= w * 1.35f && cornerCount in 6..10) {
            val topBand = pts.filter { it.y <= minY + h * 0.22f }
            val botBand = pts.filter { it.y >= maxY - h * 0.22f }
            if (topBand.isNotEmpty() && botBand.isNotEmpty()) {
                val topSpan = (topBand.maxOf { it.x } - topBand.minOf { it.x }) / w
                val botSpan = (botBand.maxOf { it.x } - botBand.minOf { it.x }) / w
                if ((topSpan <= 0.40f && botSpan <= 0.68f && areaRatio < 0.72f) ||
                    (botSpan <= 0.40f && topSpan <= 0.68f && areaRatio < 0.72f)
                ) {
                    return RecognizedShaperKind.VERTICAL_ARROW
                }
            }
        }

        // 9. Closed Lightning Bolt
        if (h >= w * 0.72f && cornerCount in 5..16 && areaRatio in 0.14f..0.72f) {
            val topSpan = pts.filter { it.y <= minY + h * 0.20f }.let {
                if (it.isEmpty()) 1f else (it.maxOf { p -> p.x } - it.minOf { p -> p.x }) / w
            }
            val botSpan = pts.filter { it.y >= maxY - h * 0.20f }.let {
                if (it.isEmpty()) 1f else (it.maxOf { p -> p.x } - it.minOf { p -> p.x }) / w
            }
            val midLeftPts = pts.filter { it.y in (minY + h * 0.26f)..(minY + h * 0.68f) && it.x < cx }
            val midRightPts = pts.filter { it.y in (minY + h * 0.26f)..(minY + h * 0.68f) && it.x > cx }
            if (topSpan <= 0.72f && botSpan <= 0.56f && normCv >= 0.12f && midLeftPts.isNotEmpty() && midRightPts.isNotEmpty()) {
                return RecognizedShaperKind.LIGHTNING
            }
        }

        return null
    }

    private fun detectOpenArrowGesture(
        pts: List<ShaperPoint>,
        w: Float,
        h: Float,
        diag: Float
    ): RecognizedShaperKind? {
        if (pts.size < 6) return null
        val simp = rdp(pts, diag * 0.055f)
        if (simp.size !in 3..7) return null
        val last = simp.last()
        val prev = simp[simp.lastIndex - 1]
        val prev2 = simp[simp.lastIndex - 2]
        val v1x = prev.x - prev2.x
        val v1y = prev.y - prev2.y
        val v2x = last.x - prev.x
        val v2y = last.y - prev.y
        val l1 = hypot(v1x, v1y).coerceAtLeast(0.001f)
        val l2 = hypot(v2x, v2y).coerceAtLeast(0.001f)
        val cosA = (v1x * v2x + v1y * v2y) / (l1 * l2)
        if (cosA < -0.15f && l2 in (diag * 0.10f)..(diag * 0.52f) && l1 >= diag * 0.28f) {
            return if (h > w * 1.25f) RecognizedShaperKind.VERTICAL_ARROW else RecognizedShaperKind.ARROW
        }
        return null
    }

    private fun detectStarRadialProfile(
        pts: List<ShaperPoint>,
        cx: Float,
        cy: Float,
        normCv: Float,
        cornerCount: Int,
        simplified: List<ShaperPoint>
    ): Boolean {
        if (normCv < 0.16f) return false
        if (cornerCount in 8..14) {
            var alternations = 0
            for (i in simplified.indices) {
                val prev = simplified[(i - 1 + cornerCount) % cornerCount]
                val curr = simplified[i]
                val next = simplified[(i + 1) % cornerCount]
                val rPrev = hypot(prev.x - cx, prev.y - cy)
                val rCurr = hypot(curr.x - cx, curr.y - cy)
                val rNext = hypot(next.x - cx, next.y - cy)
                if ((rCurr > rPrev * 1.14f && rCurr > rNext * 1.14f) ||
                    (rCurr < rPrev * 0.86f && rCurr < rNext * 0.86f)
                ) {
                    alternations++
                }
            }
            if (alternations >= 6) return true
        }
        if (pts.size < 20) return false
        val radii = FloatArray(pts.size) { hypot(pts[it].x - cx, pts[it].y - cy) }
        val step = max(2, pts.size / 28)
        var peaks = 0
        var valleys = 0
        var i = 0
        while (i < radii.size) {
            val prev = radii[(i - step + radii.size) % radii.size]
            val curr = radii[i]
            val next = radii[(i + step) % radii.size]
            if (curr > prev * 1.15f && curr > next * 1.15f) peaks++
            else if (curr < prev * 0.85f && curr < next * 0.85f) valleys++
            i += max(1, step / 2)
        }
        return peaks in 4..8 && valleys in 4..8
    }
}

/**
 * Pure-Kotlin $P-style bidirectional point-cloud template matcher for closed shapes.
 * Used as a fallback scorer for ambiguous/imperfect hand-drawn shapes.
 * Invariant to position, scale, start point, and CW/CCW drawing direction.
 */
private object ShaperTemplateMatcher {

    private const val SAMPLES = 48

    private val templates: List<Pair<RecognizedShaperKind, List<ShaperPoint>>> by lazy {
        listOf(
            RecognizedShaperKind.HEART to normalize(heartTemplate()),
            RecognizedShaperKind.STAR to normalize(starTemplate(5, 0.42f)),
            RecognizedShaperKind.TRIANGLE to normalize(polyTemplate(3)),
            RecognizedShaperKind.DIAMOND to normalize(polyTemplate(4, offsetDeg = 0.0)),
            RecognizedShaperKind.PENTAGON to normalize(polyTemplate(5)),
            RecognizedShaperKind.HEXAGON to normalize(polyTemplate(6)),
            RecognizedShaperKind.OCTAGON to normalize(polyTemplate(8)),
            RecognizedShaperKind.CIRCLE to normalize(circleTemplate()),
            RecognizedShaperKind.SQUARE to normalize(rectTemplate()),
            RecognizedShaperKind.DROPLET to normalize(dropletTemplate()),
            RecognizedShaperKind.LIGHTNING to normalize(closedLightningTemplate())
        )
    }

    fun matchClosed(pts: List<ShaperPoint>): Pair<RecognizedShaperKind, Float>? {
        if (pts.size < 8) return null
        val norm = normalize(pts)
        var bestKind: RecognizedShaperKind? = null
        var bestDist = Float.MAX_VALUE
        for ((kind, tpl) in templates) {
            val d = cloudDistance(norm, tpl)
            if (d < bestDist) {
                bestDist = d
                bestKind = kind
            }
        }
        val kind = bestKind ?: return null
        // Map normalized cloud distance (~0.05 exact, ~0.22 rough) to [0..1] confidence
        val conf = (1f - (bestDist / 0.36f)).coerceIn(0f, 1f)
        return kind to conf
    }

    private fun normalize(raw: List<ShaperPoint>): List<ShaperPoint> {
        val uniform = ShaperEngine.resampleUniform(raw, SAMPLES)
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (p in uniform) {
            if (p.x < minX) minX = p.x
            if (p.y < minY) minY = p.y
            if (p.x > maxX) maxX = p.x
            if (p.y > maxY) maxY = p.y
        }
        val cx = (minX + maxX) * 0.5f
        val cy = (minY + maxY) * 0.5f
        val scale = max(maxX - minX, maxY - minY).coerceAtLeast(1e-4f)
        return uniform.map { ShaperPoint((it.x - cx) / scale, (it.y - cy) / scale) }
    }

    private fun cloudDistance(a: List<ShaperPoint>, b: List<ShaperPoint>): Float {
        return (nearestAvg(a, b) + nearestAvg(b, a)) * 0.5f
    }

    private fun nearestAvg(src: List<ShaperPoint>, dst: List<ShaperPoint>): Float {
        var sum = 0f
        for (p in src) {
            var best = Float.MAX_VALUE
            for (q in dst) {
                val d = hypot(p.x - q.x, p.y - q.y)
                if (d < best) best = d
            }
            sum += best
        }
        return sum / src.size.coerceAtLeast(1)
    }

    private fun circleTemplate(): List<ShaperPoint> =
        (0..SAMPLES).map { i ->
            val a = 2.0 * PI * i / SAMPLES
            ShaperPoint(cos(a).toFloat(), sin(a).toFloat())
        }

    private fun polyTemplate(sides: Int, offsetDeg: Double = -90.0): List<ShaperPoint> {
        val out = ArrayList<ShaperPoint>(sides + 1)
        val off = offsetDeg * PI / 180.0
        for (i in 0..sides) {
            val a = off + 2.0 * PI * i / sides
            out.add(ShaperPoint(cos(a).toFloat(), sin(a).toFloat()))
        }
        return out
    }

    private fun rectTemplate(): List<ShaperPoint> = listOf(
        ShaperPoint(-1f, -1f),
        ShaperPoint(1f, -1f),
        ShaperPoint(1f, 1f),
        ShaperPoint(-1f, 1f),
        ShaperPoint(-1f, -1f)
    )

    private fun starTemplate(points: Int, inner: Float): List<ShaperPoint> {
        val out = ArrayList<ShaperPoint>(points * 2 + 1)
        val total = points * 2
        for (i in 0..total) {
            val a = -PI / 2.0 + 2.0 * PI * i / total
            val r = if (i % 2 == 0) 1f else inner
            out.add(ShaperPoint((cos(a) * r).toFloat(), (sin(a) * r).toFloat()))
        }
        return out
    }

    private fun heartTemplate(): List<ShaperPoint> =
        (0..SAMPLES).map { i ->
            val t = 2.0 * PI * i / SAMPLES
            val x = 16.0 * sin(t) * sin(t) * sin(t)
            val y = -(13.0 * cos(t) - 5.0 * cos(2 * t) - 2.0 * cos(3 * t) - cos(4 * t))
            ShaperPoint(x.toFloat(), y.toFloat())
        }

    private fun dropletTemplate(): List<ShaperPoint> =
        listOf(
            ShaperPoint(0f, -1f),
            ShaperPoint(0.55f, -0.1f),
            ShaperPoint(0.75f, 0.45f),
            ShaperPoint(0.45f, 0.9f),
            ShaperPoint(0f, 1f),
            ShaperPoint(-0.45f, 0.9f),
            ShaperPoint(-0.75f, 0.45f),
            ShaperPoint(-0.55f, -0.1f),
            ShaperPoint(0f, -1f)
        )

    private fun closedLightningTemplate(): List<ShaperPoint> =
        listOf(
            ShaperPoint(0.15f, -1f),
            ShaperPoint(-0.55f, 0.05f),
            ShaperPoint(-0.05f, 0.05f),
            ShaperPoint(-0.2f, 1f),
            ShaperPoint(0.6f, -0.15f),
            ShaperPoint(0.05f, -0.15f),
            ShaperPoint(0.15f, -1f)
        )
}
