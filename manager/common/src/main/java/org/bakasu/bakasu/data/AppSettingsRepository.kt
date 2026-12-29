package org.bakasu.bakasu.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import org.bakasu.bakasu.data.settings.CompanionBridgeConfig
import org.bakasu.bakasu.data.settings.LegacyPreferences
import org.bakasu.bakasu.data.settings.PlatformPreferences
import org.bakasu.bakasu.data.settings.SettingsGroup
import org.bakasu.bakasu.data.settings.ThemePreferences
import org.bakasu.bakasu.data.settings.appPreferences
import org.bakasu.bakasu.data.settings.backgroundPreferences
import org.bakasu.bakasu.data.settings.bridgeConfig
import org.bakasu.bakasu.data.settings.cardPreferences
import org.bakasu.bakasu.data.settings.encryptCredentials
import org.bakasu.bakasu.data.settings.modulePreferences
import org.bakasu.bakasu.data.settings.platformPreferences
import org.bakasu.bakasu.data.settings.themePreferences
import org.bakasu.bakasu.domain.model.AppPreferences
import org.bakasu.bakasu.domain.model.BackgroundPreferences
import org.bakasu.bakasu.domain.model.CardPreferences
import org.bakasu.bakasu.domain.model.ModulePreferences
import org.bakasu.bakasu.domain.model.ProxyConfig

class AppSettingsRepository(
    context: Context,
    applicationScope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
        corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        migrations = listOf(
            SharedPreferencesMigration(appContext, "settings"),
            SharedPreferencesMigration(appContext, "theme_prefs"),
            SharedPreferencesMigration(appContext, "card_settings"),
            SharedPreferencesMigration(appContext, "susfs_config"),
            SharedPreferencesMigration(appContext, "kernel_flash_prefs"),
        ),
        scope = CoroutineScope(
            applicationScope.coroutineContext + Dispatchers.IO,
        ),
        produceFile = { appContext.preferencesDataStoreFile("app_preferences") },
    )

    private val writes = Channel<(MutablePreferences) -> Unit>(Channel.UNLIMITED)
    private val mutableWriteErrors = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val writeErrors = mutableWriteErrors.asSharedFlow()

    @Volatile internal var snapshot: Preferences? = null
        private set
    private val initialLoad = applicationScope.async(Dispatchers.IO) {
        snapshot = dataStore.data.catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }.first()
    }

    init {
        applicationScope.launch(Dispatchers.IO) {
            for (write in writes) {
                try {
                    dataStore.edit { write(it) }
                } catch (error: IOException) {
                    Log.w("AppSettings", "Could not persist settings", error)
                    mutableWriteErrors.tryEmit(Unit)
                }
            }
        }
    }

    suspend fun preload() = initialLoad.await()

    internal val app = group("manager_options", AppPreferences.serializer(), AppPreferences(), LegacyPreferences::appPreferences)
    internal val bridge = group("companion_bridge", CompanionBridgeConfig.serializer(), CompanionBridgeConfig(), LegacyPreferences::bridgeConfig)
    internal val modules = group("module_options", ModulePreferences.serializer(), ModulePreferences(), LegacyPreferences::modulePreferences)
    internal val platform = group("platform_options", PlatformPreferences.serializer(), PlatformPreferences(), LegacyPreferences::platformPreferences)
    internal val theme = group("theme_options", ThemePreferences.serializer(), ThemePreferences(), LegacyPreferences::themePreferences)
    val background = group("background_options", BackgroundPreferences.serializer(), BackgroundPreferences(), LegacyPreferences::backgroundPreferences)
    val cards = group("card_options", CardPreferences.serializer(), CardPreferences(), LegacyPreferences::cardPreferences)
    private val proxySettings = group("network_proxy", ProxyConfig.serializer(), ProxyConfig())

    val proxy: ProxyConfig get() = proxySettings.value

    private val proxyMutex = Mutex()

    // the proxy in use has to be the one in the file: one save at a time, and none is left halfway
    suspend fun saveProxy(config: ProxyConfig) = withContext(Dispatchers.IO + NonCancellable) {
        proxyMutex.withLock { proxySettings.save(config.encryptCredentials()) }
    }

    fun <T : Any> group(
        name: String,
        serializer: KSerializer<T>,
        default: T,
        migrate: (LegacyPreferences.() -> T)? = null,
    ) = SettingsGroup(this, name, serializer, default, migrate)

    @Synchronized
    internal fun persist(key: Preferences.Key<String>, value: String, legacy: Set<Preferences.Key<*>> = emptySet()) {
        val write: (MutablePreferences) -> Unit = { prefs ->
            legacy.forEach { prefs.remove(it) }
            prefs[key] = value
        }
        snapshot = checkNotNull(snapshot).toMutablePreferences().apply(write)
        writes.trySend(write).getOrThrow()
    }

    private val sourcesKey = stringPreferencesKey("module_repository_sources")
    internal val repositorySources get() = snapshot?.get(sourcesKey)

    internal suspend fun saveRepositorySources(json: String) = save(sourcesKey, json)

    internal suspend fun save(key: Preferences.Key<String>, value: String) {
        dataStore.edit { it[key] = value }
        synchronized(this) {
            snapshot = checkNotNull(snapshot).toMutablePreferences().apply { this[key] = value }
        }
    }
}
