package com.dormpanel.app.airplay

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import io.github.jqssun.airplay.bridge.NativeBridge
import io.github.jqssun.airplay.bridge.RaopCallbackHandler
import java.net.InetAddress
import java.security.SecureRandom
import java.util.UUID

/** Owns native handles, discovery and focus. All mutations run on one service worker. */
internal class AirPlayReceiver(
    private val context: Context,
    private val worker: Handler,
    private val wantsReceiver: () -> Boolean,
    private val startNativeAudio: (Long) -> Boolean = { NativeBridge.nativeServerAudioStart(it) },
    private val onCommandBusy: (String) -> Unit = {},
    private val publish: (AirPlayState) -> Unit,
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val wifi = context.getSystemService(WifiManager::class.java)
    private var wake: PowerManager.WakeLock? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var state = AirPlayState(DEFAULT_RECEIVER_NAME)
    private var running = false
    private var handle = 0L
    private var generation = 0
    private var retries = 0
    private var pendingRegistrations = 0
    private var registeredName: String? = null
    private val registrations = mutableListOf<NsdManager.RegistrationListener>()
    private var focusRequest: AudioFocusRequest? = null
    private val audioFocus = AirPlayFocus(::requestFocus, ::abandonFocus, ::onFocusState)
    private var mediaSession: AirPlayMediaUpdates? = null
    private var duck = 1f
    private var clientGain = 1f
    private var output = false
    private var session = false
    private var packets = false
    private var peer: InetAddress? = null
    private var remote: AirPlayRemote? = null
    private var remoteIdentity: Pair<String, String>? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val networks = mutableMapOf<Network, Set<LinkAddress>>()
    private var links = emptySet<LinkAddress>()

    private val restart = Runnable { openReceiver() }
    private val discoveryTimeout = Runnable {
        if (pendingRegistrations > 0) startupFailed("局域网广播超时")
    }
    private val silenceTimeout = Runnable { pauseStream(explicit = false) }

    fun start(name: String) {
        if (running && state.name == name && networkCallback != null) {
            if (handle == 0L && links.isNotEmpty() && state.failure == AirPlayFailure.DISCOVERY) {
                retries = 0
                worker.removeCallbacks(restart)
                openReceiver()
            } else {
                // A queued start can arrive after discovery recovered. Publish the actual phase.
                publish(state)
            }
            return
        }
        close()
        running = true
        state = AirPlayState(name)
        phase(AirPlayPhase.STARTING)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                if (networkCallback !== this) return
                networks[network] = properties.linkAddresses.filter {
                    !it.address.isAnyLocalAddress && !it.address.isLoopbackAddress
                }.toSet()
                networkChanged()
            }

            override fun onLost(network: Network) {
                if (networkCallback !== this) return
                networks.remove(network)
                networkChanged()
            }
        }
        networkCallback = callback
        try {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            connectivity.registerNetworkCallback(request, callback, worker)
            phase(AirPlayPhase.OFFLINE, "等待 Wi-Fi 或有线局域网")
        } catch (_: RuntimeException) {
            networkCallback = null
            phase(AirPlayPhase.FAILED, "无法监听局域网变化", AirPlayFailure.DISCOVERY)
        }
    }

    private fun networkChanged() {
        val next = networks.values.flatten().toSet()
        if (next == links) return
        links = next
        retries = 0
        worker.removeCallbacks(restart)
        releaseReceiver()
        if (links.isEmpty()) {
            phase(AirPlayPhase.OFFLINE, "等待 Wi-Fi 或有线局域网")
        } else {
            phase(AirPlayPhase.STARTING)
            worker.postDelayed(restart, 750)
        }
    }

    private fun openReceiver() {
        if (!running || !wantsReceiver() || links.isEmpty() || handle != 0L) return
        phase(AirPlayPhase.STARTING)
        val epoch = ++generation
        try {
            multicast = wifi.createMulticastLock("DormPanel:AirPlay").apply {
                setReferenceCounted(false)
                acquire()
            }
            NativeBridge.nativeSetDefaultStreamValues(
                audio.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000,
                audio.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 256,
            )
            val keyFile = context.noBackupFilesDir.resolve("airplay-key")
            val identity = identity()
            handle = NativeBridge.nativeInit(Callbacks(epoch), identity, state.name, keyFile.path, false, false)
            check(handle != 0L)
            NativeBridge.nativeSetH265Enabled(handle, false)
            NativeBridge.nativeSetHlsEnabled(handle, false)
            // Bits 1/5/13 are Photo/Slideshow/PhotoCaching. Preserve upstream audio and pairing bits.
            for (bit in listOf(1, 2, 5, 6, 7, 8, 13)) NativeBridge.nativeSetFeature(handle, bit, false)
            NativeBridge.nativeSetCodecs(handle, true, true)
            check(NativeBridge.nativeServerAudioConfigure(handle, 0, 95, 0, true, false,
                false, false, false))
            val port = NativeBridge.nativeStart(handle, 0)
            check(port in 1..65535)
            val raopName = requireNotNull(NativeBridge.nativeGetRaopServiceName(handle))
            pendingRegistrations = 2
            register(epoch, raopName, "_raop._tcp.", port, NativeBridge.nativeGetRaopTxtRecords(handle))
            register(epoch, state.name, "_airplay._tcp.", port, NativeBridge.nativeGetAirplayTxtRecords(handle))
            worker.postDelayed(discoveryTimeout, 8_000)
        } catch (_: LinkageError) {
            startupFailed("此设备无法加载 AirPlay 音频库", retry = false)
        } catch (error: RuntimeException) {
            Log.w(TAG, "AirPlay start failed (${error.javaClass.simpleName})")
            startupFailed("无法启动监听或局域网广播")
        }
    }

    private fun register(epoch: Int, name: String, type: String, port: Int, txt: Map<String, String>?) {
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = type
            setPort(port)
            requireNotNull(txt).forEach { (key, value) -> setAttribute(key, value) }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                worker.post {
                    if (epoch != generation) {
                        unregister(this)
                        return@post
                    }
                    if (type == "_airplay._tcp.") registeredName = info.serviceName
                    if (--pendingRegistrations == 0) {
                        worker.removeCallbacks(discoveryTimeout)
                        retries = 0
                        if (!session) phase(AirPlayPhase.WAITING,
                            registeredName?.takeIf { it != state.name }?.let { "局域网名称为 $it" })
                    }
                }
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                worker.post { if (epoch == generation) startupFailed("局域网广播注册失败（$code）") }
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {
                Log.w(TAG, "AirPlay NSD unregistration failed ($code)")
            }
        }
        registrations += listener
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    private fun unregister(listener: NsdManager.RegistrationListener) {
        runCatching { nsd.unregisterService(listener) }
    }

    private fun identity(): ByteArray {
        val file = context.noBackupFilesDir.resolve("airplay-identity")
        if (file.exists()) file.readBytes().takeIf { it.size == 6 }?.let { return it }
        return ByteArray(6).also {
            SecureRandom().nextBytes(it)
            it[0] = ((it[0].toInt() and 0xfc) or 0x02).toByte()
            file.writeBytes(it)
        }
    }

    private fun startupFailed(message: String, retry: Boolean = true) {
        releaseReceiver()
        phase(AirPlayPhase.FAILED, message, AirPlayFailure.DISCOVERY)
        if (retry && running && links.isNotEmpty() && retries < 3) {
            worker.postDelayed(restart, 1_000L shl retries++)
        }
    }

    fun close() {
        running = false
        worker.removeCallbacks(restart)
        networkCallback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        networkCallback = null
        links = emptySet()
        networks.clear()
        releaseReceiver()
    }

    private fun releaseReceiver() {
        ++generation
        worker.removeCallbacks(discoveryTimeout)
        registrations.forEach(::unregister)
        registrations.clear()
        pendingRegistrations = 0
        registeredName = null
        clearSession()
        if (handle != 0L) {
            NativeBridge.nativeStop(handle)
            NativeBridge.nativeDestroy(handle)
            handle = 0L
        }
        multicast?.release()
        multicast = null
    }

    private fun clearSession() {
        session = false
        mediaSession = null
        packets = false
        worker.removeCallbacks(silenceTimeout)
        releaseFocus()
        remote?.close()
        remote = null
        remoteIdentity = null
        peer = null
        clientGain = 1f
        state = AirPlayState(state.name, state.phase)
    }

    private fun endSession() {
        if (!session) return
        clearSession()
        phase(if (pendingRegistrations == 0) AirPlayPhase.WAITING else AirPlayPhase.STARTING)
    }

    private fun phase(phase: AirPlayPhase, detail: String? = null, failure: AirPlayFailure? = null) =
        update(state.copy(phase = phase, detail = detail, failure = failure))

    private fun update(value: AirPlayState) {
        state = value
        publish(value)
    }

    private fun onPacket() {
        if (!session || !wantsReceiver()) return
        packets = true
        worker.removeCallbacks(silenceTimeout)
        worker.postDelayed(silenceTimeout, 3_000)
        if (!output && state.failure != AirPlayFailure.AUDIO_OUTPUT) audioFocus.packet(SystemClock.elapsedRealtime())
    }

    private fun pauseStream(explicit: Boolean = true) {
        if (!session) return
        packets = false
        worker.removeCallbacks(silenceTimeout)
        releaseFocus(preserveLoss = !explicit)
        if (state.failure != AirPlayFailure.AUDIO_OUTPUT) phase(AirPlayPhase.PAUSED)
    }

    private fun requestFocus(onChange: (Int) -> Unit): Int {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAcceptsDelayedFocusGain(true)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change -> onChange(change) }, worker)
            .build()
        return runCatching { audio.requestAudioFocus(request) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED).also { result ->
            if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ||
                result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) focusRequest = request
        }
    }

    private fun onFocusState(value: AirPlayFocus.State) {
        if (!session || !wantsReceiver()) {
            releaseFocus()
            return
        }
        when (value) {
            AirPlayFocus.State.GRANTED -> {
                duck = 1f
                applyGain()
                if (packets && !output) startOutput()
            }
            AirPlayFocus.State.DUCKED -> {
                duck = 0.2f
                applyGain()
            }
            AirPlayFocus.State.WAITING -> {
                stopOutput()
                phase(AirPlayPhase.PAUSED, "等待系统恢复音频焦点")
            }
            AirPlayFocus.State.UNAVAILABLE -> {
                stopOutput()
                phase(AirPlayPhase.PAUSED, "其他应用正在使用音频")
            }
            AirPlayFocus.State.LOST -> {
                stopOutput()
                phase(AirPlayPhase.PAUSED, "音频已切换到其他应用")
            }
        }
    }

    private fun startOutput() {
        applyGain()
        if (startNativeAudio(handle)) {
            output = true
            wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DormPanel:AirPlayAudio")
                .apply { setReferenceCounted(false); acquire() }
            phase(AirPlayPhase.PLAYING)
        } else {
            releaseFocus()
            phase(AirPlayPhase.FAILED, "无法启动系统音频输出，请重新连接", AirPlayFailure.AUDIO_OUTPUT)
        }
    }

    private fun stopOutput() {
        if (output) NativeBridge.nativeServerAudioStop(handle)
        output = false
        wake?.release()
        wake = null
    }

    private fun releaseFocus(preserveLoss: Boolean = false) {
        stopOutput()
        audioFocus.release(preserveLoss)
        duck = 1f
    }

    private fun abandonFocus() {
        focusRequest?.let(audio::abandonAudioFocusRequest)
        focusRequest = null
    }

    private fun applyGain() = NativeBridge.nativeServerAudioSetClientGain(handle, clientGain * duck)

    fun command(command: AirPlayCommand, commandSession: String?) {
        if (commandSession != null && commandSession == state.commandSession && state.commands.canSend(command)) {
            remote?.send(command)
        }
    }

    private fun remoteIdentity(id: String, token: String) {
        val host = peer ?: return
        if (!session || !id.matches(Regex("[0-9A-Fa-f]{1,16}")) ||
            token.toUIntOrNull() == null || links.none { sameSubnet(it, host) }) return
        if (remoteIdentity == (id to token)) return
        remote?.close()
        val commandSession = UUID.randomUUID().toString()
        update(state.copy(commands = emptyMap(), commandSession = commandSession))
        remoteIdentity = id to token
        remote = AirPlayRemote(nsd, worker, host, id, token, maySend = wantsReceiver,
            onBusy = { onCommandBusy(commandSession) }) { commands ->
            if (state.commandSession == commandSession) update(state.copy(commands = commands))
        }.also { it.start() }
    }

    private fun sameSubnet(link: LinkAddress, host: InetAddress): Boolean {
        if (host.isAnyLocalAddress || host.isLoopbackAddress || host.isMulticastAddress) return false
        return containsAddress(link.address.address, link.prefixLength, host.address)
    }

    private inner class Callbacks(private val epoch: Int) : RaopCallbackHandler {
        private var ingress: AirPlayMediaUpdates? = null
        @Volatile private var senderVolume = 0f

        private fun event(action: () -> Unit) {
            worker.post { if (epoch == generation && handle != 0L) action() }
        }

        // UxPlay joins the old RTP worker before reporting connection destruction.
        // Serialize admission and posting with format/teardown on the RTSP worker.
        @Synchronized private fun sessionEvent(action: () -> Unit) {
            val source = ingress ?: return
            event { if (mediaSession === source) action() }
        }

        @Synchronized private fun media(offer: AirPlayMediaUpdates.() -> Boolean) {
            val source = ingress ?: return
            if (!source.offer()) return
            event {
                val batch = source.take(mediaSession) ?: return@event
                batch.volume?.let { volume ->
                    clientGain = if (volume <= -144f) 0f
                        else Math.pow(10.0, volume.coerceAtLeast(-30f) / 20.0).toFloat()
                    applyGain()
                }
                val artwork = batch.artwork?.let(AirPlayMetadata::artwork)
                val next = state.copy(
                    track = batch.track ?: state.track,
                    artwork = artwork ?: state.artwork.takeUnless { batch.trackChanged },
                    progress = batch.progress ?: state.progress.takeUnless { batch.trackChanged },
                )
                if (next != state) update(next)
            }
        }

        @Synchronized override fun onAudioPeer(peer: String) {
            resetIngress()
            senderVolume = 0f
            event {
                endSession()
                this@AirPlayReceiver.peer = numericAddress(peer)
            }
        }

        @Synchronized override fun onAudioFormat(ct: Int, spf: Int, usingScreen: Boolean) {
            if (usingScreen || ct !in SUPPORTED_CODECS) return
            val source = AirPlayMediaUpdates()
            ingress = source
            event {
                NativeBridge.nativeServerAudioFormat(handle, ct, spf.takeIf { it in 1..2048 } ?: 0)
                mediaSession = source
                session = true
                phase(AirPlayPhase.CONNECTED)
            }
        }

        override fun onAudioPacket() = sessionEvent { onPacket() }
        override fun onAudioFlush() = sessionEvent { pauseStream() }
        override fun onAudioTeardown() = closeIngress()
        override fun onConnectionDestroy() = closeIngress()
        override fun onConnectionReset(reason: Int) = closeIngress()

        @Synchronized private fun closeIngress() {
            resetIngress()
            event { endSession() }
        }

        private fun resetIngress() {
            // Drop retained payloads immediately, even if the worker is decoding an older batch.
            ingress?.take()
            ingress = null
        }

        @Synchronized override fun onClientVolume(db: Float) {
            if (!db.isFinite() || ingress == null) return
            senderVolume = db.coerceIn(-144f, 0f)
            media { volume(senderVolume) }
        }

        override fun onClientVolumeQuery(): Float = senderVolume
        override fun onMetadata(data: ByteArray) = media {
            AirPlayMetadata.track(data)?.let(::track) ?: false
        }
        override fun onCoverArt(data: ByteArray) {
            if (data.size in 8..1_048_576) media { artwork(data) }
        }
        override fun onProgress(start: Long, curr: Long, end: Long) = media {
            AirPlayMetadata.progress(start, curr, end)?.let(::progress) ?: false
        }
        override fun onDacpId(dacpId: String, activeRemote: String) =
            sessionEvent { remoteIdentity(dacpId, activeRemote) }
    }

    companion object {
        private const val TAG = "DormPanelAirPlay"
        private val SUPPORTED_CODECS = setOf(2, 4, 8)

        private fun numericAddress(value: String): InetAddress? {
            val address = value.substringBefore('%')
            if (':' in address && address.all { it in "0123456789abcdefABCDEF:." }) {
                return runCatching { InetAddress.getByName(address) }.getOrNull()
            }
            val octets = address.split('.')
            if (octets.size != 4) return null
            return InetAddress.getByAddress(octets.map {
                val number = it.toIntOrNull()?.takeIf { number -> number in 0..255 } ?: return null
                number.toByte()
            }.toByteArray())
        }
    }
}
