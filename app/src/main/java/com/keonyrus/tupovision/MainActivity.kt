package com.keonyrus.tupovision

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Accent = Color(0xFF19C37D)
private val Warning = Color(0xFFFFB454)

class MainActivity : ComponentActivity() {

  companion object {
    const val ACTION_START_GEMINI_LIVE = "com.keonyrus.tupovision.START_GEMINI_LIVE"
    const val ACTION_TOGGLE_GEMINI_LIVE = "com.keonyrus.tupovision.TOGGLE_GEMINI_LIVE"
  }

  private val androidPermissions =
      registerForActivityResult(RequestMultiplePermissions()) { Engine.refreshEnvironment() }

  // Camera access on the glasses is granted in the Meta AI app, which this launcher opens.
  private val permissionMutex = Mutex()
  private var permissionContinuation: CancellableContinuation<PermissionStatus>? = null
  private val wearablesPermission =
      registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
        val status = result.getOrDefault(PermissionStatus.Denied)
        permissionContinuation?.resume(status)
        permissionContinuation = null
      }

  private suspend fun requestWearablesPermission(permission: Permission): PermissionStatus =
      permissionMutex.withLock {
        suspendCancellableCoroutine { continuation ->
          permissionContinuation = continuation
          continuation.invokeOnCancellation { permissionContinuation = null }
          wearablesPermission.launch(permission)
        }
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    updateLockScreenFlags(intent)
    enableEdgeToEdge()
    setContent {
      val state by Engine.state.collectAsStateWithLifecycle()
      MaterialTheme(colorScheme = darkColorScheme(primary = Accent, onPrimary = Color.Black)) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
          Screen(
              state = state,
              onGrantPermissions = ::requestAndroidPermissions,
              onInstallMetaAi = ::openMetaAiInStore,
              onRegister = { Engine.register(this) },
              onUnregister = { Engine.unregister(this) },
              onSignIn = { Engine.signIn(this) },
              onStart = { Engine.start(::requestWearablesPermission) },
              onCopyLog = ::copyLog,
              onNotificationAccess = ::openNotificationAccess,
              onAutoStartChange = { enabled ->
                Engine.setAutoStartGemini(enabled)
                updateLockScreenFlags(intent)
              },
              onPinShortcut = ::pinGeminiShortcut,
              onAssistantSettings = ::openAssistantSettings,
              onOverlayAccess = ::openOverlayAccess,
          )
        }
      }
    }
    if (savedInstanceState == null) {
      handleLaunchIntent(intent)
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    updateLockScreenFlags(intent)
    handleLaunchIntent(intent)
  }

  override fun onResume() {
    super.onResume()
    Engine.refreshEnvironment()
  }

  private fun isShortcutIntent(intent: Intent?): Boolean =
      when (intent?.action) {
        ACTION_START_GEMINI_LIVE,
        ACTION_TOGGLE_GEMINI_LIVE,
        Intent.ACTION_ASSIST,
        Intent.ACTION_VOICE_COMMAND -> true
        else -> false
      }

  private fun updateLockScreenFlags(intent: Intent?) {
    val allowOnLockScreen = isShortcutIntent(intent) || Engine.state.value.autoStartGemini
    setShowWhenLocked(allowOnLockScreen)
    setTurnScreenOn(allowOnLockScreen)
  }

  private fun handleLaunchIntent(intent: Intent?) {
    if (intent == null) return
    val fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
    when (intent.action) {
      ACTION_TOGGLE_GEMINI_LIVE,
      Intent.ACTION_ASSIST,
      Intent.ACTION_VOICE_COMMAND -> {
        if (!fromHistory) {
          val stopped = Engine.toggleGeminiLiveFromShortcut(::requestWearablesPermission)
          if (stopped) moveTaskToBack(true)
        }
      }
      ACTION_START_GEMINI_LIVE -> {
        if (!fromHistory) {
          Engine.startGeminiLiveFromShortcut(::requestWearablesPermission)
        }
      }
      Intent.ACTION_MAIN -> {
        if (!fromHistory && Engine.state.value.autoStartGemini && !Engine.state.value.running) {
          Engine.startGeminiLiveFromShortcut(::requestWearablesPermission)
        }
      }
    }
  }

  private fun requestAndroidPermissions() {
    val wanted = ArrayList<String>()
    wanted.addAll(Engine.REQUIRED_PERMISSIONS)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      wanted.add(Manifest.permission.POST_NOTIFICATIONS)
    }
    androidPermissions.launch(wanted.toTypedArray())
  }

  private fun openMetaAiInStore() {
    val page = "details?id=com.facebook.stella"
    try {
      startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://$page")))
    } catch (e: Exception) {
      startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/$page")))
    }
  }

  private fun openNotificationAccess() {
    runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
  }

  private fun pinGeminiShortcut() {
    val manager = getSystemService(ShortcutManager::class.java)
    if (manager == null || !manager.isRequestPinShortcutSupported) {
      Toast.makeText(
              this,
              "Long-press the Khan Gemini Ray Ban icon on your home screen to add the Gemini Live shortcut.",
              Toast.LENGTH_LONG,
          )
          .show()
      return
    }
    val launch =
        Intent(this, MainActivity::class.java)
            .setAction(ACTION_TOGGLE_GEMINI_LIVE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val shortcut =
        ShortcutInfo.Builder(this, "pinned_gemini_live")
            .setShortLabel(getString(R.string.shortcut_gemini_live_short))
            .setLongLabel(getString(R.string.shortcut_gemini_live_long))
            .setIcon(Icon.createWithResource(this, R.drawable.ic_launcher))
            .setIntent(launch)
            .build()
    manager.requestPinShortcut(shortcut, null)
  }

  private fun openAssistantSettings() {
    try {
      startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
    } catch (e: Exception) {
      runCatching { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
    }
  }

  private fun openOverlayAccess() {
    runCatching {
      startActivity(
          Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
      )
    }
  }

  private fun copyLog() {
    val clipboard = getSystemService(ClipboardManager::class.java)
    clipboard.setPrimaryClip(ClipData.newPlainText("Khan Gemini Ray Ban log", Engine.logText()))
  }
}

@Composable
private fun Screen(
    state: UiState,
    onGrantPermissions: () -> Unit,
    onInstallMetaAi: () -> Unit,
    onRegister: () -> Unit,
    onUnregister: () -> Unit,
    onSignIn: () -> Unit,
    onStart: () -> Unit,
    onCopyLog: () -> Unit,
    onNotificationAccess: () -> Unit,
    onAutoStartChange: (Boolean) -> Unit,
    onPinShortcut: () -> Unit,
    onAssistantSettings: () -> Unit,
    onOverlayAccess: () -> Unit,
) {
  Column(
      modifier =
          Modifier.fillMaxSize()
              .safeDrawingPadding()
              .verticalScroll(rememberScrollState())
              .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Text("Khan Gemini Ray Ban", style = MaterialTheme.typography.headlineSmall)

    val error = state.error
    if (error != null) {
      Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(error, color = Warning)
          TextButton(onClick = { Engine.clearError() }) { Text("Dismiss") }
        }
      }
    }

    ConversationSection(state, onStart)
    GlassesSection(state, onGrantPermissions, onInstallMetaAi, onRegister, onUnregister)
    AssistantSection(state)
    if (!state.liveMode) ChatGptSection(state, onSignIn)
    SettingsSection(
        state,
        onNotificationAccess,
        onAutoStartChange,
        onPinShortcut,
        onAssistantSettings,
        onOverlayAccess,
    )
    LogSection(state, onCopyLog)
  }
}

