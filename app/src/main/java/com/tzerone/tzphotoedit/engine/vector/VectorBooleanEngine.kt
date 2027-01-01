package com.tzerone.tzphotoedit.engine

import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Region
import com.tzerone.tzphotoedit.engine.MultiSelectAndArtboardMath.PathToken
import com.tzerone.tzphotoedit.engine.render.ShapeAndVectorRenderer
import com.tzerone.tzphotoedit.engine.render.TextLayerRenderer
import com.tzerone.tzphotoedit.model.AppDefaults
import com.tzerone.tzphotoedit.model.ArrowLayer
import com.tzerone.tzphotoedit.model.BezierAnchor
import com.tzerone.tzphotoedit.model.BezierLayer
import com.tzerone.tzphotoedit.model.StrokeConfig
import com.tzerone.tzphotoedit.model.BoundedShapeLabel
import com.tzerone.tzphotoedit.model.CanvasLayer
import com.tzerone.tzphotoedit.model.FillType
import com.tzerone.tzphotoedit.model.MediaImportHelper
import com.tzerone.tzphotoedit.model.ProjectState
import com.tzerone.tzphotoedit.model.SerializedVectorPath
import com.tzerone.tzphotoedit.model.ShapeLayer
import com.tzerone.tzphotoedit.model.TextLayer
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

enum class VectorBooleanOp(val label: String) {
    UNITE("Unite"),
    SUBTRACT("Subtract"),
    INTERSECT("Intersect"),
    EXCLUDE("Exclude")
}

enum class ShapeBuilderMode { MERGE, SUBTRACT, CUT }
enum class ShapeBuilderCutMode { STRAIGHT_90, RANDOM }

/**
 * Adobe Illustrator-grade Vector Pathfinder & Interactive Shape Builder Engine.
 * Supports ShapeLayer, TextLayer (pure glyph outline vector paths via Paint.getTextPath),
 * BezierLayer, and ArrowLayer with zero bitmap rasterization bottlenecks.
 */
object VectorBooleanEngine {

    fun isBooleanSupported(layer: CanvasLayer?): Boolean {
        return layer is ShapeLayer ||
            layer is TextLayer ||
            layer is BezierLayer ||
            layer is ArrowLayer
    }

    /**
     * Returns true when [layer] represents an open stroke/line path (e.g., Shaper/Shapes LINE,
     * open BezierLayer, or open custom vector path with zero enclosed area).
     */
    fun isOpenVectorLayer(layer: CanvasLayer, worldPath: Path? = null): Boolean {
        if (layer is BezierLayer && !layer.closed && !layer.fillEnabled) return true
        if (layer is ShapeLayer) {
            if (layer.shapeLabel == BoundedShapeLabel.LINE) return true
            val isFillNone = layer.effectiveFillType() == FillType.NONE || layer.fillOpacity <= 0
            val cvp = layer.customVectorPath
            if (cvp != null && cvp.commands.isNotEmpty() && !cvp.commands.contains('Z') && !cvp.commands.contains('z')) {
                if (isFillNone) return true
            }
            if (worldPath != null && !hasNonEmptyArea(worldPath) && layer.stroke.enabled) return true
        }
        return false
    }

    fun findOverlappingGroupForLayer(project: ProjectState, seedLayer: CanvasLayer): List<CanvasLayer> {
        if (!isBooleanSupported(seedLayer)) return emptyList()
        val candidates = project.layers.filter { !it.hidden && !it.locked && isBooleanSupported(it) }
        val seedAabb = MultiSelectAndArtboardMath.computeLayerAabb(seedLayer)
        val group = candidates.filter { cand ->
            cand.id == seedLayer.id || MultiSelectAndArtboardMath.computeLayerAabb(cand).intersects(seedAabb)
        }
        return if (group.size >= 2) group else listOf(seedLayer)
    }

    fun extractWorldVectorPath(context: Context, layer: CanvasLayer): Path {
        return when (layer) {
            is ShapeLayer -> {
                val p = ShapeAndVectorRenderer.buildLocalShapePath(layer)
                val mat = Matrix()
                if (layer.rotation != 0f) mat.postRotate(layer.rotation)
                mat.postTranslate(layer.x, layer.y)
                p.transform(mat)
                p
            }
            is TextLayer -> TextLayerRenderer.extractWorldVectorPath(context, layer)
            is BezierLayer -> {
                val p = Path()
                ShapeAndVectorRenderer.buildBezierPathInto(p, layer.anchors, layer.closed, layer.width, layer.height)
                val mat = Matrix()
                if (layer.rotation != 0f) mat.postRotate(layer.rotation)
                mat.postTranslate(layer.x, layer.y)
                p.transform(mat)
                p
            }
            is ArrowLayer -> {
                val p = Path()
                ShapePathBuilder.buildArrowOutlinePath(
                    outPath = p,
                    totalWidth = layer.width,
                    stemWidth = layer.stemWidth,
                    headSize = layer.headSize,
                    startStyle = layer.startStyle,
                    endStyle = layer.endStyle
                )
                val mat = Matrix()
                if (layer.rotation != 0f) mat.postRotate(layer.rotation)
                mat.postTranslate(layer.x, layer.y)
                p.transform(mat)
                p
            }
            else -> Path()
        }
    }

    fun hasNonEmptyArea(path: Path): Boolean {
        if (path.isEmpty) return false
        val b = RectF()
        path.computeBounds(b, true)
        if (b.width() < 2f || b.height() < 2f) return false
        val size = 28
        val rgn = Region()
        val clip = Region(0, 0, size, size)
        val mapped = Path(path)
        val m = Matrix().apply {
            postTranslate(-b.left, -b.top)
            postScale(size / max(b.width(), 1f), size / max(b.height(), 1f))
        }
        mapped.transform(m)
        return rgn.setPath(mapped, clip) && !rgn.isEmpty
    }

    internal fun serializePathToNormalizedCvp(
        worldPath: Path,
        bounds: RectF,
        flatStepPx: Float = 0.45f
    ): SerializedVectorPath? = serializePathToNormalizedCvpImpl(worldPath, bounds, flatStepPx)
    internal fun extractTokensViaPathIterator(
        path: Path,
        cx: Float,
        cy: Float,
        invW: Float,
        invH: Float
    ): List<PathToken> = extractTokensViaPathIteratorImpl(path, cx, cy, invW, invH)
    internal fun emitConicAsQuads(
        tokens: MutableList<PathToken>,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        w: Float,
        cx: Float,
        cy: Float,
        invW: Float,
        invH: Float,
        depth: Int
    ) = emitConicAsQuadsImpl(tokens, x0, y0, x1, y1, x2, y2, w, cx, cy, invW, invH, depth)
    internal fun extractTokensViaPathMeasure(
        path: Path,
        cx: Float,
        cy: Float,
        invW: Float,
        invH: Float,
        flatStepPx: Float
    ): List<PathToken> = extractTokensViaPathMeasureImpl(path, cx, cy, invW, invH, flatStepPx)
    internal fun sanitizePath(path: Path, flatStepPx: Float = 0.45f): Path = sanitizePathImpl(path, flatStepPx)
    fun serializeWorldPathToShapeLayer(
        worldPath: Path,
        templateLayer: CanvasLayer,
        id: String,
        name: String
    ): ShapeLayer? {
        if (worldPath.isEmpty) return null
        val cleanPath = sanitizePath(worldPath, flatStepPx = 0.45f)
        if (cleanPath.isEmpty) return null
        val bounds = RectF()
        cleanPath.computeBounds(bounds, true)
        if (bounds.width() < 0.8f || bounds.height() < 0.8f) return null
        val w = bounds.width().coerceAtLeast(4f)
        val h = bounds.height().coerceAtLeast(4f)
        val cx = bounds.centerX()
        val cy = bounds.centerY()
        val cvp = serializePathToNormalizedCvp(cleanPath, bounds, flatStepPx = 0.45f) ?: return null
        return createStyledShapeFromTemplate(
            template = templateLayer,
            id = id,
            name = name,
            cx = cx,
            cy = cy,
            w = w,
            h = h,
            cvp = cvp
        )
    }

