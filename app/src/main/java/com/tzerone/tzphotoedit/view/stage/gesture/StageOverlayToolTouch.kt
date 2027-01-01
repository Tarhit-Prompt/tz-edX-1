package com.tzerone.tzphotoedit.view

import android.graphics.Color
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import com.tzerone.tzphotoedit.engine.LayerTransformMath
import com.tzerone.tzphotoedit.engine.RenderCacheManager
import com.tzerone.tzphotoedit.model.ThreeDViewMode
import com.tzerone.tzphotoedit.engine.ThreeDProjectionMath
import com.tzerone.tzphotoedit.model.BezierAnchor
import com.tzerone.tzphotoedit.model.BezierLayer
import com.tzerone.tzphotoedit.model.DrawPoint
import com.tzerone.tzphotoedit.model.DrawingStroke
import com.tzerone.tzphotoedit.model.ImageLayer
import com.tzerone.tzphotoedit.model.ShapeLayer
import com.tzerone.tzphotoedit.model.TextLayer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import com.tzerone.tzphotoedit.engine.previewingShapeMaskLayerId

internal fun CanvasStageView.handlePerspectiveTouchImpl(event: MotionEvent, px: Float, py: Float) {
    val sel = project.layers.firstOrNull {
        it.id == selectedLayerId && LayerTransformMath.isLayerSelectableOnArtboard(it.hidden, it.locked)
    } ?: return
    val pts = when (sel) {
        is TextLayer -> sel.perspectivePoints
        is ShapeLayer -> sel.perspectivePoints
        is ImageLayer -> sel.perspectivePoints
        else -> return
    }
    if (pts.size != 4) return
    val np = projectToLayerNormalized(sel, px, py)

    when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            activePerspectiveIndex = pts.indices.minByOrNull { idx ->
                hypot(pts[idx].x - np.x, pts[idx].y - np.y)
            } ?: -1
            if (activePerspectiveIndex >= 0) {
                val dist = hypot((pts[activePerspectiveIndex].x - np.x) * sel.width, (pts[activePerspectiveIndex].y - np.y) * sel.height)
                if (dist > max(72f / baseScale, 56f)) activePerspectiveIndex = -1
            }
        }
        MotionEvent.ACTION_MOVE -> {
            if (activePerspectiveIndex in 0..3 && np.x.isFinite() && np.y.isFinite()) {
                val clampedX = np.x.coerceIn(
                    LayerTransformMath.MAX_PERSPECTIVE_NORM_MIN,
                    LayerTransformMath.MAX_PERSPECTIVE_NORM_MAX
                )
                val clampedY = np.y.coerceIn(
                    LayerTransformMath.MAX_PERSPECTIVE_NORM_MIN,
                    LayerTransformMath.MAX_PERSPECTIVE_NORM_MAX
                )
                val lw = sel.width.coerceAtLeast(1f)
                val lh = sel.height.coerceAtLeast(1f)
                val hw = lw * 0.5f
                val hh = lh * 0.5f
                val srcPts = floatArrayOf(-hw, -hh, hw, -hh, hw, hh, -hw, hh)
                val dstPts = FloatArray(8)
                val testMat = android.graphics.Matrix()
                val matVals = FloatArray(9)

                val curPt = pts[activePerspectiveIndex]
                fun tryQuad(tx: Float, ty: Float): List<DrawPoint>? {
                    val q = pts.toMutableList()
                    q[activePerspectiveIndex] = DrawPoint(tx, ty)
                    if (!LayerTransformMath.isValidPerspectiveQuad(q, lw, lh)) return null
                    for (i in 0..3) {
                        dstPts[i * 2] = (q[i].x - 0.5f) * lw
                        dstPts[i * 2 + 1] = (q[i].y - 0.5f) * lh
                    }
                    testMat.reset()
                    if (!testMat.setPolyToPoly(srcPts, 0, dstPts, 0, 4)) return null
                    testMat.getValues(matVals)
                    return if (LayerTransformMath.isSafePerspectiveMatrix(matVals, hw, hh)) q else null
                }

                // 1) Direct target if both geometrically convex AND projectively safe for HWUI/Skia
                var validPts: List<DrawPoint>? = tryQuad(clampedX, clampedY)
                // 2) Smooth axis slide (lets corner glide cleanly along boundary when pushing past safe edge)
                if (validPts == null) {
                    validPts = tryQuad(clampedX, curPt.y) ?: tryQuad(curPt.x, clampedY)
                }
                // 3) 12-step binary search to exact safe boundary along drag ray (never freezes or snaps flat)
                if (validPts == null) {
                    var lo = 0f
                    var hi = 1f
                    var best: List<DrawPoint>? = null
                    repeat(12) {
                        val mid = (lo + hi) * 0.5f
                        val mx = curPt.x + (clampedX - curPt.x) * mid
                        val my = curPt.y + (clampedY - curPt.y) * mid
                        val q = tryQuad(mx, my)
                        if (q != null) {
                            best = q
                            lo = mid
                        } else {
                            hi = mid
                        }
                    }
                    validPts = best
                }
                if (validPts != null) {
                    val updated = when (sel) {
                        is TextLayer -> sel.copy(perspectiveEnabled = true, perspectivePoints = validPts)
                        is ShapeLayer -> sel.copy(perspectiveEnabled = true, perspectivePoints = validPts)
                        is ImageLayer -> sel.copy(perspectiveEnabled = true, perspectivePoints = validPts)
                        else -> sel
                    }
                    onLayerTransform?.invoke(updated)
                }
            }
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> activePerspectiveIndex = -1
    }
}

internal fun CanvasStageView.handleMaskTouchImpl(event: MotionEvent, px: Float, py: Float) {
    val sel = project.layers.firstOrNull {
        it.id == selectedLayerId && LayerTransformMath.isLayerSelectableOnArtboard(it.hidden, it.locked)
    } ?: return
    val pts = when (sel) {
        is TextLayer -> sel.maskPoints
        is ShapeLayer -> sel.maskPoints
        is ImageLayer -> sel.maskPoints
        else -> return
    }
    val (spx, spy) = maybeSnapProjectPoint(px, py)
    val np = projectToLayerNormalized(sel, spx, spy)
    when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            val hitIdx = pts.indexOfFirst {
                hypot((it.x - np.x) * sel.width, (it.y - np.y) * sel.height) < max(42f / baseScale, 32f)
            }
            if (hitIdx >= 0) {
                activeVertexIndex = hitIdx
            } else {
                val nextPts = pts + np
                val updated = when (sel) {
                    is TextLayer -> sel.copy(maskEnabled = nextPts.size >= 3, maskPoints = nextPts)
                    is ShapeLayer -> sel.copy(maskEnabled = nextPts.size >= 3, maskPoints = nextPts)
                    is ImageLayer -> sel.copy(maskEnabled = nextPts.size >= 3, maskPoints = nextPts)
                    else -> sel
                }
                onLayerTransform?.invoke(updated)
                activeVertexIndex = nextPts.lastIndex
            }
        }
        MotionEvent.ACTION_MOVE -> {
            if (activeVertexIndex in pts.indices) {
                val nextPts = pts.toMutableList()
                nextPts[activeVertexIndex] = np
                val updated = when (sel) {
                    is TextLayer -> sel.copy(maskPoints = nextPts)
                    is ShapeLayer -> sel.copy(maskPoints = nextPts)
                    is ImageLayer -> sel.copy(maskPoints = nextPts)
                    else -> sel
                }
                onLayerTransform?.invoke(updated)
            }
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
            activeVertexIndex = -1
            onActiveSnapGuidesChanged?.invoke(null, null)
        }
    }
}