@Composable
private fun ConversationSection(state: UiState, onStart: () -> Unit) {
  val assistantReady = if (state.liveMode) state.geminiKeySet else state.signedIn
  val ready = assistantReady && state.registered && state.permissionsGranted
  Section("Conversation") {
    Button(
        onClick = { if (state.running) Engine.stop() else onStart() },
        enabled = state.running || ready,
        modifier = Modifier.fillMaxWidth().height(56.dp),
    ) {
      Text(if (state.running) "Stop" else "Start conversation")
    }
    if (!ready && !state.running) {
      Text(
          "Finish the steps below first: permissions, linking the glasses, and " +
              if (state.liveMode) "a Gemini API key." else "ChatGPT sign-in.",
          style = MaterialTheme.typography.bodySmall,
      )
    }
    Text(state.phase.label, style = MaterialTheme.typography.titleMedium, color = Accent)
    if (state.partial.isNotEmpty()) Text("… ${state.partial}")
    if (state.question.isNotEmpty()) Text("You: ${state.question}")
    if (state.answer.isNotEmpty()) {
      Text((if (state.liveMode) "Gemini: " else "GPT: ") + state.answer)
    }
    val latency = state.latencyMs
    if (latency != null) {
      Text(
          "Time to first sound: %.1f s".format(latency / 1000.0),
          style = MaterialTheme.typography.bodySmall,
      )
    }
    val frame = state.frame
    if (frame != null) {
      Text(
          if (state.liveMode) "What the model sees now:" else "Frame sent with the question:",
          style = MaterialTheme.typography.bodySmall,
      )
      Image(
          bitmap = frame.asImageBitmap(),
          contentDescription = "Frame from the glasses camera",
          modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
          contentScale = ContentScale.Fit,
      )
    }
    if (state.running) {
      Text(
          "Session: ${state.sessionState} · stream: ${state.streamState} · " +
              "frame: ${state.frameInfo}",
          style = MaterialTheme.typography.bodySmall,
      )
      Text(
          "One tap on the temple of the glasses pauses, a second tap resumes.",
          style = MaterialTheme.typography.bodySmall,
      )
    }
  }
}

