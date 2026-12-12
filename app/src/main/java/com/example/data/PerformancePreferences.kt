package com.example.data

import android.content.Context
import org.json.JSONObject

enum class TargetFpsMode {
    FPS_30,
    FPS_60,
    ADAPTIVE
}

enum class PerformanceProfile {
    POWER_SAVER,
    BALANCED,
    PERFORMANCE,
    CUSTOM
}

data class PerformanceConfig(
    val fpsMode: TargetFpsMode = TargetFpsMode.ADAPTIVE,
    val profile: PerformanceProfile = PerformanceProfile.BALANCED,
    val autoOptimizerEnabled: Boolean = true,
    val resolutionScale: Int = 90, // 65..100 %
    val idleThrottleEnabled: Boolean = true,
) {
    fun toEngineJson(): String = JSONObject().apply {
        put("fpsMode", fpsMode.name)
        put("autoOptimizerEnabled", autoOptimizerEnabled)
        put("resolutionScale", resolutionScale.coerceIn(65, 100))
        put("idleThrottleEnabled", idleThrottleEnabled)
    }.toString()
}

/**
 * Device-local persistence for GPU/FPS performance settings so each Android device keeps
 * the optimal frame-rate profile for its own hardware without overwriting other synced devices.
 */
class PerformancePreferences(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): PerformanceConfig {
        val fpsMode = runCatching {
            TargetFpsMode.valueOf(prefs.getString(KEY_FPS_MODE, TargetFpsMode.ADAPTIVE.name) ?: TargetFpsMode.ADAPTIVE.name)
        }.getOrDefault(TargetFpsMode.ADAPTIVE)

        val profile = runCatching {
            PerformanceProfile.valueOf(prefs.getString(KEY_PROFILE, PerformanceProfile.BALANCED.name) ?: PerformanceProfile.BALANCED.name)
        }.getOrDefault(PerformanceProfile.BALANCED)

        return PerformanceConfig(
            fpsMode = fpsMode,
            profile = profile,
            autoOptimizerEnabled = prefs.getBoolean(KEY_AUTO_OPT, true),
            resolutionScale = prefs.getInt(KEY_RES_SCALE, 90).coerceIn(65, 100),
            idleThrottleEnabled = prefs.getBoolean(KEY_IDLE_THROTTLE, true)
        )
    }

    fun save(config: PerformanceConfig) {
        prefs.edit()
            .putString(KEY_FPS_MODE, config.fpsMode.name)
            .putString(KEY_PROFILE, config.profile.name)
            .putBoolean(KEY_AUTO_OPT, config.autoOptimizerEnabled)
            .putInt(KEY_RES_SCALE, config.resolutionScale.coerceIn(65, 100))
            .putBoolean(KEY_IDLE_THROTTLE, config.idleThrottleEnabled)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "editor3d_perf_prefs"
        private const val KEY_FPS_MODE = "fps_mode"
        private const val KEY_PROFILE = "profile"
        private const val KEY_AUTO_OPT = "auto_optimizer_enabled"
        private const val KEY_RES_SCALE = "resolution_scale"
        private const val KEY_IDLE_THROTTLE = "idle_throttle_enabled"
    }
}
