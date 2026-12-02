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
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val GROUP_TOP = 0
private const val GROUP_MODS = 1
private const val GROUP_DIGITS = 2
private const val GROUP_LETTERS = 3
private const val GROUP_ESC = 4
private const val GROUP_STICK = 5

private const val KIND_MOD = 0
private const val KIND_DIGIT = 1
private const val KIND_HOTKEY = 2
private const val KIND_STICK = 3

/** 一条键位：修饰键、编队数字、红警快捷键里的一个真键，或者摇杆。 */
private class KeyDef(
    val id: String,
    val label: String,
    val kind: Int,
    val slot: Int,
    val hot: String,
    val group: Int,
    val order: Int,
)

private fun keyJson(name: String, vararg pairs: Pair<String, Any>): JSONObject {
    val json = JSONObject().put("c", name)
    pairs.forEach { (key, value) -> json.put(key, value) }
    return json
}

/** 键盘同一套结果：修饰键 + 编队数字 + 红警默认快捷键 + 顶部 F1~F12 与 0~9。 */
private fun keyCatalog(): List<KeyDef> {
    val list = ArrayList<KeyDef>()
    var index = 0
    for (n in 1..12) {
        list.add(KeyDef("f$n", "F$n", KIND_HOTKEY, 0, "F$n", GROUP_TOP, index++))
    }
    for (d in 0..9) {
        list.add(KeyDef("n$d", "$d", KIND_DIGIT, (d + 9) % 10, "", GROUP_TOP, index++))
    }
    list.add(KeyDef("ctrl", "Ctrl", KIND_MOD, 0, "", GROUP_MODS, 0))
    list.add(KeyDef("shift", "Shift", KIND_MOD, 0, "", GROUP_MODS, 1))
    list.add(KeyDef("alt", "Alt", KIND_MOD, 0, "", GROUP_MODS, 2))
    for (d in 1..9) {
        list.add(KeyDef("d$d", "$d", KIND_DIGIT, d - 1, "", GROUP_DIGITS, d - 1))
    }
    val letters = listOf(
        "D", "G", "X", "S", "Z", "H", "A", "C", "T", "Y", "U", "P", "B", "K", "L", "N", "M", "F",
    )
    letters.forEachIndexed { i, key ->
        list.add(KeyDef("k$key", key, KIND_HOTKEY, 0, key, GROUP_LETTERS, i))
    }
    list.add(KeyDef("esc", "Esc", KIND_HOTKEY, 0, "Esc", GROUP_ESC, 0))
    list.add(KeyDef("stick", "摇杆", KIND_STICK, 0, "", GROUP_STICK, 0))
    return list
}

/**
 * 键盘式虚拟键条：圆形半透明按键，Ctrl/Shift/Alt 是粘滞键（点一下锁定、
 * 再点一下松开），数字键配 Ctrl/Shift/Alt 就是编队 / 加入 / 居中；字母与
 * F1~F12、0~9 走引擎自己的快捷键，和键盘按下去一样。位置、大小、透明度
 * 都能单独调，三个存档轮流用。
 */