@Composable
private fun GlassesSection(
    state: UiState,
    onGrantPermissions: () -> Unit,
    onInstallMetaAi: () -> Unit,
    onRegister: () -> Unit,
    onUnregister: () -> Unit,
) {
  Section("1. Glasses") {
    StatusLine(state.permissionsGranted, "Permissions: Bluetooth and microphone")
    if (!state.permissionsGranted) {
      OutlinedButton(onClick = onGrantPermissions) { Text("Grant permissions") }
    }
    StatusLine(state.metaInstalled, "Meta AI app installed")
    if (!state.metaInstalled) {
      OutlinedButton(onClick = onInstallMetaAi) { Text("Open Meta AI in Google Play") }
    }
    Text(
        "Turn on Developer Mode in Meta AI first, with the glasses on and connected: " +
            "Settings → App info, tap App version five times, switch Developer Mode on, " +
            "Enable. On the same screen tap Install next to Device Access Toolkit if it is " +
            "not installed. If Meta AI says “Error while opening link”, Developer Mode is " +
            "off: switch it off and on again, restart Meta AI and link once more.",
        style = MaterialTheme.typography.bodySmall,
    )
    StatusLine(state.registered, "App linked to the glasses (${state.registration})")
    if (state.registered) {
      StatusLine(state.hasActiveDevice, "Glasses connected (devices: ${state.deviceCount})")
      TextButton(onClick = onUnregister) { Text("Unlink") }
    } else {
      OutlinedButton(onClick = onRegister, enabled = state.permissionsGranted) {
        Text("Link glasses through Meta AI")
      }
    }
  }
}

