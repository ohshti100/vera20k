package org.vera20k

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** 一条键位：修饰键、数字、字母，或者手柄。 */
private class KeyDef(
    val id: String,
    val label: String,
    val kind: Int,
    val n: Int,
    val row: Int,
    val col: Int,
    val rowCount: Int,
    val cmd: JSONObject?,
)

private fun keyJson(name: String, vararg pairs: Pair<String, Any>): JSONObject {
    val json = JSONObject().put("c", name)
    pairs.forEach { (key, value) -> json.put(key, value) }
    return json
}

/** Ctrl/Shift/Alt + 1~9 + D S G X F Z B + Esc，和键盘同一套结果。 */
private fun keyCatalog(): List<KeyDef> {
    val list = ArrayList<KeyDef>()
    list.add(KeyDef("ctrl", "Ctrl", KIND_MOD, 0, 0, 0, 4, null))
    list.add(KeyDef("shift", "Shift", KIND_MOD, 0, 0, 1, 4, null))
    list.add(KeyDef("alt", "Alt", KIND_MOD, 0, 0, 2, 4, null))
    list.add(KeyDef("esc", "Esc", KIND_CMD, 0, 0, 3, 4, keyJson("menu")))
    for (n in 1..9) {
        list.add(KeyDef("d$n", "$n", KIND_DIGIT, n, 1, n - 1, 9, null))
    }
    val letters = listOf(
        KeyDef("kD", "D", KIND_CMD, 0, 2, 0, 9, keyJson("order", "order" to "deploy")),
        KeyDef("kS", "S", KIND_CMD, 0, 2, 1, 9, keyJson("order", "order" to "stop")),
        KeyDef("kG", "G", KIND_CMD, 0, 2, 2, 9, keyJson("order", "order" to "guard")),
        KeyDef("kX", "X", KIND_CMD, 0, 2, 3, 9, keyJson("order", "order" to "scatter")),
        KeyDef("kF", "F", KIND_CMD, 0, 2, 4, 9, keyJson("order", "order" to "follow")),
        KeyDef("kZ", "Z", KIND_CMD, 0, 2, 5, 9, keyJson("plan")),
        KeyDef("kB", "B", KIND_CMD, 0, 2, 6, 9, keyJson("beacon")),
        KeyDef("force", "强攻", KIND_CMD, 0, 2, 7, 9, keyJson("order", "order" to "forceFire")),
        KeyDef("amove", "攻移", KIND_CMD, 0, 2, 8, 9, keyJson("order", "order" to "attackMove")),
    )
    list.addAll(letters)
    list.add(KeyDef("stick", "手柄", KIND_STICK, 0, 3, 0, 1, null))
    return list
}

private const val KIND_MOD = 0
private const val KIND_DIGIT = 1
private const val KIND_CMD = 2
private const val KIND_STICK = 3

/**
 * 键盘式的虚拟键条：Ctrl/Shift/Alt 是粘滞键，点一下再点数字就是 Ctrl+1、
 * Shift+1、Alt+1；键位可勾选、单指拖动、双指捏合改大小、长按调透明度，
 * 位置按 id 存进 SharedPreferences，重启游戏不丢。
 */
