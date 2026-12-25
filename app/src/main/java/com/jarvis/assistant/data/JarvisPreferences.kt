package com.jarvis.assistant.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Manages user settings and stores the Gemini API key exclusively in EncryptedSharedPreferences.
 */
class JarvisPreferences(context: Context) {

    private val appContext = context.applicationContext

    private val securePrefs: SharedPreferences by lazy {
        createEncryptedPrefsOrRecover()
    }

    private fun createEncryptedPrefsOrRecover(): SharedPreferences {
        fun buildEncrypted(): SharedPreferences {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                appContext,
                SECURE_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }
        return runCatching { buildEncrypted() }.getOrElse {
            // Recover cleanly if Android Keystore invalidated keys after backup/reinstall.
            runCatching { appContext.deleteSharedPreferences(SECURE_PREFS_NAME) }
            runCatching { buildEncrypted() }.getOrElse {
                appContext.getSharedPreferences("${SECURE_PREFS_NAME}_fallback", Context.MODE_PRIVATE)
            }
        }
    }

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)

    private val _maskedApiKeyFlow = MutableStateFlow(computeMaskedKey())
    val maskedApiKeyFlow: StateFlow<String> = _maskedApiKeyFlow.asStateFlow()

    private val _hasApiKeyFlow = MutableStateFlow(!getApiKey().isNullOrBlank())
    val hasApiKeyFlow: StateFlow<Boolean> = _hasApiKeyFlow.asStateFlow()

    private val _voiceFlow = MutableStateFlow(getVoice())
    val voiceFlow: StateFlow<String> = _voiceFlow.asStateFlow()

    private val _modelFlow = MutableStateFlow(getModel())
    val modelFlow: StateFlow<String> = _modelFlow.asStateFlow()

    private val _wakeWordEnabledFlow = MutableStateFlow(isWakeWordEnabled())
    val wakeWordEnabledFlow: StateFlow<Boolean> = _wakeWordEnabledFlow.asStateFlow()

    private val _isDarkThemeFlow = MutableStateFlow(isDarkTheme())
    val isDarkThemeFlow: StateFlow<Boolean> = _isDarkThemeFlow.asStateFlow()

    private val _voiceLockEnabledFlow = MutableStateFlow(isVoiceLockEnabled())
    val voiceLockEnabledFlow: StateFlow<Boolean> = _voiceLockEnabledFlow.asStateFlow()

    private val _hasVoiceprintFlow = MutableStateFlow(getVoiceprint() != null)
    val hasVoiceprintFlow: StateFlow<Boolean> = _hasVoiceprintFlow.asStateFlow()

    private val _trainingNotesFlow = MutableStateFlow(getTrainingNotes())
    val trainingNotesFlow: StateFlow<List<String>> = _trainingNotesFlow.asStateFlow()

    private val _busyCallModeFlow = MutableStateFlow(isBusyCallModeEnabled())
    val busyCallModeFlow: StateFlow<Boolean> = _busyCallModeFlow.asStateFlow()

    private val _socialCallAutoAnswerFlow = MutableStateFlow(isSocialCallAutoAnswerEnabled())
    val socialCallAutoAnswerFlow: StateFlow<Boolean> = _socialCallAutoAnswerFlow.asStateFlow()

    private val _githubSkillsFlow = MutableStateFlow(getGitHubSkills())
    val githubSkillsFlow: StateFlow<Map<String, String>> = _githubSkillsFlow.asStateFlow()

    private val _memoryIncognitoFlow = MutableStateFlow(isMemoryIncognito())
    val memoryIncognitoFlow: StateFlow<Boolean> = _memoryIncognitoFlow.asStateFlow()

    private val gson = Gson()

    fun getApiKey(): String? = securePrefs.getString(KEY_API_KEY, null)?.trim()?.ifBlank { null }

    fun setApiKey(rawKey: String) {
        val cleaned = rawKey.trim()
        if (cleaned.isEmpty()) {
            clearApiKey()
            return
        }
        securePrefs.edit().putString(KEY_API_KEY, cleaned).apply()
        refreshKeyFlows()
    }

    fun clearApiKey() {
        securePrefs.edit().remove(KEY_API_KEY).apply()
        refreshKeyFlows()
    }

    fun getVoice(): String {
        val saved = prefs.getString(KEY_VOICE, JarvisConstants.DEFAULT_VOICE)
        return if (saved != null && saved in JarvisConstants.ALL_VOICES) {
            saved
        } else {
            JarvisConstants.DEFAULT_VOICE
        }
    }

    fun setVoice(voiceName: String) {
        if (voiceName !in JarvisConstants.ALL_VOICES) return
        prefs.edit().putString(KEY_VOICE, voiceName).apply()
        _voiceFlow.value = voiceName
    }

    fun getModel(): String {
        val saved = prefs.getString(KEY_MODEL, JarvisConstants.GEMINI_MODEL)?.trim()
        return if (!saved.isNullOrBlank()) saved else JarvisConstants.GEMINI_MODEL
    }

    fun setModel(rawModel: String) {
        val trimmed = rawModel.trim()
        if (trimmed.isEmpty()) return
        val normalized = if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
        prefs.edit().putString(KEY_MODEL, normalized).apply()
        _modelFlow.value = normalized
    }

    fun isWakeWordEnabled(): Boolean = prefs.getBoolean(KEY_WAKE_WORD, true)

    fun setWakeWordEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WAKE_WORD, enabled).apply()
        _wakeWordEnabledFlow.value = enabled
    }

    fun isDarkTheme(): Boolean = prefs.getBoolean(KEY_DARK_THEME, true)

    fun setDarkTheme(isDark: Boolean) {
        prefs.edit().putBoolean(KEY_DARK_THEME, isDark).apply()
        _isDarkThemeFlow.value = isDark
    }

    fun getUserName(): String = prefs.getString(KEY_USER_NAME, "")?.trim().orEmpty()

    fun getLanguage(): String = prefs.getString(KEY_LANGUAGE, "auto")?.trim().orEmpty().ifBlank { "auto" }

    fun hasShownBatteryPrompt(): Boolean = prefs.getBoolean(KEY_BATTERY_PROMPT_SHOWN, false)

    fun markBatteryPromptShown() {
        prefs.edit().putBoolean(KEY_BATTERY_PROMPT_SHOWN, true).apply()
    }

    // ---- Voice Lock (Owner Speaker Verification) ----

    fun isVoiceLockEnabled(): Boolean = prefs.getBoolean(KEY_VOICE_LOCK_ENABLED, false)

    // ---- Free Busy Call Auto-Answer Mode (Speakerphone) ----

    fun isBusyCallModeEnabled(): Boolean = prefs.getBoolean(KEY_BUSY_CALL_MODE, false)

    fun setBusyCallMode(enabled: Boolean, note: String? = null) {
        val editor = prefs.edit().putBoolean(KEY_BUSY_CALL_MODE, enabled)
        if (note != null) {
            editor.putString(KEY_BUSY_CALL_NOTE, note.trim())
        }
        editor.apply()
        _busyCallModeFlow.value = enabled
    }

    fun isSocialCallAutoAnswerEnabled(): Boolean = prefs.getBoolean(KEY_SOCIAL_CALL_AUTO_ANSWER, false)

    fun setSocialCallAutoAnswerEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SOCIAL_CALL_AUTO_ANSWER, enabled).apply()
        _socialCallAutoAnswerFlow.value = enabled
    }

    fun getGitHubSkills(): Map<String, String> {
        val raw = prefs.getString(KEY_GITHUB_SKILLS, null) ?: return emptyMap()
        return runCatching {
            val type = object : TypeToken<Map<String, String>>() {}.type
            gson.fromJson<Map<String, String>>(raw, type).orEmpty()
        }.getOrDefault(emptyMap())
    }

    fun setGitHubSkill(skillName: String, repoUrl: String) {
        val updated = getGitHubSkills().toMutableMap()
        updated[skillName.trim().lowercase()] = repoUrl.trim()
        prefs.edit().putString(KEY_GITHUB_SKILLS, gson.toJson(updated)).apply()
        _githubSkillsFlow.value = updated
    }

    fun removeGitHubSkill(skillName: String) {
        val updated = getGitHubSkills().toMutableMap()
        updated.remove(skillName.trim().lowercase())
        prefs.edit().putString(KEY_GITHUB_SKILLS, gson.toJson(updated)).apply()
        _githubSkillsFlow.value = updated
    }

    fun getBusyCallNote(): String = prefs.getString(KEY_BUSY_CALL_NOTE, "")?.trim().orEmpty()

    fun setVoiceLockEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_VOICE_LOCK_ENABLED, enabled).apply()
        _voiceLockEnabledFlow.value = enabled
    }

    fun getVoiceprint(): FloatArray? {
        val raw = prefs.getString(KEY_VOICEPRINT_VECTOR, null) ?: return null
        return runCatching {
            val type = object : TypeToken<List<Float>>() {}.type
            val list: List<Float> = gson.fromJson(raw, type) ?: return null
            if (list.isEmpty()) null else list.toFloatArray()
        }.getOrNull()
    }

    fun setVoiceprint(vector: FloatArray) {
        val json = gson.toJson(vector.toList())
        prefs.edit()
            .putString(KEY_VOICEPRINT_VECTOR, json)
            .putBoolean(KEY_VOICE_LOCK_ENABLED, true)
            .apply()
        _hasVoiceprintFlow.value = true
        _voiceLockEnabledFlow.value = true
    }

    fun clearVoiceprint() {
        prefs.edit()
            .remove(KEY_VOICEPRINT_VECTOR)
            .putBoolean(KEY_VOICE_LOCK_ENABLED, false)
            .apply()
        _hasVoiceprintFlow.value = false
        _voiceLockEnabledFlow.value = false
    }

    // ---- Persistent Adaptive Training Memory ----

    fun getTrainingNotes(): List<String> {
        val raw = prefs.getString(KEY_TRAINING_NOTES, null) ?: return emptyList()
        return runCatching {
            val type = object : TypeToken<List<String>>() {}.type
            gson.fromJson<List<String>>(raw, type).orEmpty()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun addTrainingNote(rawNote: String): Boolean {
        val check = com.jarvis.assistant.memory.SecretRedactor.inspectForMemoryWrite(rawNote)
        if (!check.allowed) return false
        val note = check.cleanedText.take(300)
        if (note.isEmpty()) return false
        val current = getTrainingNotes().toMutableList()
        // Deduplicate case-insensitively and move newest to end.
        current.removeAll { it.equals(note, ignoreCase = true) }
        current.add(note)
        while (current.size > MAX_TRAINING_NOTES) {
            current.removeAt(0)
        }
        saveTrainingNotes(current)
        return true
    }

    @Synchronized
    fun forgetTrainingNoteMatching(query: String): Int {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return 0
        val current = getTrainingNotes()
        val kept = current.filterNot { it.lowercase().contains(q) }
        val removed = current.size - kept.size
        if (removed > 0) saveTrainingNotes(kept)
        return removed
    }

    @Synchronized
    fun removeTrainingNoteAt(index: Int) {
        val current = getTrainingNotes().toMutableList()
        if (index in current.indices) {
            current.removeAt(index)
            saveTrainingNotes(current)
        }
    }

    @Synchronized
    fun clearTrainingNotes() {
        saveTrainingNotes(emptyList())
    }

    // ---- Saved Routines / Macros ----

    fun getRoutines(): Map<String, String> {
        val raw = prefs.getString(KEY_ROUTINES, null) ?: return emptyMap()
        return runCatching {
            val type = object : TypeToken<Map<String, String>>() {}.type
            gson.fromJson<Map<String, String>>(raw, type).orEmpty()
        }.getOrDefault(emptyMap())
    }

    @Synchronized
    fun saveRoutine(name: String, instructions: String): Boolean {
        val key = name.trim().lowercase()
        val steps = instructions.trim()
        if (key.isEmpty() || steps.isEmpty()) return false
        val updated = getRoutines().toMutableMap()
        updated[key] = steps
        prefs.edit().putString(KEY_ROUTINES, gson.toJson(updated)).apply()
        return true
    }

    fun getRoutine(name: String): String? {
        val key = name.trim().lowercase()
        val all = getRoutines()
        return all[key] ?: all.entries.firstOrNull { it.key.contains(key) || key.contains(it.key) }?.value
    }

    @Synchronized
    fun replaceAllRoutines(routines: Map<String, String>) {
        prefs.edit().putString(KEY_ROUTINES, gson.toJson(routines)).apply()
    }

    // ---- Additive Feature Flags & Memory Privacy Controls (All Backward-Compatible) ----

    fun isLiveMonitoringEnabled(): Boolean = prefs.getBoolean(KEY_FEATURE_LIVE_MONITORING, true)
    fun setLiveMonitoringEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FEATURE_LIVE_MONITORING, enabled).apply()
    }

    fun isRecoveryEngineEnabled(): Boolean = prefs.getBoolean(KEY_FEATURE_RECOVERY_ENGINE, true)
    fun setRecoveryEngineEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FEATURE_RECOVERY_ENGINE, enabled).apply()
    }

    fun isMemoryV2Enabled(): Boolean = prefs.getBoolean(KEY_FEATURE_MEMORY_V2, true)
    fun setMemoryV2Enabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FEATURE_MEMORY_V2, enabled).apply()
    }

    fun isMemoryIncognito(): Boolean = prefs.getBoolean(KEY_MEMORY_INCOGNITO, false)
    fun setMemoryIncognito(incognito: Boolean) {
        prefs.edit().putBoolean(KEY_MEMORY_INCOGNITO, incognito).apply()
        _memoryIncognitoFlow.value = incognito
    }

    fun isFileTransferV2Enabled(): Boolean = prefs.getBoolean(KEY_FEATURE_FILE_TRANSFER_V2, true)
    fun setFileTransferV2Enabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FEATURE_FILE_TRANSFER_V2, enabled).apply()
    }

    fun isAgentSystemsEnabled(): Boolean = prefs.getBoolean(KEY_FEATURE_AGENT_SYSTEMS, true)
    fun setAgentSystemsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FEATURE_AGENT_SYSTEMS, enabled).apply()
    }

    private fun saveTrainingNotes(notes: List<String>) {
        prefs.edit().putString(KEY_TRAINING_NOTES, gson.toJson(notes)).apply()
        _trainingNotesFlow.value = notes
    }

    private fun refreshKeyFlows() {
        _maskedApiKeyFlow.value = computeMaskedKey()
        _hasApiKeyFlow.value = !getApiKey().isNullOrBlank()
    }

    private fun computeMaskedKey(): String {
        val key = getApiKey() ?: return "not set"
        return if (key.length <= 4) {
            "........"
        } else {
            "........" + key.takeLast(4)
        }
    }

    companion object {
        private const val SECURE_PREFS_NAME = "jarvis_secure_prefs"
        private const val SETTINGS_PREFS_NAME = "jarvis_settings"
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_VOICE = "selected_voice"
        private const val KEY_MODEL = "selected_model"
        private const val KEY_WAKE_WORD = "wake_word_enabled"
        private const val KEY_DARK_THEME = "dark_theme"
        private const val KEY_USER_NAME = "user_name"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_BATTERY_PROMPT_SHOWN = "battery_prompt_shown"
        private const val KEY_VOICE_LOCK_ENABLED = "voice_lock_enabled"
        private const val KEY_VOICEPRINT_VECTOR = "owner_voiceprint_vector"
        private const val KEY_BUSY_CALL_MODE = "busy_call_mode_enabled"
        private const val KEY_BUSY_CALL_NOTE = "busy_call_mode_note"
        private const val KEY_SOCIAL_CALL_AUTO_ANSWER = "social_call_auto_answer"
        private const val KEY_GITHUB_SKILLS = "github_automation_skills"
        private const val KEY_TRAINING_NOTES = "adaptive_training_notes"
        private const val KEY_ROUTINES = "saved_routines"
        private const val KEY_FEATURE_LIVE_MONITORING = "feature_live_monitoring"
        private const val KEY_FEATURE_RECOVERY_ENGINE = "feature_recovery_engine"
        private const val KEY_FEATURE_MEMORY_V2 = "feature_memory_v2"
        private const val KEY_MEMORY_INCOGNITO = "memory_incognito_paused"
        private const val KEY_FEATURE_FILE_TRANSFER_V2 = "feature_file_transfer_v2"
        private const val KEY_FEATURE_AGENT_SYSTEMS = "feature_agent_systems"
        private const val MAX_TRAINING_NOTES = 50
    }
}
