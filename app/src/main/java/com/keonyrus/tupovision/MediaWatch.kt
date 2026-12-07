package com.keonyrus.tupovision

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaRouter
import android.media.ToneGenerator
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.KeyEvent

/**
 * Exists only so the user can grant this app "notification access", which Android requires before
 * an app may see other apps' media sessions. It reads no notifications.
 */
class MediaWatchService : NotificationListenerService()

/**
 * Standby: start and stop the conversation from the glasses, phone in a pocket.
 *
 * The glasses cannot launch this app, but their tap-and-hold gesture can be assigned to "Music"
 * in the Meta AI app, which makes them ask a music app on the phone to play. Standby uses that
 * music app as a tripwire: when it starts playing while the phone is locked or its screen is off,
 * it is paused and the conversation toggles. Starting music by hand, with the phone in use, is
 * left alone, so the music app stays usable for music.
 *
 * Android does not say who asked the music app to play. A car, a watch or other headphones can
 * start it with the phone locked just as well, so a start also counts only while music goes to
 * the glasses: the Bluetooth audio device that was in use when standby was switched on.
 *
 * Every media session change is logged as package and state, never titles.
 */
object MediaWatch {
  data class TriggerPreset(val label: String, val packageName: String)

  const val DEFAULT_TRIGGER = "com.spotify.music"

  val TRIGGER_PRESETS: List<TriggerPreset> =
      listOf(
          TriggerPreset("Spotify", "com.spotify.music"),
          TriggerPreset("Apple Music", "com.apple.android.music"),
          TriggerPreset("Amazon Music", "com.amazon.mp3"),
          TriggerPreset("YouTube Music", "com.google.android.apps.youtube.music"),
          TriggerPreset("Audible", "com.audible.application"),
      )

  // One gesture causes a burst of session changes; it must toggle once.
  private const val DEBOUNCE_MS = 4000L
  private const val SILENCE_MS = 6000L

  private val handler = Handler(Looper.getMainLooper())
  private var manager: MediaSessionManager? = null
  private var component: ComponentName? = null
  private var triggerPackage = DEFAULT_TRIGGER
  private var allowScreenOn = false
  private var armed = false
  private var lastTriggerAt = 0L
  private var lastIgnoredAt = 0L
  // The music app may start playing a moment after the gesture was handled; keep it quiet.
  private var silenceUntil = 0L
  private var appContext: Context? = null
  // The glasses as Android's two audio APIs name them; the two names can differ.
  private var glassesOutput = ""
  private var glassesRoute: String? = null
  private val watched = HashMap<MediaSession.Token, Pair<MediaController, MediaController.Callback>>()
  // A music app reports the same state many times over; the log keeps only the changes.
  private val lastLogged = HashMap<String, Int>()

