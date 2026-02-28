package app.marlboroadvance.mpvex.preferences

import app.marlboroadvance.mpvex.preferences.preference.PreferenceStore

class SttPreferences(
  preferenceStore: PreferenceStore,
) {
  // Default model ID must match the actual model ID in SttModels.ALL
  val selectedModelId = preferenceStore.getString("stt_selected_model_id", "zipformer-en-2023-06-26")
  val downloadedModels = preferenceStore.getStringSet("stt_downloaded_models", emptySet())
  val sttLanguage = preferenceStore.getString("stt_language", "en")
  val isRealTimeSttEnabled = preferenceStore.getBoolean("stt_realtime_enabled", false)
}