@Composable
private fun AssistantSection(state: UiState) {
  Section("2. Assistant") {
    SettingSwitch(
        title = "Live voice (Gemini Live)",
        subtitle =
            "The model hears and speaks by itself, you can interrupt it, and it sees the " +
                "camera all the time. Needs a Gemini API key. Off: GPT on your ChatGPT plan.",
        checked = state.liveMode,
        enabled = !state.running,
        onChange = { Engine.setLiveMode(it) },
    )
    if (state.liveMode) {
      var voiceExpanded by remember { mutableStateOf(false) }
      Box {
        OutlinedButton(
            onClick = { voiceExpanded = true },
            enabled = !state.running,
        ) {
          Text("Voice: ${GeminiLive.voiceLabel(state.geminiVoice)}")
        }
        DropdownMenu(
            expanded = voiceExpanded,
            onDismissRequest = { voiceExpanded = false },
            modifier = Modifier.heightIn(max = 360.dp),
        ) {
          GeminiLive.VOICES.forEach { option ->
            DropdownMenuItem(
                text = { Text(option.label) },
                onClick = {
                  Engine.setGeminiVoice(option.id)
                  voiceExpanded = false
                },
            )
          }
        }
      }
      OutlinedTextField(
          value = state.geminiVoice,
          onValueChange = { Engine.setGeminiVoice(it.trim()) },
          label = { Text("Voice name / custom ID (optional)") },
          supportingText = {
            Text(
                "Pick from the list above or enter any Gemini Live API voice ID. " +
                    "Note: Google's Gemini API exposes these 30 voices (not the Gemini app's " +
                    "'Orbit' name; Fenrir, Orus, or Charon are the closest deep/energetic voices).",
            )
          },
          singleLine = true,
          enabled = !state.running,
          modifier = Modifier.fillMaxWidth(),
      )
      StatusLine(state.geminiKeySet, "Gemini API key saved on this phone")
      if (state.geminiKeySet) {
        TextButton(onClick = { Engine.clearGeminiKey() }) { Text("Delete key") }
      } else {
        var draft by remember { mutableStateOf("") }
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            label = { Text("Key from aistudio.google.com") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            // A password field keeps the key out of keyboard suggestions and learning.
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
              Engine.setGeminiKey(draft)
              draft = ""
            },
            enabled = draft.isNotBlank(),
        ) {
          Text("Save key")
        }
        Text(
            "The key is stored encrypted on this phone only and is sent only to Google.",
            style = MaterialTheme.typography.bodySmall,
        )
      }
    }
  }
}

@Composable
private fun ChatGptSection(state: UiState, onSignIn: () -> Unit) {
  Section("ChatGPT") {
    StatusLine(state.signedIn, "ChatGPT plan connected")
    if (state.signedIn) {
      var expanded by remember { mutableStateOf(false) }
      Box {
        OutlinedButton(onClick = { expanded = true }) { Text("Model: ${state.model}") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
          state.models.forEach { id ->
            DropdownMenuItem(
                text = { Text(id) },
                onClick = {
                  Engine.setModel(id)
                  expanded = false
                },
            )
          }
        }
      }
      Text(
          "Requests count against your plan limits. Usage per app: chatgpt.com/settings/usage",
          style = MaterialTheme.typography.bodySmall,
      )
      TextButton(onClick = { Engine.signOut() }) { Text("Sign out") }
    } else {
      Button(onClick = onSignIn) { Text("Continue with ChatGPT") }
      if (state.loginInProgress) {
        Text(
            "Waiting for the sign-in in the browser. If the tab was closed, tap the button again.",
            style = MaterialTheme.typography.bodySmall,
        )
      }
      Text(
          "Needs a Go, Plus or Pro plan. On the sign-in screen, allow the app to use your plan.",
          style = MaterialTheme.typography.bodySmall,
      )
    }
  }
}