internal fun CanvasStageView.handleShapeMaskTouchImpl(event: MotionEvent, px: Float, py: Float) {
    val sel = project.layers.firstOrNull {
        it.id == selectedLayerId && LayerTransformMath.isLayerSelectableOnArtboard(it.hidden, it.locked)
    } ?: return
    val cfg = when (sel) {
        is TextLayer -> sel.shapeMask
        is ShapeLayer -> sel.shapeMask
        is ImageLayer -> sel.shapeMask
        else -> return
    }
    val safeW = sel.width.coerceAtLeast(1f)
    val safeH = sel.height.coerceAtLeast(1f)
    val np = projectToLayerNormalized(sel, px, py)

    fun applyMask(next: com.tzerone.tzphotoedit.model.ShapeMaskConfig) {
        val updated = when (sel) {
            is TextLayer -> sel.copy(shapeMask = next)
            is ShapeLayer -> sel.copy(shapeMask = next)
            is ImageLayer -> sel.copy(shapeMask = next)
            else -> sel
        }
        onLayerTransform?.invoke(updated)
        onShapeMaskChanged?.invoke(next)
    }

    when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            shapeMaskSnapshotSent = false
            shapeMaskStartNormX = np.x
            shapeMaskStartNormY = np.y
            val effectiveCfg = if (!cfg.enabled) {
                onBeforeTransform?.invoke()
                shapeMaskSnapshotSent = true
                val initCfg = cfg.copy(
                    enabled = true,
                    centerX = np.x.coerceIn(0.05f, 0.95f),
                    centerY = np.y.coerceIn(0.05f, 0.95f)
                )
                previewingShapeMaskLayerId = sel.id
                applyMask(initCfg)
                invalidate()
                initCfg
            } else cfg
            shapeMaskOrigCfg = effectiveCfg
            var mw = (effectiveCfg.widthRatio.coerceIn(0.05f, 2f) * safeW).coerceAtLeast(8f)
            var mh = (effectiveCfg.heightRatio.coerceIn(0.05f, 2f) * safeH).coerceAtLeast(8f)
            val isUniform = effectiveCfg.shape == com.tzerone.tzphotoedit.model.MaskOverlayShape.SQUARE ||
                effectiveCfg.shape == com.tzerone.tzphotoedit.model.MaskOverlayShape.CIRCLE
            if (isUniform) {
                val side = min(mw, mh)
                mw = side
                mh = side
            }
            val halfWN = (mw * 0.5f) / safeW
            val halfHN = (mh * 0.5f) / safeH
            val leftN = effectiveCfg.centerX - halfWN
            val rightN = effectiveCfg.centerX + halfWN
            val topN = effectiveCfg.centerY - halfHN
            val bottomN = effectiveCfg.centerY + halfHN
            val hitTol = max(40f / baseScale, 28f)
            // 1..4 = corners (TL, TR, BR, BL), 6..9 = edge midpoints (Top, Right, Bottom, Left), 5 = move
            val handles = arrayOf(
                1 to (leftN to topN),
                2 to (rightN to topN),
                3 to (rightN to bottomN),
                4 to (leftN to bottomN),
                6 to (effectiveCfg.centerX to topN),
                7 to (rightN to effectiveCfg.centerY),
                8 to (effectiveCfg.centerX to bottomN),
                9 to (leftN to effectiveCfg.centerY)
            )
            var bestPart = 0
            var bestDist = hitTol
            for ((part, pt) in handles) {
                val d = hypot((pt.first - np.x) * safeW, (pt.second - np.y) * safeH)
                if (d < bestDist) {
                    bestDist = d
                    bestPart = part
                }
            }
            shapeMaskDragPart = if (bestPart > 0) bestPart else 5
        }
        MotionEvent.ACTION_MOVE -> {
            val orig = shapeMaskOrigCfg ?: return
            if (shapeMaskDragPart == 0) return
            if (!shapeMaskSnapshotSent) {
                onBeforeTransform?.invoke()
                shapeMaskSnapshotSent = true
            }
            val isUniform = orig.shape == com.tzerone.tzphotoedit.model.MaskOverlayShape.SQUARE ||
                orig.shape == com.tzerone.tzphotoedit.model.MaskOverlayShape.CIRCLE
            val origW = orig.widthRatio.coerceIn(0.05f, 2f)
            val origH = orig.heightRatio.coerceIn(0.05f, 2f)
            val origHalfW = origW * 0.5f
            val origHalfH = origH * 0.5f
            val origLeft = orig.centerX - origHalfW
            val origRight = orig.centerX + origHalfW
            val origTop = orig.centerY - origHalfH
            val origBottom = orig.centerY + origHalfH
            val minSpan = 0.08f

            val next = when (shapeMaskDragPart) {
                5 -> {
                    val dx = np.x - shapeMaskStartNormX
                    val dy = np.y - shapeMaskStartNormY
                    orig.copy(
                        enabled = true,
                        centerX = (orig.centerX + dx).coerceIn(-0.5f, 1.5f),
                        centerY = (orig.centerY + dy).coerceIn(-0.5f, 1.5f)
                    )
                }
                6 -> { // Top edge drag (bottom anchored)
                    val newTop = np.y.coerceIn(-0.5f, origBottom - minSpan)
                    val newH = (origBottom - newTop).coerceIn(minSpan, 2f)
                    val newCY = origBottom - newH * 0.5f
                    if (isUniform) {
                        val sidePx = newH * safeH
                        val newW = (sidePx / safeW).coerceIn(minSpan, 2f)
                        orig.copy(enabled = true, widthRatio = newW, heightRatio = newH, centerY = newCY)
                    } else {
                        orig.copy(enabled = true, heightRatio = newH, centerY = newCY)
                    }
                }
                8 -> { // Bottom edge drag (top anchored)
                    val newBottom = np.y.coerceIn(origTop + minSpan, 1.5f)
                    val newH = (newBottom - origTop).coerceIn(minSpan, 2f)
                    val newCY = origTop + newH * 0.5f
                    if (isUniform) {
                        val sidePx = newH * safeH
                        val newW = (sidePx / safeW).coerceIn(minSpan, 2f)
                        orig.copy(enabled = true, widthRatio = newW, heightRatio = newH, centerY = newCY)
                    } else {
                        orig.copy(enabled = true, heightRatio = newH, centerY = newCY)
                    }
                }
                9 -> { // Left edge drag (right anchored)
                    val newLeft = np.x.coerceIn(-0.5f, origRight - minSpan)
                    val newW = (origRight - newLeft).coerceIn(minSpan, 2f)
                    val newCX = origRight - newW * 0.5f
                    if (isUniform) {
                        val sidePx = newW * safeW
                        val newH = (sidePx / safeH).coerceIn(minSpan, 2f)
                        orig.copy(enabled = true, widthRatio = newW, heightRatio = newH, centerX = newCX)
                    } else {
                        orig.copy(enabled = true, widthRatio = newW, centerX = newCX)
                    }
                }
                7 -> { // Right edge drag (left anchored)
                    val newRight = np.x.coerceIn(origLeft + minSpan, 1.5f)
                    val newW = (newRight - origLeft).coerceIn(minSpan, 2f)
                    val newCX = origLeft + newW * 0.5f
                    if (isUniform) {
                        val sidePx = newW * safeW
                        val newH = (sidePx / safeH).coerceIn(minSpan, 2f)
                        orig.copy(enabled = true, widthRatio = newW, heightRatio = newH, centerX = newCX)
                    } else {
                        orig.copy(enabled = true, widthRatio = newW, centerX = newCX)
                    }
                }
                else -> { // Corner drag (1=TL, 2=TR, 3=BR, 4=BL)
                    val anchorRight = shapeMaskDragPart == 1 || shapeMaskDragPart == 4
                    val anchorBottom = shapeMaskDragPart == 1 || shapeMaskDragPart == 2
                    val newLeft = if (anchorRight) np.x.coerceIn(-0.5f, origRight - minSpan) else origLeft
                    val newRight = if (!anchorRight) np.x.coerceIn(origLeft + minSpan, 1.5f) else origRight
                    val newTop = if (anchorBottom) np.y.coerceIn(-0.5f, origBottom - minSpan) else origTop
                    val newBottom = if (!anchorBottom) np.y.coerceIn(origTop + minSpan, 1.5f) else origBottom
                    val rawW = (newRight - newLeft).coerceIn(minSpan, 2f)
                    val rawH = (newBottom - newTop).coerceIn(minSpan, 2f)
                    if (isUniform) {
                        val sidePx = max(rawW * safeW, rawH * safeH)
                        val uW = (sidePx / safeW).coerceIn(minSpan, 2f)
                        val uH = (sidePx / safeH).coerceIn(minSpan, 2f)
                        val newCX = if (anchorRight) origRight - uW * 0.5f else origLeft + uW * 0.5f
                        val newCY = if (anchorBottom) origBottom - uH * 0.5f else origTop + uH * 0.5f
                        orig.copy(enabled = true, widthRatio = uW, heightRatio = uH, centerX = newCX, centerY = newCY)
                    } else {
                        val newCX = if (anchorRight) origRight - rawW * 0.5f else origLeft + rawW * 0.5f
                        val newCY = if (anchorBottom) origBottom - rawH * 0.5f else origTop + rawH * 0.5f
                        orig.copy(enabled = true, widthRatio = rawW, heightRatio = rawH, centerX = newCX, centerY = newCY)
                    }
                }
            }
            applyMask(next)
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
            shapeMaskDragPart = 0
            shapeMaskOrigCfg = null
            shapeMaskSnapshotSent = false
        }
    }
}

