package com.tabslify.core.activities

import android.app.Application
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutManager
import android.widget.Toast
import androidx.core.content.edit
import androidx.work.WorkManager
import coil.Coil
import coil.ImageLoader
import coil.decode.ImageDecoderDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.appCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory
import com.google.firebase.messaging.FirebaseMessaging
import com.tabslify.core.functions.errorInsert
import com.tabslify.core.logging.AppLog
import com.tabslify.core.logging.LogLevel
import com.tabslify.core.objects.Config
import com.tabslify.core.objects.Config.client
import com.tabslify.core.objects.PrefsBackup
import com.tabslify.core.objects.prvt
import com.tabslify.core.ui.FeatureToggle
import com.tabslify.core.ui.getDeviceName
import com.tabslify.core.ui.isFeatureEnabled
import com.tabslify.quicksettingsfunctions.BatteryDataRepository
import com.tabslify.quicksettingsfunctions.BatteryFeature
import com.tabslify.quicksettingsfunctions.stopBatteryWorker
import com.tabslify.tabs.ainotify.AI_NOTIFY_TOPIC
import com.tabslify.tabs.tiktok.TIKTOK_PUSH_TOPIC
import com.tabslify.tabs.tiktok.tiktokPushAllowed
import com.tabslify.widget.CommandCodeUsageWidget
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.postgrest.from
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import org.mozilla.javascript.ScriptableObject
import java.time.Instant
import org.mozilla.javascript.Context as RhinoContext

class Tabslify : Application() {

    companion object {
        lateinit var coroutineExceptionHandler: CoroutineExceptionHandler
        val appScope by lazy {
            CoroutineScope(SupervisorJob() + Dispatchers.Main + coroutineExceptionHandler)
        }
        val serviceScope by lazy {
            CoroutineScope(SupervisorJob() + Dispatchers.IO + coroutineExceptionHandler)
        }

        private fun uncaughtSeverity(throwable: Throwable): String =
            if (throwable is ActivityNotFoundException || throwable is SecurityException) "WARN" else "ERROR"
    }

    override fun onCreate() {
        if (prvt()) {
            android.os.StrictMode.setVmPolicy(
                android.os.StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .penaltyLog()
                    .build()
            )
        }

        super.onCreate()

        getSystemService(ShortcutManager::class.java)
            ?.removeDynamicShortcuts(listOf("com.squareup.leakcanary.dynamic_shortcut"))

        Config.init(this)
        Config.realDevice = !getDeviceName().trim().contains("sdk_gphone", ignoreCase = true)
        AppLog.init(this)
        if (Config.realDevice) AppLog.setMinLevel(LogLevel.INFO)
        AppLog.d("Tabslify", "App gestartet")

        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                errorInsert(
                    "UncaughtException: ${thread.name}",
                    throwable.stackTraceToString().take(8000),
                    Instant.now().toString(),
                    uncaughtSeverity(throwable)
                )
            }.onFailure {
                AppLog.e("Tabslify", "Uncaught-Fehler konnte nicht gespeichert werden: ${it.message}", it)
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }

        coroutineExceptionHandler = CoroutineExceptionHandler { context, throwable ->
            errorInsert(
                "CoroutineException: $context",
                throwable.stackTraceToString().take(8000),
                Instant.now().toString(),
                uncaughtSeverity(throwable)
            )
        }

        FirebaseApp.initializeApp(this)

        if (prvt()) {
            Firebase.appCheck.installAppCheckProviderFactory(
                DebugAppCheckProviderFactory.getInstance()
            )
        } else {
            Firebase.appCheck.installAppCheckProviderFactory(
                PlayIntegrityAppCheckProviderFactory.getInstance()
            )
        }

        if (tiktokPushAllowed()) {
            FirebaseMessaging.getInstance().subscribeToTopic(TIKTOK_PUSH_TOPIC)
        } else {
            FirebaseMessaging.getInstance().unsubscribeFromTopic(TIKTOK_PUSH_TOPIC)
        }

        if (prvt()) {
            FirebaseMessaging.getInstance().subscribeToTopic(AI_NOTIFY_TOPIC)
            FirebaseMessaging.getInstance().subscribeToTopic("emails")
            if (isFeatureEnabled(this, FeatureToggle.CLOUD_BACKUP)) {
                serviceScope.launch {
                    client.auth.awaitInitialization()
                    try {
                        PrefsBackup.autoBackup(this@Tabslify)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLog.w("Tabslify", "Automatische Sicherung fehlgeschlagen: ${e.message}", e)
                    }
                }
            }
        }