internal class KeyStrip(
    context: Context,
    private val send: (JSONObject) -> Unit,
) : FrameLayout(context) {

    private class Entry(val def: KeyDef) {
        var x = -1f
        var y = -1f
        var size = 0f
        var alpha = 0.82f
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
    private val hint = TextView(context)
    private var editing = false
    private var docked = false
    private var slot = 1
    private var pressed: Entry? = null
    private var pendingDismiss: (() -> Unit)? = null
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
        hint.apply {
            text = "拖动摆位 · 双指缩放 · 长按调大小和透明度"
            setTextColor(TextColor)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(7), dp(14), dp(7))
            background = hudBackground(ActiveColor)
        }
        slot = prefs.getInt(SLOT_KEY, 1).coerceIn(1, 3)
        loadSlot(slot)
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
            send(keyJson("order", "order" to "forceFire", "lock" to false))
            cancelPendingLongPress()
            entries.forEach { it.camera?.release() }
            refresh()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutAll()
    }

    // --- 设置面板 ---

    /** 顶上“键位”按钮打开的设置面板：显示哪些键、三个存档、驻边、大小和透明度。 */
    fun openConfig() {
        pressed = null
        cancelPendingLongPress()
        entries.forEach { it.camera?.release() }
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        val group = RadioGroup(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (n in 1..3) {
            group.addView(RadioButton(context).apply {
                id = SLOT_ID_BASE + n
                text = "存档$n"
                isChecked = n == slot
                setTextColor(TextColor)
            })
        }
        list.addView(group)
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        buttons.addView(panelButton("读取该存档") {
            val picked = group.checkedRadioButtonId - SLOT_ID_BASE
            if (picked in 1..3) {
                slot = picked
                prefs.edit().putInt(SLOT_KEY, slot).apply()
                loadSlot(slot)
                rebuild()
                save()
                handler.post { openConfig() }
            }
            pendingDismiss?.invoke()
        })
        buttons.addView(panelButton("存到该存档") {
            val picked = group.checkedRadioButtonId - SLOT_ID_BASE
            if (picked in 1..3) {
                slot = picked
                prefs.edit().putInt(SLOT_KEY, slot).apply()
                save()
            }
        })
        list.addView(buttons)
        val dockBox = CheckBox(context).apply {
            text = "4:3 驻边（键条躲进两侧黑边）"
            isChecked = docked
            setTextColor(TextColor)
            setOnCheckedChangeListener { _, checked -> setDocked(checked) }
        }
        list.addView(dockBox)
        list.addView(panelTitle("全局大小"))
        list.addView(panelBar(0, 120, 20) { value ->
            entries.forEach { entry ->
                entry.size = 30f + value
                entry.placed = true
            }
            layoutAll()
        })
        list.addView(panelTitle("全局透明度"))
        list.addView(panelBar(0, 85, 67) { value ->
            val alpha = 0.15f + value / 100f
            entries.forEach { entry ->
                entry.alpha = alpha
                entry.view?.alpha = alpha
            }
        })
        val chosen = entries.map { it.def.id }.toSet()
        val boxes = ArrayList<Pair<KeyDef, CheckBox>>()
        listOf(
            GROUP_MODS to "修饰键（粘滞：点一下锁定，再点一下松开）",
            GROUP_DIGITS to "编队数字 1~9",
            GROUP_LETTERS to "红警快捷键字母",
            GROUP_TOP to "顶部 F1~F12 与 0~9",
            GROUP_ESC to "Esc",
            GROUP_STICK to "摇杆",
        ).forEach { (kind, title) ->
            list.addView(panelTitle(title))
            catalog.filter { it.group == kind }.forEach { def ->
                val box = CheckBox(context).apply {
                    text = if (def.group == GROUP_STICK) "显示摇杆（按住连续推镜头）" else def.label
                    isChecked = chosen.contains(def.id)
                    setTextColor(TextColor)
                }
                boxes.add(def to box)
                list.addView(box)
            }
        }
        val frame = FrameLayout(context).apply {
            addView(
                ScrollView(context).apply { addView(list) },
                LayoutParams(LayoutParams.MATCH_PARENT, dp(360)),
            )
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle("键位与摇杆")
            .setView(frame)
            .setPositiveButton("确定") { _, _ ->
                val picked = group.checkedRadioButtonId - SLOT_ID_BASE
                if (picked in 1..3) {
                    slot = picked
                    prefs.edit().putInt(SLOT_KEY, slot).apply()
                }
                applySelection(boxes)
            }
            .setNegativeButton("取消", null)
            .setNeutralButton("调整位置") { _, _ ->
                val picked = group.checkedRadioButtonId - SLOT_ID_BASE
                if (picked in 1..3) {
                    slot = picked
                    prefs.edit().putInt(SLOT_KEY, slot).apply()
                }
                applySelection(boxes)
                setEditing(true)
            }
            .create()
        pendingDismiss = { dialog.dismiss() }
        dialog.show()
    }

    private fun panelTitle(title: String) = TextView(context).apply {
        text = title
        textSize = 13f
        setTextColor(WarningColor)
        setPadding(0, dp(8), 0, dp(2))
    }

    private fun panelButton(label: String, action: () -> Unit) = TextView(context).apply {
        text = label
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(TextColor)
        background = hudBackground(PanelColor)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setOnClickListener { action() }
    }

    private fun panelBar(start: Int, end: Int, initial: Int, action: (Int) -> Unit) = SeekBar(context).apply {
        max = end
        progress = initial.coerceIn(start, end)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                if (fromUser) action(value)
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {}

            override fun onStopTrackingTouch(bar: SeekBar?) {
                save()
            }
        })
    }

    // --- 触摸 ---

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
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
                        hit.size = (pinchSize * gap / pinchStart).coerceIn(28f, 150f)
                        hit.placed = true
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
                    hit.y = (startY + dy / height).coerceIn(0.02f, 0.97f)
                    hit.placed = true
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
        when (def.kind) {
            KIND_MOD -> {
                if (!latched.remove(def.id)) latched.add(def.id)
                syncModifiers()
                refresh()
            }

            KIND_DIGIT -> {
                val json = when {
                    latched.contains("alt") -> keyJson("teamCenter", "n" to def.slot)
                    latched.contains("shift") -> keyJson("teamAdd", "n" to def.slot)
                    latched.contains("ctrl") -> keyJson("group", "n" to def.slot, "assign" to true)
                    else -> keyJson("group", "n" to def.slot)
                }
                send(json)
                refresh()
            }

            KIND_HOTKEY -> send(keyJson("key", "k" to def.hot))
        }
    }

    /** Ctrl 单独锁定就是强制攻击，Ctrl+Shift 是移动攻击；松开就解除。 */
    private fun syncModifiers() {
        val ctrl = latched.contains("ctrl")
        val shift = latched.contains("shift")
        send(keyJson("order", "order" to "forceFire", "lock" to false))
        send(keyJson("order", "order" to "attackMove", "lock" to false))
        if (!ctrl) return
        if (shift) {
            send(keyJson("order", "order" to "attackMove", "lock" to true))
        } else {
            send(keyJson("order", "order" to "forceFire", "lock" to true))
        }
    }

    private fun refresh() {
        entries.forEach { entry ->
            val view = entry.view ?: return@forEach
            view.alpha = entry.alpha
            view.background = circleBackground(latched.contains(entry.def.id))
            entry.text?.setTextColor(TextColor)
        }
    }

    // --- 长按调大小、透明度、隐藏 ---

    private fun openKeyEditor(entry: Entry) {
        cancelPendingLongPress()
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(6), dp(18), dp(6))
        }
        list.addView(panelTitle(entry.def.label + " · 透明度"))
        list.addView(panelBar(0, 85, ((entry.alpha - 0.15f) * 100f).roundToInt().coerceIn(0, 85)) { value ->
            entry.alpha = (0.15f + value / 100f).coerceIn(0.15f, 1f)
            entry.view?.alpha = entry.alpha
        })
        list.addView(panelTitle(entry.def.label + " · 大小"))
        list.addView(panelBar(0, 122, (entry.size - 28f).roundToInt().coerceIn(0, 122)) { value ->
            entry.size = 28f + value
            entry.placed = true
            layoutEntry(entry)
            applyText(entry)
        })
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

    // --- 勾选、摆放、存档 ---

    private fun setDocked(on: Boolean) {
        if (docked == on) return
        docked = on
        entries.forEach {
            if (it.def.group != GROUP_TOP) it.placed = false
        }
        layoutAll()
        save()
    }

    private fun applySelection(boxes: List<Pair<KeyDef, CheckBox>>) {
        val previous = entries.associateBy { it.def.id }
        entries.clear()
        boxes.filter { it.second.isChecked }.forEach { (def, _) ->
            entries.add(previous[def.id] ?: Entry(def))
        }
        rebuild()
        save()
    }

    private fun loadSlot(n: Int) {
        entries.clear()
        val raw = prefs.getString(STORAGE_PREFIX + n, null)
        if (raw == null) {
            catalog.forEach { entries.add(Entry(it)) }
            docked = false
            return
        }
        try {
            val root = JSONObject(raw)
            docked = root.optBoolean("dock", false)
            val keys = root.optJSONArray("keys") ?: return
            val layout = root.optJSONObject("layout")
            for (index in 0 until keys.length()) {
                val id = keys.optString(index)
                val def = catalog.firstOrNull { it.id == id } ?: continue
                val entry = Entry(def)
                val item = layout?.optJSONObject(id)
                if (item != null) {
                    if (item.has("x")) entry.x = item.optDouble("x", -1.0).toFloat()
                    if (item.has("y")) entry.y = item.optDouble("y", -1.0).toFloat()
                    entry.size = item.optDouble("s", 0.0).toFloat()
                    entry.alpha = item.optDouble("a", 0.82).toFloat()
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
        root.put("dock", docked)
        prefs.edit().putString(STORAGE_PREFIX + slot, root.toString()).apply()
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
                    background = circleBackground(latched.contains(entry.def.id))
                }
                entry.view = label
                entry.text = label
                applyText(entry)
                addView(label, LayoutParams(sizePx(entry), sizePx(entry)))
            }
        }
        addView(hint, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dp(96)
        })
        hint.visibility = if (editing) VISIBLE else GONE
        layoutAll()
        refresh()
    }

    private fun applyText(entry: Entry) {
        val label = entry.text ?: return
        val factor = when (entry.def.label.length) {
            1 -> 0.42f
            2 -> 0.34f
            3 -> 0.26f
            else -> 0.22f
        }
        label.textSize = (entry.size * factor).coerceIn(6f, 34f)
    }

    private fun circleBackground(active: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(if (active) ActiveColor else PanelColor)
        if (active) {
            setStroke(dp(3), Color.argb(235, 126, 232, 232))
        } else if (editing) {
            setStroke(dp(2), Color.argb(200, 126, 232, 232))
        } else {
            setStroke(dp(1), Color.argb(120, 112, 165, 170))
        }
    }

    private fun sizePx(entry: Entry): Int {
        if (entry.size <= 0f) entry.size = defaultSize(entry.def.group)
        return dp(entry.size.roundToInt())
    }

    private fun defaultSize(group: Int): Float = when (group) {
        GROUP_TOP -> 36f
        GROUP_STICK -> 104f
        GROUP_LETTERS -> 48f
        GROUP_DIGITS -> 50f
        else -> 50f
    }

    private fun layoutAll() {
        if (width <= 0 || height <= 0) return
        assignDefaults()
        entries.forEach { layoutEntry(it) }
    }

    /** 还没摆过位置的键按分组排：顶部一条、左边摇杆和修饰键、右边数字和字母。 */
    private fun assignDefaults() {
        val margin = (width - height * 4f / 3f) / 2f
        val inMargin = docked && margin > dp(72)
        val gap = dp(6)
        layoutTop(inMargin)
        var mods = 0
        var digits = 0
        var letters = 0
        for (entry in entries) {
            if (entry.placed || entry.def.group == GROUP_TOP) continue
            val k = sizePx(entry)
            val step = k + gap
            when (entry.def.group) {
                GROUP_MODS -> {
                    val cx = if (inMargin) margin / 2f else dp(36).toFloat()
                    val cy = height * 0.62f - mods * step
                    entry.x = (cx / width).coerceIn(0.03f, 0.97f)
                    entry.y = (cy / height).coerceIn(0.02f, 0.97f)
                    mods++
                }

                GROUP_STICK -> {
                    val cx = if (inMargin) margin / 2f else k / 2f + dp(10)
                    val cy = if (inMargin) height / 2f else height - k / 2f - dp(14)
                    entry.x = (cx / width).coerceIn(0.03f, 0.97f)
                    entry.y = (cy / height).coerceIn(0.02f, 0.97f)
                }

                GROUP_DIGITS -> {
                    val side = if (inMargin) margin / 2f else (width - dp(12)).toFloat()
                    val columns = if (inMargin) {
                        ((margin - dp(10)) / step).toInt().coerceIn(1, 3)
                    } else {
                        3
                    }
                    val col = digits % columns
                    val row = digits / columns
                    val cx = if (inMargin) {
                        side + (col - (columns - 1) / 2f) * step
                    } else {
                        side - (columns - 1 - col) * step
                    }
                    val cy = height * 0.16f + row * step
                    entry.x = (cx / width).coerceIn(0.03f, 0.97f)
                    entry.y = (cy / height).coerceIn(0.02f, 0.97f)
                    digits++
                }

                GROUP_LETTERS -> {
                    val side = if (inMargin) margin / 2f else (width - dp(12)).toFloat()
                    val columns = if (inMargin) {
                        ((margin - dp(10)) / step).toInt().coerceIn(1, 4)
                    } else {
                        4
                    }
                    val col = letters % columns
                    val row = letters / columns
                    val cx = if (inMargin) {
                        side + (col - (columns - 1) / 2f) * step
                    } else {
                        side - (columns - 1 - col) * step
                    }
                    val cy = height * 0.56f + row * step
                    entry.x = (cx / width).coerceIn(0.03f, 0.97f)
                    entry.y = (cy / height).coerceIn(0.02f, 0.97f)
                    letters++
                }

                GROUP_ESC -> {
                    val cx = if (inMargin) width - margin / 2f else (width - dp(38)).toFloat()
                    val cy = if (inMargin) dp(46) + k / 2f else height * 0.30f - k
                    entry.x = (cx / width).coerceIn(0.03f, 0.97f)
                    entry.y = (cy / height).coerceIn(0.02f, 0.97f)
                }
            }
        }
    }

    /** 顶部 F1~F12 和 0~9 一行排满就自动换行，整条居中。 */
    private fun layoutTop(inMargin: Boolean) {
        val tops = entries.filter { it.def.group == GROUP_TOP }
        if (tops.isEmpty()) return
        val k = dp(defaultSize(GROUP_TOP).roundToInt())
        val gap = dp(5)
        val avail = width - dp(16)
        val columns = ((avail + gap) / (k + gap)).toInt().coerceAtLeast(1)
        val totalWidth = columns * k + (columns - 1) * gap
        val startX = ((width - totalWidth) / 2f).coerceAtLeast(dp(6).toFloat())
        tops.forEachIndexed { index, entry ->
            if (entry.placed) return@forEachIndexed
            entry.size = defaultSize(GROUP_TOP)
            val col = index % columns
            val row = index / columns
            entry.x = ((startX + col * (k + gap) + k / 2f) / width).coerceIn(0.02f, 0.98f)
            entry.y = ((dp(8) + row * (k + gap) + k / 2f) / height).coerceIn(0.01f, 0.98f)
        }
    }

    private fun layoutEntry(entry: Entry) {
        val view = entry.view ?: return
        if (width <= 0 || height <= 0) return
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val SLOT_KEY = "slot"
        const val STORAGE_PREFIX = "slot-"
        const val SLOT_ID_BASE = 4100
    }
}