private var gradCropGrabOffsetU = 0f
private var gradCropGrabOffsetV = 0f

internal fun CanvasStageView.handleGradCropTouchImpl(event: MotionEvent, px: Float, py: Float) {
    val sel = project.layers.firstOrNull {
        it.id == selectedLayerId && LayerTransformMath.isLayerSelectableOnArtboard(it.hidden, it.locked)
    } ?: return
    val cfg = when (sel) {
        is TextLayer -> sel.gradientCrop
        is ShapeLayer -> sel.gradientCrop
        is ImageLayer -> sel.gradientCrop
        else -> return
    }
    val np = projectToLayerNormalized(sel, px, py)
    val safeW = sel.width.coerceAtLeast(1f)
    val safeH = sel.height.coerceAtLeast(1f)

    fun applyConfig(next: com.tzerone.tzphotoedit.model.GradientCropConfig) {
        val updated = when (sel) {
            is TextLayer -> sel.copy(gradientCrop = next)
            is ShapeLayer -> sel.copy(gradientCrop = next)
            is ImageLayer -> sel.copy(gradientCrop = next)
            else -> sel
        }
        onLayerTransform?.invoke(updated)
        onGradCropChanged?.invoke(next)
    }

    when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            parent?.requestDisallowInterceptTouchEvent(true)
            gradCropSnapshotSent = false
            gradCropLastSnappedDeg = null
            val handles = com.tzerone.tzphotoedit.engine.GradientCropMath.computeHandlesNormalized(cfg)
            gradCropOrigHandles = handles
            val sxPx = handles.startX * safeW
            val syPx = handles.startY * safeH
            val exPx = handles.endX * safeW
            val eyPx = handles.endY * safeH
            val txPx = np.x * safeW
            val tyPx = np.y * safeH
            val d0 = hypot(txPx - sxPx, tyPx - syPx)
            val d1 = hypot(txPx - exPx, tyPx - eyPx)
            val effScale = (baseScale * zoom).coerceAtLeast(0.15f)
            val hitTol = max(72f / effScale, 36f)
            gradCropActiveHandle = when {
                d0 <= d1 && d0 <= hitTol -> 1
                d1 <= hitTol -> 2
                d0 <= d1 -> 1
                else -> 2
            }
            if (gradCropActiveHandle == 1) {
                gradCropGrabOffsetU = (handles.startX - np.x).coerceIn(-0.25f, 0.25f)
                gradCropGrabOffsetV = (handles.startY - np.y).coerceIn(-0.25f, 0.25f)
            } else {
                gradCropGrabOffsetU = (handles.endX - np.x).coerceIn(-0.25f, 0.25f)
                gradCropGrabOffsetV = (handles.endY - np.y).coerceIn(-0.25f, 0.25f)
            }
            RenderCacheManager.setInteractiveDrag(true)
            invalidate()
        }
        MotionEvent.ACTION_MOVE -> {
            val handles = gradCropOrigHandles ?: com.tzerone.tzphotoedit.engine.GradientCropMath.computeHandlesNormalized(cfg)
            if (gradCropActiveHandle == 0) return
            if (!gradCropSnapshotSent) {
                onBeforeTransform?.invoke()
                gradCropSnapshotSent = true
            }
            val isStart = gradCropActiveHandle == 1
            val targetU = (np.x + gradCropGrabOffsetU).coerceIn(-0.15f, 1.15f)
            val targetV = (np.y + gradCropGrabOffsetV).coerceIn(-0.15f, 1.15f)
            val (nextCfg, snapped) = com.tzerone.tzphotoedit.engine.GradientCropMath.applyHandleDragNormalized(
                cfg = cfg,
                handles = handles,
                isStart = isStart,
                nu = targetU,
                nv = targetV,
                enableAngleSnap = true
            )
            if (snapped) {
                if (gradCropLastSnappedDeg != nextCfg.angleDeg) {
                    gradCropLastSnappedDeg = nextCfg.angleDeg
                    performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                }
            } else {
                gradCropLastSnappedDeg = null
            }
            applyConfig(nextCfg)
            invalidate()
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
            parent?.requestDisallowInterceptTouchEvent(false)
            gradCropActiveHandle = 0
            gradCropOrigHandles = null
            gradCropGrabOffsetU = 0f
            gradCropGrabOffsetV = 0f
            gradCropLastSnappedDeg = null
            gradCropSnapshotSent = false
            RenderCacheManager.setInteractiveDrag(false)
            onTransformEnd?.invoke()
            invalidate()
        }
    }
}

internal fun CanvasStageView.handleRealisticShadowTouchImpl(event: MotionEvent, px: Float, py: Float) {
    val sel = project.layers.firstOrNull {
        it.id == selectedLayerId && LayerTransformMath.isLayerSelectableOnArtboard(it.hidden, it.locked)
    } ?: return
    val rs = when (sel) {
        is TextLayer -> sel.realisticShadow
        is ShapeLayer -> sel.realisticShadow
        is ImageLayer -> sel.realisticShadow
        else -> return
    }
    if (!rs.enabled) return

    // Transform world touch into layer-local space centered at (0, 0)
    val dx = px - sel.x
    val dy = py - sel.y
    val rad = -sel.rotation * PI / 180.0
    val lx = (dx * cos(rad) - dy * sin(rad)).toFloat()
    val ly = (dx * sin(rad) + dy * cos(rad)).toFloat()

    when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            realisticLightSnapshotSent = false
            realisticLightDragging = true
            RenderCacheManager.setInteractiveDrag(true)
            invalidate()
        }
        MotionEvent.ACTION_MOVE -> {
            if (!realisticLightDragging) return
            if (!realisticLightSnapshotSent) {
                onBeforeTransform?.invoke()
                realisticLightSnapshotSent = true
            }
            val lightDeg = Math.toDegrees(atan2(ly.toDouble(), lx.toDouble())).toFloat()
            // Shadow cast direction is opposite to the light source
            val castDeg = ((((lightDeg + 180f) % 360f) + 360f) % 360f).roundToInt() % 360
            val dist = hypot(lx, ly)
            val baseDist = max(sel.width, sel.height) * 0.42f + 42f
            val elev = (100f - ((dist - baseDist) / 1.1f)).roundToInt().coerceIn(0, 100)
            val nextRs = rs.copy(
                enabled = true,
                mode = com.tzerone.tzphotoedit.model.RealisticShadowMode.MANUAL,
                preset = com.tzerone.tzphotoedit.model.RealisticShadowPreset.CUSTOM,
                angleDeg = castDeg,
                elevation = elev
            )
            val updated = when (sel) {
                is TextLayer -> sel.copy(realisticShadow = nextRs)
                is ShapeLayer -> sel.copy(realisticShadow = nextRs)
                is ImageLayer -> sel.copy(realisticShadow = nextRs)
                else -> sel
            }
            onLayerTransform?.invoke(updated)
            onRealisticShadowLightChanged?.invoke(castDeg, elev)
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
            realisticLightDragging = false
            realisticLightSnapshotSent = false
            RenderCacheManager.setInteractiveDrag(false)
            onTransformEnd?.invoke()
            invalidate()
        }
    }
}

