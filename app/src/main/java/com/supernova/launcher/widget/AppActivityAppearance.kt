package com.supernova.launcher.widget

import android.content.Context
import androidx.core.content.edit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.intOrNull

@Serializable
internal data class AppActivityAppearance(
    val showTitle: Boolean = true,
    val background: Int? = null,
    val iconDp: Int = 36,
    val labelSp: Int = 11,
    @Serializable(with = AppActivityPaddingSerializer::class)
    val padding: AppActivityPadding = AppActivityPadding()
) {
    fun encode(): String = Json.encodeToString(this)

    companion object {
        val ICON_RANGE = 24..64
        val LABEL_RANGE = 8..20

        fun decode(value: String?): AppActivityAppearance {
            val appearance = value?.let { runCatching { Json.decodeFromString<AppActivityAppearance>(it) }.getOrNull() }
                ?: AppActivityAppearance()
            return appearance.copy(
                iconDp = appearance.iconDp.coerceIn(ICON_RANGE),
                labelSp = appearance.labelSp.coerceIn(LABEL_RANGE),
                padding = appearance.padding.clamped()
            )
        }
    }
}

@Serializable
internal data class AppActivityPadding(
    val horizontal: Int = 12,
    val vertical: Int = 10
) {
    fun clamped(): AppActivityPadding = AppActivityPadding(
        horizontal.coerceIn(RANGE), vertical.coerceIn(RANGE)
    )

    // Share the available space equally between the two edges on each axis.
    fun fit(horizontalBudget: Int, verticalBudget: Int): AppActivityPadding = AppActivityPadding(
        horizontal.coerceAtMost(horizontalBudget.coerceAtLeast(0) / 2),
        vertical.coerceAtMost(verticalBudget.coerceAtLeast(0) / 2)
    )

    companion object {
        val RANGE = 0..24
    }
}

private object AppActivityPaddingSerializer :
    JsonTransformingSerializer<AppActivityPadding>(AppActivityPadding.serializer()) {

    override fun transformDeserialize(element: JsonElement): JsonElement {
        if (element !is JsonObject || element.keys.none { it in legacyEdges }) return element
        val defaults = AppActivityPadding()
        return JsonObject(
            mapOf(
                "horizontal" to (element["horizontal"] ?: element.average("left", "right", defaults.horizontal)),
                "vertical" to (element["vertical"] ?: element.average("top", "bottom", defaults.vertical))
            )
        )
    }

    // The old format omitted edges at their defaults. Round half a dp up.
    private fun JsonObject.average(first: String, second: String, default: Int): JsonPrimitive {
        fun edge(key: String): Int =
            ((get(key) as? JsonPrimitive)?.intOrNull ?: default).coerceIn(AppActivityPadding.RANGE)
        return JsonPrimitive((edge(first) + edge(second) + 1) / 2)
    }

    private val legacyEdges = setOf("left", "right", "top", "bottom")
}

// AppWidgetManager keeps the host's sizing options. Appearance is stored
// separately by widget id so resizing and app-list updates keep the choice.
internal class AppActivityAppearanceStore(context: Context) {
    private val prefs = context.getSharedPreferences("app_activity_widget_appearance", Context.MODE_PRIVATE)

    fun read(id: Int): AppActivityAppearance = AppActivityAppearance.decode(prefs.getString(id.toString(), null))

    fun write(id: Int, appearance: AppActivityAppearance) {
        prefs.edit {
            if (appearance == AppActivityAppearance()) remove(id.toString())
            else putString(id.toString(), appearance.encode())
        }
    }

    fun remove(ids: IntArray) {
        prefs.edit { ids.forEach { remove(it.toString()) } }
    }
}
