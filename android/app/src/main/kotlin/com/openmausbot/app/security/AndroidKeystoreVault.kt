package com.openmausbot.app.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

@Suppress("DEPRECATION")
class AndroidKeystoreVault(context: Context) {
    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true }

    private val prefs: SharedPreferences by lazy {
        runCatching {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }.getOrElse {
            storeUnreadable = true
            appContext.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE)
        }
    }

    @Volatile
    var storeUnreadable: Boolean = false
        private set

    fun getAlwaysOn(): Boolean = prefs.getBoolean(KEY_ALWAYS_ON, false)
    fun setAlwaysOn(enabled: Boolean) { prefs.edit().putBoolean(KEY_ALWAYS_ON, enabled).apply() }

    fun getKeepAwake(): Boolean = prefs.getBoolean(KEY_KEEP_AWAKE, true)
    fun setKeepAwake(enabled: Boolean) { prefs.edit().putBoolean(KEY_KEEP_AWAKE, enabled).apply() }

    fun getAnalyticsEnabled(): Boolean = prefs.getBoolean(KEY_ANALYTICS, true)
    fun setAnalyticsEnabled(enabled: Boolean) { prefs.edit().putBoolean(KEY_ANALYTICS, enabled).apply() }

    fun getOrCreateInstallId(): String {
        val existing = prefs.getString(KEY_INSTALL_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_INSTALL_ID, created).apply()
        return created
    }

    fun getLanguage(): String? = prefs.getString(KEY_LANGUAGE, null)
    fun setLanguage(lang: String?) {
        prefs.edit().apply {
            if (lang.isNullOrBlank()) remove(KEY_LANGUAGE) else putString(KEY_LANGUAGE, lang)
        }.apply()
    }

    fun getWindowFrame(): Boolean = prefs.getBoolean(KEY_WINDOW_FRAME, true)
    fun setWindowFrame(enabled: Boolean) { prefs.edit().putBoolean(KEY_WINDOW_FRAME, enabled).apply() }

    fun getRailHidden(): Boolean = prefs.getBoolean(KEY_RAIL_HIDDEN, false)
    fun setRailHidden(hidden: Boolean) { prefs.edit().putBoolean(KEY_RAIL_HIDDEN, hidden).apply() }

    fun getLocalColor(): String? = prefs.getString(KEY_LOCAL_COLOR, null)
    fun setLocalColor(color: String?) {
        prefs.edit().apply {
            if (color.isNullOrBlank()) remove(KEY_LOCAL_COLOR) else putString(KEY_LOCAL_COLOR, color)
        }.apply()
    }

    fun getActiveWorkspaceId(): String = prefs.getString(KEY_ACTIVE_WORKSPACE, "local") ?: "local"
    fun setActiveWorkspaceId(id: String) { prefs.edit().putString(KEY_ACTIVE_WORKSPACE, id).apply() }

    fun getSavedWorkspacesJson(): String = prefs.getString(KEY_SAVED_WORKSPACES, "[]") ?: "[]"
    fun setSavedWorkspacesJson(raw: String) { prefs.edit().putString(KEY_SAVED_WORKSPACES, raw).apply() }

    fun getSeenNoticesJson(): String = prefs.getString(KEY_SEEN_NOTICES, "[]") ?: "[]"
    fun setSeenNoticesJson(raw: String) { prefs.edit().putString(KEY_SEEN_NOTICES, raw).apply() }

    fun getUpdatesConsentJson(): String? = prefs.getString(KEY_UPDATES_CONSENT, null)
    fun setUpdatesConsentJson(raw: String?) {
        prefs.edit().apply {
            if (raw.isNullOrBlank()) remove(KEY_UPDATES_CONSENT) else putString(KEY_UPDATES_CONSENT, raw)
        }.apply()
    }

    fun getCredentials(): Map<String, String> {
        val raw = prefs.getString(KEY_CREDENTIALS_JSON, null) ?: return emptyMap()
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            obj.mapValues { it.value.jsonPrimitive.content }
        }.getOrDefault(emptyMap())
    }

    fun setCredential(name: String, value: String) {
        val next = getCredentials().toMutableMap()
        if (value.isBlank()) next.remove(name) else next[name] = value.trim()
        val encoded: JsonObject = buildJsonObject {
            for ((k, v) in next) put(k, JsonPrimitive(v))
        }
        prefs.edit().putString(KEY_CREDENTIALS_JSON, encoded.toString()).apply()
    }

    fun resetUnreadable() {
        appContext.deleteSharedPreferences(PREFS_NAME)
        storeUnreadable = false
    }

    companion object {
        private const val PREFS_NAME = "omb_keystore_vault"
        private const val FALLBACK_PREFS = "omb_vault_fallback"
        private const val KEY_ALWAYS_ON = "always_on"
        private const val KEY_KEEP_AWAKE = "keep_awake"
        private const val KEY_ANALYTICS = "analytics"
        private const val KEY_INSTALL_ID = "install_id"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_WINDOW_FRAME = "window_frame"
        private const val KEY_RAIL_HIDDEN = "rail_hidden"
        private const val KEY_LOCAL_COLOR = "local_color"
        private const val KEY_ACTIVE_WORKSPACE = "active_workspace"
        private const val KEY_SAVED_WORKSPACES = "saved_workspaces"
        private const val KEY_SEEN_NOTICES = "seen_notices"
        private const val KEY_UPDATES_CONSENT = "updates_consent"
        private const val KEY_CREDENTIALS_JSON = "credentials_json"
    }
}
