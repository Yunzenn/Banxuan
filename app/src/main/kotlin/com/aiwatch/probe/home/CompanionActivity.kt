package com.aiwatch.probe.home

import android.Manifest
import android.content.pm.PackageManager
import android.content.pm.ApplicationInfo
import android.app.Activity
import android.app.AlertDialog
import com.aiwatch.protocol.SessionPhase
import kotlinx.coroutines.delay
import android.content.Intent
import android.os.Bundle
import android.view.Window
import com.aiwatch.probe.ProbeApplication
import com.aiwatch.probe.character.AvatarProviders
import com.aiwatch.probe.character.CharacterProfile
import com.aiwatch.probe.conversation.ConversationController
import com.aiwatch.probe.conversation.ConversationState
import com.aiwatch.probe.conversation.MessageItem
import com.aiwatch.probe.product.SettingsActivity
import com.aiwatch.probe.voice.XiaozhiVoiceSession
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * P0-2A launcher: the wrist companion's Home, now driven by the real Xiaozhi voice session.
 *
 * Thin by design. It owns the profile, the [XiaozhiVoiceSession], and the wiring between that session and
 * [CompanionHomeView]. No conversation logic lives here:
 *
 *  - the four visible states come from the coordinator's conversation machine (`uiState`),
 *  - the transcript comes from STT and TTS text,
 *  - push-to-talk maps to begin/end capture,
 *  - barge-in is the coordinator's own interrupt ordering, not a rule re-implemented here.
 *
 * The scripted `ConversationController` remains reachable through [EXTRA_SCRIPTED_CONVERSATION] so the
 * P0-1 shell test stays deterministic and an endpoint-less build can still demonstrate the UI. The
 * default path is the real session.
 */
class CompanionActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var home: CompanionHomeView
    private val profile: CharacterProfile = CharacterProfile.developmentDefault()

    /** Production path. */
    private var voice: XiaozhiVoiceSession? = null

    /** Test double / no-endpoint demo, selected by [EXTRA_SCRIPTED_CONVERSATION]. */
    private var scripted: ConversationController? = null
    private var compactWindowMode: Boolean? = null
    private var endpointConfigured = false

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        super.onCreate(savedInstanceState)

        // Decor size is the actual window, including bars: using content height here would oscillate
        // across the threshold as bars appear/disappear. Re-evaluate on resize and after focus is
        // acquired/restored; Android can reset legacy system-UI flags during window transitions.
        window.decorView.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            applyCompactWindowPolicy(view)
        }
        // Apply the initial layout policy before content is measured; otherwise a compact
        // window can be permanently measured inside the visible system-bar insets.
        applyCompactWindowPolicy(window.decorView, force = true)

        home = CompanionHomeView(this)
        setContentView(home)
        home.bind(profile, AvatarProviders.forSource(profile.avatar))
        home.onSettingsClick = {
            startActivity(Intent(this@CompanionActivity, SettingsActivity::class.java))
        }

        if (intent.getBooleanExtra(EXTRA_SCRIPTED_CONVERSATION, false)) {
            startScriptedConversation()
        } else {
            startVoiceSession()
        }
    }

    private fun startVoiceSession() {
        val app = application as ProbeApplication
        // Empty until the customer deploys a reachable HTTPS bootstrap. The session logs and stays idle
        // rather than pretending to be connected; nothing is faked.
        val endpoint = runCatching { app.productStore.server().endpoint }.getOrDefault("")
        endpointConfigured = endpoint.isNotBlank()
        val session = XiaozhiVoiceSession(app, endpoint)
        voice = session

        home.onPushToTalkStart = {
            when {
                !endpointConfigured -> showVoiceSetup()
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE_REQUEST)
                session.state.value.phase != SessionPhase.READY ->
                    home.renderVoiceStatus("语音服务暂不可用，请稍后重试")
                else -> session.onCaptureStarted()
            }
        }
        home.onPushToTalkEnd = { session.onCaptureReleased() }


        scope.launch {
            session.state.collect { snapshot ->
                val message = if (!endpointConfigured) "语音服务暂不可用，请在设置中配置服务" else when (snapshot.phase) {
                    SessionPhase.READY -> when (snapshot.conversation) {
                        com.aiwatch.protocol.ConversationState.LISTENING,
                        com.aiwatch.protocol.ConversationState.INTERRUPTING -> "正在聆听"
                        com.aiwatch.protocol.ConversationState.THINKING -> "思考中"
                        com.aiwatch.protocol.ConversationState.SPEAKING -> "说话中"
                        com.aiwatch.protocol.ConversationState.IDLE -> "语音已连接，按住说话"
                    }
                    SessionPhase.ERROR, SessionPhase.AUTH_REQUIRED -> "语音服务暂不可用，请检查设置"
                    SessionPhase.RETRY_WAIT -> "连接失败，正在重试…"
                    SessionPhase.ACTIVATING -> "语音服务需要激活"
                    SessionPhase.STOPPED -> "语音服务暂不可用"
                    else -> "正在连接语音服务…"
                }
                home.renderVoiceStatus(if (session.audioError != null)
                    "语音暂不可用，请检查麦克风权限或重新打开应用" else message)
            }
        }
        scope.launch { session.uiState.collect { home.renderState(it) } }
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            home.setOnLongClickListener { showVoiceDebug(session); true }
        }
        scope.launch { session.transcript.collect { home.renderMessages(it) } }

        session.connect()
    }

    private fun showVoiceSetup() {
        home.renderVoiceStatus("语音服务暂不可用，请在设置中配置服务")
        AlertDialog.Builder(this).setMessage("请先在设置中填写语音服务地址。")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("打开设置") { _, _ ->
                startActivity(Intent(this, SettingsActivity::class.java))
            }.show()
    }

    private fun showVoiceDebug(session: XiaozhiVoiceSession) {
        val text = android.widget.TextView(this).apply { setPadding(24, 16, 24, 16) }
        val dialog = AlertDialog.Builder(this).setTitle("语音链路 Debug").setView(text)
            .setPositiveButton(android.R.string.ok, null).create()
        dialog.show()
        scope.launch {
            while (dialog.isShowing) {
                val snapshot = session.state.value
                text.text = "连接：${snapshot.phase}\n会话：${snapshot.conversation}\n上行帧：${session.txPackets.get()}\n下行帧：${session.rxPackets.get()}"
                delay(300)
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MICROPHONE_REQUEST) {
            home.renderVoiceStatus(if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
                "麦克风已授权，请再次按住说话" else "需要麦克风权限才能说话")
        }
    }

    private fun startScriptedConversation() {
        val controller = ConversationController(object : ConversationController.Listener {
            override fun onMessagesChanged(messages: List<MessageItem>) = home.renderMessages(messages)

            override fun onStateChanged(state: ConversationState) = home.renderState(state)
        })
        scripted = controller
        home.onPushToTalkStart = { controller.onPushToTalkPressed() }
        home.onPushToTalkEnd = { controller.onPushToTalkReleased() }
        controller.seedGreeting()
    }

    override fun onPause() {
        // Never record in the background. The real session stays connected; only capture stops.
        voice?.stopTalking()
        scripted?.cancel()
        home.detach()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.decorView.post { applyCompactWindowPolicy(window.decorView, force = true) }
    }

    private fun applyCompactWindowPolicy(view: android.view.View, force: Boolean = false) {
        val heightDp = if (view.height > 0) view.height / resources.displayMetrics.density
            else resources.configuration.screenHeightDp.toFloat()
        val compact = heightDp <= 300
        if (!force && compactWindowMode == compact) return
        compactWindowMode = compact

        // Use AndroidX's cross-version controller instead of maintaining legacy system-UI flags.
        // Transient bars remain available by swipe, while compact layouts reclaim the full window.
        val controller = WindowCompat.getInsetsController(window, view)
        controller.systemBarsBehavior =
            androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        WindowCompat.setDecorFitsSystemWindows(window, !compact)
        if (compact) controller.hide(WindowInsetsCompat.Type.systemBars())
        else controller.show(WindowInsetsCompat.Type.systemBars())
    }

    override fun onDestroy() {
        scope.cancel()
        voice?.close()
        voice = null
        super.onDestroy()
    }

    /** For the P0-1 instrumentation assertions; reports whichever path is active. */
    val conversationState: ConversationState
        get() = scripted?.state ?: voice?.uiState?.value ?: ConversationState.IDLE

    val conversationMessages: List<MessageItem>
        get() = scripted?.messages ?: voice?.transcript?.value ?: emptyList()

    companion object {
        private const val MICROPHONE_REQUEST = 82
        /**
         * Runs the scripted conversation instead of the real session. The P0-1 shell test uses it so
         * layout and state rendering can be asserted deterministically; it is also the only way to demo
         * Home before a bootstrap endpoint exists.
         */
        const val EXTRA_SCRIPTED_CONVERSATION = "com.aiwatch.probe.SCRIPTED_CONVERSATION"
    }
}
