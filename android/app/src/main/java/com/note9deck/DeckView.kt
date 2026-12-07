package com.note9deck

import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.cardview.widget.CardView

/**
 * DeckView - 아이콘 덱 그리드
 * - 3x3 Grid, 버튼 = 아이콘(Vector Drawable) + 라벨 2글자 + 색상
 * - 아이콘은 폰 안에 저장, PC에서 전송하지 않음 (전력 0)
 * - deck.yaml(assets/deck.yaml)을 파싱해서 버튼을 생성한다. 하드코딩하지 않는다.
 *   파싱에 실패했을 때만 deck.yaml과 동일한 9개 버튼 폴백을 쓴다.
 * - 눌림 피드백: 스케일 0.95 + 진동 10ms + 색상 플래시
 * - 토글 버튼(뮤트)은 Phase 2에서 GATT 피드백으로 색 변경. Phase 1은 로컬 토글만
 * - 종료(F20)는 1.5초, 절전(F19)은 1초 길게 누르기. 임계시간 전에 떼면 전송하지 않는다.
 * - 볼륨 +/-는 길게 누르면 반복 전송 (hold_repeat, 180ms 간격)
 */
class DeckView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : GridLayout(context, attrs) {

    data class DeckButton(
        val id: String,
        val label: String,
        val icon: String,
        val color: String,
        val hidKey: String,
        val press: String,
        val toggle: Boolean = false,
        val holdRepeat: Boolean = false,
        val action: String? = null
    )