        val imageLoader = ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizePercent(0.1)
                    .build()
            }
            .respectCacheHeaders(false)
            .components {
                    add(ImageDecoderDecoder.Factory())
            }
            .build()
        Coil.setImageLoader(imageLoader)

        BatteryDataRepository.init(this)
        if (!BatteryFeature.ENABLED) {
            stopBatteryWorker(this)
        }
        cleanupFocusGuardRemnants()
        syncPrivateComponents()
    }

    private fun cleanupFocusGuardRemnants() {
        val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("focusguard_cleanup_done", false)) return
        runCatching {
            val wm = WorkManager.getInstance(this)
            wm.cancelUniqueWork("focusguard_usage_log")
            wm.cancelUniqueWork("focusguard_daily_reset")
            wm.cancelUniqueWork("focusguard_study_reminder")
            wm.cancelUniqueWork("focusguard_sync")
        }.onFailure {
            AppLog.w("Tabslify", "FocusGuard-Arbeiten konnten nicht abgebrochen werden: ${it.message}", it)
        }
        runCatching { deleteDatabase("focusguard_db") }.onFailure {
            AppLog.w("Tabslify", "FocusGuard-Datenbank konnte nicht gelöscht werden: ${it.message}", it)
        }
        runCatching { deleteSharedPreferences("focusguard_prefs") }.onFailure {
            AppLog.w("Tabslify", "FocusGuard-Einstellungen konnten nicht gelöscht werden: ${it.message}", it)
        }
        runCatching {
            prefs.edit {
                remove("service_focusguard")
                putBoolean("focusguard_cleanup_done", true)
            }
        }.onFailure {
            AppLog.w("Tabslify", "FocusGuard-Bereinigung konnte nicht gespeichert werden: ${it.message}", it)
        }
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.deleteNotificationChannel("focusguard_channel")
            nm.deleteNotificationChannel("focusguard_service_channel")
        }.onFailure {
            AppLog.w("Tabslify", "FocusGuard-Benachrichtigungskanäle konnten nicht entfernt werden: ${it.message}", it)
        }
        runCatching {
            stopService(
                Intent().setComponent(
                    ComponentName(packageName, "com.tabslify.tabs.focusguard.FocusGuardService")
                )
            )
        }.onFailure {
            AppLog.w("Tabslify", "FocusGuard-Dienst konnte nicht beendet werden: ${it.message}", it)
        }
    }

    private fun syncPrivateComponents() {
        syncComponentEnabled(CommandCodeUsageWidget::class.java, disableWhenNotPrivate = false)
        syncComponentEnabled(ShareActivity::class.java)
    }

    private fun syncComponentEnabled(componentClass: Class<*>, disableWhenNotPrivate: Boolean = true) {
        val enable = prvt()
        if (!enable && !disableWhenNotPrivate) return
        val state = if (enable) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        val component = ComponentName(this, componentClass)
        runCatching {
            if (packageManager.getComponentEnabledSetting(component) != state) {
                packageManager.setComponentEnabledSetting(
                    component,
                    state,
                    PackageManager.DONT_KILL_APP
                )
            }
        }.onFailure {
            AppLog.w("Tabslify", "Komponente ${componentClass.simpleName} konnte nicht synchronisiert werden: ${it.message}", it)
        }
    }
}

@Serializable
data class Script(val code: String)


suspend fun fetchAndRun(scriptName: String, context: Context) {
    val script = Config.safeCall {
        client.from("scripts")
            .select { filter { eq("name", scriptName) } }
            .decodeSingle<Script>()
    }

    val result = executeJs(script.code, context)
    AppLog.d("JS", "Ergebnis: $result")
}
@Suppress("unused")
class AppBridge(private val androidContext: Context) {

    // Du musst die Methode für Rhino zugänglich machen
    fun showNotification(title: String, message: String) {
        // Hier baust du später deinen echten Android Notification-Code ein!
        // Fürs Erste zeigen wir hier zur Demo einen Toast:
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            Toast.makeText(androidContext, "$title: $message", Toast.LENGTH_LONG).show()
        }
    }

    fun logEvent(event: String) {
        AppLog.i("JS", "Event geloggt: $event")
    }
}

fun executeJs(code: String, appContext: Context): String {
    val cx = RhinoContext.enter()
    @Suppress("DEPRECATION")
    cx.optimizationLevel = -1

    cx.setClassShutter { className ->
        className == "com.tabslify.core.activities.AppBridge" ||
                className == "java.lang.String" ||
                className == "java.lang.Object" ||
                className == "java.lang.Boolean" ||
                className == "java.lang.Number" ||
                className == "java.lang.Integer" ||
                className == "java.lang.Double"
    }

    return try {
        val scope = cx.initStandardObjects()

        // 3. Brücke initialisieren und ins JS injizieren
        val bridge = AppBridge(appContext)
        val wrappedBridge = RhinoContext.javaToJS(bridge, scope)
        // Wir nennen das Objekt in JavaScript "Tabslify"
        ScriptableObject.putProperty(scope, "Tabslify", wrappedBridge)

        // Skript ausführen
        val result = cx.evaluateString(scope, code, "remote", 1, null)
        RhinoContext.toString(result)
    } catch (e: Exception) {
        "JS Execution Error: ${e.message}"
    } finally {
        RhinoContext.exit()
    }
}
