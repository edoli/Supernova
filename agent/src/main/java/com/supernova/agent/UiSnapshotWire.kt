package com.supernova.agent

import android.graphics.Rect
import android.os.Bundle

// Primitives and plain strings only. Never parcel a node, its connection, extras or action list.
private const val STRIDE = 5 // left, top, right, bottom, flags
private const val CLICK = 1
private const val HOLD = 2
private const val FOCUSED = 4
private const val EDITABLE = 8
private const val SCROLL = 16
private const val TOGGLE = 32
private const val CHECKED = 64
private const val COORDINATE = 128
private const val SELECTED = 256

// UiTrees checks MAX_TEXT before appending a line. Allow the final bounded label and metadata.
private const val WIRE_TEXT = UiTrees.MAX_TEXT + UiTrees.MAX_LABEL + 256

private fun validate(window: Int, description: String, labels: Array<out String>) {
    require(window >= 0 && description.length <= WIRE_TEXT)
    require(labels.size in 1..UiTrees.MAX_NODES)
    require(labels.all { it.length <= UiTrees.MAX_LABEL } && labels.sumOf { it.length } <= WIRE_TEXT)
}

internal fun UiSnapshot.toWire(): Bundle {
    require(elements.size in 1..UiTrees.MAX_NODES)
    val labels = Array(elements.size) { elements[it].info.label }
    validate(windowId, description, labels)
    val fields = IntArray(STRIDE * elements.size)
    for ((index, item) in elements.withIndex()) {
        val i = STRIDE * index
        fields[i] = item.bounds.left
        fields[i + 1] = item.bounds.top
        fields[i + 2] = item.bounds.right
        fields[i + 3] = item.bounds.bottom
        var flags = 0
        if (item.clickable) flags = flags or CLICK
        if (item.longClickable) flags = flags or HOLD
        if (item.focused) flags = flags or FOCUSED
        if (item.info.editable) flags = flags or EDITABLE
        if (item.info.scrollable) flags = flags or SCROLL
        if (item.info.toggle) flags = flags or TOGGLE
        if (item.checked) flags = flags or CHECKED
        if (item.info.coordinateOnly) flags = flags or COORDINATE
        if (item.selected) flags = flags or SELECTED
        fields[i + 4] = flags
    }
    return Bundle().apply {
        putInt("windowId", windowId)
        putString("description", description)
        putBoolean("incomplete", incomplete)
        putStringArray("labels", labels)
        putIntArray("fields", fields)
        // No node handles or IDs. Old servers omit these fields and only allow full matches.
        actionScope?.let {
            putInt("display", it.display)
            putString("pkg", it.pkg)
            it.crop?.let { r -> putIntArray("crop", intArrayOf(r.left, r.top, r.right, r.bottom)) }
            putStringArray("roles", Array(elements.size) { i -> elements[i].role })
        }
    }
}

internal fun uiSnapshotFromWire(data: Bundle): UiSnapshot {
    val window = data.getInt("windowId", -1)
    val description = requireNotNull(data.getString("description"))
    val labels = requireNotNull(data.getStringArray("labels"))
    val fields = requireNotNull(data.getIntArray("fields"))
    validate(window, description, labels)
    require(data.containsKey("incomplete") && fields.size == STRIDE * labels.size)
    val roles = data.getStringArray("roles")
    val scope = roles?.let {
        require(it.size == labels.size && it.all { role -> role.length <= 96 })
        val display = data.getInt("display", -1)
        val pkg = requireNotNull(data.getString("pkg"))
        require(display >= 0 && pkg.length in 1..255 && pkg.isNotBlank())
        val crop = data.getIntArray("crop")?.let { r ->
            require(r.size == 4 && r[0] >= 0 && r[1] >= 0 && r[2] > r[0] && r[3] > r[1])
            Rect(r[0], r[1], r[2], r[3])
        }
        require((display == 0) == (crop != null))
        UiActionScope(display, pkg, crop)
    }
    val elements = List(labels.size) { index ->
        val i = STRIDE * index
        val r = Rect(fields[i], fields[i + 1], fields[i + 2], fields[i + 3])
        require(r.left in 0..720 && r.right in r.left..720 && r.top in 0..1280 && r.bottom in r.top..1280)
        val flags = fields[i + 4]
        require(flags in 0..511)
        fun has(bit: Int) = flags and bit != 0
        val info = TargetInfo(labels[index], has(EDITABLE), has(SCROLL), has(TOGGLE), has(COORDINATE))
        UiElement(r, info, has(CLICK), has(FOCUSED), null, has(CHECKED), has(HOLD),
            roles?.get(index).orEmpty(), has(SELECTED))
    }
    return UiSnapshot(window, description, elements, data.getBoolean("incomplete", true), scope)
}