    var onButtonPressed: ((hidKey: String) -> Unit)? = null
    var onDrawingToggle: (() -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private var isMutedLocal = false

    init {
        columnCount = 3
        rowCount = 3
        val buttons = loadDeckButtons()
        buttons.forEach { createButton(it) }
    }

    /**
     * assets/deck.yaml의 buttons 섹션을 최소 파서로 읽는다.
     * 이 문서의 고정 스키마("- id:"로 시작하는 버튼 블록, "key: value" 줄)만 다룬다.
     * 외부 YAML 라이브러리를 쓰지 않아 Note9에서도 가볍게 동작한다.
     */
    private fun loadDeckButtons(): List<DeckButton> {
        return try {
            val text = context.assets.open("deck.yaml").bufferedReader().use { it.readText() }
            parseDeckYaml(text).ifEmpty { fallbackButtons() }
        } catch (e: Exception) {
            android.util.Log.w("DeckView", "deck.yaml load failed, using fallback", e)
            fallbackButtons()
        }
    }

    internal fun parseDeckYaml(text: String): List<DeckButton> {
        val buttons = mutableListOf<DeckButton>()
        var current = mutableMapOf<String, String>()
        var inButtons = false
        fun flush() {
            val id = current["id"] ?: return
            buttons.add(
                DeckButton(
                    id = id,
                    label = current["label"] ?: id,
                    icon = current["icon"] ?: "ic_pen",
                    color = current["color"] ?: "#34495E",
                    hidKey = current["hid_key"] ?: "NONE",
                    press = current["press"] ?: "tap",
                    toggle = current["toggle"] == "true",
                    holdRepeat = current["hold_repeat"] == "true",
                    action = current["action"]
                )
            )
            current = mutableMapOf()
        }
        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.startsWith("buttons:")) {
                inButtons = true
                continue
            }
            if (!inButtons) continue
            // buttons 섹션을 벗어나면(다음 최상위 키) 종료. "drawing:"이 그 신호다.
            if (rawLine.isNotEmpty() && !rawLine.startsWith(" ") && !rawLine.startsWith("-")) {
                break
            }
            if (line.startsWith("- id:")) {
                // 페이지 항목("- id: system", 들여쓰기 4칸)은 버튼이 아니다.
                // 버튼 항목은 들여쓰기 8칸이다. 페이지를 버튼으로 세면 10개가 된다.
                val indent = rawLine.length - rawLine.trimStart().length
                if (indent < 8) {
                    current = mutableMapOf()
                    continue
                }
                flush()
                current["id"] = line.substringAfter("- id:").trim()
            } else if (line.contains(":") && current.isNotEmpty()) {
                val key = line.substringBefore(":").trim()
                val value = line.substringAfter(":").trim().trim('"')
                current[key] = value
            }
        }
        flush()
        return buttons
    }

    /** deck.yaml 파싱 실패 시 폴백. deck.yaml 원본과 동일한 9개 버튼이다. */
    private fun fallbackButtons(): List<DeckButton> = listOf(
        DeckButton("screenshot_full", "전체", "ic_screenshot_full", "#2ECC71", "F13", "tap"),
        DeckButton("screenshot_area", "영역", "ic_screenshot_area", "#3498DB", "F14", "tap"),
        DeckButton("mute_toggle", "뮤트", "ic_mute", "#E67E22", "F15", "tap", toggle = true),
        DeckButton("volume_down", "볼륨-", "ic_volume_down", "#9B59B6", "F16", "tap", holdRepeat = true),
        DeckButton("volume_up", "볼륨+", "ic_volume_up", "#9B59B6", "F17", "tap", holdRepeat = true),
        DeckButton("lock", "잠금", "ic_lock", "#2980B9", "F18", "tap"),
        DeckButton("suspend", "절전", "ic_sleep", "#34495E", "F19", "long_press_1s"),
        DeckButton("poweroff", "종료", "ic_power", "#E74C3C", "F20", "long_press_1_5s"),
        DeckButton("drawing_fullscreen", "드로잉", "ic_pen", "#1ABC9C", "NONE", "tap",
            action = "ui_toggle_drawing_fullscreen")
    )

    private fun createButton(button: DeckButton) {
        val card = CardView(context).apply {
            radius = 24f
            cardElevation = 6f
            setCardBackgroundColor(Color.parseColor(button.color))
            useCompatPadding = true
        }
        val inner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(8, 16, 8, 16)
        }
        val iconRes = context.resources.getIdentifier(button.icon, "drawable", context.packageName)
        val iconView = ImageView(context).apply {
            if (iconRes != 0) setImageResource(iconRes)
            layoutParams = LinearLayout.LayoutParams(96, 96)
            setColorFilter(Color.WHITE)
        }
        val labelView = TextView(context).apply {
            text = button.label
            setTextColor(Color.WHITE)
            textSize = 20f
            gravity = Gravity.CENTER
        }
        inner.addView(iconView)
        inner.addView(labelView)
        card.addView(inner)

        val params = LayoutParams(
            GridLayout.spec(UNDEFINED, 1f),
            GridLayout.spec(UNDEFINED, 1f)
        ).apply {
            width = 0
            height = 0
            setMargins(8, 8, 8, 8)
        }
        card.layoutParams = params

        // 길게 누르기 임계시간: 절전 1.0초, 종료 1.5초
        val longPressMs = when (button.press) {
            "long_press_1s" -> 1000L
            "long_press_1_5s" -> 1500L
            else -> 0L
        }
        var longPressFired = false
        var repeatRunnable: Runnable? = null
        val longPressRunnable = Runnable {
            longPressFired = true
            vibrate()
            fireButton(button, card)
        }

        // 손가락만 받는다. S Pen은 DrawingView가 처리한다 (MainActivity 라우팅 참조).
        card.setOnTouchListener { _, event ->
            if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
                false
            } else when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    longPressFired = false
                    card.scaleX = 0.95f
                    card.scaleY = 0.95f
                    card.alpha = 0.85f
                    if (longPressMs > 0) {
                        handler.postDelayed(longPressRunnable, longPressMs)
                    } else if (button.holdRepeat) {
                        vibrate()
                        fireButton(button, card)
                        repeatRunnable = object : Runnable {
                            override fun run() {
                                fireButton(button, card)
                                handler.postDelayed(this, 180)
                            }
                        }
                        handler.postDelayed(repeatRunnable!!, 300)
                    } else {
                        vibrate()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    card.scaleX = 1f
                    card.scaleY = 1f
                    card.alpha = 1f
                    handler.removeCallbacks(longPressRunnable)
                    repeatRunnable?.let { handler.removeCallbacks(it) }
                    repeatRunnable = null
                    if (event.action == MotionEvent.ACTION_UP) {
                        if (longPressMs > 0) {
                            // 임계시간 전에 떼면 전송하지 않는다. 채웠을 때만 이미 전송됐다.
                            if (!longPressFired) {
                                // 의도적으로 아무것도 보내지 않음 (오작동 방지)
                            }
                        } else if (!button.holdRepeat) {
                            fireButton(button, card)
                        }
                    }
                    true
                }
                else -> true
            }
        }

        addView(card)
    }

    private fun fireButton(button: DeckButton, card: View) {
        if (button.action == "ui_toggle_drawing_fullscreen" || button.hidKey == "NONE") {
            onDrawingToggle?.invoke()
            return
        }
        if (button.toggle) {
            // Phase 1 로컬 토글만. Phase 2에서 GATT 피드백으로 색을 바꾼다.
            isMutedLocal = !isMutedLocal
            card.alpha = if (isMutedLocal) 0.55f else 1f
        }
        onButtonPressed?.invoke(button.hidKey)
    }

    private fun vibrate() {
        try {
            val vibrator = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE)
                    as android.os.VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(10, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(10)
            }
        } catch (e: Exception) {
            android.util.Log.d("DeckView", "vibrate failed", e)
        }
    }
}
