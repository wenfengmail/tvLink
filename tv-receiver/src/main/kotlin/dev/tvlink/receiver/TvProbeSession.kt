package dev.tvlink.receiver

import android.content.Context
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import dev.tvlink.diagnostics.AVC
import dev.tvlink.diagnostics.SessionDebug
import dev.tvlink.protocol.SessionRequestIds
import org.json.JSONObject
import dev.tvlink.diagnostics.listCodecs
import dev.tvlink.diagnostics.probeResources
import dev.tvlink.diagnostics.resourceMetric
import dev.tvlink.protocol.ProbeEvidence
import dev.tvlink.protocol.ProbeEvidence.Metric
import dev.tvlink.protocol.ProbeEvidence.Outcome
import dev.tvlink.protocol.ProbeEvidence.Phase
import dev.tvlink.protocol.MediaThreadHandoff
import dev.tvlink.protocol.MediaBinding
import dev.tvlink.protocol.MediaRebindState
import dev.tvlink.protocol.VideoListener
import dev.tvlink.protocol.RecoveryReceiver
import dev.tvlink.protocol.RecoveryVideo
import dev.tvlink.protocol.ProbeMedia
import dev.tvlink.protocol.SecureLink
import dev.tvlink.protocol.SecureLink.Type
import dev.tvlink.protocol.TargetInput
import dev.tvlink.protocol.TerminalReceipt
import dev.tvlink.protocol.VideoFailureOrigin
import dev.tvlink.protocol.VideoFailureOrigin.Origin
import dev.tvlink.protocol.TerminalReceipt.Stage
import dev.tvlink.protocol.TerminalReceipt.Reason
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class TvProbeSession(
    @Volatile var surface: Surface?,
    private val context: Context,
    private val surfaceGeometry: () -> SurfaceGeometry,
    private val status: (String) -> Unit,
    private val card: (String, ByteArray, Boolean) -> Unit,
    private val visual: (Long, Boolean) -> Unit,
    private val wallReady: (Long, String?) -> Unit,
    private val ready: () -> Unit,
    private val stopped: (reason: String?) -> Unit,
    private val debug: SessionDebug? = null,
    private val recoverSurface: (Long, Long) -> Unit,
    private val paired: dev.tvlink.pair.PairedConnection.Connection? = null,
) : Closeable {
    private val server = ServerSocket()
    @Volatile private var client: Socket? = null
    @Volatile private var link: SecureLink? = null
    private val receipt = TerminalReceipt(java.io.File(context.filesDir, "last-terminal.json")) { Log.i("TvLinkTerminal", it) }
    @Volatile private var lastRequest = 0L
    private fun terminal(id: Long, stage: Stage, reason: Reason, error: Throwable? = null) =
        receipt.record(link?.sessionId, id, stage, reason, error, closed.get())
    private val closed = AtomicBoolean()
    private val endRequested = AtomicBoolean()
    @Volatile private var sessionEnd: dev.tvlink.protocol.SessionEndExchange? = null
    @Volatile private var audioListener: dev.tvlink.protocol.AudioListener? = null
    private val audio = java.util.concurrent.atomic.AtomicReference<TvAudioWorker?>()
    private val pendingAudio = java.util.concurrent.atomic.AtomicReference<TvAudioWorker?>()
    @Volatile private var audioRecovery=dev.tvlink.protocol.AudioRecoveryGate()
    private val audioWorker=ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,ArrayBlockingQueue(1))
    private val audioFirstFrame=java.util.concurrent.atomic.AtomicReference<MediaBinding?>()
    private var previousAudio: TvAudioWorker? = null
    private var previousAudioListener: dev.tvlink.protocol.AudioListener? = null
    @Volatile private var videoListener: VideoListener? = null
    @Volatile private var videoLink: SecureLink? = null
    @Volatile private var rebind: MediaRebindState? = null
    @Volatile private var videoFailure = VideoFailureOrigin.First()
    @Volatile private var videoReader: Thread? = null
    private val rebinder = Executors.newSingleThreadExecutor()
    private var surfaceWait: Pair<MediaBinding, java.util.concurrent.CompletableFuture<Surface>>? = null
    private val decoderSequence = AtomicLong()
    private val videoDone = AtomicBoolean(true)
    private val active = AtomicLong()
    private val codecEpoch = DecoderEpoch()
    private val requestLock = Any()
    private var rendered = 0L
    private var lastCallbackNs = 0L
    private var firstDeadlineNs = 0L
    private var resetRequest = 0L
    private var pendingPeerReturn = 0L
    private var returnAlignment: ReturnAlignment? = null
    private var resetSinceNs = 0L
    private var resetStatus: String? = null
    private var maxReleaseNs = 0L
    @Volatile private var launchAllowed = false
    private val requests = SessionRequestIds()
    @Volatile private var media: ProbeEvidence? = null
    @Volatile private var mediaDirectory: java.io.File? = null
    @Volatile private var decoderTiming: DecoderTimeline? = null
    private val sender = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(12))
    private val timer = Executors.newSingleThreadScheduledExecutor()

    fun listen(code: ByteArray) = Thread({
        val wire = SecureLink.ReadTiming()
        val trace = ReceiverTrace(::mark)
        var reading = false
        var receivedWall = false
        try {
            check(!closed.get())
            val socket: Socket
            val peer: SecureLink
            if(paired != null) {
                socket=paired.socket;client=socket;peer=paired.link
                server.close()
            } else {
                server.reuseAddress = true
                server.soTimeout = 90_000
                server.bind(InetSocketAddress(SecureLink.PORT), 1)
                socket=server.accept().also { client=it };server.close()
                if(closed.get()) { socket.close(); return@Thread }
                peer=SecureLink.authenticate(socket,code,phone=false) {
                    Log.i("TvLinkProbe","clock=tv_monotonic ns=${System.nanoTime()} $it")
                }
            }
            link = peer
            sessionEnd = dev.tvlink.protocol.SessionEndExchange(peer, false,
                { terminal(0, Stage.COMPLETE_RETURN, Reason.NORMAL); closeWithReason(null) },
                { closeWithReason("会话结束握手失败", cause = it, stage = Stage.CONTROL_WRITE) })
            code.fill(0)
            debug?.authenticated(peer, socket)
            if (closed.get()) return@Thread
            mark(0, "lan_authenticated local=${socket.localAddress.hostAddress} peer=${socket.inetAddress.hostAddress} port=${socket.localPort}")
            ready()
            timer.scheduleAtFixedRate({ send(Type.PING) }, 1, 1, TimeUnit.SECONDS)
            fun completeReset() {
                val id = synchronized(requestLock) { resetRequest }
                if (id == 0L || closed.get()) return
                trace.tail("return_tail")
                if (!videoDone.get()) return
                synchronized(requestLock) {
                    if (closed.get() || resetRequest != id || pendingPeerReturn != 0L || returnAlignment?.awaitingIntent == true) return
                    val elapsed = System.nanoTime() - resetSinceNs
                    mark(id, "pipeline_reset elapsedNs=$elapsed")
                    resetRequest = 0
                    surface = null
                    wallReady(id, resetStatus)
                    if (endRequested.get() && resetStatus == null) sessionEnd?.cleaned()
                }
            }
            timer.scheduleAtFixedRate({ if (endRequested.get()) completeReset() }, 100, 100, TimeUnit.MILLISECONDS)
            while (!closed.get()) {
                completeReset()
                reading = true
                val msg = peer.read(wire)
                reading = false
                completeReset()
                val current = active.get()
                when (msg.type) {
                    Type.PING -> check(msg.request == 0L && msg.bytes.isEmpty())
                    Type.AAC_REQUEST -> {
                        val binding=runCatching { MediaBinding.parse(msg.bytes) }.getOrNull() ?: continue
                        val gate=audioRecovery
                        if(binding.session!=peer.sessionId || binding.request!=msg.request || !audioOwner(binding) ||
                            !gate.request(binding,true,audioFirstFrame.get()==binding && rebind?.input(binding)==true)) continue
                        if(debug?.audioAac!=true || debug.audioUdp || binding.generation!=1L) { audioStatus(binding,"UNSUPPORTED_AAC_NEGOTIATION");continue }
                        try { audioWorker.execute {
                            try {
                                if(!audioOwner(binding) || !gate.owns(binding)) return@execute
                                val cleanupDeadline=System.nanoTime()+2_000_000_000L
                                val listenerStopped=previousAudioListener?.closeAndAwait()!=false
                                val audioStopped=if(!listenerStopped) false else previousAudio?.let {
                                    if(it is TvAacAudio) it.closeAndAwait(((cleanupDeadline-System.nanoTime())/1_000_000L).coerceAtLeast(0)) else it.closeAndAwait()
                                } != false
                                if(!listenerStopped || !audioStopped) { audioStatus(binding,"FAILED_AUDIO_CLEANUP");return@execute }
                                if(!audioOwner(binding) || !gate.owns(binding)) return@execute
                                lateinit var listener: dev.tvlink.protocol.AudioListener
                                listener=dev.tvlink.protocol.AacAudioChild.listen(binding,
                                    dev.tvlink.protocol.AacOptIn(BuildConfig.DEBUG,true,debug.audioAac,debug.audioUdp),
                                    { audioOwner(binding) && gate.owns(binding) && audioListener===listener },
                                    { child ->
                                        if(!audioOwner(binding) || !gate.owns(binding) || audioListener!==listener) { child.close() }
                                        else {
                                            lateinit var playback: TvAacAudio
                                            playback=TvAacAudio(child,
                                                { audioOwner(binding) && gate.owns(binding) && audio.get()===playback },
                                                { text -> if(audioOwner(binding) && gate.owns(binding) && audio.get()===playback) audioStatus(binding,text) }, evidence=debug.observeAac(binding.request,binding.generation))
                                            if(!pendingAudio.compareAndSet(null,playback)) playback.discardUnstarted()
                                            else try { audioWorker.execute {
                                                synchronized(requestLock) {
                                                    if(audioOwner(binding) && gate.owns(binding) && audioListener===listener && pendingAudio.compareAndSet(playback,null) && audio.compareAndSet(null,playback)) {
                                                        previousAudio=playback;playback.start()
                                                    } else { pendingAudio.compareAndSet(playback,null);playback.discardUnstarted() }
                                                }
                                            } } catch(_: RejectedExecutionException) { pendingAudio.compareAndSet(playback,null);playback.discardUnstarted();audioStatus(binding,"FAILED_AUDIO_WORKER_BUSY") }
                                        }
                                    }, { e -> if(audioOwner(binding) && gate.owns(binding) && audioListener===listener) audioStatus(binding,"FAILED_AAC_AUTH_${e.javaClass.simpleName.uppercase()}") })
                                synchronized(requestLock) {
                                    if(!audioOwner(binding) || !gate.owns(binding)) { listener.close();return@execute }
                                    audioListener=listener;previousAudioListener=listener
                                }
                                val payload=listener.offer.encode();listener.start()
                                try { if(audioOwner(binding) && gate.owns(binding)) peer.write(Type.AAC_OFFER,binding.request,payload) }
                                finally { payload.fill(0) }
                            } catch(_: Exception) { if(audioOwner(binding) && gate.owns(binding)) audioStatus(binding,"FAILED_AAC_RECOVERY") }
                        } } catch(_: RejectedExecutionException) { audioStatus(binding,"FAILED_AUDIO_WORKER_BUSY") }
                    }
                    Type.AUDIO_REQUEST, Type.AUDIO_UDP_REQUEST -> {
                        val binding=runCatching { MediaBinding.parse(msg.bytes) }.getOrNull() ?: continue
                        val gate=audioRecovery
                        if(binding.session!=peer.sessionId || binding.request!=msg.request || !audioOwner(binding) ||
                            !gate.request(binding,true,audioFirstFrame.get()==binding && rebind?.input(binding)==true)) continue
                        val udpRequested=msg.type==Type.AUDIO_UDP_REQUEST
                        if(udpRequested && binding.generation>1) { audioStatus(binding,"UNSUPPORTED_UDP_GENERATION");continue }
                        try { audioWorker.execute {
                            try {
                                if(!audioOwner(binding) || !gate.owns(binding)) return@execute
                                if(previousAudioListener?.closeAndAwait()==false || previousAudio?.closeAndAwait()==false) { audioStatus(binding,"FAILED_AUDIO_CLEANUP");return@execute }
                                if(!audioOwner(binding) || !gate.owns(binding)) return@execute
                                val udpEnabled=dev.tvlink.protocol.UdpAudioTransport.enabled(debug?.audioUdp==true,udpRequested,true,binding.generation)
                                lateinit var listener: dev.tvlink.protocol.AudioListener
                                listener=dev.tvlink.protocol.AudioListener(peer.sessionId,binding.request,
                                    { audioOwner(binding) && gate.owns(binding) && audioListener===listener },
                                    { channel ->
                                        if(!audioOwner(binding) || !gate.owns(binding) || audioListener!==listener) { channel.close();return@AudioListener }
                                        val playback=TvAudio(channel,binding.request,binding.generation,
                                            { audioOwner(binding) && gate.owns(binding) && audio.get()?.owns(channel)==true },
                                            { text -> if(audioOwner(binding) && gate.owns(binding) && audio.get()?.owns(channel)==true) audioStatus(binding,text) },debug?.observeAudio(binding.request,binding.generation,10),
                                            { child -> debug?.observeAuthenticatedAudio(child,binding.session,binding.request,binding.generation,active.get(),rebind?.binding?.generation ?: -1,audioOwner(binding)) },udpEnabled=udpEnabled,parentSession=binding.session,debugTransport=debug?.audioUdp==true || udpRequested,
                                            receiveObserverFactory={ debug?.observeReceive(channel,binding.session,binding.request,binding.generation,active.get(),rebind?.binding?.generation ?: -1,audioOwner(binding),udpEnabled) })
                                        if(!pendingAudio.compareAndSet(null,playback)) { playback.discardUnstarted();return@AudioListener }
                                        if(!audioOwner(binding) || !gate.owns(binding)) { pendingAudio.compareAndSet(playback,null);playback.discardUnstarted();return@AudioListener }
                                        try { audioWorker.execute {
                                            synchronized(requestLock) {
                                                if(audioOwner(binding) && gate.owns(binding) && audioListener===listener && pendingAudio.compareAndSet(playback,null) && audio.compareAndSet(null,playback)) {
                                                    previousAudio=playback;playback.start()
                                                } else { pendingAudio.compareAndSet(playback,null);playback.discardUnstarted() }
                                            }
                                        } } catch(_: RejectedExecutionException) { pendingAudio.compareAndSet(playback,null);playback.discardUnstarted();audioStatus(binding,"FAILED_AUDIO_WORKER_BUSY") }
                                    }, { e -> if(audioOwner(binding) && gate.owns(binding) && audioListener===listener) audioStatus(binding,"FAILED_AUDIO_AUTH_${e.javaClass.simpleName.uppercase()}") },
                                    generation=binding.generation,cause=binding.cause)
                                synchronized(requestLock) {
                                    if(!audioOwner(binding) || !gate.owns(binding)) { listener.close();return@execute }
                                    audioListener=listener;previousAudioListener=listener
                                }
                                // Encode before start: admission erases the listener's capability.
                                val payload=listener.offer.encode()
                                listener.start()
                                try { if(audioOwner(binding) && gate.owns(binding)) peer.write(if(udpEnabled) Type.AUDIO_UDP_OFFER else Type.AUDIO_OFFER,binding.request,payload) }
                                finally { payload.fill(0) }
                            } catch(_: Exception) { if(audioOwner(binding) && gate.owns(binding)) audioStatus(binding,"FAILED_AUDIO_RECOVERY") }
                        } } catch(_: RejectedExecutionException) { audioStatus(binding,"FAILED_AUDIO_WORKER_BUSY") }
                    }
                    Type.AUDIO_PCM, Type.AUDIO_BIND, Type.AUDIO_OFFER, Type.AUDIO_STATUS -> error("Audio rejected on control channel")
                    Type.SESSION_END, Type.SESSION_END_ACK -> checkNotNull(sessionEnd).receive(msg) { endSession() }
                    Type.LAUNCH -> { check(msg.request == 0L && msg.bytes.isEmpty()); launch() }
                    Type.WALL -> {
                        check(!receivedWall && msg.request == 0L && msg.bytes.size in 7..96_000)
                        receivedWall = true
                        val b = ByteBuffer.wrap(msg.bytes)
                        val permitted = b.get().toInt()
                        check(permitted in 0..1)
                        val n = b.int
                        check(n in 1..320 && b.remaining() > n)
                        val name = ByteArray(n).also { b.get(it) }.toString(Charsets.UTF_8)
                        launchAllowed = permitted == 1
                        card(name, ByteArray(b.remaining()).also { b.get(it) }, launchAllowed)
                    }
                    Type.START, Type.CONFIG, Type.FRAME -> error("Media rejected on control channel")
                    Type.MEDIA_REBIND_REQUEST -> {
                        val token = runCatching { MediaBinding.parse(msg.bytes) }.getOrNull() ?: continue
                        if (token.request == msg.request) requestRebind(token, null)
                    }
                    Type.MEDIA_REBIND_READY -> synchronized(requestLock) {
                        val token = runCatching { MediaBinding.parse(msg.bytes) }.getOrNull()
                        val state = rebind
                        if (token != null && token.request == msg.request && active.get() == msg.request && state?.matches(token) == true) {
                            if (state.state == MediaRebindState.Phase.BOUND) startBoundReader(token)
                        }
                        Unit
                    }
                    Type.END -> synchronized(requestLock) {
                        val token = runCatching { MediaBinding.parse(msg.bytes) }.getOrNull()
                        if (token != null && token.request == msg.request && (rebind?.end(token) == true || rebind?.acknowledgeEnd(token) == true)) {
                            audio.get()?.normalIntent()
                            send(Type.END_ACK, msg.request, token.encode())
                            if (active.get() == msg.request) { reset(msg.request); awaitPeerCleanup(msg.request) }
                        }
                        Unit
                    }
                    Type.END_ACK -> Unit
                    Type.TARGET_EXITING -> synchronized(requestLock) {
                        val id = msg.request
                        terminal(id, if (msg.type == Type.TARGET_EXITING) Stage.INTENT else Stage.CLEANUP, Reason.ATTEMPT)
                        if (id > 0 && (active.get() == id || pendingPeerReturn == id || resetRequest == id)) {
                            check(msg.bytes.isEmpty())
                            if (returnAlignment?.intent(id, System.nanoTime()) == true) {
                                audio.get()?.normalIntent()
                                terminal(id, Stage.INTENT, Reason.SUCCESS)
                                mark(id, "target_exiting_intent accepted=true classification=normal")
                                if (active.get() == id) {
                                    reset(id)
                                    awaitPeerCleanup(id)
                                }
                                // Already reset by EOF or local RETURN: no back RETURN, no reentry.
                            } else {
                                terminal(id, Stage.INTENT, Reason.SKIPPED)
                                mark(id, "target_exiting_intent accepted=false late_or_repeated=true")
                            }
                        }
                        Unit
                    }
                    Type.RETURN, Type.ERROR -> synchronized(requestLock) {
                        val id = msg.request
                        terminal(id, if (msg.type == Type.TARGET_EXITING) Stage.INTENT else Stage.CLEANUP, Reason.ATTEMPT)
                        if (id > 0 && (active.get() == id || pendingPeerReturn == id)) {
                            check(msg.type != Type.RETURN || msg.bytes.isEmpty())
                            if(msg.type==Type.RETURN)audio.get()?.normalIntent()
                            returnAlignment?.cleanup(id)
                            terminal(id, Stage.CLEANUP, if (msg.type == Type.ERROR) Reason.FAILURE else Reason.SUCCESS)
                            val reason = if (msg.type == Type.ERROR) "手机报告目标失败；请查看手机诊断。" else null
                            media?.record(Metric(Phase.WALL_RETURN_RX, id,
                                outcome = if (reason == null) Outcome.OK else Outcome.FAILED))
                            if (pendingPeerReturn == id) {
                                pendingPeerReturn = 0L
                                if (reason != null) resetStatus = reason
                            } else reset(id, reason)
                        }
                        Unit
                    }
                    else -> error("Unexpected message direction")
                }
            }
        } catch (e: Exception) {
            if (!closed.get()) {
                mark(active.get(), "receiver_terminal reason=${e.javaClass.simpleName}")
                closeWithReason("连接结束或探针失败：${e.javaClass.simpleName}", cause = e, stage = Stage.CONTROL_READ)
            }
        } finally {
            if (reading) {
                mark(active.get(), "read_terminal channel=control readStartNs=${wire.startNs} " +
                    "readNs=${wire.readNs} decryptNs=${wire.decryptNs} availableBytes=${wire.availableBytes} recordBytes=${wire.recordBytes}")
                media?.record(Metric(Phase.READ_TERMINAL, 0,
                    wire.recordBytes.toLong(), outcome = Outcome.INCOMPLETE, waitNs = wire.startNs,
                    queue = wire.availableBytes, ioNs = wire.readNs, cryptoNs = wire.decryptNs))
            }
            trace.tail("tail")
            code.fill(0)
            close()
            if (videoDone.get()) media?.finish()
        }
    }, "tvlink-receiver").start()

    private fun receiveVideo(peer: SecureLink, request: Long, token: MediaBinding) = Thread({
        val generation = token.generation
        val tcp=debug?.observeVideo(peer.diagnosticSocket,request,generation)
        val state = checkNotNull(rebind)
        var decoder: AsyncDecoder? = null
        var decoderRequest = 0L
        var startingRequest = 0L
        val recovery = RecoveryReceiver()
        var timeline: DecoderTimeline? = null
        fun invalidateDecoder() {
            // Invalidate callbacks before any blocking owner-thread release, outside requestLock.
            synchronized(requestLock) { if (active.get() == request && state.generation(generation)) codecEpoch.invalidate(request) }
            val old = decoder
            decoder = null
            if (old != null) {
                val start = System.nanoTime()
                val ok = old.release()
                media?.record(Metric(Phase.VIDEO_RECOVERY, request, durationNs = System.nanoTime() - start,
                    outcome = if (ok) Outcome.OK else Outcome.FAILED))
                check(ok) { "recovery_codec_release" }
            }
        }
        val recoveryWatch = timer.scheduleAtFixedRate({
            if (!closed.get() && active.get() == request && state.callback(generation)) {
                runCatching { recovery.tick() }.onFailure {
                    requestRebind(token.copy(cause = MediaBinding.Cause.DECODER), it, Origin.TV_RECOVERY_TICK)
                }
                recovery.snapshot()?.let { mark(request, it) }
            }
        }, 100, 100, TimeUnit.MILLISECONDS)
        var nextResourcesNs = 0L
        var failureOrigin = Origin.TV_VIDEO_READ
        val wire = SecureLink.ReadTiming()
        val trace = ReceiverTrace(::mark)
        try {
            while (!closed.get() && active.get() == request && state.callback(generation)) {
                failureOrigin = Origin.TV_VIDEO_READ
                tcp?.io(true)
                val msg = try { peer.read(wire) } finally { tcp?.io(false) }
                val current = active.get()
                if (current != request || !state.callback(generation)) break
                if (msg.request != request) { msg.bytes.fill(0); continue }
                when (msg.type) {
                    Type.START -> if (current != 0L && msg.request == current) {
                        check(startingRequest != current)
                        val size = ProbeMedia.parseSize(msg.bytes)
                        startingRequest = current
                        mark(current, "startup encoderReported=${size.width}x${size.height} requestedFps=60")
                    }
                    Type.CONFIG -> if (current != 0L && msg.request == current) {
                        val destination = checkNotNull(surface?.takeIf { it.isValid })
                        check(startingRequest == current)
                        failureOrigin = Origin.TV_CONFIG
                        val config = recovery.config(msg.bytes)
                        RecoveryVideo.parseConfig(msg.bytes) // Validate the codec epoch; socket generation is separate.
                        val epoch = decoderSequence.incrementAndGet()
                        invalidateDecoder()
                        if (closed.get() || active.get() != current || !state.callback(generation)) break
                        val (sps, pps) = ProbeMedia.parseConfig(config)
                        // API 28 cannot report isHardwareAccelerated; use the vendor decoder proven in ENV-002.
                        val candidate = listCodecs(false) {}.first { it.mime == AVC && it.name == "OMX.amlogic.avc.decoder.awesome" }
                        val format = MediaFormat.createVideoFormat(AVC, ProbeMedia.WIDTH, ProbeMedia.HEIGHT).apply {
                            setInteger(MediaFormat.KEY_FRAME_RATE, ProbeMedia.FPS)
                            setByteBuffer("csd-0", ByteBuffer.wrap(sps)); setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                        }
                        if (timeline == null) timeline = mediaDirectory?.let { directory ->
                            val traceDirectory = if (generation == 1L) directory else java.io.File(directory, "media-generation-$generation").apply { check(mkdir()) }
                            DecoderTimeline.open(traceDirectory, peer.sessionTag, current)
                        }
                        decoderTiming = timeline
                        timeline?.display(context, surfaceGeometry(), destination.isValid)
                        synchronized(requestLock) {
                            if (!closed.get() && active.get() == current) codecEpoch.activate(current, epoch)
                        }
                        val d = AsyncDecoder(current,
                            { !closed.get() && active.get() == current && state.callback(generation) && codecEpoch.accepts(current, epoch) && destination.isValid },
                            { mark(current, it) },
                            { failure -> if (state.callback(generation) && codecEpoch.accepts(current, epoch)) requestRebind(token.copy(cause = MediaBinding.Cause.DECODER), failure, Origin.TV_DECODER_CALLBACK) },
                            timeline, finishTimeline = false, outputReleased = { recovery.output() },
                        ).also { decoder = it }
                        decoderRequest = current
                        d.start(candidate.name, format, destination) { pts, ns ->
                            synchronized(requestLock) {
                                if (state.callback(generation) && codecEpoch.accepts(current, epoch) && pts >= 0 && pts != Long.MAX_VALUE) {
                                    recovery.rendered()
                                    onFrameRendered(current, pts, ns, token)
                                }
                            }
                        }
                        mark(current, "decoder_started codec=${candidate.name} hardware=unknown_api_28 pipeline=async_single_slot")
                    }
                    Type.FRAME -> if (current != 0L && msg.request == current) {
                        check(surface?.isValid == true)
                        failureOrigin = Origin.TV_FRAME
                        val record = RecoveryVideo.parseFrame(msg.bytes)
                        if (!recovery.frame(record)) continue
                        if (state.state == MediaRebindState.Phase.AWAIT_CONFIG_IDR)
                            check(state.configIdr(generation, record.kind == RecoveryVideo.Kind.IDR))
                        val d = checkNotNull(decoder)
                        val frame = record.frame
                        decoderTiming?.receiver?.row(DecoderTimeline.RX, wire.startNs, frame.id, frame.ptsUs,
                            wire.readNs, wire.decryptNs, wire.copyNs, wire.availableBytes.toLong())
                        trace.begin(current, frame.id, frame.ptsUs, frame.size)
                        var outcome = "interrupted"
                        try {
                            tcp?.io(true,frame.id,frame.ptsUs,2)
                            val queued = try { d.submit(frame, trace, wire.startNs + wire.readNs) } finally { tcp?.io(false,ioStage=2) }
                            if (active.get() != current || !state.callback(generation)) continue
                            if (queued) { recovery.submitted(); outcome = "ok" }
                            else {
                                outcome = "recovery_drop"
                                observeVideoFailure(token, Origin.TV_INPUT_EXPIRE, null, VideoFailureOrigin.Signal.SLOT_EXPIRY)
                                failureOrigin = Origin.TV_INPUT_EXPIRE
                                val epoch = recovery.invalidate(frame.id)
                                synchronized(requestLock) { if (active.get() == current) codecEpoch.invalidate(request) }
                                check(send(Type.MEDIA_RESYNC, current, token.withPayload(RecoveryVideo.resync(epoch))))
                                invalidateDecoder()
                            }
                        } finally {
                            trace.finish(wire, outcome)
                            media?.record(Metric(Phase.DECODER, frame.id, frame.size.toLong(), frame.ptsUs,
                                durationNs = trace.inputNs, queue = wire.availableBytes,
                                outcome = if (outcome == "ok") Outcome.OK else Outcome.INCOMPLETE,
                                cryptoNs = wire.decryptNs, ioNs = wire.readNs, copyNs = trace.copyNs,
                                checkNs = wire.copyNs, recordNs = trace.queueNs, codec = 2,
                                waitNs = wire.startNs))
                        }
                        if (wire.startNs >= nextResourcesNs) {
                            nextResourcesNs = wire.startNs + 1_000_000_000L
                            decoderTiming?.display(context, surfaceGeometry(), surface?.isValid == true)
                            mark(current, probeResources(context))
                            media?.record(resourceMetric(context, processCpu = true))
                        }
                    }
                    else -> error("Control rejected on video channel")
                }
            }
        } catch (e: Exception) {
            synchronized(requestLock) {
                if (!closed.get() && active.get() == request && state.callback(generation)) {
                    if (e is java.io.EOFException && state.awaitNormalEnd(token)) {
                        rendered = 0; codecEpoch.invalidate(request); visual(request, false)
                        terminal(request, Stage.EOF_CLASSIFICATION, Reason.PENDING_CONTROL, e)
                        timer.schedule({
                            if (!closed.get() && active.get() == request && state.pendingEnd(token))
                                requestRebind(token.copy(cause = MediaBinding.Cause.EOF), e, Origin.TV_VIDEO_READ)
                        }, 200, TimeUnit.MILLISECONDS)
                    } else requestRebind(token.copy(cause = MediaBinding.Cause.DECODER), e, failureOrigin)
                }
            }
        } finally {
            recoveryWatch.cancel(false)
            recovery.snapshot(force = true)?.let { mark(request, it) }
            recovery.close()
            synchronized(requestLock) { if ((active.get() == request || resetRequest == request) && state.generation(generation)) codecEpoch.invalidate(request) }
            peer.close();tcp?.afterSocketClose()
            trace.tail("video_tail")
            try { decoder?.let { releaseDecoder(it, decoderRequest) } }
            catch (e: Exception) { closeWithReason("解码器清理失败", "cleanup_failure", e, Stage.DECODER_RELEASE) }
            finally {
                timeline?.finish()
                videoDone.set(true)
                if (closed.get()) media?.finish()
            }
        }
    }, "tvlink-video-read-g${token.generation}").apply { start() }

    private fun controlSession() = checkNotNull(link).sessionId

    fun isRecovering(request: Long, generation: Long? = null) = active.get() == request && (rebind?.recovering() == true || rebind?.state == MediaRebindState.Phase.PENDING_END) && (generation == null || rebind?.binding?.generation == generation)

    fun surfaceReady(request: Long, generation: Long, fresh: Surface) = synchronized(requestLock) {
        val wait = surfaceWait
        if (!closed.get() && fresh.isValid && active.get() == request && wait?.first?.generation == generation && rebind?.matches(wait.first) == true) {
            surface = fresh
            wait.second.complete(fresh)
        }
        Unit
    }

    private fun observeVideoFailure(token: MediaBinding, origin: Origin, error: Throwable?,
                                    signal: VideoFailureOrigin.Signal? = null) = VideoFailureOrigin.safely {
        val state = rebind
        if (!closed.get() && active.get() == token.request && state?.binding?.session == token.session)
            videoFailure.record(state.binding.generation, token.generation, origin, error, fixedSignal = signal ?: VideoFailureOrigin.signal(error))?.let { mark(token.request, it) }
    }

    private fun requestRebind(failure: MediaBinding, error: Throwable?, origin: Origin = Origin.TV_PEER_REBIND) = synchronized(requestLock) {
        val state = rebind ?: return@synchronized
        if (closed.get() || active.get() != failure.request || returnAlignment?.normal == true) return@synchronized
        observeVideoFailure(failure, origin, error)
        when (state.failure(failure, link != null && failure.session == controlSession(), launchAllowed)) {
            MediaRebindState.Decision.START -> {
                val token = state.binding
                terminal(failure.request, Stage.VIDEO_READ, Reason.FAILURE, error)
                rendered = 0; codecEpoch.invalidate(failure.request)
                visual(failure.request, false)
                cancelAudio()
        videoListener?.close(); videoListener = null
                videoLink?.close()
                mark(failure.request, "media_failed generation=${failure.generation} cause=${failure.cause} result=failed rebindGeneration=${token.generation}")
                // EOF has already had its 200ms normal-END window. Confirmed media failure
                // needs no extra alignment delay; END can still cancel every handoff phase.
                timer.schedule({
                    if (!closed.get() && active.get() == token.request && state.matches(token))
                        rebinder.execute { rebindTv(state, token) }
                }, 0, TimeUnit.MILLISECONDS)
            }
            MediaRebindState.Decision.EXHAUSTED -> requestReturn(failure.request, "视频重绑预算耗尽，已返墙")
            else -> Unit
        }
        Unit
    }

    private fun rebindTv(state: MediaRebindState, token: MediaBinding) {
        try {
            val old = videoReader
            val budget = state.remainingMs(); check(budget > 0)
            check(MediaThreadHandoff.stopped(old, budget, 3000) && videoDone.get()) { "old_reader_or_decoder_not_released" }
            val wait = java.util.concurrent.CompletableFuture<Surface>()
            synchronized(requestLock) {
                check(!closed.get() && active.get() == token.request && state.matches(token))
                check(state.resourcesReleased(token, true))
                surface = null
                surfaceWait = token to wait
                recoverSurface(token.request, token.generation)
            }
            wait.get(state.remainingMs().also { check(it > 0) }, TimeUnit.MILLISECONDS)
            synchronized(requestLock) {
                check(!closed.get() && active.get() == token.request && state.offered(token))
                val listener = VideoListener(token.session, token.request,
                    { !closed.get() && active.get() == token.request && state.matches(token) },
                    { video -> synchronized(requestLock) {
                        if (closed.get() || active.get() != token.request || !state.bound(token)) video.close()
                        else {
                            videoLink = video
                            send(Type.MEDIA_REBIND_BOUND, token.request, token.encode())
                        }
                    } },
                    { failure -> synchronized(requestLock) {
                        if (!closed.get() && active.get() == token.request && state.matches(token)) {
                            state.fail(token); requestReturn(token.request, "视频重绑认证失败")
                        }
                    } }, token.generation, token.cause, state.remainingMs().also { check(it > 0) })
                videoListener = listener
                val offer = listener.offer.encode()
                listener.start()
                check(send(Type.MEDIA_REBIND_OFFER, token.request, offer))
                timer.schedule({ synchronized(requestLock) {
                    if (!closed.get() && active.get() == token.request && state.matches(token) && state.expired()) {
                        state.fail(token); requestReturn(token.request, "视频重绑超时，已返墙")
                    }
                } }, state.remainingMs(), TimeUnit.MILLISECONDS)
            }
        } catch (e: Exception) {
            synchronized(requestLock) {
                if (!closed.get() && active.get() == token.request && state.matches(token)) {
                    terminal(token.request, Stage.DECODER_RELEASE, Reason.FAILURE, e)
                    state.fail(token); requestReturn(token.request, "视频重绑资源交接失败，已返墙")
                }
            }
        }
    }

    private fun startBoundReader(token: MediaBinding) {
        val state = rebind ?: return
        val video = videoLink ?: return
        if (!state.ready(token)) return
        surfaceWait = null
        firstDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        videoDone.set(false)
        videoReader = receiveVideo(video, token.request, token)
        timer.schedule({ synchronized(requestLock) {
            if (!closed.get() && active.get() == token.request && state.matches(token) && rendered == 0L)
                requestReturn(token.request, "重绑首帧超时，已返墙")
        } }, 8, TimeUnit.SECONDS)
        mark(token.request, "rebind_ready generation=${token.generation} result=await_config_real_idr_and_codec_callback")
    }

    fun wallMetric(phase: Phase, id: Long = 0) {
        media?.record(Metric(phase, id))
        if (phase == Phase.WALL_ENABLED && id != 0L) media?.finish()
    }

    fun wallLive(): Boolean = !closed.get() && link != null

    fun launch() = synchronized(requestLock) {
        val wall = FocusPolicy.currentWall(true, wallLive(), active.get())
        if (endRequested.get() || !FocusPolicy.canLaunch(wall, launchAllowed, resetRequest == 0L, surface?.isValid == true)) return
        val request = requests.next()
        media?.finish()
        mediaDirectory = debug?.mediaDirectory(request)
        media = mediaDirectory?.let(ProbeEvidence::openSessionMedia)
        media?.record(Metric(Phase.BEGIN, request))
        if (debug?.record("launch", request) == false) {
            closeWithReason("Debug 无法记录请求", "evidence_unavailable")
            return
        }
        firstDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        returnAlignment = ReturnAlignment(request)
        active.set(request)
        audioRecovery=dev.tvlink.protocol.AudioRecoveryGate()
        videoFailure = VideoFailureOrigin.First()
        rebind = MediaRebindState(controlSession(), request, coordinator = true)
        codecEpoch.begin(request)
        status("等待手机目标首帧")
        mark(request, "launch_requested")
        val controlPeer = checkNotNull(link)
        val listener = VideoListener(controlPeer.sessionId, request,
            { !closed.get() && active.get() == request && rebind?.binding?.generation == 1L },
            { video -> synchronized(requestLock) {
                if (closed.get() || active.get() != request || rebind?.binding?.generation != 1L) video.close()
                else {
                    videoLink = video
                    videoDone.set(false)
                    videoReader = receiveVideo(video, request, checkNotNull(rebind).binding)
                }
            } },
            { failure -> synchronized(requestLock) {
                if (!closed.get() && active.get() == request) requestReturn(request, "视频认证失败：${failure.javaClass.simpleName}")
            } },
        )
        videoListener = listener
        listener.start()
        if (!send(Type.LAUNCH, request)) { listener.close(); return }
        if (!send(Type.VIDEO_OFFER, request, listener.offer.encode())) { listener.close(); return }
        timer.schedule({
            synchronized(requestLock) {
                if (rendered != request && !closed.get() && active.get() == request &&
                    rebind?.binding?.generation == 1L && rebind?.recovering() != true && rebind?.state != MediaRebindState.Phase.PENDING_END) {
                    requestReturn(request, "首帧超时，已返墙")
                }
            }
        }, (firstDeadlineNs - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        Unit
    }

    fun returnToWall(id: Long) = synchronized(requestLock) {
        if (active.get() != id || resetRequest != 0L) return@synchronized
        if (id == 0L) endSession() else requestReturn(id)
        Unit
    }

    private fun endSession() {
        if (closed.get() || !endRequested.compareAndSet(false, true)) return
        synchronized(requestLock) {
            audio.get()?.normalIntent()
            val exchange = sessionEnd
            if (exchange == null) {
                Thread({ closeWithReason("会话尚未认证") }, "tvlink-end-failure").start()
                return
            }
            exchange.request()
            timer.schedule({ if (!closed.get()) closeWithReason("结束清理或握手超时", "cleanup_timeout") }, 8, TimeUnit.SECONDS)
            val id = active.get()
            if (id != 0L) requestReturn(id)
            else if (resetRequest == 0L && pendingPeerReturn == 0L && videoDone.get()) exchange.cleaned()
        }
    }

    private fun requestReturn(id: Long, reason: String? = null) {
        if(reason==null)audio.get()?.normalIntent()
        if (!reset(id, reason)) return
        // Receiver release alone is not permission to launch again; wait for the phone's cleanup response.
        awaitPeerCleanup(id)
        rebind?.binding?.let { send(Type.END, id, it.encode()) }
        send(Type.RETURN, id)
    }

    private fun awaitPeerCleanup(id: Long) {
        lastRequest = id
        terminal(id, Stage.CLEANUP, Reason.ATTEMPT)
        pendingPeerReturn = id
        timer.schedule({
            synchronized(requestLock) {
                if (pendingPeerReturn == id && !closed.get()) closeWithReason("手机清理回执超时", "cleanup_timeout")
            }
        }, 8, TimeUnit.SECONDS)
    }

    fun requestId() = active.get()

    fun inputGeneration() = rebind?.binding?.generation?.takeIf { inputRequest() != null }

    fun inputRequest() = synchronized(requestLock) {
        rendered.takeIf { !endRequested.get() && it != 0L && active.get() == it && returnAlignment?.allowsCallback(it) == true && rebind?.let { state -> state.input(state.binding) } == true }
    }

    fun input(id: Long, input: TargetInput, generation: Long? = inputGeneration()) = synchronized(requestLock) {
        val token = rebind?.binding
        if (!endRequested.get() && token != null && token.generation == generation && id != 0L && active.get() == id && rendered == id && returnAlignment?.allowsCallback(id) == true && rebind?.input(token) == true) send(Type.MEDIA_INPUT, id, token.withPayload(input.encode()))
        Unit
    }

    private fun onFrameRendered(id: Long, pts: Long, ns: Long, token: MediaBinding) = synchronized(requestLock) {
        if (closed.get() || endRequested.get() || active.get() != id || surface?.isValid != true || returnAlignment?.allowsCallback(id) != true || rebind?.matches(token) != true) return
        if (rendered == 0L || ns - lastCallbackNs >= 1_000_000_000L) {
            lastCallbackNs = ns
            mark(id, "codec_callback ptsUs=$pts renderNs=$ns evidence=not_panel")
        }
        if (rendered == 0L && System.nanoTime() < firstDeadlineNs && rebind?.firstFrame(token) == true && send(Type.MEDIA_FIRST_FRAME, id, token.encode())) {
            media?.record(Metric(Phase.FIRST_FRAME, id, ptsUs = pts))
            rendered = id
            audioFirstFrame.set(token)
            visual(id, true)
        }
    }

    private fun reset(id: Long, reason: String? = null): Boolean = synchronized(requestLock) {
        if (!active.compareAndSet(id, 0)) return false
        cancelAudio()
        debug?.record("reset", id, JSONObject().put("failed", reason != null)
            .put("classification", if (returnAlignment?.awaitingIntent == true) "pending_control" else if (reason != null) "failure" else "return"))
        decoderTiming?.control?.row(DecoderTimeline.STOP, System.nanoTime(), id, a = 1)
        rendered = 0L
        rebind?.cancel()
        surfaceWait?.second?.completeExceptionally(IllegalStateException("request_ended")); surfaceWait = null
        codecEpoch.invalidate(id)
        cancelAudio()
        videoListener?.close(); videoListener = null
        videoLink?.close(); videoLink = null
        resetRequest = id
        resetStatus = reason
        resetSinceNs = System.nanoTime()
        visual(id, false)
        mark(id, "returned")
        true
    }

    private fun releaseDecoder(d: AsyncDecoder, request: Long) {
        val start = System.nanoTime()
        decoderTiming?.display(context, surfaceGeometry(), surface?.isValid == true)
        val released = runCatching { d.release() }.getOrDefault(false)
        decoderTiming = null
        val elapsed = System.nanoTime() - start
        maxReleaseNs = maxOf(maxReleaseNs, elapsed)
        media?.record(Metric(Phase.WALL_RELEASE, request, durationNs = elapsed,
            outcome = if (released) Outcome.OK else Outcome.FAILED))
        mark(request, "decoder_release thread=tvlink-decoder awaitThread=${Thread.currentThread().name} elapsedNs=$elapsed maxNs=$maxReleaseNs released=$released")
        debug?.record("release", request, JSONObject().put("released", released))
        terminal(request, Stage.DECODER_RELEASE, if (released) Reason.SUCCESS else Reason.FAILURE)
        check(released) { "Decoder release failed" }
    }

    private fun audioOwner(binding: MediaBinding) = !closed.get() && !endRequested.get() && paired!=null && launchAllowed &&
        active.get()==binding.request && returnAlignment?.allowsCallback(binding.request)==true && rebind?.matches(binding)==true &&
        rebind?.recovering()!=true && rebind?.state!=MediaRebindState.Phase.PENDING_END &&
        (binding.generation==1L || (audioFirstFrame.get()==binding && rebind?.input(binding)==true))
    private fun cancelAudio() { audioFirstFrame.set(null);audioRecovery.cancel();pendingAudio.getAndSet(null)?.discardUnstarted();audio.getAndSet(null)?.close();audioListener?.close();audioListener=null }
    private val audioStatusGate=dev.tvlink.protocol.AudioStatusGate()
    private fun audioStatus(binding: MediaBinding, text: String) {
        if(!audioOwner(binding) || !audioRecovery.owns(binding) || !audioStatusGate.accept(binding.request,binding.generation,text))return
        val peer=link ?: return
        try { sender.execute {
            if(audioOwner(binding) && audioRecovery.owns(binding) && audioStatusGate.matches(binding.request,binding.generation,text))
                runCatching { peer.write(Type.AUDIO_STATUS,binding.request,dev.tvlink.protocol.AudioStatusPacket.encode(binding,text)) }
        } } catch(_: RejectedExecutionException) { Log.w("TvLinkAudio","statusDropped=true controlQueueFull=true") }
    }

    private fun send(type: Type, request: Long = 0, bytes: ByteArray = ByteArray(0)): Boolean {
        val peer = link ?: return false
        if (closed.get() || sessionEnd?.state?.cleanedForEnd() == true && type == Type.PING) return false
        return try {
            sender.execute {
                if (closed.get() || (sessionEnd?.state?.cleanedForEnd() == true && type == Type.PING || endRequested.get() && type in setOf(Type.LAUNCH, Type.FIRST_FRAME, Type.INPUT, Type.VIDEO_RESYNC, Type.MEDIA_INPUT, Type.MEDIA_FIRST_FRAME, Type.MEDIA_RESYNC, Type.MEDIA_REBIND_OFFER, Type.MEDIA_REBIND_BOUND))) return@execute
                if ((type == Type.LAUNCH || type == Type.FIRST_FRAME || type == Type.INPUT || type == Type.VIDEO_RESYNC) && active.get() != request) return@execute
                if (type in setOf(Type.MEDIA_INPUT, Type.MEDIA_FIRST_FRAME, Type.MEDIA_RESYNC, Type.MEDIA_REBIND_OFFER, Type.MEDIA_REBIND_BOUND)) {
                    val token = if (type == Type.MEDIA_REBIND_OFFER)
                        runCatching { dev.tvlink.protocol.VideoOffer.parseRebind(bytes, peer.sessionId, request).let { offer -> offer.mediaBinding.also { offer.erase() } } }.getOrNull()
                    else runCatching { MediaBinding.parse(bytes, bytes.size - MediaBinding.SIZE) }.getOrNull()
                    if (token == null || active.get() != request || rebind?.matches(token) != true ||
                        (type == Type.MEDIA_INPUT && rebind?.input(token) != true)) return@execute
                }
                runCatching { peer.write(type, request, bytes) }.onFailure {
                    mark(request, "send_failed type=$type reason=${it.javaClass.simpleName} depth=${sender.queue.size}")
                    closeWithReason("连接写入失败：${it.javaClass.simpleName}", cause = it, stage = Stage.CONTROL_WRITE)
                }
                if (type == Type.VIDEO_OFFER || type == Type.MEDIA_REBIND_OFFER || type == Type.AUDIO_OFFER) bytes.fill(0)
            }
            true
        } catch (_: RejectedExecutionException) {
            mark(request, "send_queue_rejected type=$type depth=${sender.queue.size}")
            closeWithReason("控制发送队列已满，连接已关闭。")
            false
        }
    }

    fun surfaceVisible(request: Long, width: Int, height: Int, rootWidth: Int, rootHeight: Int) = synchronized(requestLock) {
        if (!closed.get() && active.get() == request && rendered == request && surface?.isValid == true &&
            width > 0 && height > 0 && rootWidth > 0 && rootHeight > 0) {
            debug?.record("surface", request, JSONObject().put("pair_cleared", true).put("width", width)
                .put("height", height).put("root_width", rootWidth).put("root_height", rootHeight))
        }
        Unit
    }

    private fun mark(id: Long, detail: String) {
        Log.i("TvLinkProbe", "session=${link?.sessionTag} request=$id clock=tv_monotonic ns=${System.nanoTime()} $detail")
    }

    override fun close() = closeWithReason(null)

    private fun closeWithReason(reason: String?, terminal: String = if (reason == null) "closed" else "session_failure", cause: Throwable? = null, stage: Stage = Stage.CLOSE) = synchronized(requestLock) {
        if (!closed.compareAndSet(false, true)) return
        rebind?.cancel()
        surfaceWait?.second?.completeExceptionally(IllegalStateException("session_ended")); surfaceWait = null
        audioWorker.shutdownNow()
        rebinder.shutdownNow()
        codecEpoch.close()
        val id = active.get().takeIf { it != 0L } ?: pendingPeerReturn.takeIf { it != 0L } ?: resetRequest.takeIf { it != 0L } ?: lastRequest
        val category = when (terminal) {
            "closed" -> Reason.CLOSED
            "cleanup_failure" -> Reason.CLEANUP_FAILURE
            "cleanup_timeout" -> Reason.CLEANUP_TIMEOUT
            "evidence_unavailable" -> Reason.EVIDENCE_UNAVAILABLE
            else -> Reason.SESSION_FAILURE
        }
        this.terminal(id, Stage.CLOSE, category, cause)
        if (stage != Stage.CLOSE) this.terminal(id, stage, Reason.FAILURE, cause)
        val previous = active.getAndSet(0)
        if (previous != 0L) decoderTiming?.control?.row(DecoderTimeline.STOP, System.nanoTime(), previous, a = 2)
        rendered = 0L
        surface = null
        cancelAudio()
        runCatching { videoListener?.close() }; videoListener = null
        runCatching { videoLink?.close() }; videoLink = null
        runCatching { client?.close() }
        runCatching { server.close() }
        sender.shutdownNow(); timer.shutdownNow()
        sessionEnd?.close()
        debug?.end(terminal)
        stopped(reason)
    }
}
