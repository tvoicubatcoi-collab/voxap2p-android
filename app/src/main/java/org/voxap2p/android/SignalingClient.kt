package org.voxap2p.android

import kotlinx.coroutines.*
import org.eclipse.paho.client.mqttv3.*
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import java.util.UUID

class SignalingClient(
    private val onStatus: (text: String, connected: Boolean) -> Unit,
    private val onMessage: (JSONObject) -> Unit
) {
    private val brokers = listOf(
        "wss://broker.emqx.io:8084/mqtt",
        "wss://broker.hivemq.com:8884/mqtt",
        "wss://test.mosquitto.org:8081"
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var client: MqttClient? = null
    private var topic: String = ""
    private var roomId: String = ""
    private var password: String = ""
    private var brokerIdx = 0
    @Volatile private var stopped = true

    fun connect(roomId: String, peerId: String, password: String) {
        disconnect()
        this.roomId = roomId
        this.password = password
        this.topic = RoomCrypto.topicForRoom(roomId)
        this.brokerIdx = 0
        this.stopped = false
        tryConnect(peerId)
    }

    private fun tryConnect(peerId: String) {
        scope.launch {
            if (stopped) return@launch
            val brokerUrl = brokers[brokerIdx % brokers.size]
            val host = brokerUrl.substringAfter("://").substringBefore(":")
            onStatus("Подключение к $host...", false)
            try {
                val clientId = "voxa_and_${peerId}_${UUID.randomUUID().toString().take(6)}"
                val c = MqttClient(brokerUrl, clientId, MemoryPersistence())
                val opts = MqttConnectOptions().apply {
                    isCleanSession = true
                    connectionTimeout = 8
                    keepAliveInterval = 30
                    isAutomaticReconnect = false
                }
                c.setCallback(object : MqttCallback {
                    override fun connectionLost(cause: Throwable?) {
                        if (!stopped) failover(peerId)
                    }
                    override fun messageArrived(t: String?, message: MqttMessage?) {
                        if (t != topic || message == null) return
                        val raw = message.payload.toString(Charsets.UTF_8)
                        RoomCrypto.decode(raw, roomId, password)?.let { onMessage(it) }
                    }
                    override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
                })
                c.connect(opts)
                if (stopped) {
                    runCatching { c.disconnectForcibly(300, 300); c.close(true) }
                    return@launch
                }
                c.subscribe(topic, 0)
                client = c
                onStatus("P2P готов ($host)", true)
            } catch (_: Exception) {
                if (!stopped) failover(peerId)
            }
        }
    }

    private fun failover(peerId: String) {
        scope.launch {
            closeCurrent()
            if (stopped) return@launch
            brokerIdx += 1
            onStatus("Переключение брокера...", false)
            delay(1500)
            tryConnect(peerId)
        }
    }

    fun publish(payload: JSONObject) {
        scope.launch {
            val c = client ?: return@launch
            if (!c.isConnected || topic.isEmpty()) return@launch
            runCatching {
                val encoded = RoomCrypto.encode(payload, roomId, password)
                c.publish(topic, MqttMessage(encoded.toByteArray(Charsets.UTF_8)).apply { qos = 0 })
            }
        }
    }

    private fun closeCurrent() {
        val c = client
        client = null
        if (c != null) {
            runCatching { c.disconnectForcibly(300, 300) }
            runCatching { c.close(true) }
        }
    }

    fun disconnect() {
        stopped = true
        scope.launch { closeCurrent() }
        onStatus("Отключено", false)
    }
}
