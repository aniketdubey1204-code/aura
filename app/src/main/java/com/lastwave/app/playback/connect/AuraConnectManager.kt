package com.lastwave.app.playback.connect

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.lastwave.app.playback.MusicPlayer
import com.lastwave.app.playback.PlayableTrack
import dagger.hilt.android.qualifiers.ApplicationContext
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.nio.charset.StandardCharsets
import javax.inject.Inject
import javax.inject.Singleton

data class AuraConnectPeer(
    val id: String,
    val name: String,
    val type: String,
    val outputRoute: String,
    val ip: String,
    val port: Int,
    val isPlaying: Boolean,
    val currentTrackTitle: String?,
    val currentTrackArtist: String?,
    val lastSeenMs: Long,
)

/**
 * Local-Wi-Fi continuity and queue handoff service between Aura Mobile and Aura Desktop.
 * Discovers peers over UDP (8766), serves live state + queue over HTTP (8765), and supports
 * bidirectional mid-song queue + position handoff.
 */
@Singleton
class AuraConnectManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val musicPlayer: MusicPlayer,
) {
    companion object {
        private const val TAG = "AuraConnect"
        const val CONNECT_HTTP_PORT = 8765
        const val CONNECT_UDP_PORT = 8766
        private const val MAX_HANDOFF_QUEUE_ITEMS = 100
        private const val PEER_STALE_MS = 15_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var httpServer: ConnectHttpServer? = null
    private var udpListenJob: Job? = null
    private var heartbeatJob: Job? = null

    private val _peers = MutableStateFlow<List<AuraConnectPeer>>(emptyList())
    val peers: StateFlow<List<AuraConnectPeer>> = _peers.asStateFlow()

    private val deviceId: String by lazy {
        try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
                ?: Build.MODEL.replace(" ", "-").lowercase()
        } catch (_: Exception) {
            Build.MODEL.replace(" ", "-").lowercase()
        }
    }

    private val deviceName: String
        get() = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}".trim()

    fun start() {
        startHttpServer()
        startUdpListener()
        startHeartbeatLoop()
    }

    fun stop() {
        httpServer?.stop()
        httpServer = null
        udpListenJob?.cancel()
        udpListenJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    fun refreshDiscovery() {
        scope.launch {
            sendUdpBroadcast(
                JSONObject()
                    .put("type", "aura_discover")
                    .put("deviceId", deviceId)
                    .put("deviceName", deviceName)
                    .put("deviceType", "phone")
                    .put("httpPort", CONNECT_HTTP_PORT)
                    .toString(),
            )
            pruneStalePeers()
        }
    }

    suspend fun handoffToPeer(peer: AuraConnectPeer): Boolean = withContext(Dispatchers.IO) {
        val state = musicPlayer.state.value
        val rawQueue = if (state.queue.isNotEmpty()) state.queue else listOfNotNull(state.current)
        if (rawQueue.isEmpty()) return@withContext false

        val (windowedQueue, relativeIndex) = sliceQueueWindow(rawQueue, state.currentIndex)
        val posMs = withContext(Dispatchers.Main) { musicPlayer.currentPositionMs() }

        val payload = JSONObject()
            .put("action", "handoff_queue")
            .put("currentIndex", relativeIndex)
            .put("positionMs", posMs)
            .put("isPlaying", state.isPlaying)
            .put("sourceLabel", "Handoff from $deviceName")
            .put("tracks", encodeTracksJson(windowedQueue))

        val ok = postJsonAction(peer.ip, peer.port, payload)
        if (ok) {
            withContext(Dispatchers.Main) { musicPlayer.pause() }
        }
        ok
    }

    suspend fun pullFromPeer(peer: AuraConnectPeer): Boolean = withContext(Dispatchers.IO) {
        val stateJson = fetchJsonState(peer.ip, peer.port) ?: return@withContext false
        val playback = stateJson.optJSONObject("playback") ?: return@withContext false
        val queueArray = playback.optJSONArray("queue")
        val tracks = if (queueArray != null && queueArray.length() > 0) {
            decodeTracksJson(queueArray)
        } else {
            playback.optJSONObject("track")?.let { listOfNotNull(decodeTrackJson(it)) }.orEmpty()
        }
        if (tracks.isEmpty()) return@withContext false

        val startIndex = playback.optInt("currentIndex", 0).coerceIn(tracks.indices)
        val posMs = playback.optLong("positionMs", 0L).coerceAtLeast(0L)
        val isPlaying = playback.optBoolean("isPlaying", true)

        withContext(Dispatchers.Main) {
            musicPlayer.handoffQueue(
                tracks = tracks,
                startIndex = startIndex,
                startPositionMs = posMs,
                autoPlay = isPlaying,
                sourceLabel = "Handoff from ${peer.name}",
            )
        }
        postJsonAction(peer.ip, peer.port, JSONObject().put("action", "pause"))
        true
    }

    private fun startHttpServer() {
        if (httpServer != null) return
        try {
            val server = ConnectHttpServer(CONNECT_HTTP_PORT)
            server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            httpServer = server
            Log.i(TAG, "Aura Connect HTTP server listening on port $CONNECT_HTTP_PORT")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Aura Connect HTTP server: ${e.message}", e)
        }
    }

    private fun startUdpListener() {
        udpListenJob?.cancel()
        udpListenJob = scope.launch {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(CONNECT_UDP_PORT))
                    broadcast = true
                }
                val buffer = ByteArray(8192)
                while (isActive) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                        val text = String(packet.data, 0, packet.length, StandardCharsets.UTF_8).trim()
                        if (!text.startsWith("{")) continue
                        val json = runCatching { JSONObject(text) }.getOrNull() ?: continue
                        val msgType = json.optString("type", "")
                        if (msgType == "aura_discover" || text.contains("aura_ping")) {
                            val senderId = json.optString("deviceId", "")
                            if (senderId == deviceId) continue
                            val stateJson = buildStateJson(includeQueue = false).toString()
                            val responseBytes = stateJson.toByteArray(StandardCharsets.UTF_8)
                            val replyPacket = DatagramPacket(
                                responseBytes,
                                responseBytes.size,
                                packet.address,
                                packet.port,
                            )
                            socket.send(replyPacket)
                        } else if (msgType == "aura_presence" || msgType == "aura_state") {
                            handlePeerBeacon(json, packet.address.hostAddress ?: continue)
                        }
                    } catch (_: Exception) {
                        if (!isActive) break
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "UDP discovery listener error: ${e.message}")
            } finally {
                socket?.close()
            }
        }
    }

    private fun handlePeerBeacon(json: JSONObject, senderIp: String) {
        val devObj = json.optJSONObject("device")
        val peerId = devObj?.optString("id")?.takeIf { it.isNotBlank() }
            ?: json.optString("deviceId", "").takeIf { it.isNotBlank() }
            ?: return
        if (peerId == deviceId) return

        val peerName = devObj?.optString("name")?.takeIf { it.isNotBlank() }
            ?: json.optString("deviceName", "Aura Device")
        val peerType = devObj?.optString("type")?.takeIf { it.isNotBlank() }
            ?: json.optString("deviceType", "desktop")
        val outputRoute = devObj?.optString("outputRoute")?.takeIf { it.isNotBlank() }
            ?: json.optString("outputRoute", "Speakers")
        val port = devObj?.optInt("httpPort", CONNECT_HTTP_PORT)
            ?: json.optInt("httpPort", CONNECT_HTTP_PORT)

        val playback = json.optJSONObject("playback")
        val isPlaying = playback?.optBoolean("isPlaying", false) ?: json.optBoolean("isPlaying", false)
        val trackObj = playback?.optJSONObject("track")
        val trackTitle = trackObj?.optString("title")?.takeIf { it.isNotBlank() }
        val trackArtist = trackObj?.optString("artist")?.takeIf { it.isNotBlank() }

        val peer = AuraConnectPeer(
            id = peerId,
            name = peerName,
            type = peerType,
            outputRoute = outputRoute,
            ip = senderIp,
            port = port,
            isPlaying = isPlaying,
            currentTrackTitle = trackTitle,
            currentTrackArtist = trackArtist,
            lastSeenMs = System.currentTimeMillis(),
        )
        val updated = _peers.value.toMutableList()
        val idx = updated.indexOfFirst { it.id == peer.id || it.ip == peer.ip }
        if (idx >= 0) updated[idx] = peer else updated.add(peer)
        _peers.value = updated
    }

    private fun pruneStalePeers() {
        val now = System.currentTimeMillis()
        val fresh = _peers.value.filter { now - it.lastSeenMs < PEER_STALE_MS }
        if (fresh.size != _peers.value.size) {
            _peers.value = fresh
        }
    }

    private fun sendUdpBroadcast(payload: String) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply { broadcast = true }
            val bytes = payload.toByteArray(StandardCharsets.UTF_8)
            val packet = DatagramPacket(bytes, bytes.size, InetAddress.getByName("255.255.255.255"), CONNECT_UDP_PORT)
            socket.send(packet)
        } catch (_: Exception) {
        } finally {
            socket?.close()
        }
    }

    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            val socket = try {
                DatagramSocket().apply { broadcast = true }
            } catch (_: Exception) {
                null
            } ?: return@launch

            try {
                val broadcastAddress = InetAddress.getByName("255.255.255.255")
                while (isActive) {
                    pruneStalePeers()
                    val state = musicPlayer.state.value
                    if (state.isPlaying || state.current != null) {
                        try {
                            val stateJson = buildStateJson(includeQueue = false).toString()
                            val data = stateJson.toByteArray(StandardCharsets.UTF_8)
                            val packet = DatagramPacket(data, data.size, broadcastAddress, CONNECT_UDP_PORT)
                            socket.send(packet)
                        } catch (_: Exception) {}
                    }
                    delay(3000L)
                }
            } finally {
                socket.close()
            }
        }
    }

    private fun detectAudioOutputRoute(): String {
        val audioManager = context.getSystemService(AudioManager::class.java) ?: return "Phone speaker"
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        fun rank(type: Int): Int = when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> 0
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> 1
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> 2
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 3
            else -> 9
        }
        val best = devices.filter { rank(it.type) < 9 }.minByOrNull { rank(it.type) } ?: return "Phone speaker"
        val prodName = best.productName?.toString()?.trim().orEmpty()
        return when (rank(best.type)) {
            0 -> if (prodName.isNotBlank()) "Bluetooth: $prodName" else "Bluetooth Speaker"
            1 -> if (prodName.isNotBlank()) "USB: $prodName" else "USB Audio"
            2 -> if (prodName.isNotBlank()) prodName else "Wired Headphones"
            else -> "Phone speaker"
        }
    }

    private fun getVolumeFraction(): Double {
        return try {
            val audioManager = context.getSystemService(AudioManager::class.java) ?: return 1.0
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val curr = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (max > 0) curr.toDouble() / max.toDouble() else 1.0
        } catch (_: Exception) {
            1.0
        }
    }

    private fun setVolumeFraction(fraction: Double) {
        try {
            val audioManager = context.getSystemService(AudioManager::class.java) ?: return
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val target = (fraction.coerceIn(0.0, 1.0) * max).toInt()
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to set volume: ${e.message}")
        }
    }

    fun buildStateJson(includeQueue: Boolean = true): JSONObject {
        val state = musicPlayer.state.value
        val track = state.current
        val outputRoute = detectAudioOutputRoute()
        val volume = getVolumeFraction()
        val pos = musicPlayer.currentPositionMs()

        val json = JSONObject()
        json.put("type", "aura_state")
        json.put("status", "ok")

        val deviceObj = JSONObject()
        deviceObj.put("id", deviceId)
        deviceObj.put("name", deviceName)
        deviceObj.put("type", "phone")
        deviceObj.put("outputRoute", outputRoute)
        deviceObj.put("httpPort", CONNECT_HTTP_PORT)
        json.put("device", deviceObj)

        val playbackObj = JSONObject()
        playbackObj.put("isPlaying", state.isPlaying)
        playbackObj.put("positionMs", pos)
        playbackObj.put("durationMs", state.durationMs ?: 0L)
        playbackObj.put("volume", volume)
        playbackObj.put("sourceLabel", state.sourceLabel)

        if (track != null) {
            playbackObj.put("track", encodeTrackJson(track, state.durationMs ?: 0L))
        } else {
            playbackObj.put("track", JSONObject.NULL)
        }

        if (includeQueue) {
            val rawQueue = if (state.queue.isNotEmpty()) state.queue else listOfNotNull(track)
            val (windowed, relativeIndex) = sliceQueueWindow(rawQueue, state.currentIndex)
            playbackObj.put("currentIndex", relativeIndex)
            playbackObj.put("queue", encodeTracksJson(windowed))
        }

        json.put("playback", playbackObj)
        return json
    }

    private fun sliceQueueWindow(queue: List<PlayableTrack>, currentIndex: Int): Pair<List<PlayableTrack>, Int> {
        if (queue.isEmpty()) return emptyList<PlayableTrack>() to 0
        val clamped = currentIndex.coerceIn(queue.indices)
        if (queue.size <= MAX_HANDOFF_QUEUE_ITEMS) return queue to clamped
        val half = MAX_HANDOFF_QUEUE_ITEMS / 2
        val start = (clamped - half).coerceIn(0, queue.size - MAX_HANDOFF_QUEUE_ITEMS)
        val end = (start + MAX_HANDOFF_QUEUE_ITEMS).coerceAtMost(queue.size)
        return queue.subList(start, end) to (clamped - start)
    }

    private fun encodeTrackJson(track: PlayableTrack, fallbackDurationMs: Long = 0L): JSONObject =
        JSONObject()
            .put("title", track.title)
            .put("artist", track.artist)
            .put("album", track.album ?: "")
            .put("artworkUrl", track.artworkUrl ?: "")
            .put("videoId", track.videoId ?: "")
            .put("durationMs", track.durationMs ?: fallbackDurationMs)

    private fun encodeTracksJson(tracks: List<PlayableTrack>): JSONArray =
        JSONArray().apply { tracks.forEach { put(encodeTrackJson(it)) } }

    private fun decodeTrackJson(obj: JSONObject): PlayableTrack? {
        val title = obj.optString("title", "").trim()
        if (title.isBlank()) return null
        return PlayableTrack(
            title = title,
            artist = obj.optString("artist", "Unknown").ifBlank { "Unknown" },
            album = obj.optString("album", "").takeIf { it.isNotBlank() },
            artworkUrl = obj.optString("artworkUrl", "").takeIf { it.isNotBlank() },
            videoId = obj.optString("videoId", "").takeIf { it.isNotBlank() },
            durationMs = obj.optLong("durationMs", 0L).takeIf { it > 0L },
        )
    }

    private fun decodeTracksJson(arr: JSONArray): List<PlayableTrack> {
        val list = ArrayList<PlayableTrack>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            decodeTrackJson(item)?.let(list::add)
        }
        return list
    }

    private fun fetchJsonState(ip: String, port: Int): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$ip:$port/aura-connect/state").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 4000
                requestMethod = "GET"
            }
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            JSONObject(body)
        } catch (e: Exception) {
            Log.w(TAG, "fetchJsonState failed: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun postJsonAction(ip: String, port: Int, payload: JSONObject): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val bytes = payload.toString().toByteArray(StandardCharsets.UTF_8)
            conn = (URL("http://$ip:$port/aura-connect/action").openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 5000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setFixedLengthStreamingMode(bytes.size)
            }
            conn.outputStream.use { it.write(bytes) }
            conn.responseCode in 200..299
        } catch (e: Exception) {
            Log.w(TAG, "postJsonAction failed: ${e.message}")
            false
        } finally {
            conn?.disconnect()
        }
    }

    private inner class ConnectHttpServer(port: Int) : NanoHTTPD("0.0.0.0", port) {
        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri
            val method = session.method

            if (method == Method.OPTIONS) {
                val resp = newFixedLengthResponse("")
                addCorsHeaders(resp)
                return resp
            }

            if (uri == "/aura-connect/state" && method == Method.GET) {
                val resp = newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json",
                    buildStateJson(includeQueue = true).toString(),
                )
                addCorsHeaders(resp)
                return resp
            }

            if (uri == "/aura-connect/action" && (method == Method.POST || method == Method.GET)) {
                val bodyMap = HashMap<String, String>()
                try {
                    session.parseBody(bodyMap)
                } catch (e: Exception) {
                    Log.w(TAG, "NanoHTTPD parseBody failed: ${e.message}")
                }
                val postData = bodyMap["postData"] ?: ""
                val actionJson = if (postData.isNotBlank()) {
                    try { JSONObject(postData) } catch (_: Exception) { JSONObject() }
                } else JSONObject()

                val action = (if (actionJson.has("action")) actionJson.optString("action") else null)
                    ?: session.parms["action"]
                    ?: ""

                Log.d(TAG, "AuraConnect action received: $action (parms=${session.parms})")

                scope.launch(Dispatchers.Main) {
                    when (action) {
                        "play" -> musicPlayer.resume()
                        "pause" -> musicPlayer.pause()
                        "toggle" -> musicPlayer.togglePlayPause()
                        "seek" -> {
                            val pos = if (actionJson.has("positionMs")) {
                                actionJson.optLong("positionMs", 0L)
                            } else {
                                session.parms["positionMs"]?.toLongOrNull() ?: 0L
                            }
                            musicPlayer.seekTo(pos)
                        }
                        "skip_next", "next" -> musicPlayer.next()
                        "skip_previous", "previous" -> musicPlayer.previous()
                        "volume", "set_volume" -> {
                            val vol = if (actionJson.has("value")) {
                                actionJson.optDouble("value", 1.0)
                            } else {
                                session.parms["value"]?.toDoubleOrNull() ?: 1.0
                            }
                            setVolumeFraction(vol)
                        }
                        "play_track" -> {
                            val tObj = actionJson.optJSONObject("track") ?: actionJson
                            val newTrack = decodeTrackJson(tObj)
                                ?: session.parms["title"]?.takeIf { it.isNotBlank() }?.let { title ->
                                    PlayableTrack(
                                        title = title,
                                        artist = session.parms["artist"] ?: "Unknown",
                                        album = session.parms["album"]?.takeIf { it.isNotBlank() },
                                        artworkUrl = session.parms["artworkUrl"]?.takeIf { it.isNotBlank() },
                                        videoId = session.parms["videoId"]?.takeIf { it.isNotBlank() },
                                        durationMs = session.parms["durationMs"]?.toLongOrNull()?.takeIf { it > 0 },
                                    )
                                }
                            if (newTrack != null) {
                                musicPlayer.play(track = newTrack, sourceLabel = "Aura Connect")
                            }
                        }
                        "play_next" -> {
                            val tObj = actionJson.optJSONObject("track") ?: actionJson
                            decodeTrackJson(tObj)?.let { musicPlayer.playNext(it) }
                        }
                        "add_to_queue" -> {
                            val tObj = actionJson.optJSONObject("track") ?: actionJson
                            decodeTrackJson(tObj)?.let { musicPlayer.addToQueue(it) }
                        }
                        "handoff_queue" -> {
                            val tracksArr = actionJson.optJSONArray("tracks")
                            val tracks = if (tracksArr != null) decodeTracksJson(tracksArr) else emptyList()
                            if (tracks.isNotEmpty()) {
                                val startIndex = actionJson.optInt("currentIndex", 0)
                                val posMs = actionJson.optLong("positionMs", 0L)
                                val autoPlay = actionJson.optBoolean("isPlaying", true)
                                val sourceLabel = actionJson.optString("sourceLabel", "Aura Connect").ifBlank { "Aura Connect" }
                                musicPlayer.handoffQueue(
                                    tracks = tracks,
                                    startIndex = startIndex,
                                    startPositionMs = posMs,
                                    autoPlay = autoPlay,
                                    sourceLabel = sourceLabel,
                                )
                            }
                        }
                    }
                }

                val resp = newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json",
                    JSONObject().put("status", "accepted").put("action", action).toString(),
                )
                addCorsHeaders(resp)
                return resp
            }

            val notFound = newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not Found")
            addCorsHeaders(notFound)
            return notFound
        }

        private fun addCorsHeaders(response: Response) {
            response.addHeader("Access-Control-Allow-Origin", "*")
            response.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            response.addHeader("Access-Control-Allow-Headers", "Content-Type, Authorization")
        }
    }
}