internal fun CanvasStageView.handleBezierTouchImpl(event: MotionEvent, px: Float, py: Float) {
    val rawSel = project.layers.firstOrNull {
        it.id == selectedLayerId && LayerTransformMath.isLayerSelectableOnArtboard(it.hidden, it.locked)
    } ?: return
    if (rawSel is ShapeLayer) {
        handleShapeNodeTouchImpl(event, rawSel, px, py)
        return
    }
    val sel = rawSel as? BezierLayer ?: return
    val (spx, spy) = if (event.actionMasked == MotionEvent.ACTION_MOVE) maybeSnapProjectPoint(px, py) else (px to py)
    val np = projectToLayerNormalized(sel, spx, spy)
    val uiInvScaleBezier = 1f / (baseScale * zoom).coerceAtLeast(0.05f)
    val hitThresh = max(44f * uiInvScaleBezier, 36f)
    when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            bezierSnapshotSent = false
            bezierClosingCandidate = false
            bezierTouchDownViewX = event.x
            bezierTouchDownViewY = event.y
            curvatureDragMoved = false
            if (bezierActionMode == 2) {
                activeVertexIndex = 0
                activeBezierPart = 3
                bezierMoveStartProjX = spx
                bezierMoveStartProjY = spy
                bezierMoveOrigX = sel.x
                bezierMoveOrigY = sel.y
                return
            }
            // 1) Hit-test anchor points first
            var bestIdx = -1
            var bestPart = 0
            var bestDist = hitThresh
            for (i in sel.anchors.indices) {
                val anc = sel.anchors[i]
                val dAnchor = hypot((anc.x - np.x) * sel.width, (anc.y - np.y) * sel.height)
                if (dAnchor < bestDist) {
                    bestDist = dAnchor
                    bestIdx = i
                    bestPart = 0
                }
            }
            // 2) Hit-test control handles (ctrlIn / ctrlOut)
            if (bestIdx < 0) {
                for (i in sel.anchors.indices) {
                    val anc = sel.anchors[i]
                    val dIn = hypot((anc.ctrlInX - np.x) * sel.width, (anc.ctrlInY - np.y) * sel.height)
                    if (dIn < bestDist) {
                        bestDist = dIn
                        bestIdx = i
                        bestPart = 1
                    }
                    val dOut = hypot((anc.ctrlOutX - np.x) * sel.width, (anc.ctrlOutY - np.y) * sel.height)
                    if (dOut < bestDist) {
                        bestDist = dOut
                        bestIdx = i
                        bestPart = 2
                    }
                }
            }

            if (bestIdx >= 0) {
                activeVertexIndex = bestIdx
                activeBezierPart = bestPart
                bezierClosingCandidate = (
                    bestIdx == 0 &&
                    bestPart == 0 &&
                    bezierActionMode == 0 &&
                    !sel.closed &&
                    sel.anchors.size >= 3
                )
                invalidate()
            } else if (bezierActionMode == 0 || bezierActionMode == 3) {
                onBeforeTransform?.invoke()
                bezierSnapshotSent = true
                val prev = sel.anchors.lastOrNull()
                val updatedAnchors = if (bezierStraightLineMode) {
                    val list = sel.anchors.toMutableList()
                    if (prev != null && list.isNotEmpty()) {
                        list[list.lastIndex] = prev.copy(ctrlOutX = prev.x, ctrlOutY = prev.y)
                    }
                    list.add(BezierAnchor(np.x, np.y, np.x, np.y, np.x, np.y))
                    list
                } else {
                    val minHandle = 0.06f
                    val newAnchor = if (prev != null) {
                        val rawDx = (np.x - prev.x) * 0.25f
                        val rawDy = (np.y - prev.y) * 0.25f
                        val mag = hypot(rawDx, rawDy)
                        val dx = if (mag < 0.015f) minHandle else rawDx
                        val dy = if (mag < 0.015f) 0f else rawDy
                        BezierAnchor(np.x, np.y, np.x - dx, np.y - dy, np.x + dx, np.y + dy)
                    } else {
                        BezierAnchor(np.x, np.y, np.x - 0.08f, np.y, np.x + 0.08f, np.y)
                    }
                    sel.anchors + newAnchor
                }
                onLayerTransform?.invoke(sel.copy(anchors = updatedAnchors))
                activeVertexIndex = sel.anchors.size
                activeBezierPart = 0
                penDragActive = (bezierActionMode == 0 && !bezierStraightLineMode)
            } else {
                activeVertexIndex = -1
                activeBezierPart = 0
            }
        }
        MotionEvent.ACTION_MOVE -> {
            if (bezierClosingCandidate && hypot(event.x - bezierTouchDownViewX, event.y - bezierTouchDownViewY) >= dpPx(4f)) {
                bezierClosingCandidate = false
            }
            if (activeBezierPart == 3 && bezierActionMode == 2) {
                if (!bezierSnapshotSent) {
                    onBeforeTransform?.invoke()
                    bezierSnapshotSent = true
                }
                val nx = bezierMoveOrigX + (spx - bezierMoveStartProjX)
                val ny = bezierMoveOrigY + (spy - bezierMoveStartProjY)
                onLayerTransform?.invoke(sel.copy(x = nx, y = ny))
                return
            }
            if (activeVertexIndex in sel.anchors.indices) {
                if (!bezierSnapshotSent) {
                    onBeforeTransform?.invoke()
                    bezierSnapshotSent = true
                }
                val moveDist = hypot(event.x - bezierTouchDownViewX, event.y - bezierTouchDownViewY)
                if (moveDist >= dpPx(4f)) curvatureDragMoved = true
                if (bezierActionMode == 3 && activeBezierPart == 0 && !penDragActive) {
                    val nodes = sel.anchors.map {
                        com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.EditableNode(
                            it.x, it.y, it.ctrlInX, it.ctrlInY, it.ctrlOutX, it.ctrlOutY
                        )
                    }
                    val spList = listOf(
                        com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.EditableSubpath(nodes, sel.closed)
                    )
                    val updatedSps = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.moveCurvatureNode(
                        spList, 0, activeVertexIndex, np.x, np.y, sel.width, sel.height
                    )
                    val updatedAnchors = updatedSps[0].nodes.map {
                        BezierAnchor(it.x, it.y, it.ctrlInX, it.ctrlInY, it.ctrlOutX, it.ctrlOutY)
                    }
                    onLayerTransform?.invoke(sel.copy(anchors = updatedAnchors))
                    return
                }
                val list = sel.anchors.toMutableList()
                val old = list[activeVertexIndex]
                list[activeVertexIndex] = when {
                    penDragActive -> {
                        // True Adobe Illustrator Pen Tool: drag right after placing anchor pulls symmetric handles
                        val dx = np.x - old.x
                        val dy = np.y - old.y
                        old.copy(
                            ctrlInX = old.x - dx,
                            ctrlInY = old.y - dy,
                            ctrlOutX = old.x + dx,
                            ctrlOutY = old.y + dy
                        )
                    }
                    activeBezierPart == 1 -> old.copy(ctrlInX = np.x, ctrlInY = np.y)
                    activeBezierPart == 2 -> old.copy(ctrlOutX = np.x, ctrlOutY = np.y)
                    else -> {
                        val dx = np.x - old.x
                        val dy = np.y - old.y
                        old.copy(
                            x = np.x,
                            y = np.y,
                            ctrlInX = old.ctrlInX + dx,
                            ctrlInY = old.ctrlInY + dy,
                            ctrlOutX = old.ctrlOutX + dx,
                            ctrlOutY = old.ctrlOutY + dy
                        )
                    }
                }
                onLayerTransform?.invoke(sel.copy(anchors = list))
            }
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
            penDragActive = false
            onActiveSnapGuidesChanged?.invoke(null, null)
            if (bezierActionMode == 3 && activeBezierPart == 0 && activeVertexIndex in sel.anchors.indices &&
                !curvatureDragMoved && event.actionMasked == MotionEvent.ACTION_UP
            ) {
                val nowMs = android.os.SystemClock.uptimeMillis()
                val sameNode = (curvatureLastTapSubpathIdx == -2 &&
                    activeVertexIndex == curvatureLastTapNodeIdx &&
                    (nowMs - curvatureLastTapTimeMs) < 360L)
                curvatureLastTapTimeMs = nowMs
                curvatureLastTapSubpathIdx = -2
                curvatureLastTapNodeIdx = activeVertexIndex
                if (sameNode) {
                    val nodes = sel.anchors.map {
                        com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.EditableNode(
                            it.x, it.y, it.ctrlInX, it.ctrlInY, it.ctrlOutX, it.ctrlOutY
                        )
                    }
                    val spList = listOf(
                        com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.EditableSubpath(nodes, sel.closed)
                    )
                    val toggled = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.toggleCurvatureNodeSmooth(
                        spList, 0, activeVertexIndex, sel.width, sel.height
                    )
                    val updatedAnchors = toggled[0].nodes.map {
                        BezierAnchor(it.x, it.y, it.ctrlInX, it.ctrlInY, it.ctrlOutX, it.ctrlOutY)
                    }
                    onBeforeTransform?.invoke()
                    onLayerTransform?.invoke(CanvasStageView.recomputeBezierBounds(sel.copy(anchors = updatedAnchors)))
                    onTransformEnd?.invoke()
                    curvatureLastTapTimeMs = 0L
                }
            }
            curvatureDragMoved = false
            if (bezierClosingCandidate && event.actionMasked == MotionEvent.ACTION_UP) {
                onBeforeTransform?.invoke()
                val closedLayer = sel.copy(closed = true)
                val bounded = if (closedLayer.anchors.size >= 2) CanvasStageView.recomputeBezierBounds(closedLayer) else closedLayer
                onLayerTransform?.invoke(bounded)
                onTransformEnd?.invoke()
            } else if (bezierSnapshotSent) {
                if (activeBezierPart != 3 && sel.anchors.size >= 2) {
                    onLayerTransform?.invoke(CanvasStageView.recomputeBezierBounds(sel))
                }
                onTransformEnd?.invoke()
            }
            bezierClosingCandidate = false
            activeVertexIndex = -1
            activeBezierPart = 0
            bezierSnapshotSent = false
            invalidate()
        }
    }
}

