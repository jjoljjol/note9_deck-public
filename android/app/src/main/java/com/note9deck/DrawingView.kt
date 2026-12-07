package com.note9deck

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

/**
 * DrawingView - S Pen 전용 캔버스
 * - TOOL_TYPE_STYLUS만 받는다. 손가락은 무시
 * - 절대 좌표: View (0,0)~(1,1) -> HID (0,0)~(32767,32767) (Phase 2 전송 시)
 * - 필압 곡선: pow(p, 1.3) (Phase 2 전송 시. 로컬 프리뷰는 strokeWidth = pressure * 20)
 * - 호버: 커서만 표시, 선 안 그림
 * - 로컬 프리뷰: 실제 PC 전송과 별개로 폰 화면에도 얇게 보여줌
 * - Phase 2: 로컬 프리뷰 + PC 전송(sendPen, Digitizer HID Report ID 1).
 *
 * 그리기 흐름: onTouchEvent가 펜 이벤트를 onPenEvent로만 전달하고,
 * MainActivity가 previewStroke/previewHover를 불러서 그린다.
 * 이렇게 하면 로컬 프리뷰와 (Phase 2) PC 전송이 같은 이벤트에서 갈라진다.
 */
class DrawingView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var onPenEvent: ((xNorm: Float, yNorm: Float, pressure: Float, tiltX: Float, tiltY: Float, tip: Boolean, barrel: Boolean, hovering: Boolean) -> Unit)? = null

    private data class Stroke(val path: Path, val width: Float)

    private val strokes = mutableListOf<Stroke>()
    private var currentPath: Path? = null
    private var currentWidth = 4f

    private val paint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.BLACK
    }
    private val hoverPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        color = Color.GRAY
        strokeWidth = 3f
    }

    private var hoverX: Float? = null
    private var hoverY: Float? = null
    private var hoverPressure = 0f

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.getToolType(0) != MotionEvent.TOOL_TYPE_STYLUS) return false
        return handlePenEvent(event)
    }

    // Android는 호버(HOVER_ENTER/MOVE/EXIT)를 onTouchEvent가 아니라
    // onHoverEvent로 보낸다. 이걸 오버라이드하지 않으면 호버가 아예 안
    // 들어와서, 펜을 대기만 해도 커서가 안 움직이고 닿아야만(클릭처럼)
    // 반응한다 (2026-12-05 확인: "호버는 인식못해"). 터치와 같은 로직으로 처리한다.
    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (event.getToolType(0) != MotionEvent.TOOL_TYPE_STYLUS) return false
        return handlePenEvent(event)
    }

    private fun handlePenEvent(event: MotionEvent): Boolean {
        val xNorm = event.x / width.coerceAtLeast(1)
        val yNorm = event.y / height.coerceAtLeast(1)
        val pressure = event.pressure // 0.0~1.0
        // MotionEvent에는 AXIS_TILT_X/Y가 없다. AXIS_TILT(기울기 0..π/2)와
        // AXIS_ORIENTATION(방향 -π..π)으로 분해한다 (Android input 스택과 같은 식).
        // Krita에서 틸트 방향이 뒤집혀 보이면 부호를 뒤집으면 된다.
        val tilt = event.getAxisValue(MotionEvent.AXIS_TILT)
        val orientation = event.getAxisValue(MotionEvent.AXIS_ORIENTATION)
        val tiltDeg = Math.toDegrees(tilt.toDouble()).toFloat()
        val tiltX = tiltDeg * sin(orientation)
        val tiltY = -tiltDeg * cos(orientation)
        val tip = event.action != MotionEvent.ACTION_UP &&
            event.action != MotionEvent.ACTION_HOVER_ENTER &&
            event.action != MotionEvent.ACTION_HOVER_MOVE &&
            event.action != MotionEvent.ACTION_HOVER_EXIT
        val barrel = event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0
        val hovering = event.action == MotionEvent.ACTION_HOVER_MOVE ||
            event.action == MotionEvent.ACTION_HOVER_ENTER

        onPenEvent?.invoke(xNorm, yNorm, pressure, tiltX, tiltY, tip, barrel, hovering)
        return true
    }

    /** Phase 1: 로컬만 그리기. MainActivity의 onPenEvent에서 호출한다. */
    fun previewStroke(xNorm: Float, yNorm: Float, pressure: Float) {
        val x = xNorm * width
        val y = yNorm * height
        val w = (pressure * 20f).coerceIn(1f, 20f)
        if (currentPath == null) {
            currentPath = Path().apply { moveTo(x, y) }
            currentWidth = w
        } else {
            currentPath?.lineTo(x, y)
            currentWidth = w
        }
        hoverX = null
        hoverY = null
        invalidate()
    }

    /** 스트로크 종료 시 현재 Path를 확정한다. */
    fun endStroke() {
        currentPath?.let { strokes.add(Stroke(it, currentWidth)) }
        currentPath = null
        invalidate()
    }

    /** 호버 시 커서만 표시한다. 선은 그리지 않는다. */
    fun previewHover(xNorm: Float, yNorm: Float, pressure: Float) {
        hoverX = xNorm * width
        hoverY = yNorm * height
        hoverPressure = pressure
        invalidate()
    }

    fun clearCanvas() {
        strokes.clear()
        currentPath = null
        hoverX = null
        hoverY = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.WHITE)
        for (stroke in strokes) {
            paint.strokeWidth = stroke.width
            canvas.drawPath(stroke.path, paint)
        }
        currentPath?.let {
            paint.strokeWidth = currentWidth
            canvas.drawPath(it, paint)
        }
        // 호버 커서: 필압에 비례하는 작은 원
        val hx = hoverX
        val hy = hoverY
        if (hx != null && hy != null) {
            canvas.drawCircle(hx, hy, (hoverPressure * 20f).coerceIn(4f, 20f), hoverPaint)
        }
    }
}
