package org.voxap2p.android

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class VoxaWebRtcManager(
    private val context: Context,
    private val eglBase: EglBase,
    private val videoSink: VideoSink,
    private val onPeersChanged: (List<String>) -> Unit,
    private val onChat: (author: String, text: String, system: Boolean) -> Unit,
    private val onStreamInfo: (String) -> Unit
) {
    val localPeerId: String = "p_${UUID.randomUUID().toString().take(8)}"
    var localNick: String = "AndroidUser"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val screenAudioBridge = ScreenAudioBridge()

    private val factory: PeerConnectionFactory
    private val localAudioSource: AudioSource
    private val localAudioTrack: AudioTrack
    private val micStreamId = "mic_$localPeerId"

    private var screenCapturer: ScreenCapturerAndroid? = null
    private var screenTextureHelper: SurfaceTextureHelper? = null
    private var screenVideoSource: VideoSource? = null
    private var localScreenTrack: VideoTrack? = null
    private var screenStreamId: String? = null

    private var sendSignalFn: ((JSONObject) -> Unit)? = null
    private val peers = ConcurrentHashMap<String, PeerEntry>()

    data class PeerEntry(
        val id: String,
        var nick: String,
        val pc: PeerConnection,
        val polite: Boolean,
        var dc: DataChannel? = null,
        var makingOffer: Boolean = false,
        var ignoreOffer: Boolean = false,
        var screenSender: RtpSender? = null,
        var remoteVideoTrack: VideoTrack? = null
    )

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .createInitializationOptions()
        )
        val adm = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()

        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .createPeerConnectionFactory()

        adm.release()

        localAudioSource = factory.createAudioSource(MediaConstraints())
        localAudioTrack = factory.createAudioTrack("voxa_mic_$localPeerId", localAudioSource)
        localAudioTrack.setEnabled(true)

        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.isSpeakerphoneOn = true
    }

    fun attachSignalSender(sender: (JSONObject) -> Unit) {
        sendSignalFn = sender
    }

    fun setMuted(muted: Boolean) {
        localAudioTrack.setEnabled(!muted)
    }

    fun setSpeakerphone(enabled: Boolean) {
        audioManager.isSpeakerphoneOn = enabled
    }

    fun announceHello() {
        sendSignal(JSONObject().put("type", "hello").put("meta", localMeta()))
    }

    private fun localMeta(): JSONObject = JSONObject()
        .put("micStreamId", micStreamId)
        .put("screenStreamId", screenStreamId ?: JSONObject.NULL)

    private fun sendSignal(payload: JSONObject) {
        payload.put("from", localPeerId).put("nick", localNick)
        sendSignalFn?.invoke(payload)
    }

    fun handleSignal(msg: JSONObject) {
        val from = msg.optString("from", "")
        if (from.isEmpty() || from == localPeerId) return
        val to = msg.optString("to", "")
        if (to.isNotEmpty() && to != localPeerId) return
        val nick = msg.optString("nick", from)

        when (msg.optString("type")) {
            "hello" -> {
                val isNew = !peers.containsKey(from)
                val peer = ensurePeer(from, nick)
                if (isNew) {
                    onChat("", "${peer.nick} подключился", true)
                    sendSignal(JSONObject().put("type", "hello-ack").put("to", from).put("meta", localMeta()))
                }
            }
            "hello-ack" -> {
                val isNew = !peers.containsKey(from)
                val peer = ensurePeer(from, nick)
                if (isNew) onChat("", "${peer.nick} в канале", true)
            }
            "bye" -> removePeer(from, true)
            "screen-stop" -> {
                peers[from]?.let { p ->
                    p.remoteVideoTrack?.removeSink(videoSink)
                    p.remoteVideoTrack = null
                    onStreamInfo("Стрим завершён")
                }
            }
            "desc" -> {
                val descObj = msg.optJSONObject("description") ?: return
                val typeStr = descObj.optString("type")
                val sdp = descObj.optString("sdp")
                val type = SessionDescription.Type.fromCanonicalForm(typeStr)
                val peer = ensurePeer(from, nick)
                val pc = peer.pc

                val collision = type == SessionDescription.Type.OFFER &&
                    (peer.makingOffer || pc.signalingState() != PeerConnection.SignalingState.STABLE)
                peer.ignoreOffer = !peer.polite && collision
                if (peer.ignoreOffer) return

                pc.setRemoteDescription(SimpleSdpObserver(onSetOk = {
                    if (type == SessionDescription.Type.OFFER) {
                        pc.createAnswer(SimpleSdpObserver(onCreateOk = { answer ->
                            pc.setLocalDescription(SimpleSdpObserver(onSetOk = {
                                sendSignal(
                                    JSONObject()
                                        .put("type", "desc")
                                        .put("to", from)
                                        .put("description", JSONObject()
                                            .put("type", answer.type.canonicalForm())
                                            .put("sdp", answer.description))
                                )
                            }), answer)
                        }), MediaConstraints())
                    }
                }), SessionDescription(type, sdp))
            }
            "ice" -> {
                val cand = msg.optJSONObject("candidate") ?: return
                val peer = ensurePeer(from, nick)
                if (peer.ignoreOffer) return
                val sdpMid = cand.optString("sdpMid", "")
                val sdpMLineIndex = cand.optInt("sdpMLineIndex", 0)
                val candidateStr = cand.optString("candidate", "")
                if (candidateStr.isNotEmpty()) {
                    peer.pc.addIceCandidate(IceCandidate(sdpMid, sdpMLineIndex, candidateStr))
                }
            }
        }
    }

    private fun ensurePeer(remoteId: String, remoteNick: String): PeerEntry {
        peers[remoteId]?.let {
            if (remoteNick.isNotEmpty()) it.nick = remoteNick
            return it
        }

        val polite = localPeerId < remoteId
        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:global.stun.twilio.com:3478").createIceServer()
        )
        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            iceCandidatePoolSize = 4
        }

        var entryRef: PeerEntry? = null
        val pc = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) = Unit
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                if (s == PeerConnection.IceConnectionState.FAILED || s == PeerConnection.IceConnectionState.CLOSED) {
                    removePeer(remoteId, true)
                }
            }
            override fun onIceConnectionReceivingChange(b: Boolean) = Unit
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) = Unit
            override fun onIceCandidate(c: IceCandidate?) {
                if (c == null) return
                val candObj = JSONObject()
                    .put("sdpMid", c.sdpMid)
                    .put("sdpMLineIndex", c.sdpMLineIndex)
                    .put("candidate", c.sdp)
                sendSignal(JSONObject().put("type", "ice").put("to", remoteId).put("candidate", candObj))
            }
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) = Unit
            override fun onAddStream(s: MediaStream?) = Unit
            override fun onRemoveStream(s: MediaStream?) = Unit
            override fun onDataChannel(dc: DataChannel?) {
                val e = entryRef ?: return
                if (dc != null) bindDataChannel(e, dc)
            }
            override fun onRenegotiationNeeded() {
                val e = entryRef ?: return
                e.makingOffer = true
                sendSignal(JSONObject().put("type", "media-meta").put("to", remoteId).put("meta", localMeta()))
                e.pc.createOffer(SimpleSdpObserver(onCreateOk = { offer ->
                    e.pc.setLocalDescription(SimpleSdpObserver(onSetOk = {
                        e.makingOffer = false
                        sendSignal(
                            JSONObject()
                                .put("type", "desc")
                                .put("to", remoteId)
                                .put("description", JSONObject()
                                    .put("type", offer.type.canonicalForm())
                                    .put("sdp", offer.description))
                        )
                    }, onErr = { e.makingOffer = false }), offer)
                }, onErr = { e.makingOffer = false }), MediaConstraints())
            }
            override fun onAddTrack(r: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
            override fun onTrack(transceiver: RtpTransceiver?) {
                val track = transceiver?.receiver?.track() ?: return
                if (track is VideoTrack) {
                    val e = entryRef ?: return
                    e.remoteVideoTrack?.removeSink(videoSink)
                    e.remoteVideoTrack = track
                    track.setEnabled(true)
                    track.addSink(videoSink)
                    onStreamInfo("LIVE: ${e.nick}")
                }
            }
        }) ?: error("Failed to create PeerConnection")

        val entry = PeerEntry(remoteId, remoteNick, pc, polite)
        entryRef = entry
        peers[remoteId] = entry

        pc.addTrack(localAudioTrack, listOf(micStreamId))
        localScreenTrack?.let { vt ->
            entry.screenSender = pc.addTrack(vt, listOf(screenStreamId ?: "screen_$localPeerId"))
        }

        if (!polite) {
            val dc = pc.createDataChannel("voxa-chat", DataChannel.Init().apply { ordered = true })
            bindDataChannel(entry, dc)
        }

        notifyPeers()
        return entry
    }

    private fun bindDataChannel(peer: PeerEntry, dc: DataChannel) {
        peer.dc = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() = Unit
            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null) return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                if (buffer.binary) {
                    screenAudioBridge.playRemotePcm(bytes)
                    return
                }
                runCatching {
                    val msg = JSONObject(bytes.toString(Charsets.UTF_8))
                    if (msg.optString("type") == "chat") {
                        val text = msg.optString("text", "")
                        if (text.isNotEmpty()) onChat(peer.nick, text, false)
                    } else if (msg.optString("type") == "screen-stop") {
                        peer.remoteVideoTrack?.removeSink(videoSink)
                        peer.remoteVideoTrack = null
                        onStreamInfo("Стрим завершён")
                    }
                }
            }
        })
    }

    fun sendChat(text: String) {
        val payload = JSONObject()
            .put("type", "chat")
            .put("text", text)
            .put("ts", System.currentTimeMillis())
            .toString()
            .toByteArray(Charsets.UTF_8)
        peers.values.forEach { p ->
            if (p.dc?.state() == DataChannel.State.OPEN) {
                p.dc?.send(DataChannel.Buffer(ByteBuffer.wrap(payload), false))
            }
        }
    }

    fun startScreenShare(permissionData: Intent) {
        stopScreenShare()
        screenStreamId = "screen_${UUID.randomUUID().toString().take(8)}"
        val helper = SurfaceTextureHelper.create("VoxaScreenThread", eglBase.eglBaseContext)
        screenTextureHelper = helper
        val source = factory.createVideoSource(true)
        screenVideoSource = source

        val capturer = ScreenCapturerAndroid(permissionData, object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopScreenShare() }
            }
        })
        screenCapturer = capturer
        capturer.initialize(helper, context, source.capturerObserver)
        capturer.startCapture(1280, 720, 30)

        val videoTrack = factory.createVideoTrack("voxa_screen_$localPeerId", source)
        videoTrack.setEnabled(true)
        videoTrack.addSink(videoSink)
        localScreenTrack = videoTrack

        mainHandler.postDelayed({
            capturer.mediaProjection?.let { proj ->
                screenAudioBridge.startCapture(proj) { pcm ->
                    peers.values.forEach { p ->
                        val dc = p.dc
                        if (dc != null && dc.state() == DataChannel.State.OPEN && dc.bufferedAmount() < 65_536) {
                            dc.send(DataChannel.Buffer(ByteBuffer.wrap(pcm), true))
                        }
                    }
                }
            }
        }, 400)

        sendSignal(JSONObject().put("type", "media-meta").put("meta", localMeta()))
        peers.values.forEach { p ->
            p.screenSender = p.pc.addTrack(videoTrack, listOf(screenStreamId!!))
        }
        onStreamInfo("LIVE: Ваш экран (звук приложений без голосов)")
    }

    fun stopScreenShare() {
        screenAudioBridge.stopCapture()
        localScreenTrack?.removeSink(videoSink)
        peers.values.forEach { p ->
            p.screenSender?.let { runCatching { p.pc.removeTrack(it) } }
            p.screenSender = null
        }
        if (localScreenTrack != null) {
            sendSignal(JSONObject().put("type", "screen-stop"))
        }
        runCatching { screenCapturer?.stopCapture() }
        runCatching { screenCapturer?.dispose() }
        screenCapturer = null
        runCatching { localScreenTrack?.dispose() }
        localScreenTrack = null
        runCatching { screenVideoSource?.dispose() }
        screenVideoSource = null
        runCatching { screenTextureHelper?.dispose() }
        screenTextureHelper = null
        screenStreamId = null
        onStreamInfo("Стрим не активен")
    }

    fun isScreenSharing(): Boolean = localScreenTrack != null

    private fun removePeer(remoteId: String, notify: Boolean) {
        val peer = peers.remove(remoteId) ?: return
        peer.remoteVideoTrack?.removeSink(videoSink)
        runCatching { peer.dc?.close() }
        runCatching { peer.pc.close() }
        if (notify) onChat("", "${peer.nick} вышел", true)
        notifyPeers()
    }

    private fun notifyPeers() {
        val names = listOf("$localNick (Вы)") + peers.values.map { it.nick }
        onPeersChanged(names)
    }

    fun leaveAll() {
        stopScreenShare()
        sendSignal(JSONObject().put("type", "bye"))
        peers.keys.toList().forEach { removePeer(it, false) }
        notifyPeers()
    }

    fun release() {
        leaveAll()
        screenAudioBridge.release()
        runCatching { localAudioTrack.dispose() }
        runCatching { localAudioSource.dispose() }
        runCatching { factory.dispose() }
    }

    private class SimpleSdpObserver(
        private val onCreateOk: ((SessionDescription) -> Unit)? = null,
        private val onSetOk: (() -> Unit)? = null,
        private val onErr: ((String) -> Unit)? = null
    ) : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription?) { if (desc != null) onCreateOk?.invoke(desc) }
        override fun onSetSuccess() { onSetOk?.invoke() }
        override fun onCreateFailure(err: String?) { onErr?.invoke(err ?: "sdp create error") }
        override fun onSetFailure(err: String?) { onErr?.invoke(err ?: "sdp set error") }
    }
}