private fun shape3DMatrixValues(layer: ShapeLayer): FloatArray? {
    if (!layer.rotX.isFinite() || !layer.rotY.isFinite()) return null
    if (layer.rotX == 0f && layer.rotY == 0f) return null
    val w = (if (layer.width.isFinite()) layer.width else 1f).coerceAtLeast(1f)
    val h = (if (layer.height.isFinite()) layer.height else 1f).coerceAtLeast(1f)
    val focal = ThreeDProjectionMath.effectiveFocalDistance(
        w, h, if (layer.threeD.enabled) layer.threeD.depth else 0
    )
    return ThreeDProjectionMath.computePerspectiveSliceMatrix(
        rotXDeg = layer.rotX,
        rotYDeg = layer.rotY,
        rotZDeg = 0f,
        offsetX = 0f,
        offsetY = 0f,
        offsetZ = 0f,
        focalDistance = focal,
        isPerspective = layer.threeD.viewMode != ThreeDViewMode.OBLIQUE
    )
}

private fun hitTestShapeNodeProjected3D(
    layer: ShapeLayer,
    matVals: FloatArray,
    subpaths: List<com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.EditableSubpath>,
    planeX: Float,
    planeY: Float,
    maxDistPx: Float
): com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.HitResult? {
    val w = (if (layer.width.isFinite()) layer.width else 1f).coerceAtLeast(1f)
    val h = (if (layer.height.isFinite()) layer.height else 1f).coerceAtLeast(1f)
    var best: com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.HitResult? = null
    var bestDist = maxDistPx
    // Prioritize anchor points first, then control handles
    for (spIdx in subpaths.indices) {
        val sp = subpaths[spIdx]
        for (nIdx in sp.nodes.indices) {
            val node = sp.nodes[nIdx]
            val p = ThreeDProjectionMath.projectLocalToPlane(matVals, node.x * w, node.y * h) ?: continue
            val d = kotlin.math.hypot(p.first - planeX, p.second - planeY)
            if (d < bestDist) {
                bestDist = d
                best = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.HitResult(spIdx, nIdx, 0)
            }
        }
    }
    if (best != null) return best
    for (spIdx in subpaths.indices) {
        val sp = subpaths[spIdx]
        for (nIdx in sp.nodes.indices) {
            val node = sp.nodes[nIdx]
            if (node.hasIn()) {
                val pIn = ThreeDProjectionMath.projectLocalToPlane(matVals, node.ctrlInX * w, node.ctrlInY * h)
                if (pIn != null) {
                    val d = kotlin.math.hypot(pIn.first - planeX, pIn.second - planeY)
                    if (d < bestDist) {
                        bestDist = d
                        best = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.HitResult(spIdx, nIdx, 1)
                    }
                }
            }
            if (node.hasOut()) {
                val pOut = ThreeDProjectionMath.projectLocalToPlane(matVals, node.ctrlOutX * w, node.ctrlOutY * h)
                if (pOut != null) {
                    val d = kotlin.math.hypot(pOut.first - planeX, pOut.second - planeY)
                    if (d < bestDist) {
                        bestDist = d
                        best = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.HitResult(spIdx, nIdx, 2)
                    }
                }
            }
        }
    }
    return best
}

private fun hitTestShapeSegmentProjected3D(
    layer: ShapeLayer,
    matVals: FloatArray,
    subpaths: List<com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.EditableSubpath>,
    planeX: Float,
    planeY: Float,
    maxDistPx: Float
): com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.SegmentHitResult? {
    val w = (if (layer.width.isFinite()) layer.width else 1f).coerceAtLeast(1f)
    val h = (if (layer.height.isFinite()) layer.height else 1f).coerceAtLeast(1f)
    var best: com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.SegmentHitResult? = null
    var bestDist = maxDistPx
    for (spIdx in subpaths.indices) {
        val sp = subpaths[spIdx]
        val n = sp.nodes.size
        if (n < 2) continue
        val segCount = if (sp.closed) n else n - 1
        for (sIdx in 0 until segCount) {
            val p0 = sp.nodes[sIdx]
            val p3 = sp.nodes[(sIdx + 1) % n]
            val isCurve = p0.hasOut() || p3.hasIn()
            val steps = if (isCurve) 24 else 12
            for (step in 1 until steps) {
                val t = step.toFloat() / steps.toFloat()
                val mt = 1f - t
                val lx: Float
                val ly: Float
                if (isCurve) {
                    lx = (mt * mt * mt * p0.x + 3f * mt * mt * t * p0.ctrlOutX + 3f * mt * t * t * p3.ctrlInX + t * t * t * p3.x) * w
                    ly = (mt * mt * mt * p0.y + 3f * mt * mt * t * p0.ctrlOutY + 3f * mt * t * t * p3.ctrlInY + t * t * t * p3.y) * h
                } else {
                    lx = (p0.x + (p3.x - p0.x) * t) * w
                    ly = (p0.y + (p3.y - p0.y) * t) * h
                }
                val spPt = ThreeDProjectionMath.projectLocalToPlane(matVals, lx, ly) ?: continue
                val d = kotlin.math.hypot(spPt.first - planeX, spPt.second - planeY)
                if (d < bestDist) {
                    bestDist = d
                    best = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.SegmentHitResult(spIdx, sIdx, t, d)
                }
            }
        }
    }
    return best
}

