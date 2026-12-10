package org.voxap2p.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var nickEdit: EditText
    private lateinit var roomEdit: EditText
    private lateinit var passEdit: EditText
    private lateinit var joinBtn: Button
    private lateinit var leaveBtn: Button
    private lateinit var muteBtn: Button
    private lateinit var speakerBtn: Button
    private lateinit var screenBtn: Button
    private lateinit var streamLabel: TextView
    private lateinit var stageVideo: SurfaceViewRenderer
    private lateinit var peersText: TextView
    private lateinit var chatLog: TextView
    private lateinit var chatScroll: ScrollView
    private lateinit var chatEdit: EditText
    private lateinit var sendChatBtn: Button

    private lateinit var eglBase: EglBase
    private lateinit var webrtc: VoxaWebRtcManager
    private lateinit var signaling: SignalingClient

    private var muted = false
    private var speakerOn = true
    private var inRoom = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val hasMic = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            joinRoomNow()
        } else {
            Toast.makeText(this, "Нужно разрешение на микрофон", Toast.LENGTH_SHORT).show()
        }
    }

    private val screenLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (res.resultCode == Activity.RESULT_OK && data != null) {
            VoxaForegroundService.onScreenServiceReady = {
                runOnUiThread {
                    webrtc.startScreenShare(data)
                    screenBtn.text = "Стоп стрим"
                }
            }
            val svc = Intent(this, VoxaForegroundService::class.java).apply {
                action = VoxaForegroundService.ACTION_START_SCREEN
            }
            ContextCompat.startForegroundService(this, svc)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        nickEdit = findViewById(R.id.nickEdit)
        roomEdit = findViewById(R.id.roomEdit)
        passEdit = findViewById(R.id.passEdit)
        joinBtn = findViewById(R.id.joinBtn)
        leaveBtn = findViewById(R.id.leaveBtn)
        muteBtn = findViewById(R.id.muteBtn)
        speakerBtn = findViewById(R.id.speakerBtn)
        screenBtn = findViewById(R.id.screenBtn)
        streamLabel = findViewById(R.id.streamLabel)
        stageVideo = findViewById(R.id.stageVideo)
        peersText = findViewById(R.id.peersText)
        chatLog = findViewById(R.id.chatLog)
        chatScroll = findViewById(R.id.chatScroll)
        chatEdit = findViewById(R.id.chatEdit)
        sendChatBtn = findViewById(R.id.sendChatBtn)

        eglBase = EglBase.create()
        stageVideo.init(eglBase.eglBaseContext, null)
        stageVideo.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        stageVideo.setEnableHardwareScaler(true)

        webrtc = VoxaWebRtcManager(
            context = this,
            eglBase = eglBase,
            videoSink = stageVideo,
            onPeersChanged = { list ->
                runOnUiThread { peersText.text = "Участники (${list.size}): ${list.joinToString(", ")}" }
            },
            onChat = { author, text, system ->
                runOnUiThread { appendChat(if (system) "• $text" else "$author: $text") }
            },
            onStreamInfo = { info ->
                runOnUiThread {
                    streamLabel.text = info
                    if (!webrtc.isScreenSharing()) screenBtn.text = "Стрим"
                }
            }
        )

        signaling = SignalingClient(
            onStatus = { text, connected ->
                runOnUiThread {
                    statusText.text = text
                    if (connected && inRoom) webrtc.announceHello()
                }
            },
            onMessage = { msg -> webrtc.handleSignal(msg) }
        )
        webrtc.attachSignalSender { signaling.publish(it) }

        joinBtn.setOnClickListener { requestPermissionsAndJoin() }
        leaveBtn.setOnClickListener { leaveRoom() }

        muteBtn.setOnClickListener {
            muted = !muted
            webrtc.setMuted(muted)
            muteBtn.text = if (muted) "Мик ВЫКЛ" else "Микрофон"
        }

        speakerBtn.setOnClickListener {
            speakerOn = !speakerOn
            webrtc.setSpeakerphone(speakerOn)
            speakerBtn.text = if (speakerOn) "Динамик" else "Разговорн."
        }

        screenBtn.setOnClickListener {
            if (webrtc.isScreenSharing()) {
                webrtc.stopScreenShare()
                screenBtn.text = "Стрим"
            } else {
                val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }

        sendChatBtn.setOnClickListener {
            val text = chatEdit.text.toString().trim()
            if (text.isNotEmpty()) {
                appendChat("${webrtc.localNick} (Вы): $text")
                webrtc.sendChat(text)
                chatEdit.text.clear()
            }
        }
    }

    private fun requestPermissionsAndJoin() {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) joinRoomNow() else permLauncher.launch(missing.toTypedArray())
    }

    private fun joinRoomNow() {
        val nick = nickEdit.text.toString().trim().ifEmpty { "AndroidUser" }
        val room = roomEdit.text.toString().trim().ifEmpty { "drift-8859" }
        val pass = passEdit.text.toString()

        webrtc.localNick = nick
        inRoom = true
        joinBtn.isEnabled = false
        leaveBtn.isEnabled = true
        screenBtn.isEnabled = true

        val svc = Intent(this, VoxaForegroundService::class.java).apply {
            action = VoxaForegroundService.ACTION_START_CALL
        }
        ContextCompat.startForegroundService(this, svc)

        signaling.connect(room, webrtc.localPeerId, pass)
        appendChat("• Вход в комнату #$room")
    }

    private fun leaveRoom() {
        inRoom = false
        webrtc.leaveAll()
        signaling.disconnect()
        val svc = Intent(this, VoxaForegroundService::class.java).apply {
            action = VoxaForegroundService.ACTION_STOP
        }
        startService(svc)
        joinBtn.isEnabled = true
        leaveBtn.isEnabled = false
        screenBtn.isEnabled = false
        screenBtn.text = "Стрим"
        appendChat("• Вы вышли из канала")
    }

    private fun appendChat(line: String) {
        chatLog.append("$line\n")
        chatScroll.post { chatScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (inRoom) leaveRoom()
        webrtc.release()
        stageVideo.release()
        eglBase.release()
    }
}