    internal fun createStyledShapeFromTemplate(
        template: CanvasLayer,
        id: String,
        name: String,
        cx: Float,
        cy: Float,
        w: Float,
        h: Float,
        cvp: SerializedVectorPath
    ): ShapeLayer {
        return when (template) {
            is ShapeLayer -> template.copy(
                id = id,
                name = name,
                x = cx,
                y = cy,
                width = w,
                height = h,
                rotation = 0f,
                rotX = 0f,
                rotY = 0f,
                shapeLabel = BoundedShapeLabel.CUSTOM_PATH,
                cornerRadius = 0,
                cornerRadii = null,
                cornerEnabled = listOf(true, true, true, true),
                maskEnabled = false,
                perspectiveEnabled = false,
                customVectorPath = cvp
            )
            is TextLayer -> ShapeLayer(
                id = id,
                name = name,
                x = cx,
                y = cy,
                width = w,
                height = h,
                opacity = template.opacity,
                shapeLabel = BoundedShapeLabel.CUSTOM_PATH,
                fillType = template.effectiveFillType(),
                fillOpacity = template.fillOpacity,
                colorEnabled = true,
                color = template.effectiveFillColor(),
                gradient = template.gradient,
                textureUri = template.textureUri,
                stroke = template.stroke,
                shadow = template.shadow,
                innerShadow = template.innerShadow,
                emboss = template.emboss,
                threeD = template.threeD,
                threeDShadow = template.threeDShadow,
                customVectorPath = cvp
            )
            is BezierLayer -> ShapeLayer(
                id = id,
                name = name,
                x = cx,
                y = cy,
                width = w,
                height = h,
                opacity = template.opacity,
                shapeLabel = BoundedShapeLabel.CUSTOM_PATH,
                fillType = template.fillType,
                colorEnabled = true,
                color = if (template.fillEnabled) template.color else template.stroke.color,
                gradient = template.gradient,
                stroke = template.stroke,
                shadow = template.shadow,
                customVectorPath = cvp
            )
            is ArrowLayer -> ShapeLayer(
                id = id,
                name = name,
                x = cx,
                y = cy,
                width = w,
                height = h,
                opacity = template.opacity,
                shapeLabel = BoundedShapeLabel.CUSTOM_PATH,
                fillType = template.fillType,
                colorEnabled = true,
                color = template.color,
                gradient = template.gradient,
                stroke = template.stroke,
                shadow = template.shadow,
                customVectorPath = cvp
            )
            else -> ShapeLayer(
                id = id,
                name = name,
                x = cx,
                y = cy,
                width = w,
                height = h,
                shapeLabel = BoundedShapeLabel.CUSTOM_PATH,
                colorEnabled = true,
                customVectorPath = cvp
            )
        }
    }

    /**
     * Executes single-shot Pathfinder / Boolean operation on selected vector-capable layers
     * (`ShapeLayer`, `TextLayer`, `BezierLayer`, `ArrowLayer`) in project Z-order.
     * The geometry lives in [PathfinderEngine].
     */
    fun executeBooleanOp(
        context: Context,
        project: ProjectState,
        selectedIds: Set<String>,
        op: VectorBooleanOp
    ): Pair<ProjectState, String?>? {
        val pathfinderOp = when (op) {
            VectorBooleanOp.UNITE -> PathfinderOp.UNITE
            VectorBooleanOp.SUBTRACT -> PathfinderOp.MINUS_FRONT
            VectorBooleanOp.INTERSECT -> PathfinderOp.INTERSECT
            VectorBooleanOp.EXCLUDE -> PathfinderOp.EXCLUDE
        }
        return PathfinderEngine.execute(context, project, selectedIds, pathfinderOp)
            ?.let { (updated, ids) -> updated to ids.firstOrNull() }
    }

    data class ShapeBuilderCell(
        val id: Int,
        val path: Path,
        val bounds: RectF,
        val previewColor: Int,
        val templateLayer: CanvasLayer,
        val deleted: Boolean = false,
        val rings: List<List<PlanarShapeBuilderMath.Pt>> = emptyList(),
        val overrideColor: Int? = null,
        val fillNone: Boolean = false,
        val overrideStrokeEnabled: Boolean? = null,
        val overrideStrokeColor: Int? = null,
        val overrideStrokeWidth: Float? = null
    ) {
        fun buildRegion(clip: Region): Region {
            val r = Region()
            r.setPath(path, clip)
            return r
        }
    }

    data class ShapeBuilderStrokeSegment(
        val id: Int,
        val points: List<PlanarShapeBuilderMath.Pt>,
        val color: Int,
        val strokeWidth: Float,
        val templateLayer: CanvasLayer,
        val deleted: Boolean = false
    )

