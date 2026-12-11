package com.anilili.ui.sources

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.ColorMatrixColorFilter
import android.graphics.RectF
import android.view.*
import com.anilili.data.reading.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.math.min

/** The view owns displayed leases; its worker owns the page and never draws on the UI thread. */
internal class SourcePageView(context: Context, private val open: suspend (Int, Int) -> SourceTiledPage,
    private val verify: suspend () -> Unit, private val initialFraction: Double,
    private val position: (Double) -> Unit, private val turn: (Int) -> Boolean, private val failed: () -> Unit,
    initialPreferences: ReaderPreferences = ReaderPreferences(), private val loading: (Boolean) -> Unit = {},
    private val ready: () -> Unit = {}, private val touching: (Boolean) -> Unit = {}, private val menu: () -> Unit = {},
    private val action: (ReaderTapAction) -> Unit = { if (it == ReaderTapAction.toggleMenu) menu() },
    private val crossPage: (Boolean) -> Boolean = { false }) : View(context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var worker: Job? = null
    private var requests: Channel<SourceTileViewport>? = null
    private var epoch = 0L
    private var disposed = false
    private var paused = false
    private var initialized = false
    private var frame: SourceTileFrame? = null
    private var viewport: SourceTileViewport? = null
    private var fitMode = initialPreferences.text("fitMode")
    private var preferences: ReaderPreferences? = null
    private var background = Color.BLACK
    private var drawnFraction: Double? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val focusPaint = Paint().apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 3f }
    private var lastX = 0f
    private var lastY = 0f
    private var gestureStart: SourceTileViewport? = null
    private var gestureX = 0f
    private var gestureY = 0f
    private var pinched = false
    private val tap = ReaderTapGesture(ViewConfiguration.get(context).scaledTouchSlop.toDouble())
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoom(detector.scaleFactor.toDouble(), detector.focusX.toDouble(), detector.focusY.toDouble()); return true
        }
    })

    init {
        isFocusable = true; isFocusableInTouchMode = true; isClickable = true
        contentDescription = "Reading page. Use arrow keys to pan or change pages. Activate to show or hide controls."
        setBackgroundColor(Color.BLACK)
        initialized = true
    }

    private fun start() {
        if (!initialized || disposed || paused || worker != null || !isAttachedToWindow || !isShown || windowVisibility != VISIBLE || width <= 0 || height <= 0) return
        val number = ++epoch
        val channel = Channel<SourceTileViewport>(Channel.CONFLATED)
        requests = channel
        val windowWidth = width; val windowHeight = height
        loading(true)
        worker = scope.launch {
            var page: SourceTiledPage? = null
            var presented = false
            try {
                withContext(Dispatchers.IO) {
                    val opened = open(windowWidth, windowHeight).also { page = it }
                    verify()
                    withContext(Dispatchers.Main.immediate) {
                        if (number != epoch) throw CancellationException()
                        val before = viewport
                        val scale = fitScale(opened.width, opened.height)
                        viewport = if (before != null && before.imageWidth == opened.width && before.imageHeight == opened.height)
                            SourceTileViewport(opened.width, opened.height, width, height, before.scale, before.left, before.top)
                        else SourceTileViewport(opened.width, opened.height, width, height, scale,
                            top = maxOf(0.0, opened.height - height / scale) * initialFraction.coerceIn(0.0, 1.0))
                        channel.trySend(requireNotNull(viewport)); invalidate()
                    }
                    refineSourceViewports(channel, opened::wanted, opened::refine) { _, specs ->
                        verify()
                        val next = opened.frame(specs)
                        var transferred = false
                        try {
                            withContext(Dispatchers.Main.immediate) {
                                if (number != epoch) throw CancellationException()
                                replaceFrame(next); transferred = true
                                if (!presented) { presented = true; loading(false); ready() }
                            }
                        } finally { if (!transferred) next.close() }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: OutOfMemoryError) { if (number == epoch) { replaceFrame(null); loading(false); failed() } }
            catch (_: Exception) { if (number == epoch) { replaceFrame(null); loading(false); failed() } }
            finally { withContext(NonCancellable + Dispatchers.IO) { page?.close() } }
        }
    }

    internal fun replaceFrame(next: SourceTileFrame?) {
        val previous = frame
        frame = next
        invalidate()
        previous?.close()
    }

    private fun stop() {
        if (!initialized) return
        gestureStart = null; tap.cancel()
        touching(false)
        epoch++; requests?.close(); requests = null
        worker?.cancel(); worker = null
        replaceFrame(null)
        loading(false)
    }
    fun dispose() { disposed = true; stop(); scope.cancel() }
    fun pause() { paused = true; stop() }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); start() }
    override fun onDetachedFromWindow() { stop(); super.onDetachedFromWindow() }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) start() else stop()
    }
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (!isShown) stop() else start()
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        gestureStart = null; tap.cancel()
        if (w <= 0 || h <= 0) { stop(); return }
        viewport?.let { before ->
            update(SourceTileViewport(before.imageWidth, before.imageHeight, w, h, before.scale, before.left, before.top))
        }
        start()
    }

    private fun fitScale(imageWidth: Int, imageHeight: Int): Double = readerFitScale(fitMode, imageWidth, imageHeight, width, height)
    fun fit(width: Boolean) {
        fitMode = if (width) "width" else "contain"
        viewport?.let { update(it.rescale(fitScale(it.imageWidth, it.imageHeight), this.width / 2.0, height / 2.0)) }
    }
    fun configure(next: ReaderPreferences, backgroundColor: Int) {
        if (next == preferences && backgroundColor == background) return
        val fitChanged = next.text("fitMode") != preferences?.text("fitMode")
        if (next.text("readingMode") != preferences?.text("readingMode")) { gestureStart = null; tap.cancel() }
        preferences = next; background = backgroundColor
        paint.colorFilter = readerColorMatrix(next.text("colorFilter"))?.let(::ColorMatrixColorFilter)
        setBackgroundColor(backgroundColor)
        if (fitChanged) {
            fitMode = next.text("fitMode")
            viewport?.let { before ->
                val fraction = if (before.maxTop > 0) before.top / before.maxTop else 0.0
                val fitted = SourceTileViewport(before.imageWidth, before.imageHeight, width, height, fitScale(before.imageWidth, before.imageHeight))
                update(SourceTileViewport(before.imageWidth, before.imageHeight, width, height, fitted.scale, top = fitted.maxTop * fraction))
            }
        }
        invalidate()
    }
    fun zoom(factor: Double, x: Double = width / 2.0, y: Double = height / 2.0) {
        if (!factor.isFinite() || factor <= 0 || !x.isFinite() || !y.isFinite()) return
        val before = viewport ?: return
        val minimum = min(width.toDouble() / before.imageWidth, height.toDouble() / before.imageHeight)
        update(before.rescale((before.scale * factor).coerceIn(minimum, maxOf(minimum, 8.0)), x, y))
    }
    private fun update(next: SourceTileViewport) { viewport = next; requests?.trySend(next); invalidate() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val band = viewport ?: return
        val current = frame ?: return
        val saved = canvas.save()
        try {
            canvas.clipRect(0, 0, width, height)
            current.tiles.forEach { (spec, lease) ->
                fun x(value: Int) = (band.screenLeft + (value - band.left) * band.scale).toFloat()
                fun y(value: Int) = (band.screenTop + (value - band.top) * band.scale).toFloat()
                canvas.drawBitmap(lease.bitmap, null, RectF(x(spec.left), y(spec.top), x(spec.right), y(spec.bottom)), paint)
            }
        } finally { canvas.restoreToCount(saved) }
        if (isFocused) {
            canvas.drawRect(2f, 2f, width - 2f, height - 2f, focusPaint)
        }
        val fraction = if (band.maxTop == 0.0) 1.0 else band.top / band.maxTop
        if (fraction != drawnFraction) { drawnFraction = fraction; position(fraction) }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) { gestureStart = null; tap.cancel(); touching(false); parent?.requestDisallowInterceptTouchEvent(false); return false }
        if (event.pointerCount == 0 || (0 until event.pointerCount).any { !event.getX(it).isFinite() || !event.getY(it).isFinite() }) {
            gestureStart = null; tap.cancel(); touching(false); parent?.requestDisallowInterceptTouchEvent(false); return false
        }
        pinch.onTouchEvent(event)
        if (event.pointerCount > 1) pinched = true
        tap.move(event.x.toDouble(), event.y.toDouble(), event.pointerCount)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touching(true)
                parent?.requestDisallowInterceptTouchEvent(true)
                lastX = event.x; lastY = event.y; gestureX = event.x; gestureY = event.y
                gestureStart = viewport; pinched = false; requestFocus()
                tap.begin(event.x.toDouble(), event.y.toDouble(), event.eventTime)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!pinch.isInProgress && event.pointerCount == 1) viewport?.let {
                    update(it.shift(event.x.toDouble() - lastX, event.y.toDouble() - lastY))
                }
                lastX = event.x; lastY = event.y
            }
            MotionEvent.ACTION_UP -> {
                touching(false)
                val start = gestureStart
                gestureStart = null
                val mode = preferences?.text("readingMode") ?: "ltr"
                val threshold = maxOf(48.0 * resources.displayMetrics.density, (if (mode == "vertical_paged") height else width) * .15)
                val step = if (!pinched && start != null) readerSwipeStep(mode, start,
                    event.x.toDouble() - gestureX, event.y.toDouble() - gestureY, threshold) else null
                val tapped = tap.end(event.x.toDouble(), event.y.toDouble(), event.eventTime)
                if (step != null) turn(step) else if (tapped && !pinched && start != null && width > 0 && height > 0) {
                    super.performClick()
                    val selected = (preferences ?: ReaderPreferences()).tapLayout(ReaderTapLayout.scrolls(mode))
                        .actionAt(event.x.toDouble() / width, event.y.toDouble() / height, mode == "rtl")
                    when (selected) {
                        ReaderTapAction.nextPage -> turn(1)
                        ReaderTapAction.prevPage -> turn(-1)
                        ReaderTapAction.scrollUp -> viewport?.let { update(it.shift(0.0, height * .85)) }
                        ReaderTapAction.scrollDown -> viewport?.let { update(it.shift(0.0, -height * .85)) }
                        else -> action(selected)
                    }
                }
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            MotionEvent.ACTION_CANCEL -> { gestureStart = null; tap.cancel(); touching(false); parent?.requestDisallowInterceptTouchEvent(false) }
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); if (isEnabled) action(ReaderTapAction.toggleMenu); return true }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isEnabled) return super.onKeyDown(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_MENU) { menu(); return true }
        val before = viewport ?: return super.onKeyDown(keyCode, event)
        val mode = preferences?.text("readingMode") ?: "ltr"
        when (keyCode) {
            KeyEvent.KEYCODE_PAGE_UP -> return turn(-1) || super.onKeyDown(keyCode, event)
            KeyEvent.KEYCODE_PAGE_DOWN -> return turn(1) || super.onKeyDown(keyCode, event)
        }
        val next = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> before.shift(0.0, height * 0.75)
            KeyEvent.KEYCODE_DPAD_DOWN -> before.shift(0.0, -height * 0.75)
            KeyEvent.KEYCODE_DPAD_LEFT -> before.shift(width * 0.75, 0.0)
            KeyEvent.KEYCODE_DPAD_RIGHT -> before.shift(-width * 0.75, 0.0)
            KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS -> { zoom(1.5); return true }
            KeyEvent.KEYCODE_MINUS -> { zoom(1 / 1.5); return true }
            else -> return super.onKeyDown(keyCode, event)
        }
        if (next.left == before.left && next.top == before.top) {
            if (keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT) &&
                crossPage(keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) return true
            if (mode == "vertical_paged" && keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) {
                return turn(if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1) || super.onKeyDown(keyCode, event)
            }
            if (mode != "vertical_paged" && keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) {
                return turn(readerHorizontalPageStep(mode, keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) || super.onKeyDown(keyCode, event)
            }
            return super.onKeyDown(keyCode, event)
        }
        update(next); return true
    }
}
