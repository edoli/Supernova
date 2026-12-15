package com.supernova.launcher.data

@kotlinx.serialization.Serializable(with = WidgetCornerMode.Names::class)
enum class WidgetCornerMode {
    SYSTEM, CUSTOM, ORIGINAL;

    object Names : SettingEnumSerializer<WidgetCornerMode>("WidgetCornerMode", entries, SYSTEM)
}