internal fun CanvasStageView.handleShapeNodeTouchImpl(event: MotionEvent, sel: ShapeLayer, px: Float, py: Float) {
    val (spx, spy) = if (event.actionMasked == MotionEvent.ACTION_MOVE) maybeSnapProjectPoint(px, py) else (px to py)
    val safeW = (if (sel.width.isFinite()) sel.width else 1f).coerceAtLeast(1f)
    val safeH = (if (sel.height.isFinite()) sel.height else 1f).coerceAtLeast(1f)
    val safeX = if (sel.x.isFinite()) sel.x else 0f
    val safeY = if (sel.y.isFinite()) sel.y else 0f
    val safeRot = if (sel.rotation.isFinite()) sel.rotation else 0f

    // 2D-unrotated stage-plane local coordinates relative to layer center
    val dx0 = spx - safeX
    val dy0 = spy - safeY
    val rad = -safeRot * Math.PI / 180.0
    val cosR = kotlin.math.cos(rad).toFloat()
    val sinR = kotlin.math.sin(rad).toFloat()
    val planeX = dx0 * cosR - dy0 * sinR
    val planeY = dx0 * sinR + dy0 * cosR
    if (!planeX.isFinite() || !planeY.isFinite()) return

    val matVals3D = shape3DMatrixValues(sel)
    val sx: Float
    val sy: Float
    if (matVals3D != null) {
        val inv3D = ThreeDProjectionMath.invert3x3(matVals3D)
        val unproj = if (inv3D != null) ThreeDProjectionMath.unprojectPlaneToLocal(inv3D, planeX, planeY) else null
        if (unproj != null) {
            sx = (unproj.first / safeW).coerceIn(-4f, 4f)
            sy = (unproj.second / safeH).coerceIn(-4f, 4f)
        } else {
            // Near edge-on tilt: ignore move spikes rather than corrupting geometry
            if (event.actionMasked == MotionEvent.ACTION_MOVE) return
            sx = (planeX / safeW).coerceIn(-4f, 4f)
            sy = (planeY / safeH).coerceIn(-4f, 4f)
        }
    } else {
        sx = (planeX / safeW).coerceIn(-4f, 4f)
        sy = (planeY / safeH).coerceIn(-4f, 4f)
    }
    if (!sx.isFinite() || !sy.isFinite()) return

    val uiInvScale = 1f / (baseScale * zoom).coerceAtLeast(0.05f)
    val hitThresh = max(42f * uiInvScale, 34f)
    val lcTouchR = max(
        com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.LIVE_CORNER_HIT_RADIUS_PX * uiInvScale,
        34f
    )
    val subpaths = try {
        com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.extractSubpaths(sel)
    } catch (_: Throwable) {
        return
    }
    if (subpaths.isEmpty()) return
    val fillEvenOdd = sel.customVectorPath?.fillEvenOdd ?: false

    when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            RenderCacheManager.setInteractiveDrag(true)
            bezierSnapshotSent = false
            bezierTouchDownViewX = event.x
            bezierTouchDownViewY = event.y
            if (bezierActionMode == 2) {
                activeBezierPart = 3
                bezierMoveStartProjX = spx
                bezierMoveStartProjY = spy
                bezierMoveOrigX = safeX
                bezierMoveOrigY = safeY
                return
            }
            curvatureDragMoved = false
            // Evaluate both main anchor/handle hit AND Live Corner widget hit, then pick whichever
            // target center is actually closer to the touch. Both have generous invisible padding
            // and are separated cleanly by LIVE_CORNER_MIN_OFFSET_PX so neither steals the other.
            val hit = try {
                if (matVals3D != null) {
                    hitTestShapeNodeProjected3D(sel, matVals3D, subpaths, planeX, planeY, hitThresh)
                } else {
                    com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.hitTestNodeOrHandle(
                        safeW, safeH, subpaths, sx, sy, hitThresh
                    )
                }
            } catch (_: Throwable) {
                null
            }
            val hitDist = if (hit != null) {
                val n = subpaths.getOrNull(hit.subpathIdx)?.nodes?.getOrNull(hit.nodeIdx)
                if (n != null) {
                    val tx = when (hit.part) {
                        1 -> n.ctrlInX * safeW
                        2 -> n.ctrlOutX * safeW
                        else -> n.x * safeW
                    }
                    val ty = when (hit.part) {
                        1 -> n.ctrlInY * safeH
                        2 -> n.ctrlOutY * safeH
                        else -> n.y * safeH
                    }
                    if (matVals3D != null) {
                        val p3 = ThreeDProjectionMath.projectLocalToPlane(matVals3D, tx, ty)
                        if (p3 != null) kotlin.math.hypot(p3.first - planeX, p3.second - planeY) else Float.MAX_VALUE
                    } else {
                        kotlin.math.hypot(tx - sx * safeW, ty - sy * safeH)
                    }
                } else Float.MAX_VALUE
            } else Float.MAX_VALUE

            val allLc = if (bezierActionMode == 3) emptyList() else com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.computeAllLiveCornerWidgets(
                shape = sel,
                minOffsetPx = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.LIVE_CORNER_MIN_OFFSET_PX * uiInvScale
            )
            var lcHit: com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.ParametricCornerWidget? = null
            var lcDist = Float.MAX_VALUE
            for (cw in allLc) {
                val d = if (matVals3D != null) {
                    val p3 = ThreeDProjectionMath.projectLocalToPlane(matVals3D, cw.handleX, cw.handleY)
                    if (p3 != null) kotlin.math.hypot(p3.first - planeX, p3.second - planeY) else Float.MAX_VALUE
                } else {
                    kotlin.math.hypot(sx * safeW - cw.handleX, sy * safeH - cw.handleY)
                }
                if (d <= lcTouchR && d < lcDist) {
                    lcDist = d
                    lcHit = cw
                }
            }

            if (lcHit != null && lcDist < hitDist) {
                val effRadii = com.tzerone.tzphotoedit.engine.ShapeCornerRadiusEngine.resolveEffectiveRadii(sel)
                val startProj = (sx * safeW - lcHit.anchorX) * lcHit.bisectorX + (sy * safeH - lcHit.anchorY) * lcHit.bisectorY
                activeBezierPart = 4
                liveCornerDragCornerIdx = lcHit.cornerIdx
                liveCornerDragStartRadii = effRadii.copyOf()
                liveCornerDragStartProj = startProj
                liveCornerDragStartRadius = lcHit.currentRadiusPx
                liveCornerBaseSps = subpaths
                liveCornerSpIdx = lcHit.subpathIdx
                liveCornerNodeIdx = lcHit.nodeIdx
                liveCornerBisectorX = lcHit.bisectorX
                liveCornerBisectorY = lcHit.bisectorY
                liveCornerAnchorX = lcHit.anchorX
                liveCornerAnchorY = lcHit.anchorY
                liveCornerMaxPull = lcHit.maxRadiusPx
                liveCornerDragMaxPx = lcHit.maxRadiusPx
                liveCornerDragRadiusPx = lcHit.currentRadiusPx
                liveCornerDragAtMax = lcHit.currentRadiusPx >= lcHit.maxRadiusPx - 0.5f
                liveCornerDragTipX = sx * safeW
                liveCornerDragTipY = sy * safeH
                liveCornerWidgetMoved = false
                liveCornerActiveDrag = false
                invalidate()
                return
            }
            if (hit != null) {
                activeShapeSubpathIdx = hit.subpathIdx
                activeVertexIndex = hit.nodeIdx
                activeBezierPart = hit.part
                onShapeNodeSelectionChanged?.invoke(hit.subpathIdx, hit.nodeIdx)
                invalidate()
                return
            }
            if (bezierActionMode == 0 || bezierActionMode == 3) {
                val segHit = try {
                    if (matVals3D != null) {
                        hitTestShapeSegmentProjected3D(sel, matVals3D, subpaths, planeX, planeY, hitThresh)
                    } else {
                        com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.hitTestClosestSegment(
                            safeW, safeH, subpaths, sx, sy, hitThresh
                        )
                    }
                } catch (_: Throwable) {
                    null
                }
                if (segHit != null) {
                    try {
                        onBeforeTransform?.invoke()
                        bezierSnapshotSent = true
                        val (nextSps, insertedIdx) = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.insertNodeOnSegment(
                            subpaths, segHit.subpathIdx, segHit.segmentStartNodeIdx, segHit.t
                        )
                        if (insertedIdx >= 0) {
                            val finalSps = if (bezierActionMode == 3) {
                                // Curvature mode: newly added point defaults to smooth Catmull-Rom curve
                                com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.toggleCurvatureNodeSmooth(
                                    nextSps, segHit.subpathIdx, insertedIdx, safeW, safeH
                                )
                            } else nextSps
                            activeShapeSubpathIdx = segHit.subpathIdx
                            activeVertexIndex = insertedIdx
                            activeBezierPart = 0
                            val cvp = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.subpathsToSerializedPath(finalSps, fillEvenOdd)
                            onLayerTransform?.invoke(
                                sel.copy(
                                    shapeLabel = com.tzerone.tzphotoedit.model.BoundedShapeLabel.CUSTOM_PATH,
                                    customVectorPath = cvp
                                )
                            )
                            onShapeNodeSelectionChanged?.invoke(segHit.subpathIdx, insertedIdx)
                        }
                    } catch (_: Throwable) {
                        activeBezierPart = 0
                    }
                } else if (subpaths.isNotEmpty()) {
                    val targetSpIdx = activeShapeSubpathIdx.coerceIn(0, subpaths.lastIndex)
                    val targetSp = subpaths[targetSpIdx]
                    if (!targetSp.closed) {
                        try {
                            onBeforeTransform?.invoke()
                            bezierSnapshotSent = true
                            val (nextSps, addedIdx) = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.appendNodeToOpenSubpath(
                                subpaths, targetSpIdx, sx, sy, bezierStraightLineMode
                            )
                            if (addedIdx >= 0) {
                                activeShapeSubpathIdx = targetSpIdx
                                activeVertexIndex = addedIdx
                                activeBezierPart = 0
                                val cvp = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.subpathsToSerializedPath(nextSps, fillEvenOdd)
                                onLayerTransform?.invoke(
                                    sel.copy(
                                        shapeLabel = com.tzerone.tzphotoedit.model.BoundedShapeLabel.CUSTOM_PATH,
                                        customVectorPath = cvp
                                    )
                                )
                                onShapeNodeSelectionChanged?.invoke(targetSpIdx, addedIdx)
                            }
                        } catch (_: Throwable) {
                            activeBezierPart = 0
                        }
                    } else {
                        activeVertexIndex = -1
                        activeBezierPart = 0
                        liveCornerAllMode = true
                        liveCornerSelectedIdx = -1
                        onLiveCornerModeChanged?.invoke(true, -1, liveCornerDragRadiusPx)
                        onShapeNodeSelectionChanged?.invoke(activeShapeSubpathIdx, -1)
                        invalidate()
                    }
                }
            } else {
                activeVertexIndex = -1
                activeBezierPart = 0
                liveCornerAllMode = true
                liveCornerSelectedIdx = -1
                onLiveCornerModeChanged?.invoke(true, -1, liveCornerDragRadiusPx)
                onShapeNodeSelectionChanged?.invoke(activeShapeSubpathIdx, -1)
                invalidate()
            }
        }
        MotionEvent.ACTION_MOVE -> {
            val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
            val moveDist = kotlin.math.hypot(event.x - bezierTouchDownViewX, event.y - bezierTouchDownViewY)
            if (!bezierSnapshotSent && moveDist < touchSlop) {
                return
            }
            if (activeBezierPart == 3 && bezierActionMode == 2) {
                if (!bezierSnapshotSent) {
                    onBeforeTransform?.invoke()
                    bezierSnapshotSent = true
                }
                val nx = bezierMoveOrigX + (spx - bezierMoveStartProjX)
                val ny = bezierMoveOrigY + (spy - bezierMoveStartProjY)
                if (nx.isFinite() && ny.isFinite()) {
                    onLayerTransform?.invoke(sel.copy(x = nx, y = ny))
                }
                return
            }
            if (activeBezierPart == 4) {
                val firstDragFrame = !bezierSnapshotSent
                if (firstDragFrame) {
                    RenderCacheManager.setInteractiveDrag(true)
                    onBeforeTransform?.invoke()
                    bezierSnapshotSent = true
                }
                liveCornerWidgetMoved = true
                liveCornerActiveDrag = true
                val maxR = liveCornerDragMaxPx.coerceAtLeast(1f)
                val dxPx = sx * safeW - liveCornerAnchorX
                val dyPx = sy * safeH - liveCornerAnchorY
                val proj = dxPx * liveCornerBisectorX + dyPx * liveCornerBisectorY
                val rawR = (liveCornerDragStartRadius + (proj - liveCornerDragStartProj)).coerceIn(0f, maxR)
                val snappedR = if (rawR < 1.5f) 0f else if (rawR > maxR - 1.5f) maxR else rawR
                val prevR = liveCornerDragRadiusPx
                val prevPct = ((prevR / maxR) * 100f).toInt().coerceIn(0, 100)
                val uniformPct = ((snappedR / maxR) * 100f).toInt().coerceIn(0, 100)
                liveCornerDragTipX = sx * safeW
                liveCornerDragTipY = sy * safeH

                if (!firstDragFrame && kotlin.math.abs(snappedR - prevR) < 0.15f) {
                    invalidate()
                    return
                }
                liveCornerDragRadiusPx = snappedR
                liveCornerDragAtMax = snappedR >= maxR - 0.5f
                liveCornerDragFraction = (snappedR / maxR).coerceIn(0f, 1f)

                // In single-corner mode, ALWAYS isolate edits to the dragged corner so other rounded corners stay intact.
                val roundSingle = !liveCornerAllMode
                if (roundSingle && liveCornerSelectedIdx != liveCornerDragCornerIdx) {
                    liveCornerSelectedIdx = liveCornerDragCornerIdx
                }
                val nextRadii = if (roundSingle) {
                    liveCornerDragStartRadii.copyOf().also { arr ->
                        arr[liveCornerDragCornerIdx.coerceIn(0, 3)] = snappedR
                    }
                } else {
                    floatArrayOf(snappedR, snappedR, snappedR, snappedR)
                }
                onLayerTransform?.invoke(
                    sel.copy(
                        cornerRadii = nextRadii.toList(),
                        cornerRadius = if (roundSingle) sel.cornerRadius else uniformPct,
                        cornerLocked = !roundSingle
                    )
                )
                // Only push slider updates when the integer percentage changes — never rebuild tool pills during drag!
                if (firstDragFrame || uniformPct != prevPct) {
                    onLiveCornerRadiusChanged?.invoke(uniformPct)
                }
                invalidate()
                return
            }
            if (activeShapeSubpathIdx in subpaths.indices && activeVertexIndex in subpaths[activeShapeSubpathIdx].nodes.indices) {
                if (!bezierSnapshotSent) {
                    onBeforeTransform?.invoke()
                    bezierSnapshotSent = true
                }
                try {
                    val safeSpIdx = activeShapeSubpathIdx.coerceIn(0, subpaths.lastIndex)
                    val safeNodes = subpaths[safeSpIdx].nodes
                    if (activeVertexIndex !in safeNodes.indices) return
                    curvatureDragMoved = true
                    val nextSps = if (bezierActionMode == 3 && activeBezierPart == 0) {
                        com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.moveCurvatureNode(
                            subpaths = subpaths,
                            subpathIdx = safeSpIdx,
                            nodeIdx = activeVertexIndex,
                            newNormX = sx,
                            newNormY = sy,
                            aspectW = safeW,
                            aspectH = safeH
                        )
                    } else {
                        com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.moveNodeOrHandle(
                            subpaths = subpaths,
                            subpathIdx = safeSpIdx,
                            nodeIdx = activeVertexIndex,
                            part = activeBezierPart,
                            newNormX = sx,
                            newNormY = sy,
                            symmetricHandles = bezierSymmetricHandles
                        )
                    }
                    val cvp = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.subpathsToSerializedPath(nextSps, fillEvenOdd)
                    onLayerTransform?.invoke(
                        sel.copy(
                            shapeLabel = com.tzerone.tzphotoedit.model.BoundedShapeLabel.CUSTOM_PATH,
                            customVectorPath = cvp
                        )
                    )
                } catch (_: Throwable) {
                    activeBezierPart = 0
                }
            }
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
            RenderCacheManager.setInteractiveDrag(false)
            onActiveSnapGuidesChanged?.invoke(null, null)
            if (activeBezierPart == 4 && !liveCornerWidgetMoved) {
                val tappedIdx = liveCornerDragCornerIdx.coerceIn(0, 3)
                // Single tap or double tap cleanly selects just this individual corner point
                // without jumping radius to 0/max or unexpectedly switching tools/modes.
                // Use the "All Corners" toolbar button (or tap empty space) to return to All Corners mode.
                liveCornerAllMode = false
                liveCornerSelectedIdx = tappedIdx
                val curLayer = project.layers.firstOrNull { it.id == sel.id } as? ShapeLayer ?: sel
                val curRadii = com.tzerone.tzphotoedit.engine.ShapeCornerRadiusEngine.resolveEffectiveRadii(curLayer)
                val showR = curRadii[tappedIdx]
                onLiveCornerModeChanged?.invoke(false, tappedIdx, showR)
            }
            liveCornerActiveDrag = false
            liveCornerWidgetMoved = false
            if (bezierActionMode == 3 && activeBezierPart == 0 && activeVertexIndex >= 0 &&
                !curvatureDragMoved && event.actionMasked == MotionEvent.ACTION_UP
            ) {
                val nowMs = android.os.SystemClock.uptimeMillis()
                val sameNode = (activeShapeSubpathIdx == curvatureLastTapSubpathIdx &&
                    activeVertexIndex == curvatureLastTapNodeIdx &&
                    (nowMs - curvatureLastTapTimeMs) < 360L)
                curvatureLastTapTimeMs = nowMs
                curvatureLastTapSubpathIdx = activeShapeSubpathIdx
                curvatureLastTapNodeIdx = activeVertexIndex
                if (sameNode) {
                    try {
                        val curLayer = project.layers.firstOrNull { it.id == sel.id } as? ShapeLayer ?: sel
                        val curSps = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.extractSubpaths(curLayer)
                        if (activeShapeSubpathIdx in curSps.indices &&
                            activeVertexIndex in curSps[activeShapeSubpathIdx].nodes.indices
                        ) {
                            onBeforeTransform?.invoke()
                            val toggled = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.toggleCurvatureNodeSmooth(
                                curSps, activeShapeSubpathIdx, activeVertexIndex, safeW, safeH
                            )
                            val bounded = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.applySubpathsAndRecomputeBounds(
                                curLayer, toggled, curLayer.customVectorPath?.fillEvenOdd ?: fillEvenOdd
                            )
                            onLayerTransform?.invoke(bounded)
                            onTransformEnd?.invoke()
                            onShapeNodeSelectionChanged?.invoke(activeShapeSubpathIdx, activeVertexIndex)
                        }
                    } catch (_: Throwable) {}
                    // Reset double-tap tracker so a 3rd tap doesn't re-toggle immediately
                    curvatureLastTapTimeMs = 0L
                }
            }
            curvatureDragMoved = false
            if (bezierSnapshotSent) {
                if (activeBezierPart != 3 && activeBezierPart != 4 && subpaths.isNotEmpty()) {
                    try {
                        val curLayer = project.layers.firstOrNull { it.id == sel.id } as? ShapeLayer ?: sel
                        val curSps = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.extractSubpaths(curLayer)
                        if (curSps.isNotEmpty()) {
                            val bounded = com.tzerone.tzphotoedit.engine.VectorPathNodeEditor.applySubpathsAndRecomputeBounds(
                                curLayer, curSps, curLayer.customVectorPath?.fillEvenOdd ?: fillEvenOdd
                            )
                            onLayerTransform?.invoke(bounded)
                        }
                    } catch (_: Throwable) {}
                }
                onTransformEnd?.invoke()
            }
            activeBezierPart = 0
            bezierSnapshotSent = false
            invalidate()
        }
    }
}

