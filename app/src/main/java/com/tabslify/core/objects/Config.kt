package com.tabslify.core.objects

import android.Manifest
import android.annotation.SuppressLint
import android.app.LocaleManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.os.Handler
import android.os.LocaleList
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import com.tabslify.BuildConfig
import com.tabslify.R
import com.tabslify.core.functions.ExactAlarms
import com.tabslify.core.functions.canNotify
import com.tabslify.core.functions.getAppCheckToken
import com.tabslify.core.functions.isNetworkFailure
import com.tabslify.core.functions.isTokenExpiredFailure
import com.tabslify.core.functions.launchSafely
import com.tabslify.core.logging.Log
import com.tabslify.core.logging.LogThrottle
import com.tabslify.core.ui.MenuItem
import com.tabslify.core.ui.getDeviceName
import com.tabslify.privatetabslifyapp.hasValidatedInternet
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.functions.Functions
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.storage.Storage
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

object Config {
    const val SUPABASE_URL = BuildConfig.SUPABASE_URL
    const val SUPABASE_PUBLISHABLE_KEY = BuildConfig.SUPABASE_PUBLISHABLE_KEY

    @OptIn(SupabaseInternal::class)
    val client = createSupabaseClient(
        supabaseUrl = SUPABASE_URL,
        supabaseKey = SUPABASE_PUBLISHABLE_KEY
    ) {
        install(Storage)
        install(Postgrest)
        install(Realtime)
        install(Functions)
        install(Auth)

        httpConfig {
            install(WebSockets)
            install(HttpTimeout) {
                requestTimeoutMillis = 30000
                connectTimeoutMillis = 30000
                socketTimeoutMillis = 30000
            }
        }
        httpEngine = OkHttp.create {
            requestTimeout = 60.seconds
        }
    }

    const val DEF_GEMINI = "gemini-3-flash-preview"
    const val MAX_GEMINI = "gemini-3-flash-preview"

    const val SUPABASE_BUCKET = "Files"

    val helpFrameEntries: Map<MenuItem, Int> = mapOf(
        MenuItem.PRIVATE_CLOUD to R.string.so_bedienst_du_die_private,
        MenuItem.AITAB to R.string.so_bedienst_du_den_ki,
        MenuItem.BROWSER to R.string.so_bedienst_du_den_browser,
        MenuItem.AUTHENTICATOR to R.string.so_bedienst_du_den_passwort,
        MenuItem.WEATHER to R.string.so_bedienst_du_das_wetter,
        MenuItem.RECORDER to R.string.so_bedienst_du_den_rekorder,
        MenuItem.DATECALCULATOR to R.string.so_bedienst_du_den_datumsrechner,
        MenuItem.MOVIEDISCOVER to R.string.so_bedienst_du_die_film,
        MenuItem.NOTES to R.string.so_bedienst_du_die_notizen,
        MenuItem.MEDIAPLAYERTAB to R.string.so_bedienst_du_den_media,
        MenuItem.GMAIL to R.string.so_bedienst_du_die_e,
        MenuItem.Vocabs to R.string.so_bedienst_du_das_vokabeltraining,
        MenuItem.EXPLORE to R.string.so_funktioniert_die_karte_1,
        MenuItem.CALENDAR to R.string.so_bedienst_du_den_kalender,
        MenuItem.REMOTEDESKTOP to R.string.so_bedienst_du_die_fernsteuerung,
        MenuItem.HEISE_NEWS to R.string.so_bedienst_du_die_news,
        MenuItem.PC_MANAGER to R.string.so_bedienst_du_den_pc,
        MenuItem.APKM_INSTALLER to R.string.so_bedienst_du_den_apkm,
        MenuItem.PUSHUPS to R.string.so_bedienst_du_den_pushup
    )

    var LAT: Double = 0.0
    var LON: Double = 0.0

    const val SYNC_PORT = 8888
    const val NOTIFICATION_PORT = 8889
    const val UPDATE_PORT = 8890
    const val CLIPBOARD_PORT = 8891
    const val TRIGGER_PORT = 8893
    const val SESSION_PORT = 8894
    const val AI_RECEIVE_PORT = 8895
    const val FLASHCARD_SEND_PORT = 8896
    const val FLASHCARD_RECEIVE_PORT = 8897