@Composable
private fun SettingsSection(
    state: UiState,
    onNotificationAccess: () -> Unit,
    onAutoStartChange: (Boolean) -> Unit,
    onPinShortcut: () -> Unit,
    onAssistantSettings: () -> Unit,
    onOverlayAccess: () -> Unit,
) {
  Section("Settings") {
    Text(
        "Change these while the conversation is stopped; they apply from the next start.",
        style = MaterialTheme.typography.bodySmall,
    )
    SettingSwitch(
        title = "Auto-start Gemini Live on open",
        subtitle =
            "Starts Gemini Live as soon as Khan Gemini Ray Ban opens (works on the lock screen too). " +
                "Map double-press of your phone's Side / Power button to Open app → Khan Gemini Ray Ban.",
        checked = state.autoStartGemini,
        enabled = true,
        onChange = onAutoStartChange,
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      OutlinedButton(onClick = onPinShortcut, modifier = Modifier.weight(1f)) {
        Text("Pin shortcut")
      }
      OutlinedButton(onClick = onAssistantSettings, modifier = Modifier.weight(1f)) {
        Text("Side-press assist")
      }
    }
    Text(
        "Side-press assist sets Khan Gemini Ray Ban as your Digital Assistant so press-and-hold on the " +
            "Side / Power button toggles Gemini Live. You can also add the Gemini Live Quick " +
            "Settings tile.",
        style = MaterialTheme.typography.bodySmall,
    )
    SettingSwitch(
        title = "Standby — glasses side press (tap & hold)",
        subtitle =
            "Start and stop Gemini Live from your Ray-Ban Meta glasses. In the Meta AI app, " +
                "assign Tap and hold to a music app (e.g. Spotify). When you tap and hold the " +
                "right temple, Khan Gemini Ray Ban pauses the music and toggles Gemini Live. " +
                "Switch on with the glasses on." +
                if (state.standbyAudio.isNotEmpty()) "\nFollowing: ${state.standbyAudio}" else "",
        checked = state.standby,
        enabled = true,
        onChange = { Engine.setStandby(it) },
    )
    SettingSwitch(
        title = "Single tap opens Google Gemini",
        subtitle =
            "When Standby is on and Gemini Live is stopped, a single temple tap (Bluetooth " +
                "play/pause) opens the Google Gemini app (audio only, using your Gemini app " +
                "voice like Orbit). Tap & hold still starts/stops Gemini Live with glasses camera.",
        checked = state.singleTapGemini,
        enabled = true,
        onChange = { Engine.setSingleTapGemini(it) },
    )
    if (state.singleTapGemini) {
      Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        if (!state.overlayAccess) {
          OutlinedButton(onClick = onOverlayAccess, modifier = Modifier.weight(1f)) {
            Text("Allow background launch")
          }
        }
        OutlinedButton(
            onClick = { Engine.openGoogleGeminiFromTap() },
            modifier = Modifier.weight(1f),
        ) {
          Text("Test Google Gemini")
        }
      }
      if (!state.overlayAccess) {
        Text(
            "Grant 'Display over other apps' so single tap can open Google Gemini while Khan " +
                "Gemini Ray Ban is in the background.",
            style = MaterialTheme.typography.bodySmall,
        )
      }
    }
    SettingSwitch(
        title = "Standby works with screen on",
        subtitle =
            "Off: ignores music started while using your phone so Spotify still works normally. " +
                "On: temple tap-and-hold toggles Gemini Live even when the phone is unlocked.",
        checked = state.standbyScreenOn,
        enabled = true,
        onChange = { Engine.setStandbyScreenOn(it) },
    )
    if (!state.mediaAccess) {
      OutlinedButton(onClick = onNotificationAccess) { Text("Grant notification access") }
      Text(
          "Android only lets an app see which music app is playing with this access. Khan " +
              "Gemini Ray Ban reads no notifications. If the switch there is greyed out, open " +
              "Android Settings → Apps → Khan Gemini Ray Ban → ⋮ → Allow restricted settings first.",
          style = MaterialTheme.typography.bodySmall,
      )
    }
    var triggerExpanded by remember { mutableStateOf(false) }
    val presetLabel =
        MediaWatch.TRIGGER_PRESETS.firstOrNull { it.packageName == state.triggerPackage }?.label
            ?: "Custom"
    Box {
      OutlinedButton(
          onClick = { triggerExpanded = true },
          enabled = !state.standby,
      ) {
        Text("Trigger app: $presetLabel")
      }
      DropdownMenu(
          expanded = triggerExpanded,
          onDismissRequest = { triggerExpanded = false },
      ) {
        MediaWatch.TRIGGER_PRESETS.forEach { preset ->
          DropdownMenuItem(
              text = { Text(preset.label) },
              onClick = {
                Engine.setTriggerPackage(preset.packageName)
                triggerExpanded = false
              },
          )
        }
      }
    }
    OutlinedTextField(
        value = state.triggerPackage,
        onValueChange = { Engine.setTriggerPackage(it.trim()) },
        label = { Text("Standby music app (package)") },
        supportingText = { Text("Spotify is com.spotify.music. Change with standby off.") },
        singleLine = true,
        enabled = !state.standby,
        modifier = Modifier.fillMaxWidth(),
    )
    var audioModeExpanded by remember { mutableStateOf(false) }
    Box {
      OutlinedButton(
          onClick = { audioModeExpanded = true },
          enabled = !state.running,
      ) {
        Text("Live audio: ${state.liveAudioMode.label}")
      }
      DropdownMenu(
          expanded = audioModeExpanded,
          onDismissRequest = { audioModeExpanded = false },
      ) {
        LiveAudioMode.entries.forEach { mode ->
          DropdownMenuItem(
              text = { Text(mode.label) },
              onClick = {
                Engine.setLiveAudioMode(mode)
                audioModeExpanded = false
              },
          )
        }
      }
    }
    Text(
        "Live voice only. 'Phone mic + Glasses speakers' avoids the Meta firmware bug where " +
            "Bluetooth call mic (HFP) drops the camera after 3–6 seconds, and plays Gemini in " +
            "your glasses over stereo A2DP. Try 'Glasses mic in-stream' to use the glasses mic " +
            "without HFP.",
        style = MaterialTheme.typography.bodySmall,
    )
    var qualityExpanded by remember { mutableStateOf(false) }
    Box {
      OutlinedButton(
          onClick = { qualityExpanded = true },
          enabled = !state.running,
      ) {
        Text("Camera quality: ${state.videoQuality.name}")
      }
      DropdownMenu(
          expanded = qualityExpanded,
          onDismissRequest = { qualityExpanded = false },
      ) {
        VideoQuality.entries.forEach { q ->
          DropdownMenuItem(
              text = { Text(q.name) },
              onClick = {
                Engine.setVideoQuality(q)
                qualityExpanded = false
              },
          )
        }
      }
    }
    SettingSwitch(
        title = "Glasses microphone (ChatGPT mode)",
        subtitle = "ChatGPT mode only. Turn off to use the phone microphone instead.",
        checked = state.glassesMic,
        enabled = !state.running,
        onChange = { Engine.setGlassesMic(it) },
    )
    SettingSwitch(
        title = "Interrupt by voice",
        subtitle =
            "Live voice only. Turn off if the model cuts itself off: " +
                "it then stops listening while it speaks.",
        checked = state.bargeIn,
        enabled = !state.running,
        onChange = { Engine.setBargeIn(it) },
    )
    SettingSwitch(
        title = "Photo instead of video frame",
        subtitle = "ChatGPT mode only. Sharper for small text, but slower.",
        checked = state.photoMode,
        enabled = !state.running,
        onChange = { Engine.setPhotoMode(it) },
    )
    OutlinedTextField(
        value = state.language,
        onValueChange = { Engine.setLanguage(it.trim()) },
        label = { Text("Speech language") },
        supportingText = {
          Text("ChatGPT mode only: language tag for recognition and voice, e.g. en-US, ru-RU.")
        },
        singleLine = true,
        enabled = !state.running,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = state.wakeWord,
        onValueChange = { Engine.setWakeWord(it) },
        label = { Text("Wake word (optional)") },
        supportingText = { Text("ChatGPT mode only: answer only phrases that contain this word.") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
  }
}

@Composable
private fun LogSection(state: UiState, onCopyLog: () -> Unit) {
  Section("Log") {
    TextButton(onClick = onCopyLog) { Text("Copy log") }
    Text(
        state.log.takeLast(60).joinToString("\n"),
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        lineHeight = 15.sp,
    )
  }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
  Card(modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(title, style = MaterialTheme.typography.titleMedium)
      content()
    }
  }
}

@Composable
private fun StatusLine(ok: Boolean, text: String) {
  Text(
      (if (ok) "✓ " else "○ ") + text,
      color = if (ok) Accent else MaterialTheme.colorScheme.onSurfaceVariant,
  )
}

@Composable
private fun SettingSwitch(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
  Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
      Text(title)
      Text(subtitle, style = MaterialTheme.typography.bodySmall)
    }
    Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
  }
}
