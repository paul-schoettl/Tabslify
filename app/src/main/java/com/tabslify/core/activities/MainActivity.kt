package com.tabslify.core.activities

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.app.admin.DeviceAdminReceiver
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.animation.AnticipateInterpolator
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.animation.doOnEnd
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.tabslify.core.functions.EXTRA_MIC_STREAM_START
import com.tabslify.core.functions.EXTRA_VOICE_START
import com.tabslify.core.functions.startMicStreamNow
import com.tabslify.core.functions.startVoiceRecordingNow
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.Config
import com.tabslify.core.objects.prvt
import com.tabslify.core.ui.AppColorScheme
import com.tabslify.core.ui.LandingPageOrApp
import com.tabslify.core.ui.SharedViewModel
import com.tabslify.core.ui.TextPrimary
import com.tabslify.core.ui.Typography
import com.tabslify.core.update.ApkUpdater
import com.tabslify.services.QuietHoursNotificationService
import com.tabslify.tabs.pendingApkmUri
import com.tabslify.tabs.tiktok.TikTokPushStore
import com.tabslify.tabs.virustotal.pendingVirusTotalReport
import com.tabslify.widget.TabslifyMixWidget
import io.github.jan.supabase.storage.storage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MyDeviceAdminReceiver : DeviceAdminReceiver()