internal fun CanvasStageView.handleBitmapEraserTouchImpl(event: MotionEvent, px: Float, py: Float) {
    val sel = project.layers.firstOrNull {
        it.id == selectedLayerId && LayerTransformMath.isLayerSelectableOnArtboard(it.hidden, it.locked)
    } as? ImageLayer ?: return
    val np = projectToLayerNormalized(sel, px, py)
    when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            RenderCacheManager.setInteractiveDrag(true)
            onDrawingActiveChanged?.invoke(true)
            pushVectorHistorySnapshot(project)
            currentEraserSeed = (currentEraserSeed + 1).coerceAtLeast(1)
            activeEraserPoints.clear()
            activeEraserPoints.add(np)
            eraserLastLayerPt = np
            lastEraserUpdateMs = android.os.SystemClock.uptimeMillis()
            brushPinLabel = null
            brushIndicatorPt = null
            val previewStroke = DrawingStroke(
                points = activeEraserPoints.toList(),
                color = Color.TRANSPARENT,
                width = imageEraserConfig.width,
                eraser = true,
                presetId = imageEraserConfig.presetId,
                hardness = imageEraserConfig.hardness,
                opacity = imageEraserConfig.opacity,
                flow = imageEraserConfig.flow,
                seed = currentEraserSeed
            )
            eraserStrokeAdded = true
            onLayerTransform?.invoke(sel.copy(eraserStrokes = sel.eraserStrokes + previewStroke))
            invalidate()
        }
        MotionEvent.ACTION_MOVE -> {
            val last = eraserLastLayerPt
            val distLayerPx = if (last != null) {
                hypot((np.x - last.x) * sel.width, (np.y - last.y) * sel.height)
            } else {
                999f
            }
            if (distLayerPx >= 1.2f) {
                activeEraserPoints.add(np)
                eraserLastLayerPt = np
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastEraserUpdateMs >= 16L) {
                    lastEraserUpdateMs = now
                    val previewStroke = DrawingStroke(
                        points = activeEraserPoints.toList(),
                        color = Color.TRANSPARENT,
                        width = imageEraserConfig.width,
                        eraser = true,
                        presetId = imageEraserConfig.presetId,
                        hardness = imageEraserConfig.hardness,
                        opacity = imageEraserConfig.opacity,
                        flow = imageEraserConfig.flow,
                        seed = currentEraserSeed
                    )
                    val base = if (eraserStrokeAdded && sel.eraserStrokes.isNotEmpty()) sel.eraserStrokes.dropLast(1) else sel.eraserStrokes
                    eraserStrokeAdded = true
                    onLayerTransform?.invoke(sel.copy(eraserStrokes = base + previewStroke))
                }
            }
            brushPinLabel = null
            brushIndicatorPt = null
            invalidate()
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
            RenderCacheManager.setInteractiveDrag(false)
            onDrawingActiveChanged?.invoke(false)
            val hadStroke = eraserStrokeAdded || activeEraserPoints.isNotEmpty()
            if (activeEraserPoints.isNotEmpty()) {
                val last = eraserLastLayerPt
                if (last == null || hypot((np.x - last.x) * sel.width, (np.y - last.y) * sel.height) >= 0.5f) {
                    activeEraserPoints.add(np)
                }
                val finalStroke = DrawingStroke(
                    points = activeEraserPoints.toList(),
                    color = Color.TRANSPARENT,
                    width = imageEraserConfig.width,
                    eraser = true,
                    presetId = imageEraserConfig.presetId,
                    hardness = imageEraserConfig.hardness,
                    opacity = imageEraserConfig.opacity,
                    flow = imageEraserConfig.flow,
                    seed = currentEraserSeed
                )
                val base = if (eraserStrokeAdded && sel.eraserStrokes.isNotEmpty()) sel.eraserStrokes.dropLast(1) else sel.eraserStrokes
                onLayerTransform?.invoke(sel.copy(eraserStrokes = base + finalStroke))
            }
            activeEraserPoints.clear()
            eraserLastLayerPt = null
            eraserStrokeAdded = false
            brushIndicatorPt = null
            brushPinLabel = null
            if (hadStroke) {
                onTransformEnd?.invoke()
            }
            invalidate()
        }
    }
}