internal class KeyStrip(
    context: Context,
    private val send: (JSONObject) -> Unit,
) : FrameLayout(context) {

    private class Entry(val def: KeyDef) {
        var x = -1f
        var y = -1f
        var size = 52f
        var alpha = 0.85f
        var placed = false
        var view: View? = null
        var text: TextView? = null
        var camera: HudCamera? = null
    }

    private val prefs = context.getSharedPreferences("vera20k_keystrip", Context.MODE_PRIVATE)
    private val catalog = keyCatalog()
    private val entries = ArrayList<Entry>()
    private val latched = HashSet<String>()
    private val handler = Handler(Looper.getMainLooper())
    private val done = TextView(context)
    private var editing = false
    private var pressed: Entry? = null
    private var longPress: Runnable? = null
    private var downX = 0f
    private var downY = 0f
    private var startX = 0f
    private var startY = 0f
    private var moved = false
    private var pinching = false
    private var pinchStart = 0f
    private var pinchSize = 0f
    private val slop = 12f * resources.displayMetrics.density

    init {
        visibility = GONE
        isMotionEventSplittingEnabled = true
        done.apply {
            text = "完成（已自动保存）"
            setTextColor(TextColor)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(7), dp(14), dp(7))
            background = hudBackground(ActiveColor)
            setOnClickListener { setEditing(false) }
        }
        loadLayout()
        rebuild()
    }

    /** 只在本局里显示；回菜单或暂停时整层收起。 */
    fun setActive(active: Boolean) {
        if (active == (visibility == VISIBLE)) return
        visibility = if (active) VISIBLE else GONE
        if (active) {
            layoutAll()
        } else {
            editing = false
            pressed = null
            latched.clear()
            cancelPendingLongPress()
            entries.forEach { it.camera?.release() }
            refresh()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutAll()
    }

    /** 顶上“键位”按钮打开的设置面板。 */
    fun openConfig() {
        pressed = null
        cancelPendingLongPress()
        entries.forEach { it.camera?.release() }
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        val chosen = entries.map { it.def.id }.toSet()
        val boxes = ArrayList<Pair<KeyDef, CheckBox>>()
        catalog.forEach { def ->
            val box = CheckBox(context).apply {
                text = if (def.kind == KIND_STICK) "手柄（拖地图）" else def.label
                isChecked = chosen.contains(def.id)
            }
            boxes.add(def to box)
            list.addView(box)
        }
        val frame = FrameLayout(context).apply {
            addView(
                ScrollView(context).apply { addView(list) },
                LayoutParams(LayoutParams.MATCH_PARENT, dp(320)),
            )
        }
        AlertDialog.Builder(context)
            .setTitle("虚拟键条设置")
            .setView(frame)
            .setPositiveButton("确定") { _, _ -> applySelection(boxes) }
            .setNegativeButton("取消", null)
            .setNeutralButton("调整位置") { _, _ ->
                applySelection(boxes)
                setEditing(true)
            }
            .show()
    }

    // --- 触摸 ---

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        // 编辑态由本层统一接手（含手柄），游戏态放手让手柄自己拖镜头。
        if (!editing) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) return hitTest(event.x, event.y) != null
        return pressed != null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = hitTest(event.x, event.y)
                if (hit == null) {
                    pressed = null
                    return false
                }
                pressed = hit
                downX = event.x
                downY = event.y
                startX = hit.x
                startY = hit.y
                moved = false
                pinching = false
                if (editing) {
                    scheduleLongPress(hit)
                } else {
                    hit.view?.alpha = hit.alpha * 0.62f
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val hit = pressed
                if (editing && hit != null && event.pointerCount >= 2) {
                    pinching = true
                    moved = true
                    cancelPendingLongPress()
                    pinchStart = pointerSpread(event)
                    pinchSize = hit.size
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val hit = pressed ?: return true
                if (pinching) {
                    if (event.pointerCount < 2) {
                        pinching = false
                        return true
                    }
                    val gap = pointerSpread(event)
                    if (pinchStart > 1f) {
                        hit.size = (pinchSize * gap / pinchStart).coerceIn(30f, 150f)
                        layoutEntry(hit)
                    }
                    return true
                }
                if (!editing) return true
                val dx = event.x - downX
                val dy = event.y - downY
                if (!moved && (abs(dx) > slop || abs(dy) > slop)) {
                    moved = true
                    cancelPendingLongPress()
                }
                if (moved && width > 0 && height > 0) {
                    hit.x = (startX + dx / width).coerceIn(0.03f, 0.97f)
                    hit.y = (startY + dy / height).coerceIn(0.04f, 0.96f)
                    layoutEntry(hit)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val hit = pressed
                pressed = null
                cancelPendingLongPress()
                if (hit != null) {
                    if (editing) {
                        save()
                    } else {
                        hit.view?.alpha = hit.alpha
                        if (!moved && !pinching) fire(hit)
                    }
                }
                pinching = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressed?.view?.alpha = pressed?.alpha ?: 1f
                pressed = null
                pinching = false
                cancelPendingLongPress()
                return true
            }
        }
        return true
    }

    private fun pointerSpread(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        return hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
    }

    private fun hitTest(x: Float, y: Float): Entry? {
        for (index in entries.indices.reversed()) {
            val entry = entries[index]
            val view = entry.view ?: continue
            if (x >= view.left && x <= view.right && y >= view.top && y <= view.bottom) return entry
        }
        return null
    }

    private fun scheduleLongPress(entry: Entry) {
        cancelPendingLongPress()
        val runnable = Runnable { if (editing && pressed === entry) openKeyEditor(entry) }
        longPress = runnable
        handler.postDelayed(runnable, 550L)
    }

    private fun cancelPendingLongPress() {
        val runnable = longPress ?: return
        handler.removeCallbacks(runnable)
        longPress = null
    }

    // --- 按键动作 ---

    private fun fire(entry: Entry) {
        val def = entry.def
        if (def.kind == KIND_MOD) {
            if (!latched.remove(def.id)) latched.add(def.id)
            refresh()
            return
        }
        if (def.kind == KIND_DIGIT) {
            val json = when {
                latched.contains("alt") -> keyJson("teamCenter", "n" to def.n)
                latched.contains("shift") -> keyJson("teamAdd", "n" to def.n)
                latched.contains("ctrl") -> keyJson("group", "n" to def.n, "assign" to true)
                else -> keyJson("group", "n" to def.n)
            }
            clearLatches()
            send(json)
            return
        }
        val cmd = def.cmd ?: return
        clearLatches()
        send(cmd)
    }

    private fun clearLatches() {
        if (latched.isEmpty()) return
        latched.clear()
        refresh()
    }

    private fun refresh() {
        entries.forEach { entry ->
            val view = entry.view ?: return@forEach
            view.alpha = entry.alpha
            if (entry.def.kind == KIND_MOD || entry.def.kind == KIND_CMD) {
                view.background = keyBackground(latched.contains(entry.def.id))
            }
        }
    }

    // --- 长按调大小、透明度、隐藏 ---

    private fun openKeyEditor(entry: Entry) {
        cancelPendingLongPress()
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(6), dp(18), dp(6))
        }
        list.addView(TextView(context).apply {
            text = entry.def.label + " · 透明度"
            textSize = 13f
        })
        val opacity = SeekBar(context).apply {
            max = 100
            progress = ((entry.alpha - 0.15f) * 100f).roundToInt().coerceIn(0, 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    entry.alpha = (0.15f + value / 100f).coerceIn(0.15f, 1f)
                    entry.view?.alpha = entry.alpha
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) { save() }
            })
        }
        list.addView(opacity)
        list.addView(TextView(context).apply {
            text = "大小"
            textSize = 13f
        })
        val bar = SeekBar(context).apply {
            max = 120
            progress = (entry.size - 30f).roundToInt().coerceIn(0, 120)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seek: SeekBar?, value: Int, fromUser: Boolean) {
                    entry.size = 30f + value
                    layoutEntry(entry)
                    applyText(entry)
                }
                override fun onStartTrackingTouch(seek: SeekBar?) {}
                override fun onStopTrackingTouch(seek: SeekBar?) { save() }
            })
        }
        list.addView(bar)
        AlertDialog.Builder(context)
            .setTitle(entry.def.label)
            .setView(list)
            .setPositiveButton("关闭") { _, _ -> save() }
            .setNegativeButton("不显示这个键") { _, _ ->
                entries.remove(entry)
                rebuild()
                save()
            }
            .show()
    }

    private fun setEditing(on: Boolean) {
        editing = on
        pressed = null
        cancelPendingLongPress()
        entries.forEach { it.camera?.release() }
        rebuild()
        if (!on) save()
    }

    // --- 勾选、摆放、持久化 ---

    private fun applySelection(boxes: List<Pair<KeyDef, CheckBox>>) {
        val previous = entries.associateBy { it.def.id }
        entries.clear()
        boxes.filter { it.second.isChecked }.forEach { (def, _) ->
            entries.add(previous[def.id] ?: Entry(def))
        }
        rebuild()
        save()
    }

    private fun loadLayout() {
        entries.clear()
        val raw = prefs.getString(PLACE_KEY, null)
        if (raw == null) {
            catalog.forEach { entries.add(Entry(it)) }
            return
        }
        try {
            val root = JSONObject(raw)
            val keys = root.optJSONArray("keys") ?: return
            val layout = root.optJSONObject("layout")
            for (index in 0 until keys.length()) {
                val id = keys.optString(index)
                val def = catalog.firstOrNull { it.id == id } ?: continue
                val entry = Entry(def)
                val item = layout?.optJSONObject(id)
                if (item != null) {
                    entry.x = item.optDouble("x", -1.0).toFloat()
                    entry.y = item.optDouble("y", -1.0).toFloat()
                    entry.size = item.optDouble("s", 52.0).toFloat()
                    entry.alpha = item.optDouble("a", 0.85).toFloat()
                    entry.placed = entry.x >= 0f && entry.y >= 0f
                }
                entries.add(entry)
            }
        } catch (_: Exception) {
            entries.clear()
            catalog.forEach { entries.add(Entry(it)) }
        }
    }

    private fun save() {
        val root = JSONObject()
        val keys = JSONArray()
        val layout = JSONObject()
        entries.forEach { entry ->
            keys.put(entry.def.id)
            layout.put(
                entry.def.id,
                JSONObject()
                    .put("x", entry.x.toDouble())
                    .put("y", entry.y.toDouble())
                    .put("s", entry.size.toDouble())
                    .put("a", entry.alpha.toDouble()),
            )
        }
        root.put("keys", keys)
        root.put("layout", layout)
        prefs.edit().putString(PLACE_KEY, root.toString()).apply()
    }

    // --- 绘制与摆放 ---

    private fun rebuild() {
        removeAllViews()
        entries.forEach { entry ->
            if (entry.def.kind == KIND_STICK) {
                val box = FrameLayout(context)
                val camera = HudCamera(context) { dx, dy ->
                    send(keyJson("pan", "dx" to dx.toDouble(), "dy" to dy.toDouble()))
                }
                box.addView(
                    camera,
                    FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
                )
                entry.view = box
                entry.camera = camera
                addView(box, LayoutParams(sizePx(entry), sizePx(entry)))
            } else {
                val label = TextView(context).apply {
                    text = entry.def.label
                    setTextColor(TextColor)
                    gravity = Gravity.CENTER
                    isClickable = false
                    isFocusable = false
                    alpha = entry.alpha
                    background = keyBackground(false)
                }
                entry.view = label
                entry.text = label
                applyText(entry)
                addView(label, LayoutParams(sizePx(entry), sizePx(entry)))
            }
        }
        addView(done, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dp(64)
        })
        done.visibility = if (editing) VISIBLE else GONE
        layoutAll()
    }

    private fun applyText(entry: Entry) {
        val label = entry.text ?: return
        val length = entry.def.label.length
        val factor = when {
            length <= 2 -> 0.34f
            length == 3 -> 0.26f
            length <= 5 -> 0.21f
            else -> 0.16f
        }
        label.textSize = (entry.size * factor).coerceIn(6f, 30f)
    }

    private fun keyBackground(active: Boolean): GradientDrawable = GradientDrawable().apply {
        setColor(if (active) ActiveColor else PanelColor)
        if (editing) {
            setStroke(dp(2), Color.argb(230, 126, 232, 232), dp(6).toFloat(), dp(4).toFloat())
        } else {
            setStroke(dp(1), Color.argb(150, 112, 165, 170))
        }
        cornerRadius = dp(9).toFloat()
    }

    private fun layoutAll() {
        if (width <= 0 || height <= 0) return
        entries.forEach { layoutEntry(it) }
    }

    private fun layoutEntry(entry: Entry) {
        val view = entry.view ?: return
        if (width <= 0 || height <= 0) return
        if (!entry.placed) defaultPlace(entry)
        val size = sizePx(entry)
        val left = ((entry.x * width) - size / 2f).roundToInt().coerceIn(0, maxOf(0, width - size))
        val top = ((entry.y * height) - size / 2f).roundToInt().coerceIn(0, maxOf(0, height - size))
        view.layoutParams = LayoutParams(size, size).apply {
            leftMargin = left
            topMargin = top
        }
        view.alpha = entry.alpha
        applyText(entry)
    }

    /** 默认摆法：右边三排（修饰 / 数字 / 字母），手柄放左下。 */
    private fun defaultPlace(entry: Entry) {
        entry.placed = true
        entry.alpha = 0.85f
        if (entry.def.kind == KIND_STICK) {
            entry.size = 92f
            entry.x = 0.13f
            entry.y = 0.70f
            return
        }
        entry.size = 52f
        val cell = sizePx(entry) + dp(2)
        val fromRight = (entry.def.rowCount - 1 - entry.def.col).coerceAtLeast(0)
        val centerX = width - dp(6) - fromRight * cell - cell / 2f
        val centerY = height * (0.63f + entry.def.row * 0.085f)
        entry.x = (centerX / width).coerceIn(0.04f, 0.99f)
        entry.y = (centerY / height).coerceIn(0.05f, 0.96f)
    }

    private fun sizePx(entry: Entry): Int = dp(entry.size.roundToInt())

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val PLACE_KEY = "layout"
    }
}
