package com.pixani.animation

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.*
import android.media.MediaMetadataRetriever
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.Image
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.*
import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.ZipInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity() {
    private data class PixLayer(var name: String, var bitmap: Bitmap, var visible: Boolean = true, var opacity: Int = 255)
    private data class LayerSnapshot(val name: String, val bitmap: Bitmap, val visible: Boolean, val opacity: Int)
    private val frames = mutableListOf<Bitmap>()
    private val frameDurations = mutableListOf<Int>() // milliseconds per frame
    private var canvasWidth = 480
    private var canvasHeight = 480
    private val frameLayers = mutableListOf<MutableList<PixLayer>>()
    private val activeLayerIndices = mutableListOf<Int>()
    private val undo = ArrayDeque<Bitmap>()
    private val redo = ArrayDeque<Bitmap>()
    private var toolMode = 0
    private lateinit var canvasView: FrameCanvas
    private lateinit var frameLabel: TextView
    private lateinit var timeline: LinearLayout
    private lateinit var fpsLabel: TextView
    private lateinit var playbackButton: Button
    private var current = 0
    private var brushColor = Color.BLACK
    private var brushWidth = 7f
    private var fps = 12
    private var onion = true
    private var onionPreviousAlpha = 45
    private var onionNextAlpha = 28
    private var showRuler = true
    private var showGrid = false
    private var symmetry = false
    private var filledShapes = false
    private lateinit var filledShapesButton: Button
    private var eraser = false
    private var selectionRect: Rect? = null
    private var selectionBitmap: Bitmap? = null
    private var movingSelection = false
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var playing = false
    private val handler = Handler(Looper.getMainLooper())
    private val player = object : Runnable {
        override fun run() {
            if (!playing || frames.isEmpty()) return
            finishSelectionForFrameChange()
            current = (current + 1) % frames.size
            refresh()
            handler.postDelayed(this, frameDurations.getOrElse(current) { 1000 / fps }.toLong().coerceIn(16L, 10000L))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(13, 13, 18)
        window.navigationBarColor = Color.rgb(13, 13, 18)
        val firstLayer = PixLayer("Capa 1", Bitmap.createBitmap(canvasWidth, canvasHeight, Bitmap.Config.ARGB_8888))
        frameLayers += mutableListOf(firstLayer)
        activeLayerIndices += 0
        frames += firstLayer.bitmap
        frameDurations += 1000 / fps
        buildUi()
        refresh()
        restoreAutosave()
    }

    private fun ensureLayerState() {
        while (frameLayers.size < frames.size) {
            val index = frameLayers.size
            frameLayers += mutableListOf(PixLayer("Capa 1", frames[index]))
            activeLayerIndices += 0
        }
        while (frameLayers.size > frames.size) frameLayers.removeAt(frameLayers.lastIndex)
        while (activeLayerIndices.size < frames.size) activeLayerIndices += 0
        while (activeLayerIndices.size > frames.size) activeLayerIndices.removeAt(activeLayerIndices.lastIndex)
        frameLayers.forEachIndexed { frameIndex, layers ->
            if (layers.isEmpty()) layers += PixLayer("Capa 1", frames[frameIndex])
            activeLayerIndices[frameIndex] = activeLayerIndices[frameIndex].coerceIn(0, layers.lastIndex)
            frames[frameIndex] = layers[activeLayerIndices[frameIndex]].bitmap
        }
    }

    private fun canAllocateBitmaps(count: Int, width: Int, height: Int, budgetFraction: Double = 0.40): Boolean {
        if (count <= 0 || width <= 0 || height <= 0) return false
        val runtime = Runtime.getRuntime()
        val available = (runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()).coerceAtLeast(0L)
        val required = count.toLong() * width.toLong() * height.toLong() * 4L
        return required <= (available * budgetFraction).toLong()
    }

    private fun historyLimit(bitmap: Bitmap): Int {
        val runtime = Runtime.getRuntime()
        val available = (runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()).coerceAtLeast(0L)
        val bytes = bitmap.width.toLong() * bitmap.height.toLong() * 4L
        return ((available * 0.20) / bytes.coerceAtLeast(1L)).toInt().coerceIn(1, 12)
    }

    private fun hasLayerLoadBudget(layerCount: Int, width: Int, height: Int): Boolean {
        val runtime = Runtime.getRuntime()
        val available = (runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()).coerceAtLeast(0L)
        val required = layerCount.toLong() * width.toLong() * height.toLong() * 4L
        return required <= (available * 0.35).toLong()
    }

    private fun activeLayer(): PixLayer {
        ensureLayerState()
        return frameLayers[current][activeLayerIndices[current]]
    }

    private fun composeLayers(layers: List<LayerSnapshot>, width: Int, height: Int): Bitmap {
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        layers.forEach { layer ->
            if (layer.visible && !layer.bitmap.isRecycled && layer.opacity > 0) {
                val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = layer.opacity.coerceIn(0, 255) }
                canvas.drawBitmap(layer.bitmap, null, Rect(0, 0, width, height), paint)
            }
        }
        return output
    }

    private fun composeFrame(index: Int): Bitmap {
        val layers = frameLayers[index].map { LayerSnapshot(it.name, it.bitmap, it.visible, it.opacity) }
        return composeLayers(layers, canvasWidth, canvasHeight)
    }

    private fun drawFrameLayers(canvas: Canvas, index: Int, destination: RectF, overallAlpha: Int = 255) {
        frameLayers[index].forEach { layer ->
            if (layer.visible && layer.opacity > 0 && !layer.bitmap.isRecycled) {
                val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                    alpha = (layer.opacity * overallAlpha / 255).coerceIn(0, 255)
                }
                canvas.drawBitmap(layer.bitmap, null, destination, paint)
            }
        }
    }

    private fun composeThumbnail(index: Int): Bitmap {
        val maxWidth = dp(42).coerceAtLeast(1)
        val maxHeight = dp(34).coerceAtLeast(1)
        val sourceWidth = frames[index].width
        val sourceHeight = frames[index].height
        val scale = min(maxWidth.toFloat() / sourceWidth, maxHeight.toFloat() / sourceHeight)
        val width = (sourceWidth * scale).toInt().coerceAtLeast(1)
        val height = (sourceHeight * scale).toInt().coerceAtLeast(1)
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        frameLayers[index].forEach { layer ->
            if (layer.visible && layer.opacity > 0 && !layer.bitmap.isRecycled) {
                val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = layer.opacity }
                canvas.drawBitmap(layer.bitmap, null, Rect(0, 0, width, height), paint)
            }
        }
        return output
    }

    private fun snapshotLayerStacks(): List<List<LayerSnapshot>> {
        commitSelectionMove()
        ensureLayerState()
        val runtime = Runtime.getRuntime()
        val availableHeap = (runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()).coerceAtLeast(0L)
        val estimated = frameLayers.sumOf { layers ->
            layers.sumOf { layer -> layer.bitmap.width.toLong() * layer.bitmap.height.toLong() * 4L }
        }
        if (estimated > (availableHeap * 0.35).toLong()) {
            throw IllegalStateException("Las capas necesitan aproximadamente ${estimated / (1024 * 1024)} MiB para guardarse. Reduce capas o cierra otras apps.")
        }
        val result = mutableListOf<List<LayerSnapshot>>()
        try {
            frameLayers.forEach { layers ->
                val copied = mutableListOf<LayerSnapshot>()
                result += copied
                layers.forEach { layer ->
                    val bitmap = layer.bitmap.copy(Bitmap.Config.ARGB_8888, false)
                        ?: throw OutOfMemoryError("No se pudo copiar una capa")
                    copied += LayerSnapshot(layer.name, bitmap, layer.visible, layer.opacity)
                }
            }
            return result
        } catch (error: Throwable) {
            result.forEach { layers -> layers.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() } }
            if (error is OutOfMemoryError) throw IllegalStateException("Memoria insuficiente para guardar las capas.")
            throw error
        }
    }

    private fun releaseLayerSnapshots(snapshots: List<List<LayerSnapshot>>) {
        snapshots.forEach { layers -> layers.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() } }
    }

    private fun showCanvasSizeDialog() {
        if (playing) togglePlayback()
        val widthField = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "Ancho (64–1024)"
            setText(canvasWidth.toString())
        }
        val heightField = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "Alto (64–1024)"
            setText(canvasHeight.toString())
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(4))
            addView(TextView(this@MainActivity).apply { text = "Ancho"; setTextColor(Color.WHITE) })
            addView(widthField)
            addView(TextView(this@MainActivity).apply { text = "Alto"; setTextColor(Color.WHITE) })
            addView(heightField)
        }
        AlertDialog.Builder(this).setTitle("Tamaño del lienzo")
            .setView(panel)
            .setMessage("Se escalará el contenido de todas las capas. Usa dimensiones pares para exportar MP4.")
            .setPositiveButton("Aplicar") { _, _ ->
                val newWidth = widthField.text.toString().toIntOrNull()
                val newHeight = heightField.text.toString().toIntOrNull()
                if (newWidth == null || newHeight == null || newWidth !in 64..1024 || newHeight !in 64..1024 || newWidth % 2 != 0 || newHeight % 2 != 0) {
                    Toast.makeText(this, "Usa números pares entre 64 y 1024", Toast.LENGTH_LONG).show()
                } else resizeCanvas(newWidth, newHeight)
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun resizeCanvas(newWidth: Int, newHeight: Int) {
        if (newWidth == canvasWidth && newHeight == canvasHeight) return
        finishSelectionForFrameChange()
        ensureLayerState()
        val allLayers = frameLayers.flatten()
        val bytesNeeded = allLayers.size.toLong() * newWidth.toLong() * newHeight.toLong() * 4L
        val runtime = Runtime.getRuntime()
        val available = (runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()).coerceAtLeast(0L)
        if (bytesNeeded > (available * 0.55).toLong()) {
            Toast.makeText(this, "El nuevo lienzo necesita aproximadamente ${bytesNeeded / (1024 * 1024)} MiB. Reduce el tamaño o las capas.", Toast.LENGTH_LONG).show()
            return
        }
        val replacements = mutableListOf<Pair<PixLayer, Bitmap>>()
        try {
            allLayers.forEach { layer ->
                val resized = Bitmap.createBitmap(newWidth, newHeight, Bitmap.Config.ARGB_8888)
                val scale = min(newWidth.toFloat() / layer.bitmap.width, newHeight.toFloat() / layer.bitmap.height)
                val targetWidth = layer.bitmap.width * scale
                val targetHeight = layer.bitmap.height * scale
                val left = (newWidth - targetWidth) / 2f
                val top = (newHeight - targetHeight) / 2f
                Canvas(resized).drawBitmap(
                    layer.bitmap, null, RectF(left, top, left + targetWidth, top + targetHeight),
                    Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                )
                replacements += layer to resized
            }
        } catch (_: OutOfMemoryError) {
            replacements.forEach { if (!it.second.isRecycled) it.second.recycle() }
            Toast.makeText(this, "No hay memoria para cambiar el tamaño del lienzo. No se modificó el proyecto.", Toast.LENGTH_LONG).show()
            return
        } catch (_: Exception) {
            replacements.forEach { if (!it.second.isRecycled) it.second.recycle() }
            Toast.makeText(this, "No se pudo cambiar el tamaño del lienzo.", Toast.LENGTH_LONG).show()
            return
        }
        replacements.forEach { (layer, resized) ->
            val old = layer.bitmap
            layer.bitmap = resized
            if (!old.isRecycled) old.recycle()
        }
        canvasWidth = newWidth
        canvasHeight = newHeight
        ensureLayerState()
        clearHistory()
        zoom = 1f
        panX = 0f
        panY = 0f
        refresh()
        Toast.makeText(this, "Lienzo cambiado a ${newWidth} × ${newHeight}", Toast.LENGTH_LONG).show()
    }

    private fun showLayerManager() {
        if (playing) togglePlayback()
        ensureLayerState()
        val labels = frameLayers[current].mapIndexed { index, layer ->
            (if (index == activeLayerIndices[current]) "● " else "") + layer.name +
                (if (layer.visible) " · visible" else " · oculta") + " · ${layer.opacity * 100 / 255}%"
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Capas · cuadro ${current + 1}")
            .setItems(labels) { _, which ->
                finishSelectionForFrameChange()
                activeLayerIndices[current] = which
                frames[current] = frameLayers[current][which].bitmap
                clearHistory()
                refresh()
                showLayerActions()
            }
            .setPositiveButton("Nueva capa") { _, _ -> addLayer() }
            .setNeutralButton("Administrar") { _, _ -> showLayerActions() }
            .setNegativeButton("Cerrar", null).show()
    }

    private fun showLayerActions() {
        val actions = arrayOf("Nueva capa", "Duplicar capa activa", "Renombrar", "Mostrar/ocultar", "Opacidad", "Subir", "Bajar", "Fusionar hacia abajo", "Eliminar")
        AlertDialog.Builder(this).setTitle("Administrar capas").setItems(actions) { _, action ->
            when (action) {
                0 -> addLayer()
                1 -> duplicateLayer()
                2 -> renameLayer()
                3 -> toggleLayerVisibility()
                4 -> editLayerOpacity()
                5 -> reorderLayer(1)
                6 -> reorderLayer(-1)
                7 -> mergeLayerDown()
                8 -> deleteLayer()
            }
        }.show()
    }

    private fun addLayer() {
        finishSelectionForFrameChange()
        ensureLayerState()
        val layers = frameLayers[current]
        if (layers.size >= 12) { Toast.makeText(this, "Máximo 12 capas por fotograma", Toast.LENGTH_SHORT).show(); return }
        if (!canAllocateBitmaps(1, frames[current].width, frames[current].height)) {
            Toast.makeText(this, "Memoria reservada para mantener estable PixAni. No se añadió la capa.", Toast.LENGTH_LONG).show()
            return
        }
        val bitmap = try {
            Bitmap.createBitmap(frames[current].width, frames[current].height, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            Toast.makeText(this, "No hay memoria para crear otra capa", Toast.LENGTH_LONG).show()
            return
        }
        layers.add(activeLayerIndices[current] + 1, PixLayer("Capa ${layers.size + 1}", bitmap))
        activeLayerIndices[current]++
        frames[current] = bitmap
        clearHistory()
        refresh()
    }

    private fun duplicateLayer() {
        finishSelectionForFrameChange()
        val layers = frameLayers[current]
        if (layers.size >= 12) { Toast.makeText(this, "Máximo 12 capas por fotograma", Toast.LENGTH_SHORT).show(); return }
        val source = activeLayer()
        if (!canAllocateBitmaps(1, source.bitmap.width, source.bitmap.height)) {
            Toast.makeText(this, "Memoria reservada para mantener estable PixAni. No se duplicó la capa.", Toast.LENGTH_LONG).show()
            return
        }
        val copy = try { source.bitmap.copy(Bitmap.Config.ARGB_8888, true) } catch (_: OutOfMemoryError) { null }
        if (copy == null) { Toast.makeText(this, "Memoria insuficiente para duplicar la capa", Toast.LENGTH_LONG).show(); return }
        val index = activeLayerIndices[current] + 1
        layers.add(index, PixLayer(source.name + " copia", copy, source.visible, source.opacity))
        activeLayerIndices[current] = index
        frames[current] = copy
        clearHistory()
        refresh()
    }

    private fun renameLayer() {
        val layer = activeLayer()
        val field = EditText(this).apply { setText(layer.name); setSelection(text.length) }
        AlertDialog.Builder(this).setTitle("Nombre de capa").setView(field)
            .setPositiveButton("Guardar") { _, _ ->
                val name = field.text.toString().trim().take(32)
                if (name.isNotEmpty()) layer.name = name
                refresh()
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun toggleLayerVisibility() {
        val layer = activeLayer()
        layer.visible = !layer.visible
        refresh()
    }

    private fun editLayerOpacity() {
        val layer = activeLayer()
        val seek = SeekBar(this).apply { max = 255; progress = layer.opacity }
        AlertDialog.Builder(this).setTitle("Opacidad de ${layer.name}").setView(seek)
            .setPositiveButton("Aplicar") { _, _ -> layer.opacity = seek.progress; refresh() }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun reorderLayer(delta: Int) {
        finishSelectionForFrameChange()
        val layers = frameLayers[current]
        val from = activeLayerIndices[current]
        val to = from + delta
        if (to !in layers.indices) return
        val layer = layers.removeAt(from)
        layers.add(to, layer)
        activeLayerIndices[current] = to
        frames[current] = layers[to].bitmap
        refresh()
    }

    private fun mergeLayerDown() {
        finishSelectionForFrameChange()
        val layers = frameLayers[current]
        val index = activeLayerIndices[current]
        if (index <= 0) {
            Toast.makeText(this, "La capa ya está en la base", Toast.LENGTH_SHORT).show()
            return
        }
        val upper = layers[index]
        val lower = layers[index - 1]
        if (!canAllocateBitmaps(1, lower.bitmap.width, lower.bitmap.height)) {
            Toast.makeText(this, "No hay memoria para fusionar las capas", Toast.LENGTH_LONG).show()
            return
        }
        val merged = try {
            Bitmap.createBitmap(lower.bitmap.width, lower.bitmap.height, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            Toast.makeText(this, "No hay memoria para fusionar las capas", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val canvas = Canvas(merged)
            if (lower.visible && lower.opacity > 0) {
                val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = lower.opacity.coerceIn(0, 255) }
                canvas.drawBitmap(lower.bitmap, 0f, 0f, paint)
            }
            if (upper.visible && upper.opacity > 0) {
                val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = upper.opacity.coerceIn(0, 255) }
                canvas.drawBitmap(upper.bitmap, 0f, 0f, paint)
            }
        } catch (_: OutOfMemoryError) {
            if (!merged.isRecycled) merged.recycle()
            Toast.makeText(this, "No se pudo completar la fusión por falta de memoria", Toast.LENGTH_LONG).show()
            return
        }
        val oldLower = lower.bitmap
        val oldUpper = upper.bitmap
        lower.bitmap = merged
        lower.visible = true
        lower.opacity = 255
        layers.removeAt(index)
        if (!oldLower.isRecycled) oldLower.recycle()
        if (!oldUpper.isRecycled) oldUpper.recycle()
        activeLayerIndices[current] = index - 1
        frames[current] = merged
        clearHistory()
        refresh()
    }
    private fun deleteLayer() {
        finishSelectionForFrameChange()
        val layers = frameLayers[current]
        if (layers.size <= 1) { Toast.makeText(this, "Cada fotograma necesita al menos una capa", Toast.LENGTH_SHORT).show(); return }
        val removed = layers.removeAt(activeLayerIndices[current])
        if (!removed.bitmap.isRecycled) removed.bitmap.recycle()
        activeLayerIndices[current] = activeLayerIndices[current].coerceAtMost(layers.lastIndex)
        frames[current] = layers[activeLayerIndices[current]].bitmap
        clearHistory()
        refresh()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun button(text: String, action: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(54, 43, 91)))
            setOnClickListener { action() }
        }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(17, 17, 23))
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val title = TextView(this).apply {
            text = "PixAni"
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        header.addView(title, LinearLayout.LayoutParams(0, dp(46), 1f))
        val fileActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(button("Abrir") { openProject() })
            addView(button("Guardar") { saveProject() })
            addView(button("Vídeo") { pickVideo() })
            addView(button("Imagen") { pickImage() })
        }
        val fileScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(fileActions)
        }
        header.addView(fileScroll, LinearLayout.LayoutParams(0, dp(46), 1.8f))
        root.addView(header)

        val tools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        tools.addView(button("Deshacer") { undoStroke() })
        tools.addView(button("Pincel") { eraser = false; toolMode = 0; showBrushOptions() })
        tools.addView(button("Borrador") { eraser = true; toolMode = 0 })
        tools.addView(button("Línea") { eraser = false; toolMode = 1 })
        tools.addView(button("Rect.") { eraser = false; toolMode = 2 })
        tools.addView(button("Óvalo") { eraser = false; toolMode = 3 })
        filledShapesButton = button(if (filledShapes) "Formas llenas ✓" else "Formas llenas") {
            filledShapes = !filledShapes
            filledShapesButton.text = if (filledShapes) "Formas llenas ✓" else "Formas llenas"
            refresh()
        }
        tools.addView(filledShapesButton)
        tools.addView(button("Relleno") { eraser = false; toolMode = 4 })
        tools.addView(button("Cuentagotas") { eraser = false; toolMode = 5 })
        tools.addView(button("Regla") { showRuler = !showRuler; refresh() })
        tools.addView(button("Cuadrícula") { showGrid = !showGrid; refresh() })
        tools.addView(button(if (symmetry) "Simetría ✓" else "Simetría") { symmetry = !symmetry; refresh() })
        tools.addView(button("Limpiar capa") { clearCurrentFrame() })
        tools.addView(button("Color") { showColorDialog() })
        tools.addView(button("RGB") { showRgbDialog() })
        tools.addView(button("HEX") { showHexDialog() })
        tools.addView(button("Transformar") { showTransformDialog() })
        tools.addView(button("Selección") { toolMode = 7; eraser = false })
        tools.addView(button("Borrar selección") { deleteSelection() })
        tools.addView(button("Duplicar selección") { duplicateSelection() })
        tools.addView(button("Transformar selección") { transformSelection() })
        tools.addView(button("Capas") { showLayerManager() })
        tools.addView(button("Lienzo") { showCanvasSizeDialog() })
        tools.addView(button("Deseleccionar") { deselectRegion() })
        tools.addView(button("Mover vista") { toolMode = 6; eraser = false })
        tools.addView(button("Ajustar zoom") { zoom = 1f; panX = 0f; panY = 0f; refresh() })
        tools.addView(button(if (onion) "Papel cebolla ✓" else "Papel cebolla") {
            onion = !onion; refresh()
        })
        tools.addView(button("Ajustes cebolla") { showOnionSettings() })
        val toolScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tools)
        }
        root.addView(toolScroll)

        canvasView = FrameCanvas()
        root.addView(canvasView, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            topMargin = dp(7); bottomMargin = dp(7)
        })

        val frameTools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        frameLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f }
        frameTools.addView(frameLabel, LinearLayout.LayoutParams(0, dp(42), 1f))
        frameTools.addView(button("＋ Cuadro") { addFrame() })
        frameTools.addView(button("Duplicar") { duplicateFrame() })
        frameTools.addView(button("Eliminar") { deleteFrame() })
        frameTools.addView(button("↑") { reorderFrame(-1) })
        frameTools.addView(button("↓") { reorderFrame(1) })
        root.addView(frameTools)

        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        controls.addView(button("◀") { moveFrame(-1) })
        playbackButton = button(if (playing) "Pausa" else "Reproducir") { togglePlayback() }
        controls.addView(playbackButton)
        controls.addView(button("▶") { moveFrame(1) })
        controls.addView(button("Rehacer") { redoStroke() })
        controls.addView(button("Duración") { editFrameDuration() })
        controls.addView(button("FPS −") { fps = (fps - 1).coerceAtLeast(1); refresh() })
        fpsLabel = TextView(this).apply { setTextColor(Color.LTGRAY); textSize = 12f; gravity = Gravity.CENTER }
        controls.addView(fpsLabel, LinearLayout.LayoutParams(dp(45), dp(44)))
        controls.addView(button("FPS +") { fps = (fps + 1).coerceAtMost(30); refresh() })
        controls.addView(button("Exportar ZIP") { exportFrames() })
        controls.addView(button("Hoja PNG") { exportSpriteSheet() })
        controls.addView(button("MP4 sin audio") { exportMp4() })
        val controlScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(controls)
        }
        root.addView(controlScroll)

        val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        timeline = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(5), 0, dp(5)) }
        scroll.addView(timeline)
        root.addView(scroll, LinearLayout.LayoutParams(-1, dp(68)))
        setContentView(root)
    }

    private fun refresh() {
        if (!::canvasView.isInitialized) return
        current = current.coerceIn(0, frames.lastIndex)
        ensureLayerState()
        frameLabel.text = "Cuadro ${current + 1} / ${frames.size} · ${canvasWidth}×${canvasHeight} · ${frameLayers[current].size} capas"
        fpsLabel.text = "${fps} FPS"
        if (::playbackButton.isInitialized) playbackButton.text = if (playing) "Pausa" else "Reproducir"
        canvasView.invalidate()
        for (childIndex in 0 until timeline.childCount) {
            val child = timeline.getChildAt(childIndex) as? LinearLayout ?: continue
            val preview = child.getChildAt(0) as? ImageView
            val oldBitmap = preview?.drawable
            if (oldBitmap is android.graphics.drawable.BitmapDrawable) {
                val bitmap = oldBitmap.bitmap
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
        timeline.removeAllViews()
        frames.indices.forEach { index ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(3), dp(2), dp(3), dp(2))
                setBackgroundColor(if (index == current) Color.rgb(75, 48, 125) else Color.TRANSPARENT)
                setOnClickListener { finishSelectionForFrameChange(); current = index; clearHistory(); refresh() }
            }
            val preview = ImageView(this).apply {
                setImageBitmap(composeThumbnail(index))
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(Color.rgb(225, 225, 225))
                contentDescription = "Miniatura del cuadro ${index + 1}"
            }
            item.addView(preview, LinearLayout.LayoutParams(dp(42), dp(34)))
            val number = TextView(this).apply {
                text = (index + 1).toString()
                textSize = 10f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
            }
            item.addView(number, LinearLayout.LayoutParams(-1, dp(13)))
            val durationLabel = TextView(this).apply {
                text = "${frameDurations.getOrElse(index) { 1000 / fps }} ms"
                textSize = 8f
                gravity = Gravity.CENTER
                setTextColor(Color.LTGRAY)
            }
            item.addView(durationLabel, LinearLayout.LayoutParams(-1, dp(12)))
            timeline.addView(item, LinearLayout.LayoutParams(dp(54), dp(62)))
        }
    }

    private fun addFrame() {
        if (frames.size >= 120) {
            Toast.makeText(this, "Límite de 120 fotogramas por proyecto", Toast.LENGTH_SHORT).show()
            return
        }
        finishSelectionForFrameChange()
        if (!canAllocateBitmaps(1, frames[current].width, frames[current].height)) {
            Toast.makeText(this, "Memoria insuficiente para añadir otro fotograma", Toast.LENGTH_LONG).show()
            return
        }
        val blank = try {
            Bitmap.createBitmap(frames[current].width, frames[current].height, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            Toast.makeText(this, "No hay memoria para añadir otro fotograma", Toast.LENGTH_LONG).show()
            return
        }
        frames.add(current + 1, blank)
        frameLayers.add(current + 1, mutableListOf(PixLayer("Capa 1", blank)))
        activeLayerIndices.add(current + 1, 0)
        frameDurations.add(current + 1, frameDurations.getOrElse(current) { 1000 / fps })
        current++
        clearHistory()
        refresh()
    }

    private fun duplicateFrame() {
        if (frames.size >= 120) {
            Toast.makeText(this, "Límite de 120 fotogramas por proyecto", Toast.LENGTH_SHORT).show()
            return
        }
        finishSelectionForFrameChange()
        if (!canAllocateBitmaps(frameLayers[current].size, frames[current].width, frames[current].height, 0.35)) {
            Toast.makeText(this, "No hay memoria reservada para duplicar todas las capas del cuadro.", Toast.LENGTH_LONG).show()
            return
        }
        val copiedLayers = mutableListOf<PixLayer>()
        try {
            frameLayers[current].forEach { layer ->
                val bitmap = layer.bitmap.copy(Bitmap.Config.ARGB_8888, true)
                    ?: throw OutOfMemoryError("No se pudo copiar una capa")
                copiedLayers += PixLayer(layer.name, bitmap, layer.visible, layer.opacity)
            }
        } catch (_: OutOfMemoryError) {
            copiedLayers.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
            Toast.makeText(this, "Memoria insuficiente para duplicar todas las capas", Toast.LENGTH_LONG).show()
            return
        }
        frameLayers.add(current + 1, copiedLayers)
        activeLayerIndices.add(current + 1, activeLayerIndices[current])
        val copy = copiedLayers[activeLayerIndices[current + 1]].bitmap
        frames.add(current + 1, copy)
        frameDurations.add(current + 1, frameDurations.getOrElse(current) { 1000 / fps })
        current++
        clearHistory()
        refresh()
    }

    private fun reorderFrame(delta: Int) {
        val target = current + delta
        if (target !in frames.indices) return
        finishSelectionForFrameChange()
        val bitmap = frames.removeAt(current)
        val layers = frameLayers.removeAt(current)
        val activeIndex = activeLayerIndices.removeAt(current)
        val duration = frameDurations.removeAt(current)
        frames.add(target, bitmap)
        frameLayers.add(target, layers)
        activeLayerIndices.add(target, activeIndex)
        frameDurations.add(target, duration)
        current = target
        clearHistory()
        refresh()
    }

    private fun deleteFrame() {
        finishSelectionForFrameChange()
        if (frames.size <= 1) {
            frameLayers[0].forEach { it.bitmap.eraseColor(Color.TRANSPARENT) }
        } else {
            frames.removeAt(current)
            frameLayers.removeAt(current).forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
            activeLayerIndices.removeAt(current)
            frameDurations.removeAt(current)
            current = current.coerceAtMost(frames.lastIndex)
        }
        clearHistory()
        refresh()
    }

    private fun moveFrame(delta: Int) {
        val target = current + delta
        if (target !in frames.indices) return
        finishSelectionForFrameChange()
        current = target
        clearHistory()
        refresh()
    }

    private fun deselectRegion() {
        commitSelectionMove()
        selectionBitmap?.let { if (!it.isRecycled) it.recycle() }
        selectionBitmap = null
        selectionRect = null
        movingSelection = false
        canvasView.invalidate()
    }

    private fun deleteSelection() {
        val selected = selectionRect ?: run {
            Toast.makeText(this, "No hay una selección activa", Toast.LENGTH_SHORT).show()
            return
        }
        commitSelectionMove()
        if (!pushUndoSnapshot()) return
        val clear = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
        Canvas(frames[current]).drawRect(selected, clear)
        selectionRect = null
        refresh()
    }

    private fun duplicateSelection() {
        val selected = selectionRect ?: run {
            Toast.makeText(this, "Primero selecciona una región", Toast.LENGTH_SHORT).show()
            return
        }
        commitSelectionMove()
        val source = Rect(selected)
        if (source.isEmpty || source.left < 0 || source.top < 0 ||
            source.right > frames[current].width || source.bottom > frames[current].height) {
            Toast.makeText(this, "La selección no es válida", Toast.LENGTH_SHORT).show()
            return
        }
        val copy = try {
            Bitmap.createBitmap(frames[current], source.left, source.top, source.width(), source.height())
        } catch (_: OutOfMemoryError) {
            Toast.makeText(this, "No hay memoria suficiente para duplicar la selección", Toast.LENGTH_LONG).show()
            return
        } catch (_: Exception) {
            Toast.makeText(this, "La selección no se pudo copiar", Toast.LENGTH_LONG).show()
            return
        }
        val dx = min(12, frames[current].width - source.right)
        val dy = min(12, frames[current].height - source.bottom)
        val target = Rect(source).apply { offset(if (dx > 0) dx else -min(12, source.left), if (dy > 0) dy else -min(12, source.top)) }
        if (!pushUndoSnapshot()) {
            copy.recycle()
            return
        }
        Canvas(frames[current]).drawBitmap(copy, null, target, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        copy.recycle()
        selectionRect = target
        refresh()
    }

    private fun transformSelection() {
        val rect = selectionRect ?: run {
            Toast.makeText(this, "Primero selecciona una región", Toast.LENGTH_SHORT).show()
            return
        }
        commitSelectionMove()
        val actions = arrayOf("Voltear horizontal", "Voltear vertical", "Girar 90°", "Girar 180°", "Escalar al 75%", "Escalar al 125%")
        AlertDialog.Builder(this).setTitle("Transformar selección").setItems(actions) { _, which ->
            val bounds = Rect(rect)
            val source = try {
                Bitmap.createBitmap(frames[current], bounds.left, bounds.top, bounds.width(), bounds.height())
            } catch (_: OutOfMemoryError) {
                Toast.makeText(this, "No hay memoria para transformar esa selección.", Toast.LENGTH_LONG).show()
                return@setItems
            }
            val swap = which == 2
            val outW = if (swap) bounds.height() else bounds.width()
            val outH = if (swap) bounds.width() else bounds.height()
            val transformed = try {
                Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            } catch (_: OutOfMemoryError) {
                source.recycle()
                Toast.makeText(this, "No hay memoria para crear la transformación.", Toast.LENGTH_LONG).show()
                return@setItems
            }
            val transformPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            val transformCanvas = Canvas(transformed)
            when (which) {
                0 -> {
                    transformCanvas.translate(outW.toFloat(), 0f)
                    transformCanvas.scale(-1f, 1f)
                    transformCanvas.drawBitmap(source, 0f, 0f, transformPaint)
                }
                1 -> {
                    transformCanvas.translate(0f, outH.toFloat())
                    transformCanvas.scale(1f, -1f)
                    transformCanvas.drawBitmap(source, 0f, 0f, transformPaint)
                }
                2 -> {
                    transformCanvas.translate(outW / 2f, outH / 2f)
                    transformCanvas.rotate(90f)
                    transformCanvas.drawBitmap(source, -source.width / 2f, -source.height / 2f, transformPaint)
                }
                3 -> {
                    transformCanvas.translate(outW / 2f, outH / 2f)
                    transformCanvas.rotate(180f)
                    transformCanvas.drawBitmap(source, -source.width / 2f, -source.height / 2f, transformPaint)
                }
                4 -> {
                    transformCanvas.translate(outW / 2f, outH / 2f)
                    transformCanvas.scale(0.75f, 0.75f)
                    transformCanvas.drawBitmap(source, -source.width / 2f, -source.height / 2f, transformPaint)
                }
                else -> {
                    transformCanvas.translate(outW / 2f, outH / 2f)
                    transformCanvas.scale(1.25f, 1.25f)
                    transformCanvas.drawBitmap(source, -source.width / 2f, -source.height / 2f, transformPaint)
                }
            }
            source.recycle()
            val cx = (bounds.left + bounds.right) / 2f
            val cy = (bounds.top + bounds.bottom) / 2f
            val target = RectF(cx - outW / 2f, cy - outH / 2f, cx + outW / 2f, cy + outH / 2f)
            val clipped = Rect(target.left.toInt().coerceAtLeast(0), target.top.toInt().coerceAtLeast(0),
                target.right.toInt().coerceAtMost(frames[current].width), target.bottom.toInt().coerceAtMost(frames[current].height))
            if (!pushUndoSnapshot()) {
                transformed.recycle()
                return@setItems
            }
            val clear = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
            Canvas(frames[current]).drawRect(bounds, clear)
            if (!clipped.isEmpty) {
                val src = Rect(
                    (clipped.left - target.left).toInt().coerceIn(0, transformed.width - 1),
                    (clipped.top - target.top).toInt().coerceIn(0, transformed.height - 1),
                    (clipped.right - target.left).toInt().coerceIn(1, transformed.width),
                    (clipped.bottom - target.top).toInt().coerceIn(1, transformed.height)
                )
                Canvas(frames[current]).drawBitmap(transformed, src, clipped, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                selectionRect = clipped
            } else selectionRect = null
            transformed.recycle()
            refresh()
        }.setNegativeButton("Cancelar", null).show()
    }

    private fun clearCurrentFrame() {
        AlertDialog.Builder(this)
            .setTitle("Limpiar capa activa")
            .setMessage("Se borrará el contenido de la capa seleccionada. Puedes deshacer la acción.")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Limpiar") { _, _ ->
                finishSelectionForFrameChange()
                if (!pushUndoSnapshot()) return@setPositiveButton
                frames[current].eraseColor(Color.TRANSPARENT)
                refresh()
            }.show()
    }

    private fun editFrameDuration() {
        val currentDuration = frameDurations.getOrElse(current) { 1000 / fps }
        val seek = SeekBar(this).apply {
            max = 9984
            progress = (currentDuration - 16).coerceIn(0, 9984)
        }
        val value = TextView(this).apply {
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            text = "Duración: ${currentDuration} ms"
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                value.text = "Duración: ${progress + 16} ms"
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(value)
            addView(seek)
        }
        AlertDialog.Builder(this).setTitle("Duración del fotograma")
            .setView(panel)
            .setPositiveButton("Aplicar") { _, _ ->
                frameDurations[current] = seek.progress + 16
                refresh()
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun togglePlayback() {
        playing = !playing
        if (playing) {
            handler.removeCallbacks(player)
            handler.postDelayed(player, frameDurations.getOrElse(current) { 1000 / fps }.toLong().coerceIn(16L, 10000L))
        } else {
            handler.removeCallbacks(player)
        }
        refresh()
    }

    private fun finishSelectionForFrameChange() {
        commitSelectionMove()
        selectionBitmap?.let { if (!it.isRecycled) it.recycle() }
        selectionBitmap = null
        selectionRect = null
        movingSelection = false
    }

    private fun clearHistory() {
        undo.forEach { if (!it.isRecycled) it.recycle() }
        redo.forEach { if (!it.isRecycled) it.recycle() }
        undo.clear()
        redo.clear()
        selectionBitmap?.let { if (!it.isRecycled) it.recycle() }
        selectionBitmap = null
        selectionRect = null
        movingSelection = false
    }

    private fun pushUndoSnapshot(): Boolean {
        val source = frames[current]
        if (!canAllocateBitmaps(1, source.width, source.height, 0.30)) {
            Toast.makeText(this, "Memoria reservada para el dibujo. No se pudo guardar el historial.", Toast.LENGTH_LONG).show()
            return false
        }
        val snapshot = try {
            source.copy(Bitmap.Config.ARGB_8888, true)
                ?: throw OutOfMemoryError("No se pudo crear la copia")
        } catch (_: OutOfMemoryError) {
            Toast.makeText(this, "Memoria insuficiente para guardar el historial. Cierra otras apps.", Toast.LENGTH_LONG).show()
            return false
        }
        undo.addLast(snapshot)
        val limit = historyLimit(source)
        while (undo.size > limit) undo.removeFirst().recycle()
        redo.forEach { if (!it.isRecycled) it.recycle() }
        redo.clear()
        return true
    }

    private fun undoStroke() {
        finishSelectionForFrameChange()
        if (undo.isNotEmpty()) {
            val source = frames[current]
            if (!canAllocateBitmaps(1, source.width, source.height, 0.30)) {
                Toast.makeText(this, "No hay memoria para deshacer sin perder el estado actual.", Toast.LENGTH_LONG).show()
                return
            }
            val currentCopy = try {
                source.copy(Bitmap.Config.ARGB_8888, true)
                    ?: throw OutOfMemoryError("No se pudo crear la copia")
            } catch (_: OutOfMemoryError) {
                Toast.makeText(this, "No hay memoria para deshacer sin perder el estado actual.", Toast.LENGTH_LONG).show()
                return
            }
            redo.addLast(currentCopy)
            val limit = historyLimit(source)
            while (redo.size > limit) redo.removeFirst().recycle()
            frames[current].recycle()
            val restored = undo.removeLast()
            frameLayers[current][activeLayerIndices[current]].bitmap = restored
            frames[current] = restored
            refresh()
        } else Toast.makeText(this, "No hay trazos para deshacer", Toast.LENGTH_SHORT).show()
    }

    private fun redoStroke() {
        finishSelectionForFrameChange()
        if (redo.isNotEmpty()) {
            val source = frames[current]
            if (!canAllocateBitmaps(1, source.width, source.height, 0.30)) {
                Toast.makeText(this, "No hay memoria para rehacer sin perder el estado actual.", Toast.LENGTH_LONG).show()
                return
            }
            val currentCopy = try {
                source.copy(Bitmap.Config.ARGB_8888, true)
                    ?: throw OutOfMemoryError("No se pudo crear la copia")
            } catch (_: OutOfMemoryError) {
                Toast.makeText(this, "No hay memoria para rehacer sin perder el estado actual.", Toast.LENGTH_LONG).show()
                return
            }
            undo.addLast(currentCopy)
            val limit = historyLimit(source)
            while (undo.size > limit) undo.removeFirst().recycle()
            frames[current].recycle()
            val restored = redo.removeLast()
            frameLayers[current][activeLayerIndices[current]].bitmap = restored
            frames[current] = restored
            refresh()
        } else Toast.makeText(this, "No hay cambios para rehacer", Toast.LENGTH_SHORT).show()
    }

    private fun floodFill(bitmap: Bitmap, sx: Int, sy: Int, color: Int) {
        if (sx !in 0 until bitmap.width || sy !in 0 until bitmap.height) return
        val target = bitmap.getPixel(sx, sy)
        if (target == color) return
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val stack = java.util.ArrayDeque<Int>()
        val queued = BooleanArray(pixels.size)
        val start = sy * w + sx
        stack.add(start)
        queued[start] = true
        while (stack.isNotEmpty()) {
            val pos = stack.removeLast()
            if (pixels[pos] != target) continue
            pixels[pos] = color
            val x = pos % w
            val y = pos / w
            if (x > 0 && !queued[pos - 1] && pixels[pos - 1] == target) { stack.add(pos - 1); queued[pos - 1] = true }
            if (x < w - 1 && !queued[pos + 1] && pixels[pos + 1] == target) { stack.add(pos + 1); queued[pos + 1] = true }
            if (y > 0 && !queued[pos - w] && pixels[pos - w] == target) { stack.add(pos - w); queued[pos - w] = true }
            if (y < h - 1 && !queued[pos + w] && pixels[pos + w] == target) { stack.add(pos + w); queued[pos + w] = true }
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    private fun showTransformDialog() {
        val actions = arrayOf("Voltear horizontal", "Voltear vertical", "Girar 90°", "Girar 180°")
        AlertDialog.Builder(this).setTitle("Transformar fotograma")
            .setItems(actions) { _, which ->
                finishSelectionForFrameChange()
                if (!pushUndoSnapshot()) return@setItems
                val source = frames[current]
                val output = try {
                    Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
                } catch (_: OutOfMemoryError) {
                    Toast.makeText(this, "No hay memoria para transformar el fotograma.", Toast.LENGTH_LONG).show()
                    return@setItems
                }
                val transformPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                if (which == 2) {
                    val rotation = Matrix().apply { postRotate(90f) }
                    val rotated = try {
                        Bitmap.createBitmap(source, 0, 0, source.width, source.height, rotation, true)
                    } catch (_: OutOfMemoryError) {
                        output.recycle()
                        Toast.makeText(this, "No hay memoria para girar el fotograma.", Toast.LENGTH_LONG).show()
                        return@setItems
                    }
                    val scale = min(source.width.toFloat() / rotated.width, source.height.toFloat() / rotated.height)
                    val targetWidth = rotated.width * scale
                    val targetHeight = rotated.height * scale
                    val target = RectF((source.width - targetWidth) / 2f, (source.height - targetHeight) / 2f,
                        (source.width + targetWidth) / 2f, (source.height + targetHeight) / 2f)
                    Canvas(output).drawBitmap(rotated, null, target, transformPaint)
                    rotated.recycle()
                } else {
                    val matrix = Matrix()
                    when (which) {
                        0 -> { matrix.setScale(-1f, 1f); matrix.postTranslate(source.width.toFloat(), 0f) }
                        1 -> { matrix.setScale(1f, -1f); matrix.postTranslate(0f, source.height.toFloat()) }
                        else -> { matrix.setRotate(180f, source.width / 2f, source.height / 2f) }
                    }
                    Canvas(output).drawBitmap(source, matrix, transformPaint)
                }
                source.recycle()
                frameLayers[current][activeLayerIndices[current]].bitmap = output
                frames[current] = output
                refresh()
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun showColorDialog() {
        val colors = intArrayOf(Color.BLACK, Color.WHITE, Color.RED, 0xffff8800.toInt(), Color.YELLOW, Color.GREEN, Color.CYAN, Color.BLUE, Color.MAGENTA, 0xff795548.toInt(), 0xff808080.toInt(), 0xffff80ab.toInt())
        val names = arrayOf("Negro","Blanco","Rojo","Naranja","Amarillo","Verde","Cian","Azul","Magenta","Marrón","Gris","Rosa")
        AlertDialog.Builder(this).setTitle("Paleta digital").setItems(names) { _, i -> brushColor = colors[i]; eraser = false; toolMode = 0 }.setNegativeButton("Cerrar", null).show()
    }
    private fun showHexDialog() {
        val field = EditText(this).apply {
            hint = "#RRGGBB o #AARRGGBB"
            setSingleLine(true)
            setText(String.format("#%06X", 0xFFFFFF and brushColor))
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }
        AlertDialog.Builder(this).setTitle("Color hexadecimal")
            .setView(field)
            .setPositiveButton("Aplicar") { _, _ ->
                try {
                    brushColor = Color.parseColor(field.text.toString().trim())
                    eraser = false
                    toolMode = 0
                } catch (_: IllegalArgumentException) {
                    Toast.makeText(this, "Código hexadecimal no válido", Toast.LENGTH_SHORT).show()
                }
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun showRgbDialog() {
        val red = SeekBar(this).apply { max = 255; progress = Color.red(brushColor) }
        val green = SeekBar(this).apply { max = 255; progress = Color.green(brushColor) }
        val blue = SeekBar(this).apply { max = 255; progress = Color.blue(brushColor) }
        val alpha = SeekBar(this).apply { max = 255; progress = Color.alpha(brushColor) }
        val preview = View(this).apply { setBackgroundColor(brushColor) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(TextView(this@MainActivity).apply { text = "Rojo"; setTextColor(Color.WHITE) })
            addView(red)
            addView(TextView(this@MainActivity).apply { text = "Verde"; setTextColor(Color.WHITE) })
            addView(green)
            addView(TextView(this@MainActivity).apply { text = "Azul"; setTextColor(Color.WHITE) })
            addView(blue)
            addView(TextView(this@MainActivity).apply { text = "Opacidad"; setTextColor(Color.WHITE) })
            addView(alpha)
            addView(preview, LinearLayout.LayoutParams(-1, dp(42)))
        }
        val update = { preview.setBackgroundColor(Color.argb(alpha.progress, red.progress, green.progress, blue.progress)) }
        red.setOnSeekBarChangeListener(simpleSeekListener { update() })
        green.setOnSeekBarChangeListener(simpleSeekListener { update() })
        blue.setOnSeekBarChangeListener(simpleSeekListener { update() })
        alpha.setOnSeekBarChangeListener(simpleSeekListener { update() })
        AlertDialog.Builder(this).setTitle("Color personalizado RGB")
            .setView(panel)
            .setPositiveButton("Usar color") { _, _ ->
                brushColor = Color.argb(alpha.progress, red.progress, green.progress, blue.progress)
                eraser = false
                toolMode = 0
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun simpleSeekListener(onChange: () -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { onChange() }
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }

    private fun showOnionSettings() {
        val previous = SeekBar(this).apply { max = 255; progress = onionPreviousAlpha }
        val next = SeekBar(this).apply { max = 255; progress = onionNextAlpha }
        val previousLabel = TextView(this).apply { setTextColor(Color.WHITE); text = "Fotograma anterior: $onionPreviousAlpha" }
        val nextLabel = TextView(this).apply { setTextColor(Color.WHITE); text = "Fotograma siguiente: $onionNextAlpha" }
        previous.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                previousLabel.text = "Fotograma anterior: $value"
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        next.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                nextLabel.text = "Fotograma siguiente: $value"
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(previousLabel); addView(previous)
            addView(nextLabel); addView(next)
        }
        AlertDialog.Builder(this).setTitle("Papel cebolla")
            .setView(panel)
            .setPositiveButton("Aplicar") { _, _ ->
                onionPreviousAlpha = previous.progress
                onionNextAlpha = next.progress
                refresh()
            }
            .setNeutralButton("Restablecer") { _, _ ->
                onionPreviousAlpha = 45
                onionNextAlpha = 28
                refresh()
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun showBrushOptions() {
        toolMode = 0
        val colors = intArrayOf(Color.BLACK, Color.WHITE, Color.RED, Color.rgb(255, 145, 0),
            Color.YELLOW, Color.GREEN, Color.CYAN, Color.BLUE, Color.MAGENTA)
        val names = arrayOf("Negro", "Blanco", "Rojo", "Naranja", "Amarillo", "Verde", "Cian", "Azul", "Magenta")
        AlertDialog.Builder(this).setTitle("Pincel digital")
            .setItems(names) { _, which -> brushColor = colors[which]; canvasView.invalidate() }
            .setPositiveButton("Tamaño") { _, _ ->
                val seek = SeekBar(this).apply { max = 49; progress = (brushWidth - 1).toInt() }
                AlertDialog.Builder(this).setTitle("Tamaño del pincel").setView(seek)
                    .setPositiveButton("Aplicar") { _, _ -> brushWidth = (seek.progress + 1).toFloat() }
                    .setNegativeButton("Cancelar", null).show()
            }.setNegativeButton("Cerrar", null).show()
    }

    private fun pickImage() {
        if (playing) togglePlayback()
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(intent, 45)
    }

    private fun importImage(uri: Uri) {
        val targetCanvasWidth = canvasWidth
        val targetCanvasHeight = canvasHeight
        Thread {
            var bitmap: Bitmap? = null
            var outputFrame: Bitmap? = null
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                    ?: throw IllegalArgumentException("No se pudo abrir la imagen")
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalArgumentException("Imagen no válida")
                var sample = 1
                while (bounds.outWidth / sample > 960 || bounds.outHeight / sample > 960) sample *= 2
                val options = BitmapFactory.Options().apply { inSampleSize = sample.coerceAtLeast(1); inPreferredConfig = Bitmap.Config.ARGB_8888 }
                contentResolver.openInputStream(uri)?.use { bitmap = BitmapFactory.decodeStream(it, null, options) }
                    ?: throw IllegalArgumentException("No se pudo leer la imagen")
                val source = bitmap ?: throw IllegalArgumentException("Imagen no válida")
                val scale = min(targetCanvasWidth.toFloat() / source.width, targetCanvasHeight.toFloat() / source.height).coerceAtMost(1f)
                val w = (source.width * scale).toInt().coerceAtLeast(1)
                val h = (source.height * scale).toInt().coerceAtLeast(1)
                val frame = Bitmap.createBitmap(targetCanvasWidth, targetCanvasHeight, Bitmap.Config.ARGB_8888)
                outputFrame = frame
                Canvas(frame).drawBitmap(source, null, RectF((targetCanvasWidth-w)/2f, (targetCanvasHeight-h)/2f, (targetCanvasWidth+w)/2f, (targetCanvasHeight+h)/2f), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                source.recycle()
                bitmap = null
                outputFrame = null
                runOnUiThread {
                    if (frames.size >= 120) {
                        frame.recycle()
                        Toast.makeText(this, "Límite de 120 fotogramas por proyecto", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    finishSelectionForFrameChange()
                    frames.add(current + 1, frame)
                    frameLayers.add(current + 1, mutableListOf(PixLayer("Imagen importada", frame)))
                    activeLayerIndices.add(current + 1, 0)
                    frameDurations.add(current + 1, 1000 / fps)
                    current++
                    clearHistory()
                    refresh()
                    Toast.makeText(this, "Imagen importada como fotograma", Toast.LENGTH_LONG).show()
                }
            } catch (e: OutOfMemoryError) {
                bitmap?.let { if (!it.isRecycled) it.recycle() }
                outputFrame?.let { if (!it.isRecycled) it.recycle() }
                runOnUiThread {
                    Toast.makeText(this, "La imagen es demasiado grande para la memoria disponible.", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                bitmap?.let { if (!it.isRecycled) it.recycle() }
                outputFrame?.let { if (!it.isRecycled) it.recycle() }
                runOnUiThread { Toast.makeText(this, "Error al importar imagen", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun pickVideo() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
        }
        startActivityForResult(intent, 41)
    }

    @Deprecated("Legacy result API is used for compatibility with the native Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 41 && resultCode == RESULT_OK && data?.data != null) importVideo(data.data!!)
        if (requestCode == 42 && resultCode == RESULT_OK && data?.data != null) writeZip(data.data!!)
        if (requestCode == 43 && resultCode == RESULT_OK && data?.data != null) writeProject(data.data!!)
        if (requestCode == 44 && resultCode == RESULT_OK && data?.data != null) readProject(data.data!!)
        if (requestCode == 45 && resultCode == RESULT_OK && data?.data != null) importImage(data.data!!)
        if (requestCode == 46 && resultCode == RESULT_OK && data?.data != null) writeSpriteSheet(data.data!!)
        if (requestCode == 47 && resultCode == RESULT_OK && data?.data != null) writeMp4(data.data!!)
    }

    private fun importVideo(uri: Uri) {
        val targetCanvasWidth = canvasWidth
        val targetCanvasHeight = canvasHeight
        if (playing) togglePlayback()
        Toast.makeText(this, "Importando fotogramas…", Toast.LENGTH_SHORT).show()
        Thread {
            val extracted = mutableListOf<Bitmap>()
            var extractedFrameDurationMs = 1000 / fps
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(this, uri)
                val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                // Older Android releases cannot ask MediaMetadataRetriever for a scaled frame.
                // Restrict their extraction count to reduce peak memory on modest devices.
                val platformLimit = if (Build.VERSION.SDK_INT >= 27) 60 else 12
                val runtime = Runtime.getRuntime()
                val availableHeap = (runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()).coerceAtLeast(0L)
                val bytesPerFrame = targetCanvasWidth.toLong() * targetCanvasHeight.toLong() * 4L
                val memoryLimit = (availableHeap * 0.25 / bytesPerFrame.coerceAtLeast(1L)).toInt().coerceIn(1, platformLimit)
                val extractionLimit = min(platformLimit, memoryLimit)
                val intervalUs = if (duration > 0L) max(125_000L, (duration * 1000L) / extractionLimit) else 250_000L
                extractedFrameDurationMs = (intervalUs / 1000L).toInt().coerceIn(16, 10000)
                val count = min(extractionLimit, max(1, ((duration * 1000L) / intervalUs).toInt().coerceAtLeast(1)))
                for (i in 0 until count) {
                    val frame = if (Build.VERSION.SDK_INT >= 27) {
                        retriever.getScaledFrameAtTime(i * intervalUs, MediaMetadataRetriever.OPTION_CLOSEST, 320, 320)
                    } else {
                        retriever.getFrameAtTime(i * intervalUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    } ?: continue
                    val scale = min(320f / frame.width, 320f / frame.height).coerceAtMost(1f)
                    val targetWidth = (frame.width * scale).toInt().coerceAtLeast(1)
                    val targetHeight = (frame.height * scale).toInt().coerceAtLeast(1)
                    val scaled = try {
                        Bitmap.createScaledBitmap(frame, targetWidth, targetHeight, true)
                    } catch (error: OutOfMemoryError) {
                        if (!frame.isRecycled) frame.recycle()
                        throw error
                    }
                    if (scaled !== frame && !frame.isRecycled) frame.recycle()
                    val sheet = try {
                        Bitmap.createBitmap(targetCanvasWidth, targetCanvasHeight, Bitmap.Config.ARGB_8888)
                    } catch (error: OutOfMemoryError) {
                        if (!scaled.isRecycled) scaled.recycle()
                        throw error
                    }
                    try {
                        Canvas(sheet).drawBitmap(
                            scaled,
                            (targetCanvasWidth - targetWidth) / 2f,
                            (targetCanvasHeight - targetHeight) / 2f,
                            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                        )
                        extracted += sheet
                    } catch (error: Throwable) {
                        if (!sheet.isRecycled) sheet.recycle()
                        throw error
                    } finally {
                        if (!scaled.isRecycled) scaled.recycle()
                    }
                }
            } catch (e: OutOfMemoryError) {
                extracted.forEach { if (!it.isRecycled) it.recycle() }
                extracted.clear()
                runOnUiThread {
                    Toast.makeText(this, "El vídeo supera la memoria disponible. Prueba con un clip más corto.", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "No se pudo leer el vídeo: ${e.message}", Toast.LENGTH_LONG).show() }
            } finally { try { retriever.release() } catch (_: Exception) {} }
            runOnUiThread {
                if (extracted.isNotEmpty()) {
                    frameLayers.forEach { layers -> layers.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() } }
                    frameLayers.clear()
                    activeLayerIndices.clear()
                    frames.clear()
                    extracted.forEachIndexed { index, bitmap ->
                        frameLayers += mutableListOf(PixLayer("Capa 1", bitmap))
                        activeLayerIndices += 0
                        frames += bitmap
                    }
                    clearHistory()
                    frameDurations.clear()
                    repeat(frames.size) { frameDurations += extractedFrameDurationMs }
                    current = 0; undo.clear(); refresh()
                    Toast.makeText(this, "${frames.size} fotogramas importados", Toast.LENGTH_LONG).show()
                } else Toast.makeText(this, "El vídeo no contiene fotogramas legibles", Toast.LENGTH_LONG).show()
            }
        }.start()
    }


    private fun saveProject() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "Proyecto_PixAni.pixani")
        }
        startActivityForResult(intent, 43)
    }

    private fun openProject() {
        if (playing) togglePlayback()
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, 44)
    }

    private fun writeProject(uri: Uri) {
        val layers = try { snapshotLayerStacks() } catch (e: Exception) {
            Toast.makeText(this, "No se pudo preparar el proyecto: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        val durations = frameDurations.toList()
        val savedActiveIndices = activeLayerIndices.toList()
        val projectFps = fps
        val projectWidth = canvasWidth
        val projectHeight = canvasHeight
        val savedOnion = onion
        val previousAlpha = onionPreviousAlpha
        val nextAlpha = onionNextAlpha
        Thread {
            try {
                contentResolver.openOutputStream(uri)?.use { output ->
                    ZipOutputStream(BufferedOutputStream(output)).use { zip ->
                        val metadata = StringBuilder()
                        metadata.append("PIXANI3\nFPS=$projectFps\nWIDTH=$projectWidth\nHEIGHT=$projectHeight\nFRAME_COUNT=${layers.size}\n")
                        metadata.append("DURATIONS=${durations.joinToString(",")}\n")
                        metadata.append("ONION=${if (savedOnion) 1 else 0}\nONION_PREV=$previousAlpha\nONION_NEXT=$nextAlpha\nLAYERS=1\n")
                        layers.forEachIndexed { frameIndex, frameLayersSnapshot ->
                            frameLayersSnapshot.forEachIndexed { layerIndex, layer ->
                                val safeName = layer.name.replace(",", " ").replace("\n", " ").replace("\r", " ").take(32)
                                metadata.append("LAYER=$frameIndex,$layerIndex,${if (layer.visible) 1 else 0},${layer.opacity},$safeName\n")
                            }
                            metadata.append("ACTIVE=$frameIndex,${savedActiveIndices.getOrElse(frameIndex) { 0 }}\n")
                        }
                        zip.putNextEntry(ZipEntry("project.txt"))
                        zip.write(metadata.toString().toByteArray(Charsets.UTF_8))
                        zip.closeEntry()
                        layers.forEachIndexed { frameIndex, frameLayersSnapshot ->
                            frameLayersSnapshot.forEachIndexed { layerIndex, layer ->
                                zip.putNextEntry(ZipEntry("layers/${frameIndex.toString().padStart(5, '0')}/${layerIndex.toString().padStart(2, '0')}.png"))
                                if (!layer.bitmap.compress(Bitmap.CompressFormat.PNG, 100, zip)) throw IllegalStateException("No se pudo codificar una capa")
                                zip.closeEntry()
                            }
                            val composite = composeLayers(frameLayersSnapshot, projectWidth, projectHeight)
                            try {
                                zip.putNextEntry(ZipEntry("frames/${frameIndex.toString().padStart(5, '0')}.png"))
                                if (!composite.compress(Bitmap.CompressFormat.PNG, 100, zip)) throw IllegalStateException("No se pudo codificar un fotograma")
                                zip.closeEntry()
                            } finally {
                                if (!composite.isRecycled) composite.recycle()
                            }
                        }
                    }
                } ?: throw IllegalStateException("No se pudo abrir el destino")
                runOnUiThread { Toast.makeText(this, "Proyecto con capas guardado", Toast.LENGTH_LONG).show() }
            } catch (_: OutOfMemoryError) {
                runOnUiThread { Toast.makeText(this, "Memoria insuficiente para guardar el proyecto.", Toast.LENGTH_LONG).show() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Error guardando: ${e.message}", Toast.LENGTH_LONG).show() }
            } finally {
                releaseLayerSnapshots(layers)
            }
        }.start()
    }

    private fun readProject(uri: Uri) {
        Thread {
            val loaded = mutableListOf<Bitmap>()
            val loadedLayerBitmaps = mutableMapOf<Int, MutableMap<Int, Bitmap>>()
            val layerMetadata = mutableMapOf<Pair<Int, Int>, Triple<String, Boolean, Int>>()
            val savedActiveIndices = mutableMapOf<Int, Int>()
            var containsLayers = false
            var expectedFrameCount = 0
            var loadedFps = 12
            var loadedWidth = canvasWidth
            var loadedHeight = canvasHeight
            val loadedDurations = mutableListOf<Int>()
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    ZipInputStream(input).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            when {
                                entry.name == "project.txt" -> {
                                    val metadata = readZipEntryLimited(zip).toString(Charsets.UTF_8.name())
                                    loadedFps = Regex("FPS=(\\d+)").find(metadata)?.groupValues?.get(1)?.toIntOrNull() ?: 12
                                    loadedWidth = Regex("WIDTH=(\\d+)").find(metadata)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(64, 1024)?.takeIf { it % 2 == 0 } ?: 480
                                    loadedHeight = Regex("HEIGHT=(\\d+)").find(metadata)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(64, 1024)?.takeIf { it % 2 == 0 } ?: 480
                                    loadedDurations.clear()
                                    loadedDurations.addAll(Regex("DURATIONS=([0-9,]+)").find(metadata)?.groupValues?.get(1)?.split(",")?.mapNotNull { it.toIntOrNull()?.coerceIn(16, 10000) } ?: emptyList())
                                    onion = Regex("ONION=(\\d+)").find(metadata)?.groupValues?.get(1)?.toIntOrNull()?.let { it != 0 } ?: true
                                    onionPreviousAlpha = Regex("ONION_PREV=(\\d+)").find(metadata)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 255) ?: 45
                                    onionNextAlpha = Regex("ONION_NEXT=(\\d+)").find(metadata)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 255) ?: 28
                                    containsLayers = Regex("LAYERS=1").containsMatchIn(metadata)
                                    expectedFrameCount = Regex("FRAME_COUNT=(\\d+)").find(metadata)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 120) ?: 0
                                    metadata.lineSequence().filter { it.startsWith("ACTIVE=") }.forEach { line ->
                                        val parts = line.removePrefix("ACTIVE=").split(",")
                                        if (parts.size == 2) {
                                            val frameIndex = parts[0].toIntOrNull()
                                            val layerIndex = parts[1].toIntOrNull()
                                            if (frameIndex != null && layerIndex != null && frameIndex in 0 until 120) savedActiveIndices[frameIndex] = layerIndex.coerceIn(0, 11)
                                        }
                                    }
                                    metadata.lineSequence().filter { it.startsWith("LAYER=") }.forEach { line ->
                                        val parts = line.removePrefix("LAYER=").split(",", limit = 5)
                                        if (parts.size == 5) {
                                            val frameIndex = parts[0].toIntOrNull()
                                            val layerIndex = parts[1].toIntOrNull()
                                            val visible = parts[2] == "1"
                                            val opacity = parts[3].toIntOrNull()?.coerceIn(0, 255) ?: 255
                                            if (frameIndex != null && layerIndex != null && frameIndex in 0 until 120 && layerIndex in 0 until 12) {
                                                layerMetadata[frameIndex to layerIndex] = Triple(parts[4].take(32).ifBlank { "Capa ${layerIndex + 1}" }, visible, opacity)
                                            }
                                        }
                                    }
                                    if (containsLayers && !hasLayerLoadBudget(layerMetadata.size, loadedWidth, loadedHeight)) {
                                        throw IllegalArgumentException("Este proyecto tiene demasiadas capas para la memoria disponible")
                                    }
                                }
                                entry.name.startsWith("layers/") && entry.name.endsWith(".png") -> {
                                    val parts = entry.name.split("/")
                                    val frameIndex = parts.getOrNull(1)?.toIntOrNull()
                                    val layerIndex = parts.getOrNull(2)?.removeSuffix(".png")?.toIntOrNull()
                                    if (frameIndex != null && layerIndex != null && frameIndex in 0 until 120 && layerIndex in 0 until 12) {
                                        val frameMap = loadedLayerBitmaps.getOrPut(frameIndex) { mutableMapOf() }
                                        if (frameMap.size < 12 && !frameMap.containsKey(layerIndex) && layerMetadata.containsKey(frameIndex to layerIndex)) {
                                            val bitmap = decodeProjectBitmap(readZipEntryLimited(zip), loadedWidth, loadedHeight)
                                            if (bitmap != null) frameMap[layerIndex] = bitmap
                                        }
                                    }
                                }
                                entry.name.startsWith("frames/") && entry.name.endsWith(".png") -> {
                                    if (!containsLayers && loaded.size < 120) {
                                        decodeProjectBitmap(readZipEntryLimited(zip), loadedWidth, loadedHeight)?.let { loaded.add(it) }
                                    }
                                }
                            }
                            zip.closeEntry()
                        }
                    }
                }
                val rebuiltLayers = mutableListOf<MutableList<PixLayer>>()
                if (containsLayers && loadedLayerBitmaps.isNotEmpty()) {
                    val maxFrame = loadedLayerBitmaps.keys.maxOrNull() ?: -1
                    for (frameIndex in 0..maxFrame) {
                        val map = loadedLayerBitmaps[frameIndex] ?: mutableMapOf()
                        val layers = mutableListOf<PixLayer>()
                        map.toSortedMap().forEach { (layerIndex, bitmap) ->
                            val meta = layerMetadata[frameIndex to layerIndex]
                            layers += PixLayer(meta?.first ?: "Capa ${layerIndex + 1}", bitmap, meta?.second ?: true, meta?.third ?: 255)
                        }
                        if (layers.isNotEmpty()) rebuiltLayers += layers
                    }
                }
                val useLayerData = rebuiltLayers.isNotEmpty()
                if (containsLayers && expectedFrameCount > 0) {
                    if (rebuiltLayers.size != expectedFrameCount) throw IllegalArgumentException("El proyecto tiene capas incompletas")
                    for (frameIndex in 0 until expectedFrameCount) {
                        val expectedLayers = layerMetadata.keys.count { it.first == frameIndex }
                        if (rebuiltLayers[frameIndex].size != expectedLayers) throw IllegalArgumentException("Faltan capas en el fotograma ${frameIndex + 1}")
                    }
                }
                if (useLayerData) loaded.forEach { if (!it.isRecycled) it.recycle() }
                runOnUiThread {
                    if (useLayerData || loaded.isNotEmpty()) {
                        frameLayers.forEach { layers -> layers.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() } }
                        frameLayers.clear()
                        activeLayerIndices.clear()
                        frames.clear()
                        if (useLayerData) {
                            rebuiltLayers.forEach { layers ->
                                frameLayers += layers
                                val selectedLayer = savedActiveIndices.getOrElse(activeLayerIndices.size) { 0 }.coerceIn(0, layers.lastIndex)
                                activeLayerIndices += selectedLayer
                                frames += layers[selectedLayer].bitmap
                            }
                        } else {
                            loaded.forEach { bitmap ->
                                frameLayers += mutableListOf(PixLayer("Capa 1", bitmap))
                                activeLayerIndices += 0
                                frames += bitmap
                            }
                        }
                        clearHistory()
                        canvasWidth = loadedWidth
                        canvasHeight = loadedHeight
                        frameDurations.clear()
                        frameDurations.addAll(frames.indices.map { loadedDurations.getOrNull(it) ?: (1000 / loadedFps.coerceIn(1, 30)) })
                        fps = loadedFps.coerceIn(1, 30)
                        current = 0
                        // Never let an autosave from the previously opened project replace this one on next launch.
                        autosaveFile().delete()
                        refresh()
                        Toast.makeText(this, "Proyecto abierto: ${frames.size} cuadros · capas conservadas", Toast.LENGTH_LONG).show()
                    } else Toast.makeText(this, "Archivo PixAni no válido", Toast.LENGTH_LONG).show()
                }
            } catch (e: OutOfMemoryError) {
                loaded.forEach { if (!it.isRecycled) it.recycle() }
                loadedLayerBitmaps.values.forEach { layerMap -> layerMap.values.forEach { if (!it.isRecycled) it.recycle() } }
                runOnUiThread {
                    Toast.makeText(this, "El proyecto supera la memoria disponible. Cierra otras apps e inténtalo de nuevo.", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                loaded.forEach { if (!it.isRecycled) it.recycle() }
                loadedLayerBitmaps.values.flatMap { it.values }.forEach { if (!it.isRecycled) it.recycle() }
                runOnUiThread { Toast.makeText(this, "No se pudo abrir: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun readZipEntryLimited(zip: ZipInputStream, limit: Int = 12 * 1024 * 1024): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val count = zip.read(buffer)
            if (count < 0) break
            total += count
            if (total > limit) throw IllegalArgumentException("Entrada del proyecto demasiado grande")
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun decodeProjectBitmap(bytes: ByteArray, targetWidth: Int = canvasWidth, targetHeight: Int = canvasHeight): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val maxDecodeDimension = max(targetWidth, targetHeight).coerceIn(64, 960)
        var sample = 1
        while (bounds.outWidth / sample > maxDecodeDimension || bounds.outHeight / sample > maxDecodeDimension) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        // Normalize legacy or externally-created project frames to the saved canvas dimensions.
        if (decoded.width == targetWidth && decoded.height == targetHeight) return decoded
        return try {
            val normalized = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
            val scale = min(targetWidth.toFloat() / decoded.width, targetHeight.toFloat() / decoded.height)
            val width = decoded.width * scale
            val height = decoded.height * scale
            val left = (targetWidth.toFloat() - width) / 2f
            val top = (targetHeight.toFloat() - height) / 2f
            Canvas(normalized).drawBitmap(
                decoded, null, RectF(left, top, left + width, top + height),
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            )
            decoded.recycle()
            normalized
        } catch (error: OutOfMemoryError) {
            if (!decoded.isRecycled) decoded.recycle()
            throw error
        } catch (error: Exception) {
            if (!decoded.isRecycled) decoded.recycle()
            throw error
        }
    }

    private fun autosaveFile() = java.io.File(filesDir, "pixani_autosave.pixani")

    private fun saveAutosave() {
        if (frames.isEmpty()) return
        // onPause runs on the UI thread, so no drawing event can mutate these
        // bitmaps while they are streamed into the temporary archive.
        commitSelectionMove()
        ensureLayerState()
        val durations = frameDurations.toList()
        val savedActiveIndices = activeLayerIndices.toList()
        val savedFps = fps
        val savedWidth = canvasWidth
        val savedHeight = canvasHeight
        val savedOnion = onion
        val savedPreviousAlpha = onionPreviousAlpha
        val savedNextAlpha = onionNextAlpha
        try {
            val target = autosaveFile()
            val temporary = java.io.File(filesDir, "pixani_autosave.tmp")
            java.io.FileOutputStream(temporary).use { output ->
                ZipOutputStream(BufferedOutputStream(output)).use { zip ->
                    val metadata = StringBuilder()
                    metadata.append("PIXANI3\nFPS=$savedFps\nWIDTH=$savedWidth\nHEIGHT=$savedHeight\nFRAME_COUNT=${frameLayers.size}\n")
                    metadata.append("DURATIONS=${durations.joinToString(",")}\n")
                    metadata.append("ONION=${if (savedOnion) 1 else 0}\nONION_PREV=$savedPreviousAlpha\nONION_NEXT=$savedNextAlpha\nLAYERS=1\n")
                    frameLayers.forEachIndexed { frameIndex, frameLayersLive ->
                        frameLayersLive.forEachIndexed { layerIndex, layer ->
                            val safeName = layer.name.replace(",", " ").replace("\n", " ").replace("\r", " ").take(32)
                            metadata.append("LAYER=$frameIndex,$layerIndex,${if (layer.visible) 1 else 0},${layer.opacity},$safeName\n")
                        }
                        metadata.append("ACTIVE=$frameIndex,${savedActiveIndices.getOrElse(frameIndex) { 0 }}\n")
                    }
                    zip.putNextEntry(ZipEntry("project.txt"))
                    zip.write(metadata.toString().toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                    frameLayers.forEachIndexed { frameIndex, frameLayersLive ->
                        frameLayersLive.forEachIndexed { layerIndex, layer ->
                            zip.putNextEntry(ZipEntry("layers/${frameIndex.toString().padStart(5, '0')}/${layerIndex.toString().padStart(2, '0')}.png"))
                            if (!layer.bitmap.compress(Bitmap.CompressFormat.PNG, 100, zip)) throw IllegalStateException("No se pudo guardar una capa")
                            zip.closeEntry()
                        }
                    }
                }
            }
            if (!temporary.renameTo(target)) {
                temporary.copyTo(target, overwrite = true)
                temporary.delete()
            }
        } catch (_: OutOfMemoryError) {
        } catch (_: Exception) {
        }
    }

    private fun restoreAutosave() {
        val file = autosaveFile()
        if (!file.exists()) return
        val restored = mutableListOf<Bitmap>()
        val restoredLayerBitmaps = mutableMapOf<Int, MutableMap<Int, Bitmap>>()
        val layerMetadata = mutableMapOf<Pair<Int, Int>, Triple<String, Boolean, Int>>()
        val savedActiveIndices = mutableMapOf<Int, Int>()
        try {
            val restoredDurations = mutableListOf<Int>()
            var restoredFps = fps
            var restoredWidth = canvasWidth
            var restoredHeight = canvasHeight
            var containsLayers = false
            var expectedFrameCount = 0
            java.io.FileInputStream(file).use { input ->
                ZipInputStream(input).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        when {
                            entry.name == "project.txt" -> {
                                val metadata = readZipEntryLimited(zip).toString(Charsets.UTF_8.name())
                                restoredFps = Regex("FPS=(\\d+)").find(metadata)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(1, 30) ?: restoredFps
                                restoredWidth = Regex("WIDTH=(\\d+)").find(metadata)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(64, 1024)?.takeIf { it % 2 == 0 } ?: 480
                                restoredHeight = Regex("HEIGHT=(\\d+)").find(metadata)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(64, 1024)?.takeIf { it % 2 == 0 } ?: 480
                                val durationLine = Regex("DURATIONS=([0-9,]+)").find(metadata)?.groupValues?.get(1)
                                if (durationLine != null) restoredDurations.addAll(durationLine.split(",").mapNotNull { it.toIntOrNull()?.coerceIn(16, 10000) })
                                onion = Regex("ONION=(\\d+)").find(metadata)?.groupValues?.get(1)?.toIntOrNull()?.let { it != 0 } ?: onion
                                onionPreviousAlpha = Regex("ONION_PREV=(\\d+)").find(metadata)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 255) ?: onionPreviousAlpha
                                onionNextAlpha = Regex("ONION_NEXT=(\\d+)").find(metadata)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 255) ?: onionNextAlpha
                                containsLayers = Regex("LAYERS=1").containsMatchIn(metadata)
                                expectedFrameCount = Regex("FRAME_COUNT=(\\d+)").find(metadata)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 120) ?: 0
                                metadata.lineSequence().filter { it.startsWith("ACTIVE=") }.forEach { line ->
                                    val parts = line.removePrefix("ACTIVE=").split(",")
                                    if (parts.size == 2) {
                                        val frameIndex = parts[0].toIntOrNull()
                                        val layerIndex = parts[1].toIntOrNull()
                                        if (frameIndex != null && layerIndex != null && frameIndex in 0 until 120) savedActiveIndices[frameIndex] = layerIndex.coerceIn(0, 11)
                                    }
                                }
                                metadata.lineSequence().filter { it.startsWith("LAYER=") }.forEach { line ->
                                    val parts = line.removePrefix("LAYER=").split(",", limit = 5)
                                    if (parts.size == 5) {
                                        val frameIndex = parts[0].toIntOrNull()
                                        val layerIndex = parts[1].toIntOrNull()
                                        if (frameIndex != null && layerIndex != null && frameIndex in 0 until 120 && layerIndex in 0 until 12) {
                                            layerMetadata[frameIndex to layerIndex] = Triple(parts[4].take(32).ifBlank { "Capa ${layerIndex + 1}" }, parts[2] == "1", parts[3].toIntOrNull()?.coerceIn(0, 255) ?: 255)
                                        }
                                    }
                                }
                                if (containsLayers && !hasLayerLoadBudget(layerMetadata.size, restoredWidth, restoredHeight)) {
                                    throw IllegalArgumentException("El autoguardado tiene demasiadas capas para la memoria disponible")
                                }
                            }
                            entry.name.startsWith("layers/") && entry.name.endsWith(".png") -> {
                                val parts = entry.name.split("/")
                                val frameIndex = parts.getOrNull(1)?.toIntOrNull()
                                val layerIndex = parts.getOrNull(2)?.removeSuffix(".png")?.toIntOrNull()
                                if (frameIndex != null && layerIndex != null && frameIndex in 0 until 120 && layerIndex in 0 until 12) {
                                    val frameMap = restoredLayerBitmaps.getOrPut(frameIndex) { mutableMapOf() }
                                    if (frameMap.size < 12 && !frameMap.containsKey(layerIndex) && layerMetadata.containsKey(frameIndex to layerIndex)) {
                                        decodeProjectBitmap(readZipEntryLimited(zip), restoredWidth, restoredHeight)?.let { frameMap[layerIndex] = it }
                                    }
                                }
                            }
                            entry.name.startsWith("frames/") && entry.name.endsWith(".png") -> {
                                if (!containsLayers && restored.size < 120) decodeProjectBitmap(readZipEntryLimited(zip), restoredWidth, restoredHeight)?.let { restored.add(it) }
                            }
                        }
                        zip.closeEntry()
                    }
                }
            }
            val rebuiltLayers = mutableListOf<MutableList<PixLayer>>()
            if (containsLayers && restoredLayerBitmaps.isNotEmpty()) {
                val maxFrame = restoredLayerBitmaps.keys.maxOrNull() ?: -1
                for (frameIndex in 0..maxFrame) {
                    val layers = mutableListOf<PixLayer>()
                    restoredLayerBitmaps[frameIndex]?.toSortedMap()?.forEach { (layerIndex, bitmap) ->
                        val meta = layerMetadata[frameIndex to layerIndex]
                        layers += PixLayer(meta?.first ?: "Capa ${layerIndex + 1}", bitmap, meta?.second ?: true, meta?.third ?: 255)
                    }
                    if (layers.isNotEmpty()) rebuiltLayers += layers
                }
            }
            if (containsLayers && expectedFrameCount > 0) {
                if (rebuiltLayers.size != expectedFrameCount) throw IllegalArgumentException("El autoguardado tiene capas incompletas")
                for (frameIndex in 0 until expectedFrameCount) {
                    val expectedLayers = layerMetadata.keys.count { it.first == frameIndex }
                    if (rebuiltLayers[frameIndex].size != expectedLayers) throw IllegalArgumentException("Faltan capas en el autoguardado")
                }
            }
            if (rebuiltLayers.isNotEmpty() || restored.isNotEmpty()) {
                restored.forEach { if (!it.isRecycled) it.recycle() }
                frameLayers.forEach { layers -> layers.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() } }
                frameLayers.clear()
                activeLayerIndices.clear()
                frames.clear()
                if (rebuiltLayers.isNotEmpty()) {
                    rebuiltLayers.forEach { layers ->
                        frameLayers += layers
                        val selectedLayer = savedActiveIndices.getOrElse(activeLayerIndices.size) { 0 }.coerceIn(0, layers.lastIndex)
                        activeLayerIndices += selectedLayer
                        frames += layers[selectedLayer].bitmap
                    }
                } else {
                    restored.forEach { bitmap ->
                        frameLayers += mutableListOf(PixLayer("Capa 1", bitmap))
                        activeLayerIndices += 0
                        frames += bitmap
                    }
                }
                canvasWidth = restoredWidth
                canvasHeight = restoredHeight
                fps = restoredFps
                frameDurations.clear()
                frameDurations.addAll(frames.indices.map { restoredDurations.getOrNull(it) ?: (1000 / fps).coerceIn(16, 10000) })
                clearHistory()
                current = 0
                refresh()
                Toast.makeText(this, "Proyecto recuperado automáticamente con capas", Toast.LENGTH_LONG).show()
            } else {
                restored.forEach { if (!it.isRecycled) it.recycle() }
                restoredLayerBitmaps.values.forEach { layerMap -> layerMap.values.forEach { if (!it.isRecycled) it.recycle() } }
            }
        } catch (_: OutOfMemoryError) {
            restored.forEach { if (!it.isRecycled) it.recycle() }
            restoredLayerBitmaps.values.flatMap { it.values }.forEach { if (!it.isRecycled) it.recycle() }
        } catch (_: Exception) {
            restored.forEach { if (!it.isRecycled) it.recycle() }
            restoredLayerBitmaps.values.flatMap { it.values }.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    override fun onPause() {
        if (playing) {
            playing = false
            handler.removeCallbacks(player)
            if (::playbackButton.isInitialized) playbackButton.text = "Reproducir"
        }
        if (::canvasView.isInitialized && frames.isNotEmpty()) saveAutosave()
        super.onPause()
    }

    private fun commitSelectionMove() {
        if (!movingSelection) return
        val bitmap = selectionBitmap
        val rect = selectionRect
        if (bitmap != null && rect != null && !bitmap.isRecycled) {
            Canvas(frames[current]).drawBitmap(bitmap, null, rect, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            bitmap.recycle()
        }
        selectionBitmap = null
        movingSelection = false
    }

    // Export workers must never read live timeline bitmaps: the user can keep drawing,
    // changing frames or triggering undo while compression is running.
    private fun snapshotFrames(): Pair<List<Bitmap>, List<Int>> {
        commitSelectionMove()
        ensureLayerState()
        val copies = mutableListOf<Bitmap>()
        // A full 120-frame snapshot is about 106 MiB at 480×480 ARGB_8888.
        // Keep a conservative heap reserve so export/autosave cannot consume
        // nearly all memory on entry-level Android devices.
        val runtime = Runtime.getRuntime()
        val availableHeap = (runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory()).coerceAtLeast(0L)
        val bytesPerFrame = canvasWidth.toLong() * canvasHeight.toLong() * 4L
        val estimatedBytes = bytesPerFrame * frames.size.toLong()
        val safeBudget = (availableHeap * 0.35).toLong()
        if (estimatedBytes > safeBudget) {
            throw IllegalStateException(
                "La exportación necesita aproximadamente ${estimatedBytes / (1024 * 1024)} MiB libres; " +
                    "cierra otras apps o reduce la cantidad de fotogramas."
            )
        }
        try {
            frames.indices.forEach { index ->
                if (frames[index].isRecycled) throw IllegalStateException("Fotograma no disponible")
                copies += composeFrame(index)
            }
            return copies to frameDurations.toList()
        } catch (error: Throwable) {
            copies.forEach { if (!it.isRecycled) it.recycle() }
            if (error is OutOfMemoryError) {
                throw IllegalStateException("Memoria insuficiente para preparar la exportación. Reduce los fotogramas o cierra otras apps.")
            }
            throw error
        }
    }

    private fun exportFrames() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "PixAni_fotogramas.zip")
        }
        startActivityForResult(intent, 42)
    }

    private fun exportSpriteSheet() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/png"
            putExtra(Intent.EXTRA_TITLE, "PixAni_hoja.png")
        }
        startActivityForResult(intent, 46)
    }

    private fun exportMp4() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/mp4"
            putExtra(Intent.EXTRA_TITLE, "PixAni_animacion.mp4")
        }
        startActivityForResult(intent, 47)
    }

    private fun bitmapToYuv420(bitmap: Bitmap, planar: Boolean): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val frameSize = width * height
        val quarter = frameSize / 4
        val output = ByteArray(frameSize + quarter * 2)
        var uIndex = frameSize
        var vIndex = frameSize + quarter
        var interleavedIndex = frameSize
        for (y in 0 until height) {
            for (x in 0 until width) {
                val color = pixels[y * width + x]
                val red = Color.red(color)
                val green = Color.green(color)
                val blue = Color.blue(color)
                output[y * width + x] = (((66 * red + 129 * green + 25 * blue + 128) shr 8) + 16).coerceIn(0, 255).toByte()
            }
        }
        for (y in 0 until height step 2) {
            for (x in 0 until width step 2) {
                var red = 0
                var green = 0
                var blue = 0
                for (dy in 0..1) for (dx in 0..1) {
                    val color = pixels[(y + dy) * width + x + dx]
                    red += Color.red(color)
                    green += Color.green(color)
                    blue += Color.blue(color)
                }
                red /= 4
                green /= 4
                blue /= 4
                val u = (((-38 * red - 74 * green + 112 * blue + 128) shr 8) + 128).coerceIn(0, 255).toByte()
                val v = (((112 * red - 94 * green - 18 * blue + 128) shr 8) + 128).coerceIn(0, 255).toByte()
                if (planar) {
                    output[uIndex++] = u
                    output[vIndex++] = v
                } else {
                    output[interleavedIndex++] = u
                    output[interleavedIndex++] = v
                }
            }
        }
        return output
    }

    private fun fillFlexibleYuvImage(image: Image, bitmap: Bitmap) {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val planes = image.planes
        if (planes.size < 3) throw IllegalStateException("El codificador no expuso tres planos YUV")
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val yBase = yBuffer.position()
        val uBase = uBuffer.position()
        val vBase = vBuffer.position()
        for (y in 0 until height) {
            for (x in 0 until width) {
                val color = pixels[y * width + x]
                val red = Color.red(color)
                val green = Color.green(color)
                val blue = Color.blue(color)
                val value = (((66 * red + 129 * green + 25 * blue + 128) shr 8) + 16).coerceIn(0, 255)
                yBuffer.put(yBase + y * yPlane.rowStride + x * yPlane.pixelStride, value.toByte())
            }
        }
        for (y in 0 until height step 2) {
            for (x in 0 until width step 2) {
                var red = 0
                var green = 0
                var blue = 0
                for (dy in 0..1) for (dx in 0..1) {
                    val color = pixels[(y + dy) * width + x + dx]
                    red += Color.red(color)
                    green += Color.green(color)
                    blue += Color.blue(color)
                }
                red /= 4
                green /= 4
                blue /= 4
                val u = (((-38 * red - 74 * green + 112 * blue + 128) shr 8) + 128).coerceIn(0, 255)
                val v = (((112 * red - 94 * green - 18 * blue + 128) shr 8) + 128).coerceIn(0, 255)
                val chromaX = x / 2
                val chromaY = y / 2
                uBuffer.put(uBase + chromaY * uPlane.rowStride + chromaX * uPlane.pixelStride, u.toByte())
                vBuffer.put(vBase + chromaY * vPlane.rowStride + chromaX * vPlane.pixelStride, v.toByte())
            }
        }
    }

    private fun writeMp4(uri: Uri) {
        val snapshot = try { snapshotFrames() } catch (e: Exception) {
            Toast.makeText(this, "No se pudo preparar el vídeo: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        val bitmaps = snapshot.first
        val durations = snapshot.second
        val exportFps = fps.coerceIn(1, 30)
        Toast.makeText(this, "Codificando vídeo MP4…", Toast.LENGTH_SHORT).show()
        Thread {
            val temporary = java.io.File(cacheDir, "pixani_export_${System.currentTimeMillis()}.mp4")
            var encoder: MediaCodec? = null
            var muxer: MediaMuxer? = null
            var muxerStarted = false
            try {
                val format = MediaFormat.createVideoFormat("video/avc", bitmaps[0].width, bitmaps[0].height)
                val candidate = MediaCodec.createEncoderByType("video/avc")
                encoder = candidate
                val supported = candidate.codecInfo.getCapabilitiesForType("video/avc").colorFormats
                val flexibleFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                val colorFormat = when {
                    supported.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) ->
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                    supported.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) ->
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
                    supported.contains(flexibleFormat) -> flexibleFormat
                    else -> throw IllegalStateException("Este dispositivo no ofrece un formato YUV compatible para MP4")
                }
                val planar = colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
                val flexible = colorFormat == flexibleFormat
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
                val targetBitrate = (bitmaps[0].width.toLong() * bitmaps[0].height * exportFps * 0.16)
                    .toLong().coerceIn(450_000L, 6_000_000L).toInt()
                format.setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                format.setInteger(MediaFormat.KEY_FRAME_RATE, exportFps)
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                candidate.start()
                muxer = MediaMuxer(temporary.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val info = MediaCodec.BufferInfo()
                var trackIndex = -1

                fun drain(endOfStream: Boolean) {
                    var finished = false
                    var idleCount = 0
                    while (!finished) {
                        val outputIndex = candidate.dequeueOutputBuffer(info, 10_000)
                        when {
                            outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                                if (!endOfStream) return
                                idleCount++
                                if (idleCount > 100) throw IllegalStateException("El codificador no terminó el vídeo")
                            }
                            outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                if (muxerStarted) throw IllegalStateException("El codificador cambió el formato más de una vez")
                                trackIndex = muxer!!.addTrack(candidate.outputFormat)
                                muxer!!.start()
                                muxerStarted = true
                            }
                            outputIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                            outputIndex >= 0 -> {
                                val encoded = candidate.getOutputBuffer(outputIndex)
                                    ?: throw IllegalStateException("No se pudo leer un bloque de vídeo")
                                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                                if (info.size > 0) {
                                    if (!muxerStarted || trackIndex < 0) throw IllegalStateException("El codificador no entregó la cabecera MP4")
                                    encoded.position(info.offset)
                                    encoded.limit(info.offset + info.size)
                                    muxer!!.writeSampleData(trackIndex, encoded, info)
                                }
                                finished = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                candidate.releaseOutputBuffer(outputIndex, false)
                            }
                        }
                    }
                }

                var presentationTimeUs = 0L
                bitmaps.forEachIndexed { index, bitmap ->
                    var inputIndex = candidate.dequeueInputBuffer(10_000)
                    var waits = 0
                    while (inputIndex < 0 && waits++ < 100) {
                        drain(false)
                        inputIndex = candidate.dequeueInputBuffer(10_000)
                    }
                    if (inputIndex < 0) throw IllegalStateException("El codificador no aceptó el fotograma ${index + 1}")
                    if (flexible) {
                        val image = candidate.getInputImage(inputIndex)
                            ?: throw IllegalStateException("No se pudo acceder a la imagen YUV del codificador")
                        try { fillFlexibleYuvImage(image, bitmap) } finally { image.close() }
                        candidate.queueInputBuffer(inputIndex, 0, 0, presentationTimeUs, 0)
                    } else {
                        val input = candidate.getInputBuffer(inputIndex)
                            ?: throw IllegalStateException("No se pudo reservar memoria de entrada")
                        input.clear()
                        val yuv = bitmapToYuv420(bitmap, planar)
                        if (input.remaining() < yuv.size) throw IllegalStateException("El codificador reservó un búfer demasiado pequeño")
                        input.put(yuv)
                        candidate.queueInputBuffer(inputIndex, 0, yuv.size, presentationTimeUs, 0)
                    }
                    presentationTimeUs += durations.getOrElse(index) { 1000 / exportFps }.coerceIn(16, 10000) * 1000L
                    drain(false)
                }
                var eosInput = candidate.dequeueInputBuffer(10_000)
                var eosWaits = 0
                while (eosInput < 0 && eosWaits++ < 100) {
                    drain(false)
                    eosInput = candidate.dequeueInputBuffer(10_000)
                }
                if (eosInput < 0) throw IllegalStateException("No se pudo finalizar la entrada de vídeo")
                candidate.queueInputBuffer(eosInput, 0, 0, presentationTimeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                drain(true)
                if (!muxerStarted) throw IllegalStateException("No se generó una pista de vídeo")
                muxer!!.stop()
                muxerStarted = false
                contentResolver.openOutputStream(uri)?.use { output ->
                    temporary.inputStream().use { input -> input.copyTo(output) }
                } ?: throw IllegalStateException("No se pudo guardar el archivo MP4")
                runOnUiThread { Toast.makeText(this, "Vídeo MP4 exportado correctamente", Toast.LENGTH_LONG).show() }
            } catch (error: OutOfMemoryError) {
                runOnUiThread { Toast.makeText(this, "No hay memoria suficiente para codificar el MP4. Reduce los fotogramas.", Toast.LENGTH_LONG).show() }
            } catch (error: Exception) {
                runOnUiThread { Toast.makeText(this, "No se pudo exportar MP4: ${error.message}", Toast.LENGTH_LONG).show() }
            } finally {
                try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
                try { muxer?.release() } catch (_: Exception) {}
                try { encoder?.stop() } catch (_: Exception) {}
                try { encoder?.release() } catch (_: Exception) {}
                temporary.delete()
                bitmaps.forEach { if (!it.isRecycled) it.recycle() }
            }
        }.start()
    }

    private fun writeSpriteSheet(uri: Uri) {
        val snapshot = try { snapshotFrames() } catch (e: Exception) {
            Toast.makeText(this, "No se pudo preparar la exportación: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        Thread {
            var sheet: Bitmap? = null
            val copies = snapshot.first
            try {
                val columns = kotlin.math.ceil(kotlin.math.sqrt(copies.size.toDouble())).toInt().coerceAtLeast(1)
                val rows = (copies.size + columns - 1) / columns
                val maxCellWidth = (4096 / columns).coerceAtLeast(1)
                val maxCellHeight = (4096 / rows).coerceAtLeast(1)
                val cellScale = min(maxCellWidth.toFloat() / copies[0].width, maxCellHeight.toFloat() / copies[0].height)
                val cellWidth = (copies[0].width * cellScale).toInt().coerceAtLeast(1)
                val cellHeight = (copies[0].height * cellScale).toInt().coerceAtLeast(1)
                sheet = Bitmap.createBitmap(columns * cellWidth, rows * cellHeight, Bitmap.Config.ARGB_8888)
                val target = Canvas(sheet!!)
                val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                copies.forEachIndexed { index, bitmap ->
                    val x = (index % columns) * cellWidth
                    val y = (index / columns) * cellHeight
                    target.drawBitmap(bitmap, null, Rect(x, y, x + cellWidth, y + cellHeight), cellPaint)
                }
                contentResolver.openOutputStream(uri)?.use { output ->
                    if (!sheet!!.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                        throw IllegalStateException("No se pudo codificar la hoja PNG")
                    }
                } ?: throw IllegalStateException("No se pudo abrir el destino")
                runOnUiThread { Toast.makeText(this, "Hoja de sprites exportada: $columns × $rows", Toast.LENGTH_LONG).show() }
            } catch (_: OutOfMemoryError) {
                runOnUiThread { Toast.makeText(this, "No hay memoria para crear la hoja de sprites.", Toast.LENGTH_LONG).show() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Error al exportar hoja: " + e.message, Toast.LENGTH_LONG).show() }
            } finally {
                sheet?.let { if (!it.isRecycled) it.recycle() }
                copies.forEach { if (!it.isRecycled) it.recycle() }
            }
        }.start()
    }

    private fun writeZip(uri: Uri) {
        val snapshot = try { snapshotFrames() } catch (e: Exception) {
            Toast.makeText(this, "No se pudo preparar la exportación: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        val copies = snapshot.first
        val durations = snapshot.second
        val exportFps = fps
        Thread {
            try {
                contentResolver.openOutputStream(uri)?.use { output ->
                    ZipOutputStream(BufferedOutputStream(output)).use { zip ->
                        copies.forEachIndexed { index, bitmap ->
                            zip.putNextEntry(ZipEntry("frame_${(index + 1).toString().padStart(4, '0')}.png"))
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, zip)
                            zip.closeEntry()
                        }
                        zip.putNextEntry(ZipEntry("pixani.txt"))
                        zip.write("PixAni frame sequence\nFPS=$exportFps\nFrames=${copies.size}\nWIDTH=${copies[0].width}\nHEIGHT=${copies[0].height}\nDURATIONS=${durations.joinToString(",")}\n".toByteArray())
                        zip.closeEntry()
                    }
                } ?: throw IllegalStateException("No se pudo abrir el destino")
                runOnUiThread { Toast.makeText(this, "Fotogramas exportados en ZIP", Toast.LENGTH_LONG).show() }
            } catch (_: OutOfMemoryError) {
                runOnUiThread { Toast.makeText(this, "No hay memoria para exportar los fotogramas.", Toast.LENGTH_LONG).show() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Error al exportar: ${e.message}", Toast.LENGTH_LONG).show() }
            } finally {
                copies.forEach { if (!it.isRecycled) it.recycle() }
            }
        }.start()
    }

    override fun onDestroy() {
        playing = false
        handler.removeCallbacksAndMessages(null)
        // onPause() writes the autosave. Release native bitmap memory here without
        // creating another snapshot or recycling the same active-layer alias twice.
        frameLayers.forEach { layers ->
            layers.forEach { layer -> if (!layer.bitmap.isRecycled) layer.bitmap.recycle() }
        }
        frameLayers.clear()
        frames.clear()
        undo.forEach { if (!it.isRecycled) it.recycle() }
        redo.forEach { if (!it.isRecycled) it.recycle() }
        undo.clear()
        redo.clear()
        selectionBitmap?.let { if (!it.isRecycled) it.recycle() }
        selectionBitmap = null
        super.onDestroy()
    }

    private inner class FrameCanvas : View(this@MainActivity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = brushColor; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        private var lastX = 0f
        private var lastY = 0f
        private var startX = 0f
        private var startY = 0f
        private var drawing = false
        private var previousFocusX = 0f
        private var previousFocusY = 0f
        private var lastTouchX = 0f
        private var lastTouchY = 0f
        private val checker = Paint()
        private val canvasPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val scaleDetector = ScaleGestureDetector(this@MainActivity, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val oldZoom = zoom
                val newZoom = (oldZoom * detector.scaleFactor).coerceIn(1f, 4f)
                val centerX = width / 2f
                val centerY = height / 2f
                val ratio = newZoom / oldZoom
                panX = detector.focusX - centerX - (detector.focusX - centerX - panX) * ratio
                panY = detector.focusY - centerY - (detector.focusY - centerY - panY) * ratio
                zoom = newZoom
                clampPan()
                invalidate()
                return true
            }
        })

        private fun canvasDisplaySize(): Pair<Float, Float> {
            val available = (min(width, height).toFloat() - dp(12)).coerceAtLeast(1f)
            val aspect = canvasWidth.toFloat() / canvasHeight.toFloat()
            return if (aspect >= 1f) available to (available / aspect) else (available * aspect) to available
        }

        private fun clampPan() {
            val (baseWidth, baseHeight) = canvasDisplaySize()
            val limitX = (baseWidth * (zoom - 1f) / 2f).coerceAtLeast(0f)
            val limitY = (baseHeight * (zoom - 1f) / 2f).coerceAtLeast(0f)
            panX = panX.coerceIn(-limitX, limitX)
            panY = panY.coerceIn(-limitY, limitY)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val (baseWidth, baseHeight) = canvasDisplaySize()
            val scaledWidth = baseWidth * zoom
            val scaledHeight = baseHeight * zoom
            val dest = RectF(
                (width - scaledWidth) / 2f + panX,
                (height - scaledHeight) / 2f + panY,
                (width + scaledWidth) / 2f + panX,
                (height + scaledHeight) / 2f + panY
            )
            val cell = dp(14).toFloat()
            var y = dest.top
            var row = 0
            while (y < dest.bottom) {
                var x = dest.left
                var col = 0
                while (x < dest.right) {
                    checker.color = if ((row + col) % 2 == 0) Color.rgb(238,238,238) else Color.rgb(205,205,205)
                    canvas.drawRect(x, y, min(x + cell, dest.right), min(y + cell, dest.bottom), checker)
                    x += cell; col++
                }
                y += cell; row++
            }
            if (onion && current > 0) drawFrameLayers(canvas, current - 1, dest, onionPreviousAlpha)
            if (onion && current < frames.lastIndex) drawFrameLayers(canvas, current + 1, dest, onionNextAlpha)
            drawFrameLayers(canvas, current, dest)
            if (movingSelection) {
                val bitmap = selectionBitmap
                val selected = selectionRect
                if (bitmap != null && selected != null) {
                    val selectedDest = RectF(
                        dest.left + selected.left * dest.width() / frames[current].width,
                        dest.top + selected.top * dest.height() / frames[current].height,
                        dest.left + selected.right * dest.width() / frames[current].width,
                        dest.top + selected.bottom * dest.height() / frames[current].height
                    )
                    canvas.drawBitmap(bitmap, null, selectedDest, canvasPaint)
                }
            }
            if (showGrid) {
                val gp = Paint().apply { color = 0x55777777; strokeWidth = 1f }
                for (i in 1 until 16) {
                    val gx = dest.left + dest.width() * i / 16f
                    val gy = dest.top + dest.height() * i / 16f
                    canvas.drawLine(gx, dest.top, gx, dest.bottom, gp)
                    canvas.drawLine(dest.left, gy, dest.right, gy, gp)
                }
            }
            selectionRect?.let { selected ->
                val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(40, 150, 255)
                    style = Paint.Style.STROKE
                    strokeWidth = dp(2).toFloat()
                    pathEffect = DashPathEffect(floatArrayOf(dp(6).toFloat(), dp(4).toFloat()), 0f)
                }
                val sx = dest.left + selected.left * dest.width() / frames[current].width
                val sy = dest.top + selected.top * dest.height() / frames[current].height
                val ex = dest.left + selected.right * dest.width() / frames[current].width
                val ey = dest.top + selected.bottom * dest.height() / frames[current].height
                canvas.drawRect(sx, sy, ex, ey, selectionPaint)
            }
            if (showRuler) {
                val rp = Paint().apply { color = Color.WHITE; textSize = dp(10).toFloat(); strokeWidth = 1f }
                for (i in 0..10) {
                    val rx = dest.left + dest.width() * i / 10f
                    canvas.drawLine(rx, dest.top - dp(5), rx, dest.top, rp)
                    canvas.drawText((i * 10).toString(), rx, dest.top - dp(8), rp)
                }
            }
            canvas.drawRect(dest, Paint().apply { color = Color.DKGRAY; style = Paint.Style.STROKE; strokeWidth = dp(1).toFloat() })
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            if (event.pointerCount > 1) {
                if (movingSelection) {
                    commitSelectionMove()
                    invalidate()
                }
                val focusX = (event.getX(0) + event.getX(1)) / 2f
                val focusY = (event.getY(0) + event.getY(1)) / 2f
                if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
                    previousFocusX = focusX
                    previousFocusY = focusY
                } else if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                    panX += focusX - previousFocusX
                    panY += focusY - previousFocusY
                    clampPan()
                    previousFocusX = focusX
                    previousFocusY = focusY
                    invalidate()
                }
                drawing = false
                return true
            }
            if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) return true
            val (baseWidth, baseHeight) = canvasDisplaySize()
            val scaledWidth = baseWidth * zoom
            val scaledHeight = baseHeight * zoom
            val canvasLeft = (width - scaledWidth) / 2f + panX
            val canvasTop = (height - scaledHeight) / 2f + panY
            val x = ((event.x - canvasLeft) / scaledWidth * frames[current].width).coerceIn(0f, frames[current].width.toFloat())
            val y = ((event.y - canvasTop) / scaledHeight * frames[current].height).coerceIn(0f, frames[current].height.toFloat())
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (event.x < canvasLeft || event.x > canvasLeft + scaledWidth || event.y < canvasTop || event.y > canvasTop + scaledHeight) return false
                    if (toolMode != 7 && selectionRect != null) finishSelectionForFrameChange()
                    if (toolMode != 6 && toolMode != 5 && toolMode != 7 && !pushUndoSnapshot()) return true
                    lastX = x; lastY = y; startX = x; startY = y; lastTouchX = event.x; lastTouchY = event.y; drawing = true
                    if (toolMode == 6) return true
                    if (toolMode == 7) {
                        val selected = selectionRect
                        if (selected != null && x >= selected.left && x <= selected.right && y >= selected.top && y <= selected.bottom) {
                            if (!pushUndoSnapshot()) return true
                            val l = selected.left.coerceIn(0, frames[current].width - 1)
                            val t = selected.top.coerceIn(0, frames[current].height - 1)
                            val r = selected.right.coerceIn(l + 1, frames[current].width)
                            val b = selected.bottom.coerceIn(t + 1, frames[current].height)
                            val extracted = try {
                                Bitmap.createBitmap(frames[current], l, t, r - l, b - t)
                            } catch (_: OutOfMemoryError) {
                                Toast.makeText(this@MainActivity, "No hay memoria para mover esa selección.", Toast.LENGTH_LONG).show()
                                drawing = false
                                return true
                            }
                            selectionBitmap?.let { if (!it.isRecycled) it.recycle() }
                            selectionBitmap = extracted
                            val clear = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
                            Canvas(frames[current]).drawRect(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat(), clear)
                            selectionRect = Rect(l, t, r, b)
                            movingSelection = true
                        } else {
                            selectionBitmap?.recycle()
                            selectionBitmap = null
                            selectionRect = null
                            movingSelection = false
                        }
                        invalidate()
                        return true
                    }
                    if (toolMode == 5) {
                        brushColor = frames[current].getPixel(x.toInt().coerceIn(0, frames[current].width - 1), y.toInt().coerceIn(0, frames[current].height - 1))
                        drawing = false
                        invalidate()
                        return true
                    }
                    if (toolMode == 4) {
                        try {
                            floodFill(frames[current], x.toInt(), y.toInt(), brushColor)
                        } catch (_: OutOfMemoryError) {
                            Toast.makeText(this@MainActivity, "No hay memoria para rellenar esa zona.", Toast.LENGTH_LONG).show()
                        }
                        drawing = false
                        invalidate()
                        return true
                    }
                    if (toolMode == 0) {
                        paint.color = if (eraser) Color.TRANSPARENT else brushColor
                        paint.xfermode = if (eraser) PorterDuffXfermode(PorterDuff.Mode.CLEAR) else null
                        paint.strokeWidth = brushWidth
                        val target = Canvas(frames[current])
                        target.drawPoint(x, y, paint)
                        if (symmetry) target.drawPoint(frames[current].width - 1f - x, y, paint)
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> if (drawing) {
                    if (toolMode == 6) {
                        panX += event.x - lastTouchX
                        panY += event.y - lastTouchY
                        clampPan()
                        lastTouchX = event.x
                        lastTouchY = event.y
                    } else if (toolMode == 7) {
                        if (movingSelection && selectionRect != null) {
                            val dx = (x - lastX).toInt()
                            val dy = (y - lastY).toInt()
                            selectionRect?.offset(dx, dy)
                            selectionRect?.let { rect ->
                                val maxX = frames[current].width
                                val maxY = frames[current].height
                                if (rect.left < 0) rect.offset(-rect.left, 0)
                                if (rect.top < 0) rect.offset(0, -rect.top)
                                if (rect.right > maxX) rect.offset(maxX - rect.right, 0)
                                if (rect.bottom > maxY) rect.offset(0, maxY - rect.bottom)
                            }
                            lastX = x; lastY = y
                        } else {
                            val l = min(startX, x).toInt().coerceIn(0, frames[current].width - 1)
                            val t = min(startY, y).toInt().coerceIn(0, frames[current].height - 1)
                            val r = max(startX, x).toInt().coerceIn(l + 1, frames[current].width)
                            val b = max(startY, y).toInt().coerceIn(t + 1, frames[current].height)
                            selectionRect = Rect(l, t, r, b)
                        }
                    } else if (toolMode == 0) {
                        val c = Canvas(frames[current])
                        paint.color = if (eraser) Color.TRANSPARENT else brushColor
                        paint.xfermode = if (eraser) PorterDuffXfermode(PorterDuff.Mode.CLEAR) else null
                        paint.strokeWidth = brushWidth * event.pressure.coerceIn(0.25f, 1.5f)
                        c.drawLine(lastX, lastY, x, y, paint)
                        if (symmetry) c.drawLine(frames[current].width - 1f - lastX, lastY, frames[current].width - 1f - x, y, paint)
                        lastX = x; lastY = y
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (drawing && toolMode == 7) {
                        if (movingSelection) {
                            val bitmap = selectionBitmap
                            val rect = selectionRect
                            if (bitmap != null && rect != null) {
                                Canvas(frames[current]).drawBitmap(bitmap, null, rect, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                                bitmap.recycle()
                                selectionBitmap = null
                            }
                            movingSelection = false
                        } else if (event.action == MotionEvent.ACTION_UP) {
                            val l = min(startX, x).toInt().coerceIn(0, frames[current].width - 1)
                            val t = min(startY, y).toInt().coerceIn(0, frames[current].height - 1)
                            val r = max(startX, x).toInt().coerceIn(l + 1, frames[current].width)
                            val b = max(startY, y).toInt().coerceIn(t + 1, frames[current].height)
                            selectionRect = Rect(l, t, r, b)
                        }
                        drawing = false
                        refresh()
                    }
                    if (drawing && event.action == MotionEvent.ACTION_UP && toolMode != 0 && toolMode != 6 && toolMode != 7) {
                        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = brushColor
                            style = if (filledShapes && (toolMode == 2 || toolMode == 3)) Paint.Style.FILL else Paint.Style.STROKE
                            strokeWidth = brushWidth * event.pressure.coerceIn(0.25f, 1.5f)
                            strokeCap = Paint.Cap.ROUND
                            strokeJoin = Paint.Join.ROUND
                        }
                        val target = Canvas(frames[current])
                        when (toolMode) {
                            1 -> {
                                target.drawLine(startX, startY, x, y, p)
                                if (symmetry) target.drawLine(frames[current].width - 1f - startX, startY, frames[current].width - 1f - x, y, p)
                            }
                            2 -> {
                                target.drawRect(min(startX,x), min(startY,y), max(startX,x), max(startY,y), p)
                                if (symmetry) target.drawRect(frames[current].width - 1f - max(startX,x), min(startY,y), frames[current].width - 1f - min(startX,x), max(startY,y), p)
                            }
                            3 -> {
                                target.drawOval(min(startX,x), min(startY,y), max(startX,x), max(startY,y), p)
                                if (symmetry) target.drawOval(frames[current].width - 1f - max(startX,x), min(startY,y), frames[current].width - 1f - min(startX,x), max(startY,y), p)
                            }
                        }
                    }
                    drawing = false; invalidate(); return true
                }
            }
            return true
        }
    }
}
