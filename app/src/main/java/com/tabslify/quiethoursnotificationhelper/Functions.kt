package com.tabslify.quiethoursnotificationhelper

import android.content.Context
import android.content.Context.AUDIO_SERVICE
import android.media.AudioManager
import android.provider.Settings
import com.tabslify.R
import com.tabslify.core.functions.showSimpleNotificationExtern
import com.tabslify.core.logging.Log
import kotlin.time.Duration.Companion.seconds

fun setSoundMode(mode: String, context: Context) {
    try {
        val audioManager = context.getSystemService(AUDIO_SERVICE) as AudioManager

        if (!canWriteSettings(context)) {
            showSimpleNotificationExtern(
                context.getString(R.string.keine_berechtigung),
                context.getString(R.string.write_settings_berechtigung_fehlt_aktiviere),
                20.seconds,
                context
            )
            return
        }

        when (mode.lowercase()) {
            "vibrate", "vib", "v" -> {
                audioManager.ringerMode = AudioManager.RINGER_MODE_VIBRATE

                try {
                    Settings.System.putInt(
                        context.contentResolver,
                        Settings.System.VIBRATE_ON,
                        1
                    )
                    Settings.System.putInt(
                        context.contentResolver,
                        Settings.System.SOUND_EFFECTS_ENABLED,
                        0
                    )
                } catch (e: Exception) {
                    Log.w("QuietHoursService", "Could not set vibration settings", e)
                }

                showSimpleNotificationExtern(
                    context.getString(R.string.vibration_aktiviert),
                    context.getString(R.string.nur_vibrationen_keine_tone),
                    context = context
                )
            }

            "silent", "mute", "m" -> {
                audioManager.ringerMode = AudioManager.RINGER_MODE_SILENT

                try {
                    Settings.System.putInt(
                        context.contentResolver,
                        Settings.System.VIBRATE_ON,
                        0
                    )
                    Settings.System.putInt(
                        context.contentResolver,
                        Settings.System.SOUND_EFFECTS_ENABLED,
                        0
                    )
                } catch (e: Exception) {
                    Log.w("QuietHoursService", "Could not set silent settings", e)
                }

                showSimpleNotificationExtern(
                    context.getString(R.string.stumm),
                    context.getString(R.string.keine_tone_keine_vibrationen),
                    context = context
                )
            }

            "normal", "loud", "l", "on" -> {
                audioManager.ringerMode = AudioManager.RINGER_MODE_NORMAL

                try {
                    Settings.System.putInt(
                        context.contentResolver,
                        Settings.System.VIBRATE_ON,
                        1
                    )
                    Settings.System.putInt(
                        context.contentResolver,
                        Settings.System.SOUND_EFFECTS_ENABLED,
                        1
                    )
                } catch (e: Exception) {
                    Log.w("QuietHoursService", "Could not set normal settings", e)
                }

                showSimpleNotificationExtern(
                    context.getString(R.string.normal),
                    context.getString(R.string.tone_und_vibrationen_aktiviert),
                    context = context
                )
            }

            else -> {
                showSimpleNotificationExtern(
                    context.getString(R.string.ungultig),
                    context.getString(R.string.nutze_sound_vibrate_silent_normal),
                    20.seconds,
                    context
                )
            }
        }

    } catch (e: Exception) {
        showSimpleNotificationExtern(
            context.getString(R.string.fehler_2),
            context.getString(R.string.sound_modus_konnte_nicht_geandert, e.message),
            20.seconds,
            context
        )
    }
}

private fun canWriteSettings(context: Context): Boolean {
    return Settings.System.canWrite(context)
}