    const val IMAGE_SHARE_PORT = 8898
    const val MEDIA_COMMAND_PORT = 8899
    const val MEDIA_STATE_PORT = 8900
    const val AI_PORT = 8902
    const val SPOTIFY_HISTORY_PORT = 8903
    const val VOICE_PORT = 8904
    const val EXECUTE_PORT = 8905
    const val EXECUTE_RESPONSE_PORT = 8907
    const val INFO_PORT = 8909
    const val SMS_PORT = 8910
    const val GALLERY_PORT = 8911

    private const val ITERATIONS = 200_000
    private const val KEY_LENGTH = 256

    fun deriveKey(password: String, salt: ByteArray): SecretKey {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_LENGTH)
        val tmp = factory.generateSecret(spec).encoded
        return SecretKeySpec(tmp, "AES")
    }

    var masterPassword: String = ""

    @Volatile
    private var networkContext: Context? = null

    fun init(context: Context) {
        networkContext = context.applicationContext
        masterPassword = PasswordStorage.loadPassword(context)
            ?: ""
        HomeLocation.migrateLegacy(context)
        val prefs = HomeLocation.prefs(context)
        LAT = if (prefs.contains(HomeLocation.KEY_LAT)) {
            java.lang.Double.longBitsToDouble(prefs.getLong(HomeLocation.KEY_LAT, 0L))
        } else {
            context.getSharedPreferences("tabslify_app_prefs", Context.MODE_PRIVATE)
                .getFloat("lat_key", 0.0f).toDouble()
        }
        LON = if (prefs.contains(HomeLocation.KEY_LON)) {
            java.lang.Double.longBitsToDouble(prefs.getLong(HomeLocation.KEY_LON, 0L))
        } else {
            context.getSharedPreferences("tabslify_app_prefs", Context.MODE_PRIVATE)
                .getFloat("lon_key", 0.0f).toDouble()
        }
    }

    var realDevice = false

    fun setAppLanguage(context: Context, tag: String) {
        val manager = context.getSystemService(LocaleManager::class.java) ?: return
        manager.applicationLocales =
            if (tag.isEmpty()) LocaleList.getEmptyLocaleList()
            else LocaleList.forLanguageTags(tag)
    }

    fun currentAppLanguage(context: Context): String {
        val locales = context.getSystemService(LocaleManager::class.java)?.applicationLocales
        return locales?.takeUnless { it.isEmpty }?.get(0)?.language ?: ""
    }

    fun ensureDefaultLanguage(context: Context) {
        val prefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("language_initialized", false)) return
        prefs.edit(commit = true) { putBoolean("language_initialized", true) }
        if (currentAppLanguage(context).isNotEmpty()) return
        setAppLanguage(context, "en")
    }

    fun cms(): Int = System.currentTimeMillis().toInt()

    const val SHOWCOMMANDS = 20000
    const val GAL = 70000
    const val DEL_GAL_CONF = 70001
    const val PD_QUEUE = 50001
    const val VOICE_NOTE = 40000
    const val TODOS = 10000
    const val CHAT_SERVICE = 30000
    const val CHAT_SERVICE_HISTORY = 30001
    const val COMPLETED_PODCASTS = 50002
    const val PODCASTS = 50003
    const val PLALISTS = 50101
    const val MEDIA_PLAYER = 50000
    const val BLOCKED_MESSAGES = 60000
    const val EXPLORE_TRACKING = 80000
    const val EMAIL_NOTIF_TAG = "email"

    @Suppress("unused")
    fun sendBridgeCommand(context: Context, json: String) {
        if (prvt()) {
            context.sendBroadcast(Intent("com.paluss1122.accessibily.EXECUTE").apply {
                setPackage("com.paluss1122.accessibily")
                putExtra("cmd", json)
            })
        }
    }

    fun requestPermission(
        target: String,
        launcher: ActivityResultLauncher<Array<String>>
    ): Boolean {
        when (target) {
            "audio" -> launcher.launch(arrayOf(Manifest.permission.READ_MEDIA_AUDIO))
            "img" -> {
                launcher.launch(
                    arrayOf(
                        Manifest.permission.READ_MEDIA_IMAGES,
                        Manifest.permission.READ_MEDIA_VIDEO,
                        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                    )
                )
            }

            "loc" -> launcher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )

            "loc_bg" -> launcher.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
            "activity" -> launcher.launch(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION))
            "cam" -> launcher.launch(arrayOf(Manifest.permission.CAMERA))

            "not" -> launcher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            "mic" -> launcher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            "bt" -> launcher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
            "all" -> {
                val permissions = mutableListOf(
                    Manifest.permission.READ_MEDIA_AUDIO,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.CAMERA,
                    Manifest.permission.POST_NOTIFICATIONS
                )
                if (prvt()) {
                    permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
                }
                permissions.add(Manifest.permission.READ_MEDIA_IMAGES)
                permissions.add(Manifest.permission.READ_MEDIA_VIDEO)
                permissions.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                if (prvt() && Build.VERSION.SDK_INT >= 37) {
                    permissions.add(Manifest.permission.ACCESS_LOCAL_NETWORK)
                }
                launcher.launch(permissions.toTypedArray())
            }

            "wireguard" -> launcher.launch(arrayOf("com.wireguard.android.permission.CONTROL_TUNNELS"))

            else -> return false
        }
        return true
    }

    private const val NOTIFICATION_LISTENER_PERMISSION = "NOTIFICATION_LISTENER"
    private const val HEALTH_PERMISSION_PREFIX = "android.permission.health."
    private const val ACCESS_SUPERUSER_PERMISSION = "android.permission.ACCESS_SUPERUSER"

    private val settingsBasedPermissions = setOf(
        Manifest.permission.SYSTEM_ALERT_WINDOW,
        Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Manifest.permission.MANAGE_EXTERNAL_STORAGE,
        Manifest.permission.ACCESS_NOTIFICATION_POLICY,
        Manifest.permission.PACKAGE_USAGE_STATS,
        Manifest.permission.SCHEDULE_EXACT_ALARM,
        Manifest.permission.REQUEST_INSTALL_PACKAGES
    )

    fun isPermissionRequestable(key: String): Boolean =
        key != ACCESS_SUPERUSER_PERMISSION && !key.startsWith(HEALTH_PERMISSION_PREFIX)

    @SuppressLint("BatteryLife")
    fun requestPermissionForKey(
        context: Context,
        key: String,
        launcher: ActivityResultLauncher<Array<String>>
    ) {
        when (key) {
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION -> launcher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )

            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED -> requestPermission("img", launcher)

            Manifest.permission.SYSTEM_ALERT_WINDOW -> launchSafely(
                context,
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    "package:${context.packageName}".toUri()
                ),
                "Config"
            )

            Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS -> launchSafely(
                context,
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    "package:${context.packageName}".toUri()
                ),
                "Config"
            )

            Manifest.permission.MANAGE_EXTERNAL_STORAGE -> launchSafely(
                context,
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    "package:${context.packageName}".toUri()
                ),
                "Config"
            )

            Manifest.permission.REQUEST_INSTALL_PACKAGES -> launchSafely(
                context,
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:${context.packageName}".toUri()
                ),
                "Config"
            )

            Manifest.permission.PACKAGE_USAGE_STATS -> launchSafely(
                context,
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
                "Config"
            )

            Manifest.permission.ACCESS_NOTIFICATION_POLICY -> launchSafely(
                context,
                Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
                "Config"
            )

            Manifest.permission.SCHEDULE_EXACT_ALARM -> ExactAlarms.requestPermission(context)

            NOTIFICATION_LISTENER_PERMISSION -> launchSafely(
                context,
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                "Config"
            )

            else -> launcher.launch(arrayOf(key))
        }
    }

    fun requestAllRuntimePermissions(
        keys: List<String>,
        launcher: ActivityResultLauncher<Array<String>>
    ) {
        val permissions = keys.filter {
            isPermissionRequestable(it) &&
                it !in settingsBasedPermissions &&
                it != Manifest.permission.ACCESS_BACKGROUND_LOCATION
        }
        if (permissions.isNotEmpty()) launcher.launch(permissions.distinct().toTypedArray())
    }

    @Suppress("DEPRECATION")
    fun declaredRuntimePermissions(context: Context): List<String> {
        val declared = try {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_PERMISSIONS
            ).requestedPermissions?.distinct().orEmpty()
        } catch (_: PackageManager.NameNotFoundException) {
            return emptyList()
        }
        return declared.filter { permission ->
            permission !in settingsBasedPermissions &&
                isPermissionRequestable(permission) &&
                permission != Manifest.permission.ACCESS_BACKGROUND_LOCATION &&
                try {
                    context.packageManager.getPermissionInfo(permission, 0)
                        .protection and PermissionInfo.PROTECTION_DANGEROUS != 0
                } catch (_: PackageManager.NameNotFoundException) {
                    false
                }
        }
    }

    fun requestAllDeclaredRuntimePermissions(
        context: Context,
        launcher: ActivityResultLauncher<Array<String>>
    ) {
        val permissions = declaredRuntimePermissions(context)
        if (permissions.isNotEmpty()) launcher.launch(permissions.toTypedArray())
    }

    fun getAppSignatureSha256(context: Context): String? {
        val allowedHashes = listOf(
            BuildConfig.DEBUG_SHA256,
            BuildConfig.RELEASE_SHA256
        ).map { it.replace(":", "").lowercase() }

        try {
            val packageInfo = context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES
            )
            val signingInfo = packageInfo.signingInfo
            val signatures =
                signingInfo?.signingCertificateHistory ?: signingInfo?.apkContentsSigners
            if (signatures != null) {
                for (signature in signatures) {
                    val md = MessageDigest.getInstance("SHA-256")
                    md.update(signature.toByteArray())
                    val digest = md.digest()
                    val toRet =
                        digest.fold("") { str, it -> str + "%02x".format(it) }.replace(":", "")
                            .lowercase()

                    if (allowedHashes.contains(toRet)) {
                        return toRet
                    } else {
                        Log.e(
                            "Config",
                            "Invalid App Signature SHA256: $toRet. Please add this hash to BuildConfig if it is valid."
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("Config", "Error getting signature: ${e.message}")
        }
        return null
    }

    fun hasAuthSession(): Boolean {
        val session = client.auth.currentSessionOrNull() ?: return false
        return session.expiresAt > Clock.System.now()
    }

    suspend fun ensureAuthSession(timeoutMs: Long = 8_000L): Boolean {
        if (hasAuthSession()) return true
        val appContext = networkContext
        if (appContext != null && !hasValidatedInternet(appContext)) {
            LogThrottle.warnOnceUntilRecovered(
                "Config",
                "session-offline",
                "Kein Internet – Auth-Session wird nicht erneuert"
            )
            return false
        }
        LogThrottle.recovered(
            "Config",
            "session-offline",
            "Internet wieder verfügbar – Auth-Session wird erneuert"
        )
        val loaded = try {
            client.auth.loadFromStorage(autoRefresh = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isNetworkFailure(e)) {
                LogThrottle.warn(
                    "Config",
                    "session-reload-network",
                    "Session reload failed: ${e.message}"
                )
            } else {
                LogThrottle.error("Config", "session-reload", "Session reload failed", throwable = e)
            }
            return false
        }
        if (!loaded) return false
        withTimeoutOrNull(timeoutMs.milliseconds) {
            client.auth.sessionStatus.first {
                it is SessionStatus.Authenticated || it is SessionStatus.NotAuthenticated
            }
        }
        return hasAuthSession()
    }

    private val authRefreshMutex = Mutex()

    @Volatile
    private var authRefreshVersion = 0L

    @Volatile
    private var authRefreshError: Exception? = null

    private suspend fun refreshAuthSession(failedVersion: Long) {
        val error = authRefreshMutex.withLock {
            if (authRefreshVersion != failedVersion) return@withLock authRefreshError
            try {
                client.auth.refreshCurrentSession()
                authRefreshError = null
                LogThrottle.recovered("Config", "auth-refresh-network", "Auth-Session-Refresh wieder möglich")
            } catch (e: CancellationException) {
                authRefreshError = null
                throw e
            } catch (e: Exception) {
                if (isNetworkFailure(e)) {
                    LogThrottle.warn(
                        "Config",
                        "auth-refresh-network",
                        "Auth-Session-Refresh nicht möglich: ${e.message}"
                    )
                } else {
                    LogThrottle.error("Config", "auth-refresh", "Refresh failed", throwable = e)
                }
                authRefreshError = e
            } finally {
                authRefreshVersion++
            }
            authRefreshError
        }
        if (error != null) throw error
    }

    suspend fun <T> safeCall(block: suspend () -> T): T {
        val version = authRefreshVersion
        return try {
            block()
        } catch (e: Exception) {
            if (!isTokenExpiredFailure(e)) throw e
            refreshAuthSession(version)
            block()
        }
    }

    suspend fun openApiProxyConnection(
        context: Context,
        readTimeoutMs: Int = 15_000
    ): HttpURLConnection? = withContext(Dispatchers.IO) {
        val sha256 = getAppSignatureSha256(context) ?: return@withContext null
        val appCheckToken = getAppCheckToken()
        (URL("$SUPABASE_URL/functions/v1/api-proxy").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Authorization", "Bearer $SUPABASE_PUBLISHABLE_KEY")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("X-Android-Cert", sha256)
            if (appCheckToken != null) {
                setRequestProperty("X-Firebase-AppCheck", appCheckToken)
            }
            connectTimeout = 15_000
            readTimeout = readTimeoutMs
            doOutput = true
        }
    }

    suspend fun apiProxyPost(
        context: Context,
        body: JSONObject,
        tag: String = "apiProxy",
        readTimeoutMs: Int = 15_000
    ): String? = withContext(Dispatchers.IO) {
        val connection = openApiProxyConnection(context, readTimeoutMs) ?: return@withContext null
        try {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (connection.responseCode != 200) {
                val errorText =
                    connection.errorStream?.bufferedReader()?.readText() ?: "No error body"
                Log.e(tag, "api-proxy failed: Code ${connection.responseCode}, Body: $errorText")
                return@withContext null
            }
            connection.inputStream.bufferedReader().readText()
        } finally {
            connection.disconnect()
        }
    }

    suspend fun fetchBWMP(context: Context): String {
        if (getAppSignatureSha256(context) == null) return "App-Signatur konnte nicht validiert werden"
        val body = JSONObject().apply { put("action", "BWMP") }
        val responseText = apiProxyPost(context, body, "FetchBWMP") ?: return ""
        return JSONObject(responseText).getString("value")
    }

    fun userApiKey(context: Context, name: String): String {
        return context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            .getString("api_key_$name", "")?.trim().orEmpty()
    }
}

fun toast(context: Context, text: String) {
    val appContext = context.applicationContext
    Handler(Looper.getMainLooper()).post {
        Toast.makeText(appContext, text, Toast.LENGTH_LONG).show()
    }
}

fun prvt(): Boolean {
    @Suppress("KotlinConstantConditions", "RedundantSuppression", "SimplifyBooleanWithConstants")
    return (getDeviceName().trim().contains(
        BuildConfig.LOCAL_DEVICE_NAME,
        ignoreCase = true
    ) || !Config.realDevice) && BuildConfig.IS_DEV
}

fun nrelease(): Boolean = BuildConfig.IS_DEV

fun tNotify(ctx: Context, notificationId: Int, notification: Any, tag: String? = null) {
    if (!canNotify(ctx)) return

    val notificationManager = ctx.getSystemService(NotificationManager::class.java)
    val resolvedNotification = when (notification) {
        is NotificationCompat.Builder -> notification.build()
        is Notification -> notification
        else -> {
            Log.w("tNotify", "Unsupported notification type: ${notification::class.java.name}")
            return
        }
    }

    if (tag == null) {
        notificationManager?.notify(notificationId, resolvedNotification)
    } else {
        notificationManager?.notify(tag, notificationId, resolvedNotification)
    }
}

fun emailNotificationId(account: String, uid: String): Int = "$account/$uid".hashCode()

fun cancelOrphanedEmailNotifications(context: Context, existing: List<Pair<String, String>>) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    val keep = hashSetOf<Int>()
    for ([account, uid] in existing) keep.add(emailNotificationId(account, uid))
    for (sbn in manager.activeNotifications) {
        val tag = sbn.tag ?: continue
        if (tag != Config.EMAIL_NOTIF_TAG || keep.contains(sbn.id)) continue
        manager.cancel(tag, sbn.id)
    }
}