  private val sessionsListener =
      MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        onSessions(controllers.orEmpty())
      }

  val isOn: Boolean
    get() = manager != null

  fun hasAccess(context: Context): Boolean {
    val enabled =
        Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            ?: return false
    return enabled.split(":").any {
      ComponentName.unflattenFromString(it)?.packageName == context.packageName
    }
  }

  /** Bluetooth devices that music can play through right now, by name. */
  fun bluetoothOutputs(context: Context): List<String> {
    val audio = context.getSystemService(AudioManager::class.java)
    return runCatching {
          audio
              .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
              .filter {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
              }
              .map { it.productName?.toString().orEmpty() }
              .filter { it.isNotBlank() }
              .distinct()
        }
        .getOrDefault(emptyList())
  }

  /** The Bluetooth device Android has selected for music, or null when it is not Bluetooth. */
  private fun bluetoothRoute(context: Context): String? =
      runCatching {
            val route =
                context
                    .getSystemService(MediaRouter::class.java)
                    .getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO)
            if (route.deviceType == MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH) {
              route.name?.toString()
            } else {
              null
            }
          }
          .getOrNull()

  fun setAllowScreenOn(value: Boolean) {
    allowScreenOn = value
  }

  /**
   * Call on the main thread, with the glasses on. [glasses] is the Bluetooth audio device to
   * follow, one of [bluetoothOutputs]. Returns false when notification access is missing.
   */
  fun start(
      context: Context,
      trigger: String,
      glasses: String,
      allowWhenScreenOn: Boolean = false,
  ): Boolean {
    allowScreenOn = allowWhenScreenOn
    if (manager != null) return true
    glassesOutput = glasses
    glassesRoute = bluetoothRoute(context)
    val sessions = context.getSystemService(MediaSessionManager::class.java)
    val listener = ComponentName(context, MediaWatchService::class.java)
    return try {
      sessions.addOnActiveSessionsChangedListener(sessionsListener, listener, handler)
      manager = sessions
      component = listener
      appContext = context.applicationContext
      triggerPackage = trigger.ifBlank { DEFAULT_TRIGGER }
      // Sessions that already exist are the baseline, not a gesture.
      armed = false
      lastLogged.clear()
      onSessions(sessions.getActiveSessions(listener))
      armed = true
      true
    } catch (e: SecurityException) {
      false
    }
  }

  fun stop() {
    val sessions = manager ?: return
    manager = null
    armed = false
    runCatching { sessions.removeOnActiveSessionsChangedListener(sessionsListener) }
    watched.values.forEach { (controller, callback) ->
      runCatching { controller.unregisterCallback(callback) }
    }
    watched.clear()
    appContext?.let { setTapSessionEnabled(it, enabled = false, handleSingleTap = false) }
  }

  private fun onSessions(controllers: List<MediaController>) {
    val current = controllers.map { it.sessionToken }.toSet()
    for (token in watched.keys.filter { it !in current }) {
      watched.remove(token)?.let { (controller, callback) ->
        runCatching { controller.unregisterCallback(callback) }
        if (armed) Engine.log("Media: ${controller.packageName} session ended")
      }
    }
    for (controller in controllers) {
      if (controller.packageName == appContext?.packageName) continue
      if (controller.sessionToken in watched) continue
      val callback =
          object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
              onState(controller, state)
            }
          }
      controller.registerCallback(callback, handler)
      watched[controller.sessionToken] = controller to callback
      if (armed) {
        Engine.log(
            "Media: ${controller.packageName} session appeared, " +
                stateName(controller.playbackState),
        )
        if (controller.packageName == triggerPackage) trigger(controller)
      }
    }
  }

  private fun onState(controller: MediaController, state: PlaybackState?) {
    if (!armed) return
    val code = state?.state ?: -1
    if (lastLogged.put(controller.packageName, code) != code) {
      Engine.log("Media: ${controller.packageName} is ${stateName(state)}")
    }
    if (controller.packageName != triggerPackage || state == null) return
    if (state.state == PlaybackState.STATE_PLAYING && SystemClock.elapsedRealtime() < silenceUntil) {
      runCatching { controller.transportControls.pause() }
      return
    }
    // Asked to play: it either starts, or fails because nobody is signed in. Both count.
    val asked =
        state.state == PlaybackState.STATE_PLAYING ||
            state.state == PlaybackState.STATE_BUFFERING ||
            state.state == PlaybackState.STATE_CONNECTING ||
            state.state == PlaybackState.STATE_ERROR
    if (asked) trigger(controller)
  }

  private fun trigger(controller: MediaController) {
    val now = SystemClock.elapsedRealtime()
    if (now - lastTriggerAt < DEBOUNCE_MS) return
    if (!allowScreenOn && !phonePutAway()) {
      // Someone is using the phone, so this is them starting music, not a gesture.
      if (now - lastIgnoredAt > DEBOUNCE_MS) {
        lastIgnoredAt = now
        Engine.log("Media: started with the phone in use, not treated as a gesture")
      }
      return
    }
    val context = appContext ?: return
    val outputs = bluetoothOutputs(context)
    val route = bluetoothRoute(context)
    val expectedRoute = glassesRoute
    val elsewhere =
        glassesOutput !in outputs || (route != null && expectedRoute != null && route != expectedRoute)
    if (elsewhere) {
      // A car or other headphones: whoever started the music, it was not meant for the glasses.
      if (now - lastIgnoredAt > DEBOUNCE_MS) {
        lastIgnoredAt = now
        val where = route ?: outputs.firstOrNull() ?: "the phone"
        Engine.log("Media: music goes to $where, not to $glassesOutput; not treated as a gesture")
      }
      return
    }
    lastTriggerAt = now
    silenceUntil = now + SILENCE_MS
    // The music was only a signal; nobody wants to hear it.
    runCatching { controller.transportControls.pause() }
    Engine.toggleFromGesture()
  }

  /** Locked or screen off: the phone is in a pocket, not in a hand. */
  private fun phonePutAway(): Boolean {
    val context = appContext ?: return false
    val power = context.getSystemService(PowerManager::class.java)
    val keyguard = context.getSystemService(KeyguardManager::class.java)
    return !power.isInteractive || keyguard.isKeyguardLocked
  }

  private fun stateName(state: PlaybackState?): String =
      when (state?.state) {
        null -> "no state"
        PlaybackState.STATE_NONE -> "none"
        PlaybackState.STATE_STOPPED -> "stopped"
        PlaybackState.STATE_PAUSED -> "paused"
        PlaybackState.STATE_PLAYING -> "playing"
        PlaybackState.STATE_BUFFERING -> "buffering"
        PlaybackState.STATE_CONNECTING -> "connecting"
        PlaybackState.STATE_ERROR -> "error"
        else -> "state ${state.state}"
      }

  /** A short tone in the glasses: high when the conversation starts, low when it stops. */
  fun beep(starting: Boolean) {
    Thread {
          runCatching {
            val tones = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
            val tone = if (starting) ToneGenerator.TONE_PROP_BEEP2 else ToneGenerator.TONE_PROP_NACK
            tones.startTone(tone, 250)
            Thread.sleep(400)
            tones.release()
          }
        }
        .start()
  }

  /** Distinct short tone when a single tap launches Google Gemini. */
  fun beepTap() {
    Thread {
          runCatching {
            val tones = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
            tones.startTone(ToneGenerator.TONE_PROP_ACK, 180)
            Thread.sleep(300)
            tones.release()
          }
        }
        .start()
  }

  // ---- glasses Bluetooth taps: single tap → Google Gemini, double tap → Gemini Live ----

  private const val TAP_DEBOUNCE_MS = 1500L
  private const val SILENCE_RATE = 16000
  private var tapSession: MediaSession? = null
  private var singleTapEnabled = false
  private var lastTapAt = 0L
  private var lastDoubleTapAt = 0L

  /**
   * Claims Bluetooth media buttons while Standby is active and no Gemini Live session is running:
   * - Double tap (MEDIA_NEXT) starts Gemini Live with the glasses camera.
   * - Single tap (MEDIA_PLAY/PAUSE) opens Google Gemini (audio only) when [handleSingleTap] is on.
   */
  fun setTapSessionEnabled(
      context: Context,
      enabled: Boolean,
      handleSingleTap: Boolean,
      delayClaimMs: Long = 0L,
  ) {
    singleTapEnabled = handleSingleTap
    if (!enabled) {
      val current = tapSession ?: return
      tapSession = null
      runCatching {
        current.isActive = false
        current.release()
      }
      return
    }
    if (tapSession != null) {
      if (delayClaimMs > 0L) playSilence(delayClaimMs)
      return
    }
    val created = MediaSession(context.applicationContext, "TupoVisionSingleTap")
    created.setCallback(
        object : MediaSession.Callback() {
          override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            @Suppress("DEPRECATION")
            val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
            if (event != null && event.action == KeyEvent.ACTION_DOWN) {
              val name = KeyEvent.keyCodeToString(event.keyCode).removePrefix("KEYCODE_")
              Engine.log("Glasses button: $name")
              when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT -> triggerDoubleTap()
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PAUSE,
                KeyEvent.KEYCODE_HEADSETHOOK -> if (singleTapEnabled) triggerSingleTap()
              }
            }
            return true
          }

          override fun onPlay() {
            Engine.log("Glasses button: PLAY")
            if (singleTapEnabled) triggerSingleTap()
          }

          override fun onPause() {
            Engine.log("Glasses button: PAUSE")
            if (singleTapEnabled) triggerSingleTap()
          }

          override fun onSkipToNext() {
            Engine.log("Glasses button: SKIP_NEXT")
            triggerDoubleTap()
          }
        },
        handler,
    )
    created.setPlaybackState(
        PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT,
            )
            .setState(PlaybackState.STATE_PAUSED, 0L, 0f)
            .build(),
    )
    created.isActive = true
    tapSession = created
    playSilence(delayClaimMs)
  }

  private fun triggerSingleTap() {
    val now = SystemClock.elapsedRealtime()
    if (now - lastTapAt < TAP_DEBOUNCE_MS) return
    lastTapAt = now
    Engine.openGoogleGeminiFromTap()
  }

  private fun triggerDoubleTap() {
    val now = SystemClock.elapsedRealtime()
    if (now - lastDoubleTapAt < TAP_DEBOUNCE_MS) return
    lastDoubleTapAt = now
    Engine.toggleFromGesture()
  }

  /** Half a second of silent media playback so Android routes Bluetooth media taps to this session. */
  private fun playSilence(delayMs: Long = 0L) {
    Thread {
          runCatching {
            if (delayMs > 0L) Thread.sleep(delayMs)
            if (tapSession == null) return@runCatching
            val samples = ByteArray(SILENCE_RATE)
            val track =
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SILENCE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(samples.size)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
            track.write(samples, 0, samples.size)
            track.play()
            Thread.sleep(500)
            track.stop()
            track.release()
          }
        }
        .start()
  }

  /**
   * Launches Google Gemini (preferring the voice Assist overlay on Google app, then the Gemini
   * app itself). Returns a label describing what launched, or null if nothing could handle it.
   */
  fun launchGoogleGemini(context: Context): String? {
    val pm = context.packageManager
    val candidates =
        listOf(
            "Google Gemini Assist" to
                Intent(Intent.ACTION_ASSIST)
                    .setPackage("com.google.android.googlequicksearchbox"),
            "Gemini Assist" to
                Intent(Intent.ACTION_ASSIST).setPackage("com.google.android.apps.bard"),
            "Google Voice Command" to
                Intent(Intent.ACTION_VOICE_COMMAND)
                    .setPackage("com.google.android.googlequicksearchbox"),
            "Google Gemini app" to pm.getLaunchIntentForPackage("com.google.android.apps.bard"),
        )
    for ((label, rawIntent) in candidates) {
      val intent = rawIntent ?: continue
      if (intent.resolveActivity(pm) == null) continue
      intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      if (runCatching { context.startActivity(intent) }.isSuccess) return label
    }
    // Final fallback: any other ASSIST activity that is not Tupo Vision itself.
    val assist = Intent(Intent.ACTION_ASSIST)
    val other =
        pm.queryIntentActivities(assist, 0)
            .firstOrNull { it.activityInfo.packageName != context.packageName }
    if (other != null) {
      val fallback =
          Intent(Intent.ACTION_ASSIST)
              .setClassName(other.activityInfo.packageName, other.activityInfo.name)
              .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      if (runCatching { context.startActivity(fallback) }.isSuccess) {
        return other.activityInfo.packageName
      }
    }
    return null
  }
}