    internal fun flattenPathContours(
        path: Path,
        flatStepPx: Float = 0.35f,
        allowOpenTwoPoint: Boolean = false
    ): List<List<PlanarShapeBuilderMath.Pt>> = flattenPathContoursImpl(path, flatStepPx, allowOpenTwoPoint)
    internal fun flattenContoursViaPathIterator(
        path: Path,
        allowOpenTwoPoint: Boolean = false
    ): List<List<PlanarShapeBuilderMath.Pt>> = flattenContoursViaPathIteratorImpl(path, allowOpenTwoPoint)
    internal fun buildPathFromExtractedFace(face: PlanarShapeBuilderMath.ExtractedFace): Path = buildPathFromExtractedFaceImpl(face)
    class ShapeBuilderSession private constructor(
        val participatingLayerIds: Set<String>,
        val insertIndex: Int,
        private var clipRegion: Region
    ) {
        var mode: ShapeBuilderMode = ShapeBuilderMode.MERGE
        var cutMode: ShapeBuilderCutMode = ShapeBuilderCutMode.STRAIGHT_90
        var cutStraightMode: Boolean = true
            set(value) {
                field = value
                cutMode = if (value) ShapeBuilderCutMode.STRAIGHT_90 else ShapeBuilderCutMode.RANDOM
            }
        var activeColor: Int = AppDefaults.DEFAULT_SHAPE_FILL_COLOR
        var fillEnabled: Boolean = AppDefaults.DEFAULT_SHAPE_FILL_TYPE != FillType.NONE
        var hasCustomColor: Boolean = false

        var strokeEnabled: Boolean = AppDefaults.DEFAULT_SHAPE_STROKE_ENABLED
        var activeStrokeColor: Int = AppDefaults.DEFAULT_STROKE_COLOR
        var activeStrokeWidth: Float = AppDefaults.DEFAULT_STROKE_WIDTH_PX
        var hasCustomStroke: Boolean = false

        fun setCutModeValue(next: ShapeBuilderCutMode) {
            cutMode = next
            cutStraightMode = (next == ShapeBuilderCutMode.STRAIGHT_90)
        }

        fun setColor(color: Int) {
            activeColor = color
            fillEnabled = true
            hasCustomColor = true
        }

        fun setFillNone() {
            fillEnabled = false
            hasCustomColor = true
        }

        fun setStrokeColor(color: Int) {
            activeStrokeColor = color
            strokeEnabled = true
            hasCustomStroke = true
        }

        fun setStrokeNone() {
            strokeEnabled = false
            hasCustomStroke = true
        }

        fun setStrokeWidth(widthPx: Float) {
            activeStrokeWidth = widthPx.coerceIn(1f, 60f)
            if (strokeEnabled) hasCustomStroke = true
        }
        var cells: MutableList<ShapeBuilderCell> = mutableListOf()
            private set
        var strokeSegments: MutableList<ShapeBuilderStrokeSegment> = mutableListOf()
            private set
        var highlightedCellIds: LinkedHashSet<Int> = linkedSetOf()
        var highlightedStrokeIds: LinkedHashSet<Int> = linkedSetOf()
        var dragTrailPoints: MutableList<Pair<Float, Float>> = mutableListOf()
        private val undoStack = ArrayDeque<List<ShapeBuilderCell>>()
        private val redoStack = ArrayDeque<List<ShapeBuilderCell>>()
        private val undoStrokeStack = ArrayDeque<List<ShapeBuilderStrokeSegment>>()
        private val redoStrokeStack = ArrayDeque<List<ShapeBuilderStrokeSegment>>()
        private var nextCellId = 1
        private var nextStrokeId = 1
        var hasEdited: Boolean = false
            private set

        private val cellRegions = HashMap<Int, Region>()
        private val sourceCurves = ArrayList<ShapeBuilderCurveRestorer.Curve>()

        fun canUndo(): Boolean = undoStack.isNotEmpty()
        fun canRedo(): Boolean = redoStack.isNotEmpty()

        fun rebuildRegions() {
            cellRegions.clear()
            val totalB = RectF()
            var any = false
            for (c in cells) {
                if (!c.deleted) {
                    if (!any) {
                        totalB.set(c.bounds)
                        any = true
                    } else {
                        totalB.union(c.bounds)
                    }
                }
            }
            if (any) {
                clipRegion = Region(
                    floor(totalB.left - 32f).toInt(),
                    floor(totalB.top - 32f).toInt(),
                    ceil(totalB.right + 32f).toInt(),
                    ceil(totalB.bottom + 32f).toInt()
                )
            }
            for (c in cells) {
                if (!c.deleted) {
                    cellRegions[c.id] = c.buildRegion(clipRegion)
                }
            }
        }

        fun findCellAt(worldX: Float, worldY: Float, invScale: Float = 1f): ShapeBuilderCell? {
            val edgeTol = (6.5 * invScale.coerceIn(0.4f, 6.0f)).coerceIn(1.2, 18.0)
            val activeCells = cells.filter { !it.deleted }
            if (activeCells.isEmpty()) return null
            val cellRingsList = activeCells.map { cell ->
                if (cell.rings.isNotEmpty()) cell.rings else flattenPathContours(cell.path, 0.4f)
            }
            val hitIdx = PlanarShapeBuilderMath.findHitCellIndex(
                px = worldX.toDouble(),
                py = worldY.toDouble(),
                cellPolys = cellRingsList,
                edgeTol = edgeTol
            )
            if (hitIdx in activeCells.indices) {
                return activeCells[hitIdx]
            }
            val ix = worldX.roundToInt()
            val iy = worldY.roundToInt()
            for (i in activeCells.indices.reversed()) {
                val cell = activeCells[i]
                val rgn = cellRegions[cell.id]
                if (rgn != null && rgn.contains(ix, iy)) {
                    return cell
                }
            }
            return null
        }

        fun findCellsAlongSegment(
            x0: Float,
            y0: Float,
            x1: Float,
            y1: Float,
            invScale: Float = 1f
        ): List<ShapeBuilderCell> {
            val edgeTol = (6.5 * invScale.coerceIn(0.4f, 6.0f)).coerceIn(1.2, 18.0)
            val activeCells = cells.filter { !it.deleted }
            if (activeCells.isEmpty()) return emptyList()
            val cellRingsList = activeCells.map { cell ->
                if (cell.rings.isNotEmpty()) cell.rings else flattenPathContours(cell.path, 0.4f)
            }
            val hitIndices = PlanarShapeBuilderMath.findCellsAlongSegment(
                x0 = x0.toDouble(),
                y0 = y0.toDouble(),
                x1 = x1.toDouble(),
                y1 = y1.toDouble(),
                cellPolys = cellRingsList,
                edgeTol = edgeTol
            )
            return hitIndices.mapNotNull { idx -> activeCells.getOrNull(idx) }
        }

        fun findStrokeSegmentAt(worldX: Float, worldY: Float, invScale: Float = 1f): ShapeBuilderStrokeSegment? {
            val active = strokeSegments.filter { !it.deleted }
            if (active.isEmpty()) return null
            val hitTol = (7.0 * invScale.coerceIn(0.4f, 6.0f)).coerceIn(2.5, 14.0)
            val hitIdx = PlanarShapeBuilderMath.findHitStrokeSegmentIndex(
                px = worldX.toDouble(),
                py = worldY.toDouble(),
                segments = active.map { it.points },
                hitTol = hitTol
            )
            return active.getOrNull(hitIdx)
        }

        fun findStrokeSegmentsAlongSegment(
            x0: Float,
            y0: Float,
            x1: Float,
            y1: Float,
            invScale: Float = 1f
        ): List<ShapeBuilderStrokeSegment> {
            val active = strokeSegments.filter { !it.deleted }
            if (active.isEmpty()) return emptyList()
            val hitTol = (7.0 * invScale.coerceIn(0.4f, 6.0f)).coerceIn(2.5, 14.0)
            val hitIndices = PlanarShapeBuilderMath.findStrokeSegmentsAlongSegment(
                x0 = x0.toDouble(),
                y0 = y0.toDouble(),
                x1 = x1.toDouble(),
                y1 = y1.toDouble(),
                segments = active.map { it.points },
                hitTol = hitTol
            )
            return hitIndices.mapNotNull { active.getOrNull(it) }
        }

        fun commitSubtractGesture(cellIds: Set<Int>, strokeIds: Set<Int>): Boolean {
            if (cellIds.isEmpty() && strokeIds.isEmpty()) return false
            val targetCells = cells.filter { !it.deleted && it.id in cellIds }
            val targetStrokes = strokeSegments.filter { !it.deleted && it.id in strokeIds }
            if (targetCells.isEmpty() && targetStrokes.isEmpty()) return false

            val deleteCellIds = LinkedHashSet<Int>(cellIds)
            if (targetCells.isNotEmpty()) {
                val targetRingsList = targetCells.map { c ->
                    if (c.rings.isNotEmpty()) c.rings else flattenPathContours(c.path, 0.4f)
                }.filter { it.isNotEmpty() }
                if (targetRingsList.isNotEmpty()) {
                    for (c in cells) {
                        if (c.deleted || c.id in deleteCellIds) continue
                        val cRings = if (c.rings.isNotEmpty()) c.rings else flattenPathContours(c.path, 0.4f)
                        if (cRings.isNotEmpty() && PlanarShapeBuilderMath.isAdjacentMicroSliver(cRings, targetRingsList)) {
                            deleteCellIds.add(c.id)
                        }
                    }
                }
            }

            pushUndo()
            for (i in cells.indices) {
                if (cells[i].id in deleteCellIds) {
                    cells[i] = cells[i].copy(deleted = true)
                }
            }
            for (i in strokeSegments.indices) {
                if (strokeSegments[i].id in strokeIds) {
                    strokeSegments[i] = strokeSegments[i].copy(deleted = true)
                }
            }
            hasEdited = true
            rebuildRegions()
            return true
        }

        private fun samplePolylineAtFraction(
            pts: List<PlanarShapeBuilderMath.Pt>,
            totalLen: Double,
            fraction: Double
        ): PlanarShapeBuilderMath.Pt {
            val target = (totalLen * fraction).coerceIn(0.0, totalLen)
            var acc = 0.0
            for (i in 1 until pts.size) {
                val a = pts[i - 1]
                val b = pts[i]
                val segLen = kotlin.math.hypot(b.x - a.x, b.y - a.y)
                if (segLen <= 1e-6) continue
                if (acc + segLen >= target) {
                    val t = ((target - acc) / segLen).coerceIn(0.0, 1.0)
                    return PlanarShapeBuilderMath.Pt(
                        x = a.x + (b.x - a.x) * t,
                        y = a.y + (b.y - a.y) * t
                    )
                }
                acc += segLen
            }
            return pts.last()
        }

        private fun removeInternalStrokesInCells(
            mergedCells: List<ShapeBuilderCell>,
            edgeClearTol: Double = 1.2
        ) {
            if (mergedCells.isEmpty() || strokeSegments.isEmpty()) return
            val mergedData = mergedCells.mapNotNull { c ->
                val rings = if (c.rings.isNotEmpty()) c.rings else flattenPathContours(c.path, 0.4f)
                if (rings.isEmpty()) null else Triple(c.bounds, rings, true)
            }
            if (mergedData.isEmpty()) return

            for (i in strokeSegments.indices) {
                val seg = strokeSegments[i]
                if (seg.deleted || seg.points.size < 2) continue

                var totalLen = 0.0
                var minX = Double.POSITIVE_INFINITY
                var minY = Double.POSITIVE_INFINITY
                var maxX = Double.NEGATIVE_INFINITY
                var maxY = Double.NEGATIVE_INFINITY
                for (pi in seg.points.indices) {
                    val p = seg.points[pi]
                    if (p.x < minX) minX = p.x
                    if (p.y < minY) minY = p.y
                    if (p.x > maxX) maxX = p.x
                    if (p.y > maxY) maxY = p.y
                    if (pi > 0) {
                        totalLen += kotlin.math.hypot(
                            p.x - seg.points[pi - 1].x,
                            p.y - seg.points[pi - 1].y
                        )
                    }
                }
                if (totalLen <= 0.5) continue

                // Quick reject if segment bbox doesn't overlap any merged cell bbox
                var overlapsAny = false
                for ((b, _, _) in mergedData) {
                    if (maxX >= b.left - edgeClearTol &&
                        minX <= b.right + edgeClearTol &&
                        maxY >= b.top - edgeClearTol &&
                        minY <= b.bottom + edgeClearTol
                    ) {
                        overlapsAny = true
                        break
                    }
                }
                if (!overlapsAny) continue

                val fractions = if (totalLen < 8.0) doubleArrayOf(0.5) else doubleArrayOf(0.25, 0.5, 0.75)
                var insideCount = 0
                for (frac in fractions) {
                    val pt = samplePolylineAtFraction(seg.points, totalLen, frac)
                    var strictlyInside = false
                    for ((b, rings, _) in mergedData) {
                        if (pt.x < b.left - edgeClearTol || pt.x > b.right + edgeClearTol ||
                            pt.y < b.top - edgeClearTol || pt.y > b.bottom + edgeClearTol
                        ) continue
                        if (PlanarShapeBuilderMath.isPointInEvenOddRings(pt, rings) &&
                            PlanarShapeBuilderMath.distanceToEvenOddRings(pt, rings) > edgeClearTol
                        ) {
                            strictlyInside = true
                            break
                        }
                    }
                    if (strictlyInside) insideCount++
                }

                val threshold = if (fractions.size == 1) 1 else 2
                if (insideCount >= threshold) {
                    strokeSegments[i] = seg.copy(deleted = true)
                }
            }
        }

        private fun pushUndo() {
            if (undoStack.size >= 30) {
                undoStack.removeFirst()
                if (undoStrokeStack.isNotEmpty()) undoStrokeStack.removeFirst()
            }
            undoStack.addLast(cells.map { it.copy(path = Path(it.path), bounds = RectF(it.bounds)) })
            undoStrokeStack.addLast(strokeSegments.map { it.copy() })
            redoStack.clear()
            redoStrokeStack.clear()
        }

        fun undo(): Boolean {
            if (undoStack.isEmpty()) return false
            redoStack.addLast(cells.map { it.copy(path = Path(it.path), bounds = RectF(it.bounds)) })
            redoStrokeStack.addLast(strokeSegments.map { it.copy() })
            cells = undoStack.removeLast().toMutableList()
            strokeSegments = if (undoStrokeStack.isNotEmpty()) undoStrokeStack.removeLast().toMutableList() else mutableListOf()
            highlightedCellIds.clear()
            highlightedStrokeIds.clear()
            dragTrailPoints.clear()
            rebuildRegions()
            hasEdited = undoStack.isNotEmpty()
            return true
        }

        fun redo(): Boolean {
            if (redoStack.isEmpty()) return false
            undoStack.addLast(cells.map { it.copy(path = Path(it.path), bounds = RectF(it.bounds)) })
            undoStrokeStack.addLast(strokeSegments.map { it.copy() })
            cells = redoStack.removeLast().toMutableList()
            strokeSegments = if (redoStrokeStack.isNotEmpty()) redoStrokeStack.removeLast().toMutableList() else mutableListOf()
            highlightedCellIds.clear()
            highlightedStrokeIds.clear()
            dragTrailPoints.clear()
            rebuildRegions()
            hasEdited = true
            return true
        }

        fun commitGesture(cellIds: Set<Int>): Boolean {
            if (cellIds.isEmpty()) return false
            if (mode == ShapeBuilderMode.MERGE) {
                if (cellIds.size == 1) {
                    if (!hasCustomColor && !hasCustomStroke) return false
                    val targetId = cellIds.first()
                    val idx = cells.indexOfFirst { !it.deleted && it.id == targetId }
                    if (idx < 0) return false
                    pushUndo()
                    val cur = cells[idx]
                    val nextFillNone = if (hasCustomColor) !fillEnabled else cur.fillNone
                    val nextOverrideColor = if (hasCustomColor && fillEnabled) activeColor else if (hasCustomColor) null else cur.overrideColor
                    val nextPreviewColor = if (hasCustomColor) {
                        if (fillEnabled) activeColor else Color.TRANSPARENT
                    } else cur.previewColor
                    val nextStrokeEn = if (hasCustomStroke) strokeEnabled else cur.overrideStrokeEnabled
                    val nextStrokeCol = if (hasCustomStroke && strokeEnabled) activeStrokeColor else cur.overrideStrokeColor
                    val nextStrokeW = if (hasCustomStroke && strokeEnabled) activeStrokeWidth else cur.overrideStrokeWidth
                    cells[idx] = cur.copy(
                        previewColor = nextPreviewColor,
                        overrideColor = nextOverrideColor,
                        fillNone = nextFillNone,
                        overrideStrokeEnabled = nextStrokeEn,
                        overrideStrokeColor = nextStrokeCol,
                        overrideStrokeWidth = nextStrokeW
                    )
                    hasEdited = true
                    rebuildRegions()
                    return true
                }
                if (cellIds.size < 2) return false
                val toMerge = cells.filter { !it.deleted && it.id in cellIds }
                if (toMerge.size < 2) return false

                // Compute expected minimum area across all selected cells so a topological
                // edge case can NEVER drop shapes or make Merge behave like Subtract.
                fun netRingsArea(rings: List<List<PlanarShapeBuilderMath.Pt>>): Double {
                    if (rings.isEmpty()) return 0.0
                    var outerA = kotlin.math.abs(PlanarShapeBuilderMath.computeSignedArea(rings[0]))
                    for (k in 1 until rings.size) {
                        outerA = (outerA - kotlin.math.abs(PlanarShapeBuilderMath.computeSignedArea(rings[k]))).coerceAtLeast(0.0)
                    }
                    return outerA
                }

                val mergeInputs = ArrayList<PlanarShapeBuilderMath.ClosedInputPoly>(toMerge.size)
                var maxSingleArea = 0.0
                var unionBBox = RectF()
                var hasUnionBBox = false
                toMerge.forEachIndexed { idx, cell ->
                    if (!hasUnionBBox) {
                        unionBBox.set(cell.bounds)
                        hasUnionBBox = true
                    } else {
                        unionBBox.union(cell.bounds)
                    }
                    val rawRings = if (cell.rings.isNotEmpty()) cell.rings else flattenPathContours(cell.path, flatStepPx = 0.22f)
                    val cellRings = PlanarShapeBuilderMath.cleanAndFilterRings(rawRings, minArea = 0.5, minThickness = 0.12)
                    if (cellRings.isNotEmpty()) {
                        val a = netRingsArea(cellRings)
                        if (a > maxSingleArea) maxSingleArea = a
                        mergeInputs.add(
                            PlanarShapeBuilderMath.ClosedInputPoly(
                                ownerIndex = idx,
                                color = cell.previewColor,
                                rings = cellRings
                            )
                        )
                    }
                }

                val mFillNone = hasCustomColor && !fillEnabled
                val mPreviewColor = when {
                    mFillNone -> Color.TRANSPARENT
                    hasCustomColor -> activeColor
                    else -> toMerge.first().previewColor
                }
                val mOverrideColor = when {
                    mFillNone -> null
                    hasCustomColor -> activeColor
                    else -> toMerge.first().overrideColor
                }
                val mStrokeEn = if (hasCustomStroke) strokeEnabled else toMerge.first().overrideStrokeEnabled
                val mStrokeCol = if (hasCustomStroke && strokeEnabled) activeStrokeColor else toMerge.first().overrideStrokeColor
                val mStrokeW = if (hasCustomStroke && strokeEnabled) activeStrokeWidth else toMerge.first().overrideStrokeWidth

                // Only accept planar merge output if EVERY selected cell contributed AND
                // total output area didn't shrink below the largest selected shape (zero-loss guard).
                val mergedFaces = if (mergeInputs.size == toMerge.size && mergeInputs.size >= 2) {
                    PlanarShapeBuilderMath.mergeFaces(mergeInputs, weldEps = 0.35)
                } else emptyList()

                val validFaces = mergedFaces.mapNotNull { face ->
                    val outer = PlanarShapeBuilderMath.cleanupPolygonRing(face.outer)
                    if (PlanarShapeBuilderMath.isSliverOrDegenerateRing(outer, minArea = 1.0, minThickness = 0.18)) {
                        null
                    } else {
                        val cleanHoles = PlanarShapeBuilderMath.cleanAndFilterRings(face.holes, minArea = 1.0, minThickness = 0.18)
                        face.copy(outer = outer, holes = cleanHoles)
                    }
                }

                val outputArea = validFaces.sumOf { face ->
                    var a = kotlin.math.abs(PlanarShapeBuilderMath.computeSignedArea(face.outer))
                    for (h in face.holes) {
                        a = (a - kotlin.math.abs(PlanarShapeBuilderMath.computeSignedArea(h))).coerceAtLeast(0.0)
                    }
                    a
                }
                val topoHealthy = validFaces.isNotEmpty() &&
                    (maxSingleArea <= 1.0 || outputArea >= maxSingleArea * 0.96)

                val candidateCells = ArrayList<ShapeBuilderCell>(validFaces.size.coerceAtLeast(1))
                if (topoHealthy) {
                    for (face in validFaces) {
                        val facePath = ShapeBuilderCurveRestorer.buildPath(face, sourceCurves)
                        val b = RectF()
                        facePath.computeBounds(b, true)
                        if (facePath.isEmpty || b.width() < 0.8f || b.height() < 0.8f) continue
                        val faceRings = ArrayList<List<PlanarShapeBuilderMath.Pt>>(1 + face.holes.size).apply {
                            add(face.outer)
                            addAll(face.holes)
                        }
                        candidateCells.add(
                            ShapeBuilderCell(
                                id = nextCellId++,
                                path = facePath,
                                bounds = b,
                                previewColor = mPreviewColor,
                                templateLayer = toMerge.first().templateLayer,
                                deleted = false,
                                rings = faceRings,
                                overrideColor = mOverrideColor,
                                fillNone = mFillNone,
                                overrideStrokeEnabled = mStrokeEn,
                                overrideStrokeColor = mStrokeCol,
                                overrideStrokeWidth = mStrokeW
                            )
                        )
                    }
                }

                // Exact Skia Path.Op.UNION fallback if planar merge dropped any cell or area
                if (candidateCells.isEmpty()) {
                    val rawUnion = Path(toMerge.first().path)
                    for (i in 1 until toMerge.size) {
                        val nextPath = toMerge[i].path
                        val opResult = Path()
                        if (opResult.op(rawUnion, nextPath, Path.Op.UNION) && !opResult.isEmpty) {
                            rawUnion.set(opResult)
                        } else {
                            // If a specific pairwise Path.Op fails, combine contours with non-zero winding
                            rawUnion.addPath(nextPath)
                        }
                    }
                    val sanitized = sanitizePath(rawUnion, flatStepPx = 0.22f)
                    val sanB = RectF()
                    sanitized.computeBounds(sanB, true)
                    val rawB = RectF()
                    rawUnion.computeBounds(rawB, true)
                    val finalUnion = if (!sanitized.isEmpty &&
                        sanB.width() >= rawB.width() * 0.90f &&
                        sanB.height() >= rawB.height() * 0.90f
                    ) sanitized else rawUnion
                    val fb = RectF()
                    finalUnion.computeBounds(fb, true)
                    if (!finalUnion.isEmpty && fb.width() >= 0.8f && fb.height() >= 0.8f) {
                        val cleanRings = PlanarShapeBuilderMath.cleanAndFilterRings(
                            flattenPathContours(finalUnion, flatStepPx = 0.22f),
                            minArea = 0.8,
                            minThickness = 0.15
                        )
                        candidateCells.add(
                            ShapeBuilderCell(
                                id = nextCellId++,
                                path = finalUnion,
                                bounds = fb,
                                previewColor = mPreviewColor,
                                templateLayer = toMerge.first().templateLayer,
                                deleted = false,
                                rings = cleanRings,
                                overrideColor = mOverrideColor,
                                fillNone = mFillNone,
                                overrideStrokeEnabled = mStrokeEn,
                                overrideStrokeColor = mStrokeCol,
                                overrideStrokeWidth = mStrokeW
                            )
                        )
                    }
                }

                // Never delete the selected cells if building the merged output produced nothing.
                if (candidateCells.isEmpty()) return false

                pushUndo()
                cells.removeAll { it.id in cellIds }
                cells.addAll(candidateCells)
                // Adobe Illustrator parity: remove internal slicing stroke segments lying inside the merged region
                // while preserving outer perimeter lines and unmerged segments outside.
                removeInternalStrokesInCells(candidateCells)
                hasEdited = true
                rebuildRegions()
                return true
            } else {
                val targetCells = cells.filter { !it.deleted && it.id in cellIds }
                if (targetCells.isEmpty()) return false
                val targetRingsList = targetCells.map { c ->
                    if (c.rings.isNotEmpty()) c.rings else flattenPathContours(c.path, 0.4f)
                }.filter { it.isNotEmpty() }

                val deleteIds = LinkedHashSet<Int>(cellIds)
                if (targetRingsList.isNotEmpty()) {
                    for (c in cells) {
                        if (c.deleted || c.id in deleteIds) continue
                        val cRings = if (c.rings.isNotEmpty()) c.rings else flattenPathContours(c.path, 0.4f)
                        if (cRings.isNotEmpty() && PlanarShapeBuilderMath.isAdjacentMicroSliver(cRings, targetRingsList)) {
                            deleteIds.add(c.id)
                        }
                    }
                }

                pushUndo()
                for (i in cells.indices) {
                    if (cells[i].id in deleteIds) {
                        cells[i] = cells[i].copy(deleted = true)
                    }
                }
                hasEdited = true
                rebuildRegions()
                return true
            }
        }

        /**
         * [invScale] = world units per screen pixel, so the finger tolerance stays the same at every zoom.
         * Only the cells that the line really splits are rebuilt; all others stay untouched.
         */
        fun cutWithPolyline(
            rawPoints: List<Pair<Float, Float>>,
            straightLine: Boolean = cutStraightMode,
            invScale: Float = 1f
        ): Boolean {
            if (rawPoints.size < 2) return false
            val rawPts = rawPoints.map { PlanarShapeBuilderMath.Pt(it.first.toDouble(), it.second.toDouble()) }
            val linePts = if (straightLine || rawPts.size == 2) {
                listOf(rawPts.first(), rawPts.last())
            } else {
                smoothOpenLine(PlanarShapeBuilderMath.simplifyPolyline(rawPts, 1.1 * invScale))
            }
            if (linePts.size < 2) return false

            var lineLen = 0.0
            for (i in 0 until linePts.lastIndex) {
                lineLen += hypot(linePts[i + 1].x - linePts[i].x, linePts[i + 1].y - linePts[i].y)
            }
            if (lineLen < 4.0 * invScale) return false

            val next = ArrayList<ShapeBuilderCell>(cells.size + 4)
            var changed = false
            for (cell in cells) {
                val pieces = if (cell.deleted) emptyList() else splitCell(cell, linePts, 10.0 * invScale)
                if (pieces.size < 2) {
                    next.add(cell)
                } else {
                    next.addAll(pieces)
                    changed = true
                }
            }
            if (!changed) return false

            pushUndo()
            cells = next
            hasEdited = true
            rebuildRegions()
            return true
        }

        private fun splitCell(
            cell: ShapeBuilderCell,
            line: List<PlanarShapeBuilderMath.Pt>,
            snapTol: Double
        ): List<ShapeBuilderCell> {
            val rawRings = if (cell.rings.isNotEmpty()) cell.rings else flattenPathContours(cell.path, flatStepPx = 0.22f)
            val rings = PlanarShapeBuilderMath.cleanAndFilterRings(rawRings, minArea = 1.0, minThickness = 0.2)
            if (rings.isEmpty()) return emptyList()
            val input = listOf(
                PlanarShapeBuilderMath.ClosedInputPoly(ownerIndex = 0, color = cell.previewColor, rings = rings)
            )
            fun facesWith(lines: List<List<PlanarShapeBuilderMath.Pt>>) =
                PlanarShapeBuilderMath.extractFaces(closedPolys = input, openPolylines = lines, weldEps = 0.08)
                    .filter { f ->
                        val outer = PlanarShapeBuilderMath.cleanupPolygonRing(f.outer)
                        !PlanarShapeBuilderMath.isSliverOrDegenerateRing(outer, minArea = 1.2, minThickness = 0.2)
                    }
            val faces = facesWith(listOf(extendNearBoundaryEndpoints(line, input, snapTol)))
            if (faces.size < 2 || faces.size <= facesWith(emptyList()).size) return emptyList()

            return faces.mapNotNull { f ->
                val outer = PlanarShapeBuilderMath.cleanupPolygonRing(f.outer)
                val holes = PlanarShapeBuilderMath.cleanAndFilterRings(f.holes, minArea = 1.2, minThickness = 0.2)
                val path = ShapeBuilderCurveRestorer.buildPath(f.copy(outer = outer, holes = holes), sourceCurves)
                val b = RectF()
                path.computeBounds(b, true)
                if (b.width() < 0.8f || b.height() < 0.8f) null
                else cell.copy(id = nextCellId++, path = path, bounds = b, rings = listOf(outer) + holes)
            }
        }

        /** Chaikin smoothing for freehand cuts; both sides of the cut share the same points. */
        private fun smoothOpenLine(
            pts: List<PlanarShapeBuilderMath.Pt>
        ): List<PlanarShapeBuilderMath.Pt> {
            var cur = pts
            repeat(3) {
                if (cur.size < 3) return cur
                val out = ArrayList<PlanarShapeBuilderMath.Pt>(cur.size * 2)
                out.add(cur.first())
                for (i in 0 until cur.lastIndex) {
                    val a = cur[i]
                    val b = cur[i + 1]
                    out.add(PlanarShapeBuilderMath.Pt(a.x * 0.75 + b.x * 0.25, a.y * 0.75 + b.y * 0.25))
                    out.add(PlanarShapeBuilderMath.Pt(a.x * 0.25 + b.x * 0.75, a.y * 0.25 + b.y * 0.75))
                }
                out.add(cur.last())
                cur = out
            }
            return cur
        }

        private fun extendNearBoundaryEndpoints(
            pts: List<PlanarShapeBuilderMath.Pt>,
            polys: List<PlanarShapeBuilderMath.ClosedInputPoly>,
            snapTol: Double
        ): List<PlanarShapeBuilderMath.Pt> {
            if (pts.size < 2) return pts
            val mutable = pts.toMutableList()
            val p0 = mutable[0]
            val p1 = mutable[1]
            val dx0 = p0.x - p1.x
            val dy0 = p0.y - p1.y
            val len0 = hypot(dx0, dy0)
            if (len0 > 1e-3 && isNearAnyEdge(p0, polys, snapTol)) {
                mutable[0] = PlanarShapeBuilderMath.Pt(p0.x + (dx0 / len0) * (snapTol + 0.5), p0.y + (dy0 / len0) * (snapTol + 0.5))
            }
            val pn = mutable[mutable.lastIndex]
            val prev = mutable[mutable.lastIndex - 1]
            val dxn = pn.x - prev.x
            val dyn = pn.y - prev.y
            val lenn = hypot(dxn, dyn)
            if (lenn > 1e-3 && isNearAnyEdge(pn, polys, snapTol)) {
                mutable[mutable.lastIndex] = PlanarShapeBuilderMath.Pt(pn.x + (dxn / lenn) * (snapTol + 0.5), pn.y + (dyn / lenn) * (snapTol + 0.5))
            }
            return mutable
        }

        private fun isNearAnyEdge(
            pt: PlanarShapeBuilderMath.Pt,
            polys: List<PlanarShapeBuilderMath.ClosedInputPoly>,
            tol: Double
        ): Boolean {
            for (poly in polys) {
                for (ring in poly.rings) {
                    if (ring.size < 2) continue
                    for (i in ring.indices) {
                        val a = ring[i]
                        val b = ring[(i + 1) % ring.size]
                        val dx = b.x - a.x
                        val dy = b.y - a.y
                        val lenSq = dx * dx + dy * dy
                        val d = if (lenSq <= 1e-9) hypot(pt.x - a.x, pt.y - a.y) else {
                            val t = (((pt.x - a.x) * dx + (pt.y - a.y) * dy) / lenSq).coerceIn(0.0, 1.0)
                            hypot(pt.x - (a.x + t * dx), pt.y - (a.y + t * dy))
                        }
                        if (d <= tol) return true
                    }
                }
            }
            return false
        }

        fun applyToProject(project: ProjectState): Pair<ProjectState, Set<String>> {
            val activeCells = cells.filter { !it.deleted }
            val resultShapes = ArrayList<ShapeLayer>(activeCells.size)
            val stamp = System.currentTimeMillis()
            val seq = MediaImportHelper.nextSequenceId()
            activeCells.forEachIndexed { idx, cell ->
                val created = serializeWorldPathToShapeLayer(
                    worldPath = cell.path,
                    templateLayer = cell.templateLayer,
                    id = "shp_sb_${stamp}_${seq}_$idx",
                    name = if (activeCells.size == 1) "Built Shape" else "Shape Part ${idx + 1}"
                )
                if (created != null) {
                    var finalShape = when {
                        cell.fillNone -> created.copy(
                            fillType = FillType.NONE,
                            colorEnabled = false,
                            color = Color.TRANSPARENT,
                            fillOpacity = 100,
                            textureUri = null
                        )
                        cell.overrideColor != null -> created.copy(
                            fillType = FillType.COLOR,
                            colorEnabled = true,
                            color = cell.overrideColor,
                            fillOpacity = if (created.fillOpacity <= 0) 100 else created.fillOpacity,
                            textureUri = null
                        )
                        else -> created
                    }
                    if (cell.overrideStrokeEnabled != null) {
                        val stEn = cell.overrideStrokeEnabled
                        finalShape = finalShape.copy(
                            stroke = finalShape.stroke.copy(
                                enabled = stEn,
                                color = if (stEn) (cell.overrideStrokeColor ?: finalShape.stroke.color) else finalShape.stroke.color,
                                width = if (stEn) (cell.overrideStrokeWidth ?: if (finalShape.stroke.width > 0f) finalShape.stroke.width else AppDefaults.DEFAULT_STROKE_WIDTH_PX) else finalShape.stroke.width
                            )
                        )
                    }
                    resultShapes.add(finalShape)
                }
            }
            val resultOutputs = ArrayList<CanvasLayer>(resultShapes.size + strokeSegments.size)
            resultOutputs.addAll(resultShapes)
            val activeStrokes = strokeSegments.filter { !it.deleted && it.points.size >= 2 }
            activeStrokes.filter { seg ->
                if (Color.alpha(seg.color) <= 0 || seg.strokeWidth <= 0f) return@filter false
                var segLen = 0.0
                for (pi in 1 until seg.points.size) {
                    segLen += kotlin.math.hypot(
                        seg.points[pi].x - seg.points[pi - 1].x,
                        seg.points[pi].y - seg.points[pi - 1].y
                    )
                }
                segLen >= 2.0
            }.forEachIndexed { sIdx, seg ->
                var minX = Float.POSITIVE_INFINITY
                var minY = Float.POSITIVE_INFINITY
                var maxX = Float.NEGATIVE_INFINITY
                var maxY = Float.NEGATIVE_INFINITY
                for (pt in seg.points) {
                    val fx = pt.x.toFloat()
                    val fy = pt.y.toFloat()
                    if (fx < minX) minX = fx
                    if (fy < minY) minY = fy
                    if (fx > maxX) maxX = fx
                    if (fy > maxY) maxY = fy
                }
                val w = max(1f, maxX - minX)
                val h = max(1f, maxY - minY)
                val cx = (minX + maxX) * 0.5f
                val cy = (minY + maxY) * 0.5f
                val anchors = seg.points.map { pt ->
                    BezierAnchor(
                        x = ((pt.x.toFloat() - cx) / w) + 0.5f,
                        y = ((pt.y.toFloat() - cy) / h) + 0.5f
                    )
                }
                val tmpl = seg.templateLayer
                resultOutputs.add(
                    BezierLayer(
                        id = "bez_sb_${stamp}_${seq}_$sIdx",
                        name = if (activeStrokes.size == 1) "Trimmed Line" else "Line Part ${sIdx + 1}",
                        x = cx,
                        y = cy,
                        width = w,
                        height = h,
                        opacity = tmpl.opacity,
                        anchors = anchors,
                        closed = false,
                        fillEnabled = false,
                        color = seg.color,
                        stroke = StrokeConfig(
                            enabled = Color.alpha(seg.color) > 0 && seg.strokeWidth > 0f,
                            color = seg.color,
                            width = seg.strokeWidth.coerceAtLeast(0f),
                            joinStyle = when (val tl = seg.templateLayer) {
                                is ShapeLayer -> tl.stroke.joinStyle
                                is BezierLayer -> tl.stroke.joinStyle
                                is ArrowLayer -> tl.stroke.joinStyle
                                else -> 2
                            },
                            capStyle = when (val tl = seg.templateLayer) {
                                is ShapeLayer -> tl.stroke.capStyle
                                is BezierLayer -> tl.stroke.capStyle
                                is ArrowLayer -> tl.stroke.capStyle
                                else -> 0
                            }
                        )
                    )
                )
            }
            val newLayers = ArrayList<CanvasLayer>(project.layers.size + resultOutputs.size)
            var inserted = false
            for (i in project.layers.indices) {
                val l = project.layers[i]
                if (l.id in participatingLayerIds) {
                    if (i == insertIndex && !inserted) {
                        newLayers.addAll(resultOutputs)
                        inserted = true
                    }
                } else {
                    newLayers.add(l)
                }
            }
            if (!inserted) {
                newLayers.addAll(resultOutputs)
            }
            return project.copy(layers = newLayers) to resultOutputs.map { it.id }.toCollection(LinkedHashSet())
        }

        companion object {
            fun create(
                context: Context,
                project: ProjectState,
                targetLayers: List<CanvasLayer>
            ): ShapeBuilderSession? {
                val valid = targetLayers.filter { isBooleanSupported(it) }
                if (valid.isEmpty()) return null

                val closedInputs = ArrayList<PlanarShapeBuilderMath.ClosedInputPoly>(valid.size)
                val closedLayerRefs = ArrayList<Pair<CanvasLayer, Int>>(valid.size)
                val openPolylines = ArrayList<List<PlanarShapeBuilderMath.Pt>>()
                val curves = ArrayList<ShapeBuilderCurveRestorer.Curve>()
                val openMeta = ArrayList<Triple<CanvasLayer, Int, Float>>()
                val totalBounds = RectF()
                val tmpB = RectF()
                var hasAnyBounds = false

                for (layer in valid) {
                    val p = extractWorldVectorPath(context, layer)
                    if (p.isEmpty) continue
                    curves.addAll(ShapeBuilderCurveRestorer.collect(p))
                    p.computeBounds(tmpB, true)
                    if (!hasAnyBounds) {
                        totalBounds.set(tmpB)
                        hasAnyBounds = true
                    } else {
                        totalBounds.union(tmpB)
                    }
                    val isFillNone = when (layer) {
                        is ShapeLayer -> layer.effectiveFillType() == FillType.NONE || layer.fillOpacity <= 0
                        is TextLayer -> layer.effectiveFillType() == FillType.NONE || layer.fillOpacity <= 0
                        is BezierLayer -> !layer.fillEnabled || layer.fillType == FillType.NONE
                        is ArrowLayer -> layer.fillType == FillType.NONE
                        else -> false
                    }
                    val col = if (isFillNone) {
                        Color.TRANSPARENT
                    } else when (layer) {
                        is ShapeLayer -> layer.effectiveFillColor()
                        is TextLayer -> layer.effectiveFillColor()
                        is BezierLayer -> layer.color
                        is ArrowLayer -> layer.color
                        else -> AppDefaults.DEFAULT_SHAPE_FILL_COLOR
                    }
                    val isOpenPath = isOpenVectorLayer(layer, p)
                    // Keep closed shapes strictly as zero-width vector centerline contours in the planar graph.
                    // Open lines (from Shaper, Shapes LINE, or open Bezier) act as slicing paths and remain
                    // selectable/trimmable stroke segments without vanishing (Adobe Illustrator parity).
                    if (isOpenPath) {
                        val lines = flattenPathContours(p, flatStepPx = 0.25f, allowOpenTwoPoint = true)
                        val stColor = when (layer) {
                            is BezierLayer -> if (layer.stroke.enabled && Color.alpha(layer.stroke.color) > 0) layer.stroke.color else Color.TRANSPARENT
                            is ShapeLayer -> if (layer.stroke.enabled && Color.alpha(layer.stroke.color) > 0) layer.stroke.color else Color.TRANSPARENT
                            is ArrowLayer -> if (layer.stroke.enabled && Color.alpha(layer.stroke.color) > 0) layer.stroke.color else Color.TRANSPARENT
                            else -> Color.TRANSPARENT
                        }
                        val stWidth = when (layer) {
                            is BezierLayer -> if (layer.stroke.enabled && Color.alpha(layer.stroke.color) > 0) layer.stroke.width.coerceAtLeast(0.5f) else 0f
                            is ShapeLayer -> if (layer.stroke.enabled && Color.alpha(layer.stroke.color) > 0) layer.stroke.width.coerceAtLeast(0.5f) else 0f
                            is ArrowLayer -> if (layer.stroke.enabled && Color.alpha(layer.stroke.color) > 0) layer.stroke.width.coerceAtLeast(0.5f) else 0f
                            else -> 0f
                        }
                        for (ln in lines) {
                            if (ln.size >= 2) {
                                openPolylines.add(ln)
                                openMeta.add(Triple(layer, stColor, stWidth))
                            }
                        }
                    } else {
                        val rawRings = flattenPathContours(p, flatStepPx = 0.25f)
                        val rings = PlanarShapeBuilderMath.cleanAndFilterRings(rawRings, minArea = 0.25, minThickness = 0.12)
                        if (rings.isNotEmpty()) {
                            val ownerIdx = closedLayerRefs.size
                            closedLayerRefs.add(layer to col)
                            closedInputs.add(
                                PlanarShapeBuilderMath.ClosedInputPoly(
                                    ownerIndex = ownerIdx,
                                    color = col,
                                    rings = rings,
                                    useNonZeroWinding = (layer is BezierLayer) || (p.fillType == Path.FillType.WINDING),
                                    isFillNone = isFillNone
                                )
                            )
                        }
                    }
                }

                if ((closedInputs.isEmpty() && openPolylines.isEmpty()) || !hasAnyBounds) return null

                val faces = if (closedInputs.isNotEmpty()) {
                    PlanarShapeBuilderMath.extractFaces(
                        closedPolys = closedInputs,
                        openPolylines = openPolylines,
                        weldEps = 0.06
                    )
                } else emptyList()

                val allClosedRings = closedInputs.flatMap { it.rings }
                val splitOpenSegs = if (openPolylines.isNotEmpty()) {
                    PlanarShapeBuilderMath.splitOpenPolylinesAtIntersections(
                        openLines = openPolylines.mapIndexed { idx, pts -> idx to pts },
                        closedRings = allClosedRings,
                        weldEps = 0.08,
                        minSegLen = 1.5
                    )
                } else emptyList()

                if (faces.isEmpty() && splitOpenSegs.isEmpty()) return null

                val clip = Region(
                    floor(totalBounds.left - 32f).toInt(),
                    floor(totalBounds.top - 32f).toInt(),
                    ceil(totalBounds.right + 32f).toInt(),
                    ceil(totalBounds.bottom + 32f).toInt()
                )

                val participatingIds = valid.map { it.id }.toSet()
                val insertIdx = project.layers.indexOfLast { it.id in participatingIds }.coerceAtLeast(0)
                val session = ShapeBuilderSession(
                    participatingLayerIds = participatingIds,
                    insertIndex = insertIdx,
                    clipRegion = clip
                )

                session.sourceCurves.addAll(curves)

                for (face in faces) {
                    val outerClean = PlanarShapeBuilderMath.cleanupPolygonRing(face.outer)
                    if (PlanarShapeBuilderMath.isSliverOrDegenerateRing(outerClean, minArea = 0.25, minThickness = 0.12)) {
                        continue
                    }
                    val cleanHoles = PlanarShapeBuilderMath.cleanAndFilterRings(face.holes, minArea = 0.25, minThickness = 0.12)
                    val cleanFace = face.copy(outer = outerClean, holes = cleanHoles)
                    val ref = closedLayerRefs.getOrNull(face.topOwnerIndex) ?: closedLayerRefs.first()
                    val cellPath = ShapeBuilderCurveRestorer.buildPath(cleanFace, session.sourceCurves)
                    val cb = RectF()
                    cellPath.computeBounds(cb, true)
                    if (cb.width() < 1f || cb.height() < 1f) continue
                    val faceRings = ArrayList<List<PlanarShapeBuilderMath.Pt>>(1 + cleanHoles.size).apply {
                        add(outerClean)
                        addAll(cleanHoles)
                    }
                    val origIsFillNone = when (val tl = ref.first) {
                        is ShapeLayer -> tl.effectiveFillType() == FillType.NONE || tl.fillOpacity <= 0
                        is TextLayer -> tl.effectiveFillType() == FillType.NONE || tl.fillOpacity <= 0
                        is BezierLayer -> !tl.fillEnabled || tl.fillType == FillType.NONE
                        is ArrowLayer -> tl.fillType == FillType.NONE
                        else -> false
                    }
                    session.cells.add(
                        ShapeBuilderCell(
                            id = session.nextCellId++,
                            path = cellPath,
                            bounds = cb,
                            previewColor = if (origIsFillNone) Color.TRANSPARENT else ref.second,
                            templateLayer = ref.first,
                            rings = faceRings,
                            fillNone = origIsFillNone
                        )
                    )
                }

                if (session.cells.isEmpty() && splitOpenSegs.isEmpty()) return null
                for ((ownerIdx, pts) in splitOpenSegs) {
                    val meta = openMeta.getOrNull(ownerIdx) ?: continue
                    session.strokeSegments.add(
                        ShapeBuilderStrokeSegment(
                            id = session.nextStrokeId++,
                            points = pts,
                            color = meta.second,
                            strokeWidth = meta.third,
                            templateLayer = meta.first,
                            deleted = false
                        )
                    )
                }
                session.rebuildRegions()
                return session
            }
        }
    }
}
