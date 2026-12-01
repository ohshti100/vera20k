package org.vera20k

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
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

/** 一条可自定义的虚拟按键：只保存“发哪条指令、显示什么字”。 */
private class HudKey(val id: String, val label: String, val cmd: JSONObject)

private fun hudCommand(name: String, vararg pairs: Pair<String, Any>): JSONObject {
    val json = JSONObject().put("c", name)
    pairs.forEach { (key, value) -> json.put(key, value) }
    return json
}

/** 引擎能接的、和键盘快捷键等价的指令，够覆盖编队、强制攻击和命令面板。 */
private fun hudCatalog(): List<HudKey> {
    val keys = mutableListOf<HudKey>()
    keys.add(HudKey("attackMove", "攻击移动", hudCommand("order", "order" to "attackMove")))
    keys.add(HudKey("forceFire", "强制开火", hudCommand("order", "order" to "forceFire")))
    keys.add(HudKey("stop", "停止", hudCommand("order", "order" to "stop")))
    keys.add(HudKey("guard", "警戒", hudCommand("order", "order" to "guard")))
    keys.add(HudKey("deploy", "部署", hudCommand("order", "order" to "deploy")))
    keys.add(HudKey("scatter", "散开", hudCommand("order", "order" to "scatter")))
    keys.add(HudKey("follow", "跟随", hudCommand("order", "order" to "follow")))
    keys.add(HudKey("formation", "队形", hudCommand("order", "order" to "formation")))
    keys.add(HudKey("repair", "维修", hudCommand("repair")))
    keys.add(HudKey("sell", "出售", hudCommand("sell")))
    keys.add(HudKey("base", "回基地", hudCommand("base")))
    keys.add(HudKey("event", "警报", hudCommand("event")))
    keys.add(HudKey("menu", "菜单", hudCommand("menu")))
    keys.add(HudKey("confirm", "确认", hudCommand("confirm")))
    keys.add(HudKey("cancelAim", "取消", hudCommand("cancelAim")))
    for (n in 1..9) keys.add(HudKey("team$n", "编队$n", hudCommand("group", "n" to n, "assign" to true)))
    for (n in 1..9) keys.add(HudKey("pick$n", "选队$n", hudCommand("group", "n" to n)))
    return keys
}

/**
 * 和平精英式的自定义键位层：自选按键、单指拖动位置、双指捏合改大小、
 * 长按滑杆调透明度，布局按 id 持久化，重启游戏也不会丢。
 */
