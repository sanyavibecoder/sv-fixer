package com.october.fixer

import android.content.Context

internal class InterfaceEffects(context: Context) {
    private val prefs = context.getSharedPreferences("interface_effects", Context.MODE_PRIVATE)
    private val legacyEnabled = prefs.getBoolean("enabled", false)
    private val legacySnow = prefs.getString("effect", null) == "SNOW"

    var particlesEnabled: Boolean
        get() = prefs.getBoolean("particles_enabled", legacyEnabled && !legacySnow)
        set(value) = prefs.edit().putBoolean("particles_enabled", value).apply()

    var snowEnabled: Boolean
        get() = prefs.getBoolean("snow_enabled", legacyEnabled && legacySnow)
        set(value) = prefs.edit().putBoolean("snow_enabled", value).apply()
}