class MainActivity : FragmentActivity() {
    val sbclient = Config.client
    private val sharedViewModel: SharedViewModel by viewModels()
    private var startTarget by mutableStateOf<String?>(null)
    private var appliedAiPromptToken: String? = null

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.RECORD_AUDIO] == true) {
            if (!startMicStreamNow(this)) {
                Toast.makeText(this, "Handy-Mikrofon konnte nicht starten", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "Mikrofon-Berechtigung fehlt", Toast.LENGTH_LONG).show()
        }
    }

    private val voicePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.RECORD_AUDIO] == true) {
            if (!startVoiceRecordingNow(this)) {
                Toast.makeText(this, "Voice-Aufnahme konnte nicht starten", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "Mikrofon-Berechtigung fehlt", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)

        Config.ensureDefaultLanguage(this)

        enableEdgeToEdge()

        splashScreen.setOnExitAnimationListener { splashScreenView ->
            val animator = AnimatorSet().apply {
                playTogether(
                    ObjectAnimator.ofFloat(
                        splashScreenView,
                        View.TRANSLATION_Y,
                        0f,
                        -splashScreenView.height.toFloat()
                    )
                )
                interpolator = AnticipateInterpolator()
                duration = 1000L
            }
            animator.doOnEnd { splashScreenView.remove() }
            animator.start()
        }

        WindowCompat.getInsetsController(
            window,
            window.decorView
        ).isAppearanceLightStatusBars = false
        val launcher = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { results ->
            val notificationsGranted = results[Manifest.permission.POST_NOTIFICATIONS] == true
            if (notificationsGranted) {
                QuietHoursNotificationService.ensureRunning(this)
            }
        }

        val onboardingFinished = getSharedPreferences("app_prefs", MODE_PRIVATE)
            .getBoolean("has_seen_permission_info", false)
        if (onboardingFinished) {
            Config.requestAllDeclaredRuntimePermissions(this, launcher)
        }

        if (QuietHoursNotificationService.isEnabled(this)) {
            runCatching { QuietHoursNotificationService.ensureRunning(this) }.onFailure {
                Log.w("MainActivity", "QHNS konnte nicht gestartet werden: ${it.message}", it)
            }
        }

        if (prvt()) {
            val musicPrefs = getSharedPreferences("music_player_prefs", MODE_PRIVATE)
            val wasPlayingMusic = musicPrefs.getBoolean("was_playing_music", false)
            val wasPlayingPodcast = musicPrefs.getBoolean("was_playing_podcast", false)

            if (wasPlayingMusic || wasPlayingPodcast) {
                runCatching { com.tabslify.services.MediaPlayerService.startMusicService(this) }.onFailure {
                    Log.w("MainActivity", "Medienwiedergabe konnte nicht fortgesetzt werden: ${it.message}", it)
                }
            }
        }

        appliedAiPromptToken = savedInstanceState?.getString(KEY_AI_PROMPT_TOKEN)

        val apkmUri = resolveApkmUri(intent)
        if (apkmUri != null) pendingApkmUri = apkmUri
        startTarget = if (apkmUri != null) "apkm" else intent.getStringExtra("target")
        applyEmailDeepLink(intent)
        applyTikTokDeepLink(intent)
        applyAiNotifyDeepLink(intent)
        applyVirusTotalDeepLink(intent)
        applyTextActionDeepLink(intent)
        applyAiChatDeepLink(intent)
        applyWidgetTargetDeepLink(intent)
        applyVoiceDeepLink(intent)
        applyMicStreamDeepLink(intent)
        setContent {
            MaterialTheme(
                colorScheme = AppColorScheme.copy(
                    onSurface = TextPrimary
                ),
                typography = Typography,
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = AppColorScheme.background
                ) {
                    if (startTarget == "files") {
                        //FilesTabContent()
                    } else {
                        LandingPageOrApp(sbclient.storage, startTarget)
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        appliedAiPromptToken?.let { outState.putString(KEY_AI_PROMPT_TOKEN, it) }
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch(Dispatchers.IO) { ApkUpdater.deleteLocalIfInstalled(this@MainActivity) }
        lifecycleScope.launch(Dispatchers.IO) { TikTokPushStore.refreshNotificationStates(this@MainActivity) }
        if (QuietHoursNotificationService.isEnabled(this)) {
            runCatching { QuietHoursNotificationService.ensureRunning(this) }.onFailure {
                Log.w("MainActivity", "QHNS konnte nicht gestartet werden: ${it.message}", it)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        val apkmUri = resolveApkmUri(intent)
        if (apkmUri != null) {
            pendingApkmUri = apkmUri
            startTarget = "apkm"
        } else {
            intent.getStringExtra("target")?.let { startTarget = it }
        }
        applyEmailDeepLink(intent)
        applyTikTokDeepLink(intent)
        applyAiNotifyDeepLink(intent)
        applyVirusTotalDeepLink(intent)
        applyTextActionDeepLink(intent)
        applyAiChatDeepLink(intent)
        applyWidgetTargetDeepLink(intent)
        applyVoiceDeepLink(intent)
        applyMicStreamDeepLink(intent)
    }

    private fun applyMicStreamDeepLink(intent: Intent) {
        if (!prvt()) return
        if (!intent.getBooleanExtra(EXTRA_MIC_STREAM_START, false)) return
        intent.removeExtra(EXTRA_MIC_STREAM_START)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            if (!startMicStreamNow(this)) {
                Toast.makeText(this, "Handy-Mikrofon konnte nicht starten", Toast.LENGTH_LONG).show()
            }
        } else {
            micPermissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun applyWidgetTargetDeepLink(intent: Intent) {
        intent.getStringExtra(TabslifyMixWidget.EXTRA_WIDGET_TARGET)
            ?.takeIf { it.isNotEmpty() }
            ?.let { sharedViewModel.setPendingWidgetTarget(it) }
    }

    private fun applyTikTokDeepLink(intent: Intent) {
        val convId = intent.getStringExtra("tiktok_conv")?.takeIf { it.isNotEmpty() }
        if (convId != null) {
            sharedViewModel.setPendingTikTokOpen(convId)
        }
    }

    private fun applyEmailDeepLink(intent: Intent) {
        val account = intent.getStringExtra("email_account")
        val uid = intent.getStringExtra("email_uid")
        if (account != null && uid != null) {
            sharedViewModel.setPendingEmailOpen(account to uid)
        }
    }

    private fun applyAiNotifyDeepLink(intent: Intent) {
        intent.getStringExtra("ai_session_id")?.let { sessionId ->
            sharedViewModel.setPendingAiSession(sessionId)
        }
    }

    private fun applyVirusTotalDeepLink(intent: Intent) {
        intent.getStringExtra("vt_report_id")?.let { reportId ->
            pendingVirusTotalReport = reportId
        }
    }

    private fun applyTextActionDeepLink(intent: Intent) {
        val prompt = intent.getStringExtra("ai_prompt")?.trim()
        if (prompt.isNullOrEmpty()) return
        val token = intent.getStringExtra("ai_prompt_token")
        intent.removeExtra("ai_prompt")
        intent.removeExtra("ai_prompt_token")
        if (token != null && token == appliedAiPromptToken) return
        appliedAiPromptToken = token
        sharedViewModel.setPendingAiPrompt(prompt)
    }

    private fun applyAiChatDeepLink(intent: Intent) {
        intent.getStringExtra("ai_chat_id")?.takeIf { it.isNotEmpty() }?.let { chatId ->
            sharedViewModel.setPendingAiChatOpen(chatId)
        }
    }

    private fun applyVoiceDeepLink(intent: Intent) {
        if (!prvt()) return
        if (!intent.getBooleanExtra(EXTRA_VOICE_START, false)) return
        intent.removeExtra(EXTRA_VOICE_START)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            if (!startVoiceRecordingNow(this)) {
                Toast.makeText(this, "Voice-Aufnahme konnte nicht starten", Toast.LENGTH_LONG).show()
            }
        } else {
            voicePermissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun resolveApkmUri(intent: Intent): Uri? {
        val hasApkmMimeType = intent.type in APKM_MIME_TYPES
        val hasApkmSuffix = intent.data?.lastPathSegment
            ?.lowercase()
            ?.let { name -> APKM_SUFFIXES.any { name.endsWith(it) } } == true
        if (!hasApkmMimeType && !hasApkmSuffix) return null
        return when (intent.action) {
            Intent.ACTION_SEND -> intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else -> intent.data
        }
    }

    companion object {
        private const val KEY_AI_PROMPT_TOKEN = "ai_prompt_token_applied"
        private val APKM_MIME_TYPES = setOf(
            "application/vnd.apkm", "application/vnd.apks", "application/vnd.xapk"
        )
        private val APKM_SUFFIXES = listOf(".apkm", ".apks", ".xapk")
    }
}