internal class FreeKeys(
    context: Context,
    private val send: (JSONObject) -> Unit,
) : FrameLayout(context) {

    private class Entry(val def: HudKey) {
        var x = 0.9f
        var y = 0.2f
        var size = 52f
        var alpha = 0.85f
        var view: TextView? = null
    }

    private val prefs = context.getSharedPreferences("vera20k_hud_layout", Context.MODE_PRIVATE)
    private val catalog = hudCatalog()
    private val entries = ArrayList<Entry>()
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
    }

    /** 只在本局游戏内显示；退到菜单或暂停时整层收起。 */
    fun setActive(active: Boolean) {
        if (active == (visibility == VISIBLE)) return
        visibility = if (active) VISIBLE else GONE
        if (active) {
            layoutAll()
        } else {
            editing = false
            pressed = null
            cancelPendingLongPress()
            rebuild()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutAll()
    }

    /** 顶栏“键位”按钮打开的设置面板：勾选要显示的键。 */
    fun openConfig() {
        pressed = null
        cancelPendingLongPress()
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        val boxes = ArrayList<Pair<HudKey, CheckBox>>()
        val chosen = entries.map { it.def.id }.toSet()
        catalog.forEach { def ->
            val box = CheckBox(context).apply {
                text = def.label
                isChecked = chosen.contains(def.id)
            }
            boxes.add(def to box)
            list.addView(box)
        }
        val frame = FrameLayout(context).apply {
            addView(ScrollView(context).apply { addView(list) }, LayoutParams(LayoutParams.MATCH_PARENT, dp(300)))
        }
        AlertDialog.Builder(context)
            .setTitle("虚拟键设置")
            .setView(frame)
            .setPositiveButton("确定") { _, _ -> applySelection(boxes) }
            .setNegativeButton("取消", null)
            .setNeutralButton("调整位置") { _, _ ->
                applySelection(boxes)
                setEditing(true)
            }
            .show()
    }

    // --- 触摸：编辑态拖动/捏合，游戏态单击发指令 ---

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
                if (editing) scheduleLongPress(hit)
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
                        hit.size = (pinchSize * gap / pinchStart).coerceIn(34f, 120f)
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
                    } else if (!moved && !pinching) {
                        send(hit.def.cmd)
                    }
                }
                pinching = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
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
        val runnable = Runnable {
            if (editing && pressed === entry) openKeyEditor(entry)
        }
        longPress = runnable
        handler.postDelayed(runnable, 550L)
    }

    private fun cancelPendingLongPress() {
        val runnable = longPress ?: return
        handler.removeCallbacks(runnable)
        longPress = null
    }

    /** 长按一个键：调透明度、调大小、或者删掉它。 */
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
            text = "按键大小"
            textSize = 13f
        })
        val box = SeekBar(context).apply {
            max = 86
            progress = (entry.size - 34f).roundToInt().coerceIn(0, 86)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    entry.size = 34f + value
                    layoutEntry(entry)
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) { save() }
            })
        }
        list.addView(box)
        AlertDialog.Builder(context)
            .setTitle(entry.def.label)
            .setView(list)
            .setPositiveButton("关闭") { _, _ -> save() }
            .setNegativeButton("删除这个键") { _, _ ->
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
        rebuild()
        if (!on) save()
    }

    // --- 勾选结果应用、默认摆放、持久化 ---

    private fun applySelection(boxes: List<Pair<HudKey, CheckBox>>) {
        val previous = entries.associateBy { it.def.id }
        val chosen = boxes.filter { it.second.isChecked }.map { it.first }
        entries.clear()
        chosen.forEachIndexed { index, def ->
            val entry = previous[def.id]
            if (entry != null) {
                entries.add(entry)
            } else {
                val fresh = Entry(def)
                placeDefault(fresh, index)
                entries.add(fresh)
            }
        }
        rebuild()
        save()
    }

    private fun placeDefault(entry: Entry, index: Int) {
        val column = index / 7
        entry.x = (0.9f - column * 0.17f).coerceIn(0.08f, 0.95f)
        entry.y = (0.16f + (index % 7) * 0.105f).coerceIn(0.05f, 0.95f)
        entry.size = 52f
        entry.alpha = 0.85f
    }

    private fun loadLayout() {
        entries.clear()
        val raw = prefs.getString(PLACE_KEY, null) ?: return
        try {
            val root = JSONObject(raw)
            val keys = root.optJSONArray("keys") ?: return
            val layout = root.optJSONObject("layout")
            for (index in 0 until keys.length()) {
                val id = keys.optString(index)
                val def = catalog.firstOrNull { it.id == id }
                if (def != null) {
                    val entry = Entry(def)
                    val item = layout?.optJSONObject(id)
                    if (item != null) {
                        entry.x = item.optDouble("x", entry.x.toDouble()).toFloat()
                        entry.y = item.optDouble("y", entry.y.toDouble()).toFloat()
                        entry.size = item.optDouble("s", entry.size.toDouble()).toFloat()
                        entry.alpha = item.optDouble("a", entry.alpha.toDouble()).toFloat()
                    }
                    entries.add(entry)
                }
            }
        } catch (_: Exception) {
            entries.clear()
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

    // --- 绘制 ---

    private fun rebuild() {
        removeAllViews()
        entries.forEach { entry ->
            val view = TextView(context).apply {
                text = entry.def.label
                setTextColor(TextColor)
                textSize = entry.size * 0.27f
                gravity = Gravity.CENTER
                maxLines = 2
                alpha = entry.alpha
                background = keyBackground()
            }
            entry.view = view
            addView(view, LayoutParams(sizePx(entry), sizePx(entry)))
        }
        addView(done, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dp(64)
        })
        done.visibility = if (editing) VISIBLE else GONE
        layoutAll()
    }

    private fun keyBackground() = GradientDrawable().apply {
        setColor(PanelColor)
        if (editing) {
            setStroke(2, Color.argb(230, 126, 232, 232), 12f, 9f)
        } else {
            setStroke(1, Color.argb(150, 112, 165, 170))
        }
        cornerRadius = dp(10).toFloat()
    }

    private fun layoutAll() {
        if (width <= 0 || height <= 0) return
        entries.forEach { layoutEntry(it) }
    }

    private fun layoutEntry(entry: Entry) {
        val view = entry.view ?: return
        if (width <= 0 || height <= 0) return
        val size = sizePx(entry)
        val left = ((entry.x * width) - size / 2f).roundToInt().coerceIn(0, maxOf(0, width - size))
        val top = ((entry.y * height) - size / 2f).roundToInt().coerceIn(0, maxOf(0, height - size))
        val old = view.layoutParams as? LayoutParams
        view.layoutParams = LayoutParams(size, size).apply {
            leftMargin = left
            topMargin = top
            if (old != null) rightMargin = old.rightMargin
        }
        view.textSize = entry.size * 0.27f
        view.alpha = entry.alpha
    }

    private fun sizePx(entry: Entry): Int = dp(entry.size.roundToInt())

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val PLACE_KEY = "layout"
    }
}