internal fun CanvasStageView.handleRelightTouchImpl(event: MotionEvent, px: Float, py: Float) {
    val sel = project.layers.firstOrNull {
        it.id == selectedLayerId && LayerTransformMath.isLayerSelectableOnArtboard(it.hidden, it.locked)
    } ?: return
    val rl = when (sel) {
        is TextLayer -> sel.relight
        is ShapeLayer -> sel.relight
        is ImageLayer -> sel.relight
        else -> return
    }
    if (!rl.enabled) return
    val lights = rl.effectiveLights()
    if (lights.isEmpty()) return

    val dx = px - sel.x
    val dy = py - sel.y
    val rad = -sel.rotation * PI / 180.0
    val lx = (dx * cos(rad) - dy * sin(rad)).toFloat()
    val ly = (dx * sin(rad) + dy * cos(rad)).toFloat()
    val invScale = 1f / zoom.coerceAtLeast(0.05f)
    val hitR = 30f * invScale

    when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            // Find closest light handle dot
            var bestIdx = -1
            var bestDist = Float.MAX_VALUE
            for (i in lights.indices) {
                val (hx, hy) = overlayRenderer.relightLightLocalPos(sel, lights[i])
                val d = hypot(lx - hx, ly - hy)
                if (d <= hitR && d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            // If user taps anywhere else on canvas, grab the currently selected light dot directly
            if (bestIdx < 0) {
                bestIdx = rl.activeSelectedIndex()
            }
            relightDraggingIndex = bestIdx
            relightSnapshotSent = false
            RenderCacheManager.setInteractiveDrag(true)
            if (bestIdx != rl.activeSelectedIndex()) {
                val nextRl = rl.copy(selectedLightIndex = bestIdx)
                val updated = when (sel) {
                    is TextLayer -> sel.copy(relight = nextRl)
                    is ShapeLayer -> sel.copy(relight = nextRl)
                    is ImageLayer -> sel.copy(relight = nextRl)
                    else -> sel
                }
                project = project.copy(layers = project.layers.map { if (it.id == sel.id) updated else it })
                onRelightChanged?.invoke(nextRl)
            }
            invalidate()
        }
        MotionEvent.ACTION_MOVE -> {
            val idx = relightDraggingIndex
            if (idx !in lights.indices) return
            if (!relightSnapshotSent) {
                onBeforeTransform?.invoke()
                relightSnapshotSent = true
            }
            val light = lights[idx]
            val diag = max(sel.width, sel.height).coerceAtLeast(32f)
            val distNorm = light.distance.coerceIn(0, 100) / 100f
            val span = (diag * (0.34f + distNorm * 0.44f)).coerceAtLeast(24f)
            val nextPx = ((lx / span) * 100f).roundToInt().coerceIn(-100, 100)
            val nextPy = ((-ly / span) * 100f).roundToInt().coerceIn(-100, 100)
            val nextLights = lights.toMutableList()
            nextLights[idx] = light.copy(posX = nextPx, posY = nextPy)
            val nextRl = rl.copy(enabled = true, lights = nextLights, selectedLightIndex = idx)
            val updated = when (sel) {
                is TextLayer -> sel.copy(relight = nextRl)
                is ShapeLayer -> sel.copy(relight = nextRl)
                is ImageLayer -> sel.copy(relight = nextRl)
                else -> sel
            }
            project = project.copy(layers = project.layers.map { if (it.id == sel.id) updated else it })
            onRelightChanged?.invoke(nextRl)
            postInvalidateOnAnimation()
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
            if (relightDraggingIndex >= 0) {
                relightDraggingIndex = -1
                relightSnapshotSent = false
                RenderCacheManager.setInteractiveDrag(false)
                invalidate()
            }
        }
    }
}
