package com.bettergi.pocket.mapmask

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

class MapMaskSettingsRepository(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(MapMaskConfig) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var current: MapMaskConfig = readFromPrefs()

    fun get(): MapMaskConfig = current

    fun addListener(listener: (MapMaskConfig) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (MapMaskConfig) -> Unit) {
        listeners.remove(listener)
    }

    fun setProvider(provider: MapPointApiProvider) {
        update { it.copy(provider = provider) }
    }

    fun setHoYoLabLanguage(language: String) {
        update { it.copy(hoYoLabLanguage = MapMaskLanguages.normalize(language)) }
    }

    private fun update(transform: (MapMaskConfig) -> MapMaskConfig) {
        val next: MapMaskConfig
        synchronized(lock) {
            val updated = transform(current)
            if (updated == current) return
            current = updated
            next = updated
            prefs.edit()
                .putString(KEY_PROVIDER, updated.provider.name)
                .putString(KEY_HOYOLAB_LANG, updated.hoYoLabLanguage)
                .apply()
        }
        listeners.forEach { l -> mainHandler.post { l(next) } }
    }

    private fun readFromPrefs(): MapMaskConfig = MapMaskConfig(
        provider = MapPointApiProvider.fromName(prefs.getString(KEY_PROVIDER, null)),
        hoYoLabLanguage = MapMaskLanguages.normalize(prefs.getString(KEY_HOYOLAB_LANG, null)),
    )

    private companion object {
        const val PREFS_NAME = "map_mask_settings"
        const val KEY_PROVIDER = "provider"
        const val KEY_HOYOLAB_LANG = "hoYoLabLanguage"
    }
}
