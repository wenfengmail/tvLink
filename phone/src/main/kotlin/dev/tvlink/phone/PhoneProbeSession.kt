package dev.tvlink.phone

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Binder
import android.os.SystemClock
import android.util.Log
import dev.tvlink.diagnostics.AVC
import dev.tvlink.diagnostics.SessionDebug
import dev.tvlink.protocol.SessionLaunches
import org.json.JSONObject
import dev.tvlink.diagnostics.encoderFormat
import dev.tvlink.diagnostics.listCodecs
import dev.tvlink.diagnostics.probeResources
import dev.tvlink.diagnostics.resourceMetric
import dev.tvlink.protocol.Control
import dev.tvlink.protocol.ProbeEvidence
import dev.tvlink.protocol.ProbeEvidence.Metric
import dev.tvlink.protocol.ProbeEvidence.Outcome
import dev.tvlink.protocol.ProbeEvidence.Phase
import dev.tvlink.protocol.evidence
import dev.tvlink.protocol.writeObserver
import dev.tvlink.protocol.RecoveringVideoQueue
import dev.tvlink.protocol.RecoveryVideo
import dev.tvlink.protocol.MediaThreadHandoff
import dev.tvlink.protocol.MediaBinding
import dev.tvlink.protocol.MediaRebindState
import dev.tvlink.protocol.VideoOffer
import dev.tvlink.protocol.ProbeMedia
import dev.tvlink.protocol.SecureLink
import dev.tvlink.protocol.SecureLink.Type
import dev.tvlink.protocol.TargetInput
import dev.tvlink.protocol.TargetReadiness
import dev.tvlink.protocol.TerminalReceipt
import dev.tvlink.protocol.VideoFailureOrigin
import dev.tvlink.protocol.VideoFailureOrigin.Origin
import dev.tvlink.protocol.TerminalReceipt.Stage
import dev.tvlink.protocol.TerminalReceipt.Reason
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class PhoneProbeSession(
    private val shell: IShellDiagnostics,
    private val component: String,
    private val card: ByteArray,
    private val event: (Event) -> Unit,
    private val stopped: (String?) -> Unit,
    private val diagnosticLoopbackPort: Int? = null,
    private val context: Context? = null,
    private val debug: SessionDebug? = null,
    private val authorized: () -> Boolean = { true },
    private val paired: dev.tvlink.pair.PairedConnection.Connection? = null,
    private val nativeSource: Boolean = false,
    private val audioEnabled: Boolean = false,
    private val debugAudioFixture: Boolean = false,
) : Closeable {
    sealed interface Event {
        data object Authenticated : Event
        data class Audio(val request: Long, val generation: Long, val status: String) : Event
        data class Starting(val request: Long) : Event
        data class Active(val request: Long) : Event
        data class Recovering(val request: Long) : Event
        data class Exiting(val request: Long) : Event
        data class Wall(val request: Long, val error: String?) : Event
    }

    private val socket = paired?.socket ?: Socket()
    private val control = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(16))
    private val rebinder = Executors.newSingleThreadExecutor()
    private val audioWorker = ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,ArrayBlockingQueue(1))
    private var previousAudio: PhoneAudioWorker? = null
    private val heartbeat = Executors.newSingleThreadScheduledExecutor()
    private val closed = AtomicBoolean()
    @Volatile private var currentLink: SecureLink? = null
    private val receipt = TerminalReceipt(context?.filesDir?.let { java.io.File(it, "last-terminal.json") }) { Log.i("TvLinkTerminal", it) }
    @Volatile private var lastRequest = 0L
    private fun terminal(id: Long, stage: Stage, reason: Reason, error: Throwable? = null) =
        receipt.record(currentLink?.sessionId, id, stage, reason, error, closed.get())
    private val target = AtomicReference<Run?>()
    private val returnGate = TargetReturnGate()
    @Volatile private var sessionEnd: dev.tvlink.protocol.SessionEndExchange? = null
    private val endRequested = AtomicBoolean()
    private val returnInFlight = AtomicBoolean()
    private val launches = SessionLaunches()
    @Volatile private var media: ProbeEvidence? = null
    private class Run(val id: Long, session: String, val owner: Binder = Binder()) {
        val rebind = MediaRebindState(session, id, coordinator = false)
        val videoFailure = VideoFailureOrigin.First()
        val audioRecovery = dev.tvlink.protocol.AudioRecoveryGate()
        val audioStatus = PhoneAudioStatusMerge(owner, id)
        val audio = AtomicReference<PhoneAudioWorker?>()
        val pendingAudioOffer = AtomicReference<dev.tvlink.protocol.AudioOffer?>()
        val boundAck = AtomicReference<Pair<MediaBinding, java.util.concurrent.CompletableFuture<Unit>>?>()
        val queueSwap = AtomicReference<java.util.concurrent.CompletableFuture<RecoveringVideoQueue>?>()
        @Volatile var rebindDrops = 0L
        var pointerDown = false
        var pointerX = 0f
        var pointerY = 0f
        val uiReturn = UiReturnSubmission()
        val offer = java.util.concurrent.CompletableFuture<VideoOffer>()
        val channel = AtomicReference<SecureLink?>()
        val connecting = AtomicReference<Socket?>()
        @Volatile var packets = newQueue()
        fun newQueue() = RecoveringVideoQueue().also { queue -> queue.observeDrops { frame, count, reason ->
            capture?.row(7, System.nanoTime(), frame, -1, count,
                listOf("INITIAL_IDR", "SENDER_CAPACITY", "SENDER_AGE", "RECEIVER_AGE", "MEDIA_REBIND").indexOf(reason).toLong())
        } }
        @Volatile var writer: Thread? = null
        @Volatile var readiness = TargetReadiness(id)
        val firstRecord = AtomicBoolean()
        val sourceFrames = SourceFrameGate(id)
        val encodedEvidence = AtomicReference<NativeSourceEncodedEvidence?>()
        @Volatile var capture: CaptureNumericProbe? = null
        @Volatile var displayTiming: java.util.concurrent.ScheduledExecutorService? = null
        @Volatile var retainedCodec: MediaCodec? = null
        @Volatile var gpu: NativeSourceGpuCapture? = null
        @Volatile var gpuLive = GpuOwnerSnapshot(1_000_000_000L)
        val stop = TargetStopGate()
        @Volatile var firstFrameDeadlineMs = 0L
    }

    fun connect(address: String, code: ByteArray) = Thread({
        try {
            check(!closed.get() && authorized())
            check(diagnosticLoopbackPort == null || (address == "127.0.0.1" && component.isEmpty()))
            if (paired == null) socket.connect(InetSocketAddress(address, diagnosticLoopbackPort ?: SecureLink.PORT), 5_000)
            val tag = AtomicReference("unpaired")
            val link = paired?.link ?: SecureLink.authenticate(socket, code, phone = true) { metric ->
                Log.i("TvLinkProbe", "session=${tag.get()} request=${metric.request} clock=phone_monotonic ns=${System.nanoTime()} $metric")
            }
            currentLink=link
            endExchange(link)
            tag.set(link.sessionTag)
            code.fill(0)
            debug?.let { it.authenticated(link, socket, shell.runtimeUid().also { uid -> check(uid == 2000) }) }
            if (closed.get() || !authorized()) return@Thread
            event(Event.Authenticated)
            link.write(Type.WALL, bytes = card)
            heartbeat.scheduleAtFixedRate({
                if (!authorized()) {
                    closeWithReason("Shizuku 授权已失效", "authorization_lost")
                    return@scheduleAtFixedRate
                }
                if (endRequested.get() && sessionEnd?.state?.cleanedForEnd() == true) return@scheduleAtFixedRate
                runCatching { link.write(Type.PING) }.onFailure { closeWithReason("连接写入失败：${it.javaClass.simpleName}", cause = it, stage = Stage.CONTROL_WRITE) }
            }, 1, 1, TimeUnit.SECONDS)
            while (!closed.get()) {
                val message = link.read()
                when (message.type) {
                    Type.PING -> check(message.request == 0L && message.bytes.isEmpty())
                    Type.SESSION_END, Type.SESSION_END_ACK -> endExchange(link).receive(message) { endSession() }
                    Type.LAUNCH -> returnGate.launch {
                        if (closed.get() || endRequested.get()) return@launch
                        if (!authorized()) {
                            closeWithReason("Shizuku 授权已失效", "authorization_lost")
                            return@launch
                        }
                        when (launches.claim(message.request, message.bytes.isEmpty(), target.get() != null)) {
                            SessionLaunches.Decision.STALE, SessionLaunches.Decision.MALFORMED -> return@launch
                            SessionLaunches.Decision.BUSY -> {
                                link.write(Type.ERROR, message.request, "上一目标仍在退出。".toByteArray())
                                return@launch
                            }
                            SessionLaunches.Decision.ACCEPT -> Unit
                        }
                        val run = Run(message.request, link.sessionId)
                        lastRequest = run.id
                        if (target.compareAndSet(null, run)) {
                            event(Event.Starting(run.id))
                            Thread({ encode(link, run) }, "tvlink-encode").start()
                        }
                    }
                    Type.AUDIO_OFFER, Type.AUDIO_UDP_OFFER, Type.AAC_OFFER -> {
                        val run=target.get()?.takeIf { it.id==message.request && current(it) && audioEnabled && paired!=null }
                        if(run==null) { message.bytes.fill(0);continue }
                        val token=run.rebind.binding
                        val offer=runCatching { if(token.generation==1L) dev.tvlink.protocol.AudioOffer.parse(message.bytes,link.sessionId,run.id)
                            else dev.tvlink.protocol.AudioOffer.parseRebind(message.bytes,link.sessionId,run.id) }.getOrNull()
                        message.bytes.fill(0)
                        if(offer==null) continue
                        if(offer.mediaBinding!=token || !run.audioRecovery.offer(token,audioCurrent(run,token))) { offer.erase();continue }
                        val udpOffer=message.type==Type.AUDIO_UDP_OFFER
                        val aacOffer=message.type==Type.AAC_OFFER
                        if ((debug?.audioAac==true) != aacOffer || (aacOffer && (debug?.audioUdp==true || token.generation!=1L))) { offer.erase();emitAudio(run, Event.Audio(run.id,token.generation,"UNSUPPORTED_AAC_NEGOTIATION"));continue }
                        if(udpOffer && (debug?.audioUdp!=true || token.generation!=1L)) { offer.erase();emitAudio(run, Event.Audio(run.id,token.generation,"UNSUPPORTED_UDP_GENERATION"));continue }
                        if(!run.pendingAudioOffer.compareAndSet(null,offer)) { offer.erase();continue }
                        if(!audioCurrent(run,token)) { run.pendingAudioOffer.compareAndSet(offer,null);offer.erase();continue }
                        try { audioWorker.execute {
                            var transferred=false
                            try {
                                if(!audioCurrent(run,token)) return@execute
                                if(previousAudio?.closeAndAwait()==false) { emitAudio(run, Event.Audio(run.id,token.generation,"FAILED_AUDIO_CLEANUP"));return@execute }
                                if(!audioCurrent(run,token)) return@execute
                                lateinit var audio: PhoneAudioWorker
                                audio=if(aacOffer) PhoneAacAudio(shell,run.owner,offer,socket.inetAddress,
                                    dev.tvlink.protocol.AacOptIn(BuildConfig.DEBUG,audioEnabled,debug?.audioAac==true,debug?.audioUdp==true),
                                    { audioCurrent(run,token) && run.audio.get()===audio },
                                    { text -> if(audioCurrent(run,token) && run.audio.get()===audio) emitAudio(run, Event.Audio(run.id,token.generation,text)) }, evidence=debug?.observeAac(run.id,token.generation)) else PhoneAudio(shell,run.owner,offer,socket.inetAddress,
                                    { audioCurrent(run,token) && run.audio.get()===audio },
                                    { text -> if(audioCurrent(run,token) && run.audio.get()===audio) emitAudio(run, Event.Audio(run.id,token.generation,text)) }, debug?.observeAudio(run.id,token.generation),
                                    { peer -> debug?.observeAuthenticatedAudio(peer,token.session,token.request,token.generation,run.id,run.rebind.binding.generation,audioCurrent(run,token)) },
                                    udpEnabled=dev.tvlink.protocol.UdpAudioTransport.enabled(debug?.audioUdp==true,udpOffer,audioCurrent(run,token),token.generation),debugTransport=debug?.audioUdp==true,
                                    localSuppressionProbe=LocalSuppressionProbePolicy.admit(LocalSuppressionProbePolicy.Admission(
                                        BuildConfig.DEBUG, debug?.localSuppressionProbe==true, debug!=null, paired!=null,
                                        authorized(), audioEnabled, !aacOffer && !udpOffer && debug?.audioUdp!=true && debug?.audioAac!=true, audioCurrent(run,token))),
                                    sourceAppOpsContext=context?.takeIf { SourceAppOpsRuntimeLease.optIn(BuildConfig.DEBUG,
                                        SourceAudioSessionPolicy.flags(debug?.sourceAppOpsProbe==true, debug?.sourceAudioSession==true), nativeSource, debugAudioFixture, audioEnabled, paired!=null,
                                        authorized(), audioCurrent(run,token), !aacOffer && !udpOffer && debug?.audioUdp!=true && debug?.audioAac!=true) },
                                    sourceAudioSession=debug?.sourceAudioSession==true)
                                synchronized(run) {
                                    if(audioCurrent(run,token) && run.audio.compareAndSet(null,audio)) { previousAudio=audio;run.pendingAudioOffer.compareAndSet(offer,null);audio.start();transferred=true }
                                    else audio.discardUnstarted()
                                }
                            } finally { run.pendingAudioOffer.compareAndSet(offer,null);if(!transferred) offer.erase() }
                        } } catch(_: RejectedExecutionException) { run.pendingAudioOffer.compareAndSet(offer,null);offer.erase();emitAudio(run, Event.Audio(run.id,token.generation,"FAILED_AUDIO_WORKER_BUSY")) }
                    }
                    Type.AUDIO_STATUS -> {
                        val run=target.get()?.takeIf { current(it) && it.id==message.request } ?: continue
                        val token=run.rebind.binding
                        val text=runCatching { dev.tvlink.protocol.AudioStatusPacket.parse(message.bytes,token) }.getOrNull()
                        message.bytes.fill(0)
                        if(text!=null && audioCurrent(run,token)) emitAudio(run, Event.Audio(run.id,token.generation,text), PhoneAudioStatusMerge.Source.REMOTE)
                    }
                    Type.AUDIO_PCM, Type.AUDIO_BIND, Type.AUDIO_REQUEST -> error("Audio rejected on control channel")
                    Type.VIDEO_OFFER -> {
                        val run = target.get()?.takeIf { it.id == message.request && current(it) && it.rebind.binding.generation == 1L }
                        val offer = if (run != null) runCatching { VideoOffer.parse(message.bytes, link.sessionId, run.id) }.getOrNull() else null
                        message.bytes.fill(0)
                        if (run == null || offer == null) continue
                        if (!run.offer.complete(offer)) offer.erase()
                    }
                    Type.MEDIA_REBIND_OFFER -> {
                        val run = target.get()?.takeIf { it.id == message.request && current(it) }
                        val offer = if (run != null) runCatching { VideoOffer.parseRebind(message.bytes, link.sessionId, run.id) }.getOrNull() else null
                        message.bytes.fill(0)
                        if (run == null || offer == null) continue
                        synchronized(run) {
                            if (!current(run) || !run.rebind.adopt(offer.mediaBinding, true, authorized())) {
                                offer.erase()
                                if (run.rebind.state == MediaRebindState.Phase.FAILED) stopTarget(run, "REBIND_LIMIT")
                            } else {
                                run.boundAck.set(offer.mediaBinding to java.util.concurrent.CompletableFuture())
                                revokeMediaInput(run)
                                cancelAudio(run)
                                
                                run.packets.abortForRebind(); run.channel.getAndSet(null)?.close()
                                rebinder.execute { rebindPhone(link, run, offer) }
                            }
                        }
                    }
                    Type.MEDIA_REBIND_BOUND -> {
                        val run = target.get()?.takeIf { it.id == message.request && current(it) } ?: continue
                        val token = runCatching { MediaBinding.parse(message.bytes) }.getOrNull() ?: continue
                        val ack = run.boundAck.get()
                        if (run.rebind.matches(token) && ack?.first == token) ack.second.complete(Unit)
                    }
                    Type.END -> {
                        val run = target.get()?.takeIf { it.id == message.request && current(it) } ?: continue
                        val token = runCatching { MediaBinding.parse(message.bytes) }.getOrNull() ?: continue
                        synchronized(run) {
                            if (run.rebind.end(token) || run.rebind.acknowledgeEnd(token)) { link.write(Type.END_ACK, run.id, token.encode()); stopTarget(run, null) }
                        }
                    }
                    Type.END_ACK -> Unit // Receipt only; cannot activate or initiate media.
                    Type.MEDIA_RESYNC -> {
                        val run = target.get()?.takeIf { it.id == message.request && current(it) } ?: continue
                        val token = runCatching { MediaBinding.parse(message.bytes, 12) }.getOrNull() ?: continue
                        if (!run.rebind.matches(token)) continue
                        try { run.packets.requestSync(RecoveryVideo.parseResync(message.bytes.copyOfRange(MediaBinding.SIZE, message.bytes.size))) }
                        catch (e: Exception) { requestRebind(link, run, token.generation, MediaBinding.Cause.DECODER, e, Origin.PHONE_MEDIA_RESYNC) }
                    }
                    Type.VIDEO_RESYNC -> {
                        val run = target.get()?.takeIf { it.id == message.request && current(it) } ?: continue
                        try { if (run.rebind.binding.generation == 1L) run.packets.requestSync(RecoveryVideo.parseResync(message.bytes)) }
                        catch (e: Exception) { requestRebind(link, run, run.rebind.binding.generation, MediaBinding.Cause.DECODER, e, Origin.PHONE_VIDEO_RESYNC) }
                    }
                    Type.RETURN -> if (message.bytes.isEmpty()) target.get()?.takeIf { it.id == message.request }?.let { stopTarget(it, null) }
                    Type.FIRST_FRAME, Type.MEDIA_FIRST_FRAME -> {
                        val run = target.get()?.takeIf { it.id == message.request && current(it) } ?: continue
                        val token = if (message.type == Type.FIRST_FRAME && message.bytes.isEmpty() && run.rebind.binding.generation == 1L)
                            run.rebind.binding else if (message.type == Type.MEDIA_FIRST_FRAME)
                            runCatching { MediaBinding.parse(message.bytes) }.getOrNull() else null
                        token ?: continue
                        synchronized(run) {
                            run.uiReturn.allowActivation {
                                if (current(run) && authorized() && (!nativeSource || shell.sourceState(run.owner) == 1) &&
                                    run.firstRecord.get() && run.rebind.matches(token) &&
                                    run.readiness.firstFrame(message.request, SystemClock.elapsedRealtime(), run.firstFrameDeadlineMs) &&
                                    run.rebind.firstFrame(token)) {
                                    media?.record(Metric(Phase.FIRST_FRAME, run.id))
                                    debug?.record("ready", run.id)
                                    mark(link, run.id, "first_frame_ack generation=${token.generation} evidence=tv_codec_callback_not_panel")
                                    event(Event.Active(run.id))
                                    if(token.generation>1) requestAudio(link,run,token)
                                }
                            }
                        }
                    }
                    Type.INPUT, Type.MEDIA_INPUT -> {
                        val run = target.get()?.takeIf { it.id == message.request && current(it) } ?: continue
                        if (message.type == Type.INPUT) {
                            if (run.rebind.binding.generation == 1L) sendInput(run, TargetInput.decode(message.bytes))
                        } else {
                            val token = runCatching { MediaBinding.parse(message.bytes, 9) }.getOrNull() ?: continue
                            if (run.rebind.input(token)) sendInput(run, TargetInput.decode(message.bytes.copyOfRange(MediaBinding.SIZE, message.bytes.size)), token.generation)
                        }
                    }
                    else -> error("Unexpected message direction")
                }
            }
        } catch (e: Exception) {
            closeWithReason("连接结束：${e.javaClass.simpleName}", cause = e, stage = Stage.CONTROL_READ)
        } finally {
            code.fill(0)
            close()
        }
    }, "tvlink-phone").start()

    fun launchFromPhone() {
        if(closed.get() || endRequested.get() || target.get() != null || !authorized()) return
        Thread({ runCatching { currentLink?.write(Type.LAUNCH) }.onFailure { closeWithReason("连接写入失败") } },"tvlink-launch-control").start()
    }

    fun inputRequest(): Long? = target.get()?.takeIf { current(it) && it.readiness.ready(it.id) && it.rebind.input(it.rebind.binding) }?.id

    fun input(event: TargetInput, request: Long? = inputRequest(), generation: Long? = inputGeneration()) {
        target.get()?.takeIf { it.id == request && generation != null }?.let { sendInput(it, event, checkNotNull(generation)) }
    }

    /** Confirmed end: revoke immediately, then send normal intent/END and perform existing
     * target cleanup on workers. Finishing the Activity waits for the stopped callback. */
    @Synchronized private fun endExchange(link: SecureLink): dev.tvlink.protocol.SessionEndExchange =
        sessionEnd ?: dev.tvlink.protocol.SessionEndExchange(link, true,
            { terminal(0, Stage.COMPLETE_RETURN, Reason.NORMAL); closeWithReason(null) },
            { closeWithReason("会话结束握手失败", cause = it, stage = Stage.CONTROL_WRITE) }).also { sessionEnd = it }

    fun endSession() {
        if (closed.get() || !endRequested.compareAndSet(false, true)) return
        val run = target.get()
        run?.readiness?.stop(); run?.let { cancelAudio(it) }; run?.rebind?.cancel()
        Thread({
            if (closed.get()) return@Thread
            val link = currentLink
            if (link == null) { closeWithReason("会话尚未认证"); return@Thread }
            val exchange = endExchange(link)
            exchange.request()
            if (!closed.get()) runCatching { heartbeat.schedule({
                if (!closed.get()) closeWithReason("结束清理或握手超时", "cleanup_failure")
            }, 8, TimeUnit.SECONDS) }
            if (run == null && !returnInFlight.get()) exchange.cleaned()
            else if (run != null) {
                stopTarget(run, null)

            }
        }, "tvlink-confirmed-end").start()
    }

    fun returnToWall(request: Long) {
        val run = target.get()?.takeIf { it.id == request && current(it) }
        media?.record(Metric(Phase.WALL_BUTTON, request, outcome = if (run != null) Outcome.OK else Outcome.REJECTED))
        run ?: return
        val link = currentLink ?: return
        run.uiReturn.submit(control, revoke = { run.readiness.stop(); cancelAudio(run)
            run.rebind.cancel() }, valid = {
            current(run) && currentLink === link && run.id == request
        }, action = {
            // The Run retains its immutable Binder owner. Recheck under the same lock as stop/cleanup.
            synchronized(run) {
                if (current(run) && currentLink === link && run.id == request) {
                    if (!authorized()) closeWithReason("Shizuku 授权已失效", "authorization_lost")
                    else stopTarget(run, null)
                }
            }
        }, failed = { failure ->
            // Rejection can run on UI; socket abort/cleanup must not wait there for an owner lock.
            Thread({ closeWithReason("返墙控制任务拒绝或失败", "session_failure", failure, Stage.INTENT) },
                "tvlink-return-failure").start()
        })
    }

    fun isRecovering(id: Long) = target.get()?.let { it.id == id && current(it) && it.rebind.recovering() } == true

    fun inputGeneration() = target.get()?.takeIf { inputRequest() == it.id }?.rebind?.binding?.generation

    private fun sendInput(run: Run, event: TargetInput, generation: Long = run.rebind.binding.generation) {
        if (!current(run) || !run.readiness.ready(run.id) || !run.rebind.input(run.rebind.binding.copy(generation = generation))) return
        try {
            control.execute {
                synchronized(run) {
                    if (!current(run) || !run.rebind.generation(generation) || !run.rebind.input(run.rebind.binding)) return@execute
                    try {
                        if (!authorized()) {
                            closeWithReason("Shizuku 授权已失效", "authorization_lost")
                            return@execute
                        }
                        val result = run.readiness.dispatch(run.id) { shell.input(run.owner, event.kind.ordinal, event.x, event.y) }
                        if (result == TargetReadiness.InputResult.ACCEPTED) {
                            if (event.kind == Control.DOWN) run.pointerDown = true
                            if (event.kind == Control.UP || event.kind == Control.CANCEL) run.pointerDown = false
                            if (event.kind in setOf(Control.DOWN, Control.MOVE, Control.UP, Control.CANCEL)) {
                                run.pointerX = event.x; run.pointerY = event.y
                            }
                        }
                        if (result == TargetReadiness.InputResult.REJECTED) stopTarget(run, "Shell input rejected ${event.kind}")
                    } catch (e: Exception) {
                        stopTarget(run, "Shell input failed ${event.kind}: ${e.javaClass.simpleName}")
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            Thread({ stopTarget(run, "Input queue full depth=${control.queue.size}") }, "tvlink-input-rejected").start()
        }
    }

    private fun revokeMediaInput(run: Run) {
        run.readiness.stop(); run.firstRecord.set(false)
        event(Event.Recovering(run.id))
    }

    /** Release only a pointer actually dispatched by this owner. Blind CANCEL when no DOWN
     * was accepted would disable Shell input. This worker cleanup never forwards stale user input. */
    private fun releasePointer(run: Run) = synchronized(run) {
        if (run.pointerDown) {
            check(current(run) && authorized())
            check(shell.input(run.owner, Control.CANCEL.ordinal, run.pointerX, run.pointerY)) { "rebind_pointer_cancel_failed" }
            run.pointerDown = false
        }
    }

    private fun observeVideoFailure(link: SecureLink, run: Run, generation: Long, origin: Origin,
                                    error: Throwable?, afterClose: Boolean = false) = VideoFailureOrigin.safely {
        run.videoFailure.record(run.rebind.binding.generation, generation, origin, error, afterClose)?.let { mark(link, run.id, it) }
    }

    private fun requestRebind(link: SecureLink, run: Run, generation: Long, cause: MediaBinding.Cause, error: Exception, origin: Origin) {
        synchronized(run) {
            if (!current(run)) return
            observeVideoFailure(link, run, generation, origin, error)
            val failure = run.rebind.binding.copy(generation = generation, cause = cause)
            when (run.rebind.failure(failure, currentLink === link, authorized())) {
                MediaRebindState.Decision.START -> {
                    terminal(run.id, Stage.VIDEO_READ, Reason.FAILURE, error)
                    revokeMediaInput(run)
                    cancelAudio(run)
                                
                                run.packets.abortForRebind(); run.channel.getAndSet(null)?.close()
                    mark(link, run.id, "media_failed generation=$generation cause=$cause result=failed rebind=pending")
                    try { link.write(Type.MEDIA_REBIND_REQUEST, run.id, failure.encode()) }
                    catch (e: Exception) { stopTarget(run, "REBIND_CONTROL_FAILED", e) }
                    heartbeat.schedule({
                        if (current(run) && run.rebind.expired()) stopTarget(run, "REBIND_TIMEOUT_5000ms")
                    }, run.rebind.remainingMs(), TimeUnit.MILLISECONDS)
                }
                MediaRebindState.Decision.EXHAUSTED -> stopTarget(run, "REBIND_LIMIT", error)
                else -> Unit
            }
        }
    }

    private fun startWriter(controlLink: SecureLink, run: Run, video: SecureLink, queue: RecoveringVideoQueue, token: MediaBinding) {
        val tcp=debug?.observeVideo(video.diagnosticSocket,run.id,token.generation)
        run.writer = Thread({
            var failureOrigin = Origin.PHONE_QUEUE_POLL
            try {
                while (current(run) && run.rebind.generation(token.generation) && run.channel.get() === video) {
                    failureOrigin = Origin.PHONE_QUEUE_POLL
                    val packet = queue.poll()
                    if (packet == null) { Thread.sleep(2); continue }
                    var written = false
                    try {
                        if (!current(run) || !run.rebind.callback(token.generation)) break
                        if (packet.type == Type.FRAME) {
                            if (run.rebind.state == MediaRebindState.Phase.AWAIT_CONFIG_IDR)
                                run.rebind.configIdr(token.generation, RecoveryVideo.parseFrame(packet.bytes).kind == RecoveryVideo.Kind.IDR)
                            run.firstRecord.set(true)
                        }
                        tcp?.io(true,packet.frame,if(packet.type==Type.FRAME) runCatching { RecoveryVideo.parseFrame(packet.bytes).frame.ptsUs }.getOrDefault(-1) else -1)
                        failureOrigin = Origin.PHONE_WRITE
                        try { video.write(packet.type, run.id, packet.bytes, packet.frame, media?.writeObserver()) }
                        finally { tcp?.io(false) }
                        written = true
                    } finally { queue.complete(packet, written) }
                }
            } catch (e: Exception) {
                if (current(run)) observeVideoFailure(controlLink, run, token.generation, failureOrigin, e, run.channel.get() !== video)
                if (current(run) && run.rebind.generation(token.generation))
                    requestRebind(controlLink, run, token.generation, MediaBinding.Cause.WRITE, e, failureOrigin)
            } finally {
                queue.snapshot(force = true)?.let { mark(controlLink, run.id, it); run.capture?.recovery(it) }
                video.close();tcp?.afterSocketClose()
            }
        }, "tvlink-video-write-g${token.generation}").apply { start() }
    }

    private fun rebindPhone(link: SecureLink, run: Run, offer: VideoOffer) {
        val token = offer.mediaBinding
        var video: SecureLink? = null
        val freshSocket = Socket()
        try {
            check(current(run) && authorized() && shell.targetPresent(run.owner) && run.rebind.matches(token))
            val old = run.writer
            val joinBudget = run.rebind.remainingMs(); check(joinBudget > 0)
            old?.interrupt()
            check(MediaThreadHandoff.stopped(old, joinBudget, 1000)) { "old_writer_alive" }
            releasePointer(run)
            check(run.rebind.resourcesReleased(token, true) && run.rebind.offered(token))
            run.connecting.set(freshSocket)
            val budget = run.rebind.remainingMs(); check(budget > 0)
            video = offer.connect(freshSocket, socket.inetAddress, budget)
            check(current(run) && authorized() && run.rebind.bound(token))
            val ack = checkNotNull(run.boundAck.get()).also { check(it.first == token) }
            ack.second.get(run.rebind.remainingMs().also { check(it > 0) }, TimeUnit.MILLISECONDS)
            val swap = java.util.concurrent.CompletableFuture<RecoveringVideoQueue>()
            check(run.queueSwap.compareAndSet(null, swap))
            val queue = swap.get(run.rebind.remainingMs().also { check(it > 0) }, TimeUnit.MILLISECONDS)
            synchronized(run) {
                check(current(run) && authorized() && run.rebind.ready(token))
                run.readiness = TargetReadiness(run.id)
                run.firstFrameDeadlineMs = SystemClock.elapsedRealtime() + 8_000
                run.channel.set(video)
                startWriter(link, run, checkNotNull(video), queue, token)
                link.write(Type.MEDIA_REBIND_READY, run.id, token.encode())
                mark(link, run.id, "rebind_bound generation=${token.generation} result=await_current_firstframe sameEncoderOwner=true")
            }
        } catch (e: Exception) {
            if (current(run) && run.rebind.generation(token.generation)) {
                run.rebind.resourcesReleased(token, false)
                stopTarget(run, "REBIND_FAILED", e)
            }
            video?.close(); freshSocket.close()
        } finally {
            offer.erase(); run.connecting.compareAndSet(freshSocket, null)
        }
    }

    private fun encode(link: SecureLink, run: Run) {
        var codec: MediaCodec? = null
        var surface: android.view.Surface? = null
        var capture: CaptureNumericProbe? = null
        var preparation: SourceEncoderPreparation? = null
        var startupSourceState = -1
        var startupSourceReady = -1
        var startupFirstFrame = false
        val startup = if (nativeSource && BuildConfig.DEBUG && debug != null) SourceStartupDiagnostic { stage, failure ->
            debug.record("source-startup-${if (failure == 0) "stage-$stage" else "fail"}", run.id,
                JSONObject().put("stage", stage).put("failure", failure)
                    .put("source_state", startupSourceState).put("source_ready", startupSourceReady)
                    .put("discarded_au", preparation?.discardedAus ?: 0))
        } else null
        startup?.at(SourceStartupDiagnostic.Stage.BEGIN)
        try {
            NativeSourceGpuCapture.requireIdle()
            if (!current(run) || !authorized()) return
            startup?.at(SourceStartupDiagnostic.Stage.OFFER_CONNECT)
            val offerDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5000)
            val offer = run.offer.get(5000, TimeUnit.MILLISECONDS)
            val videoSocket = Socket()
            run.connecting.set(videoSocket)
            val video: SecureLink
            try {
                check(current(run) && authorized())
                val remaining = TimeUnit.NANOSECONDS.toMillis(offerDeadline - System.nanoTime()).coerceAtMost(5000).toInt()
                check(remaining > 0) { "video_connect_timeout" }
                video = offer.connect(videoSocket, socket.inetAddress, remaining.toLong())
                run.channel.set(video)
                check(current(run))
            } finally {
                offer.erase()
                run.connecting.compareAndSet(videoSocket, null)
                if (run.channel.get() == null) videoSocket.close()
            }
            startWriter(link, run, video, run.packets, run.rebind.binding)
            media = debug?.mediaDirectory(run.id)?.let(ProbeEvidence::openSessionMedia)
            media?.record(Metric(Phase.BEGIN, run.id))
            startup?.at(SourceStartupDiagnostic.Stage.CODEC_CONFIGURE)
            val candidate = listCodecs(encoder = true) {}.first { it.mime == AVC && it.hardware == true && it.surfaceColor == true && it.widthHeightRate == true }
            val encoder = MediaCodec.createByCodecName(candidate.name).also { codec = it; run.retainedCodec = it }
            val requestedFormat = encoderFormat(AVC)
            encoder.configure(requestedFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val input = encoder.createInputSurface().also { surface = it }
            check(!nativeSource || (BuildConfig.DEBUG && component == DebugSourcePolicy.COMPONENT && diagnosticLoopbackPort == null))
            val capturePath = CapturePathPolicy.select(BuildConfig.DEBUG, debug?.captureGpu == true,
                paired != null, diagnosticLoopbackPort != null, context != null, authorized(), nativeSource)
            val gpuEnabled = capturePath.gpu
            if (gpuEnabled) run.gpuLive = GpuOwnerSnapshot(if (nativeSource) 100_000_000L else 1_000_000_000L)
            val captureSurface = if (gpuEnabled) NativeSourceGpuCapture(checkNotNull(context).filesDir, run.id, input,
                current = { current(run) && authorized() && run.owner.isBinderAlive },
                sourceLive = { run.gpuLive.live(System.nanoTime()) }, nativeSource = nativeSource,
                diagnostics = capturePath.diagnostics,
                onFailure = { stopTarget(run, "GPU_CAPTURE_FAILURE", it) }).also { run.gpu = it }.awaitCapture() else input
            val info = MediaCodec.BufferInfo()
            var configSent = false
            var cachedSize: ByteArray? = null
            var cachedConfig: ByteArray? = null
            var cachedCsd: Pair<ByteArray, ByteArray>? = null
            var cachedOutput: MediaFormat? = null
            fun cacheFormat() {
                check(cachedConfig == null) { "Encoder format changed again" }
                val format = encoder.outputFormat
                val size = recordFormat(link, run, format)
                check(size.isProbeSize()) { "Incompatible encoder output size" }
                fun csd(key: String): ByteArray = checkNotNull(format.getByteBuffer(key)).duplicate().let { b ->
                    check(b.remaining() in 1..4096)
                    ByteArray(b.remaining()).also { b.get(it) }
                }
                val first = csd("csd-0"); val second = csd("csd-1")
                cachedSize = size.encode(); cachedConfig = ProbeMedia.config(first, second)
                cachedCsd = first to second; cachedOutput = format
            }
            fun startFormalQueue() {
                check(current(run) && cachedConfig != null && !configSent)
                capture?.output(checkNotNull(cachedOutput))
                cachedCsd?.let { (first, second) -> run.encodedEvidence.get()?.csd(first, second) }
                startup?.at(SourceStartupDiagnostic.Stage.CONFIG)
                run.packets.start(checkNotNull(cachedSize), checkNotNull(cachedConfig))
                configSent = true
            }
            if (!nativeSource) encoder.start()
            if (!current(run)) return
            val actual: String
            val id: Int
            if (nativeSource) {
                run.firstFrameDeadlineMs = SystemClock.elapsedRealtime() + 8_000
                preparation = SourceEncoderPreparation(run.firstFrameDeadlineMs)
                actual = preparation.startAndLaunch({
                    startup?.at(SourceStartupDiagnostic.Stage.START)
                    encoder.start()
                    run.gpu?.prepare(System.nanoTime())
                }) {
                    startup?.at(SourceStartupDiagnostic.Stage.SHELL_LAUNCH)
                    Log.i("TvLinkAudio","stage=12 mediaRequested=${if(audioEnabled) 1 else 0} fixtureExplicit=${if(debugAudioFixture) 1 else 0} fixtureDispatch=${if(BuildConfig.DEBUG && debugAudioFixture && audioEnabled) 1 else 0}")
                    if(BuildConfig.DEBUG && debugAudioFixture && audioEnabled) shell.launchSourceAttachedAudio(run.owner,captureSurface) else shell.launchSourceAttached(run.owner, captureSurface)
                }
                id = Regex("^display=([1-9][0-9]*) task=").find(actual)?.groupValues?.get(1)?.toInt()
                    ?: error("No fresh source task on attached display")
            } else {
                id = if (diagnosticLoopbackPort != null) shell.launchLifecycleFixture(run.owner) else shell.launch(run.owner, component)
                check(id > 0) { "Invalid target display" }
                if (!current(run)) return
                actual = shell.attach(run.owner, captureSurface)
                if (gpuEnabled) {
                    val queryNs = System.nanoTime()
                    run.gpuLive.refresh(queryNs, shell.targetPresent(run.owner))
                    run.gpu?.startTarget()
                }
            }
            check(actual.isNotEmpty()) { "No fresh task on requested display" }
            if(audioEnabled && paired != null && current(run)) requestAudio(link,run,run.rebind.binding)
            else emitAudio(run, Event.Audio(run.id,run.rebind.binding.generation,"OFF"))
            if (!current(run)) return
            if (nativeSource) {
                val prep = checkNotNull(preparation)
                startup?.at(SourceStartupDiagnostic.Stage.PREPARE_TERMINAL)
                if (!prep.awaitBoundary(
                        active = { current(run) }, authorized = {
                            authorized().also { if (!it) startup?.observedFailure = SourceStartupDiagnostic.Failure.AUTH }
                        },
                        nowMs = { SystemClock.elapsedRealtime().also {
                            if (it >= run.firstFrameDeadlineMs) startup?.observedFailure = SourceStartupDiagnostic.Failure.TIMEOUT
                        } },
                        terminal = {
                            val queryNs = System.nanoTime()
                            try { (shell.sourceState(run.owner).also { startupSourceState = it; if (gpuEnabled) run.gpuLive.refresh(queryNs, it != 2) } == 2).also {
                                if (it) startup?.observedFailure = SourceStartupDiagnostic.Failure.SOURCE_TERMINAL
                            } } catch (e: Exception) {
                                startupSourceState = -2
                                startup?.observedFailure = SourceStartupDiagnostic.Failure.READ_FAILURE; throw e
                            }
                        },
                        ready = {
                            try { shell.sourceReady(run.owner).also { startupSourceReady = if (it) 1 else 0 } } catch (e: Exception) {
                                startupSourceReady = -2
                                startup?.observedFailure = SourceStartupDiagnostic.Failure.READ_FAILURE; throw e
                            }
                        },
                        drain = {
                            // Same owner as formal dequeue; every acquired buffer is released even on failure.
                            val index = encoder.dequeueOutputBuffer(info, 12_000)
                            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) cacheFormat()
                            else if (index >= 0) try {
                                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) prep.discarded()
                            } finally { encoder.releaseOutputBuffer(index, false) }
                        })) return
                mark(link, run.id, "source_preparation discardedAU=${prep.discardedAus} formalSent=0 owner=encoder")
                startup?.at(SourceStartupDiagnostic.Stage.BOUNDARY)
                val boundary = shell.sourceBoundary(run.owner)
                check(current(run) && authorized() && SystemClock.elapsedRealtime() < run.firstFrameDeadlineMs)
                check(run.sourceFrames.bind(run.id, boundary)) { "Invalid native source clock boundary" }
                startup?.at(SourceStartupDiagnostic.Stage.CAPTURE)
                val boundCapture = CaptureNumericProbe(checkNotNull(context).filesDir, run.id)
                capture = boundCapture
                run.capture = boundCapture
                boundCapture.boundary(boundary)
                run.gpu?.correlate(boundCapture.directory.name, boundary)
                run.gpu?.start(boundary)
                if (NativeSourceEncodedEvidence.qualified(nativeSource, BuildConfig.DEBUG, component,
                        bound = true, current = current(run))) {
                    // Diagnostic creation failure must never fail the product media path.
                    val evidence = runCatching { NativeSourceEncodedEvidence(checkNotNull(context).filesDir,
                        run.id, boundCapture.directory.name, boundCapture.start, boundary) }
                        .onFailure { boundCapture.row(8, System.nanoTime(), run.id, -1, 1) }.getOrNull()
                    run.encodedEvidence.set(evidence)
                    if (!current(run)) run.encodedEvidence.getAndSet(null)?.close()
                }
                check(current(run) && authorized() && SystemClock.elapsedRealtime() < run.firstFrameDeadlineMs)
                boundCapture.codec(encoder, requestedFormat)
                if (cachedConfig != null) startFormalQueue()
                mark(link, run.id, "native_source_first_post uid_verified=true evidence=hardware_canvas_post_not_panel")
                scheduleSourceDisplayTiming(run, id)
            }
            if (debug != null) {
                val task = Regex("^display=$id task=([1-9][0-9]*) ").find(actual)?.groupValues?.get(1)?.toInt()
                check(task != null && debug.record("target", run.id, JSONObject().put("display", id).put("task", task)
                    .put("package", component.substringBefore('/')))) { "Debug target receipt unavailable" }
            }
            mark(link, run.id, "target_verified scope=${if (nativeSource) "NATIVE_SOURCE_ONLY" else if (diagnosticLoopbackPort != null) "DIAGNOSTIC_ONLY" else "THIRD_PARTY"} codec=${candidate.name} $actual requested=1920x1080@60")
            var frame = 0L
            var nextTaskCheck = 0L
            var nextResources = 0L
            var previousDrainEndNs = System.nanoTime()
            if (!nativeSource) run.firstFrameDeadlineMs = SystemClock.elapsedRealtime() + 8_000
            while (current(run)) {
                val liveQueryNs = System.nanoTime()
                val sourceAlive = !nativeSource || (authorized() && shell.sourceState(run.owner) == 1)
                if (gpuEnabled && nativeSource) run.gpuLive.refresh(liveQueryNs, sourceAlive)
                check(sourceAlive) { "Native source terminal or heartbeat expired" }
                val now = SystemClock.elapsedRealtime()
                if (now >= run.firstFrameDeadlineMs && !run.uiReturn.pending && !run.rebind.recovering()) check(run.readiness.ready(run.id)) { "No TV first-frame callback" }
                if (now >= nextTaskCheck) {
                    nextTaskCheck = now + 800
                    val queryNs = System.nanoTime()
                    val present = shell.targetPresent(run.owner)
                    if (gpuEnabled && !nativeSource) run.gpuLive.refresh(queryNs, present)
                    if (!present) break
                }
                run.queueSwap.getAndSet(null)?.let { swap ->
                    try {
                        check(current(run) && run.rebind.state == MediaRebindState.Phase.BOUND && cachedConfig != null)
                        val fresh = run.newQueue()
                        fresh.start(checkNotNull(cachedSize), checkNotNull(cachedConfig))
                        run.packets = fresh
                        swap.complete(fresh)
                    } catch (e: Exception) { swap.completeExceptionally(e) }
                }
                try { run.packets.tick() } catch (e: Exception) {
                    requestRebind(link, run, run.rebind.binding.generation, MediaBinding.Cause.DECODER, e, Origin.PHONE_QUEUE_TICK)
                }
                if (run.packets.takeSync()) {
                    check(current(run))
                    encoder.setParameters(android.os.Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    })
                }
                run.packets.snapshot()?.let { mark(link, run.id, it); capture?.recovery(it) }
                val drainStartNs = System.nanoTime()
                val index = encoder.dequeueOutputBuffer(info, 12_000)
                val outputNs = System.nanoTime()
                capture?.row(3, outputNs, frame, if (index >= 0) info.presentationTimeUs else -1,
                    index.toLong(), outputNs - drainStartNs, drainStartNs - previousDrainEndNs)
                previousDrainEndNs = outputNs
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    cacheFormat()
                    if (!current(run)) break
                    startFormalQueue()
                } else if (index >= 0) {
                    if (nativeSource) {
                        val outputQueryNs = System.nanoTime()
                        val outputSourceLive = shell.sourceState(run.owner) == 1
                        if (gpuEnabled) run.gpuLive.refresh(outputQueryNs, outputSourceLive)
                        if (!outputSourceLive) run.sourceFrames.close()
                    }
                    val isFrame = info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                    if (isFrame && (nativeSource || (configSent && current(run)))) ++frame
                    val decision = if (isFrame && nativeSource) run.sourceFrames.accept(run.id, info.presentationTimeUs, outputNs)
                        else SourceFrameGate.Decision.ACCEPT
                    capture?.row(2, outputNs, frame, info.presentationTimeUs, info.size.toLong(), info.flags.toLong(),
                        decision.ordinal.toLong(), run.sourceFrames.rejected)
                    val bytes = try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && configSent && current(run) && decision == SourceFrameGate.Decision.ACCEPT) {
                            val payload = checkNotNull(encoder.getOutputBuffer(index)).apply { position(info.offset); limit(info.offset + info.size) }
                            check(payload.remaining() in 1..SecureLink.MAX_PAYLOAD - RecoveryVideo.HEADER)
                            ByteArray(payload.remaining()).also { payload.get(it) }
                        } else {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 && current(run)) {
                                val payload = checkNotNull(encoder.getOutputBuffer(index)).apply { position(info.offset); limit(info.offset + info.size) }
                                check(payload.remaining() in 1..8196)
                                val configOutput = ByteArray(payload.remaining()).also { payload.get(it) }
                                check(RecoveryVideo.kind(configOutput, info.flags) == RecoveryVideo.Kind.CONFIG)
                            }
                            null
                        }
                    } finally {
                        val releaseStartNs = System.nanoTime()
                        encoder.releaseOutputBuffer(index, false)
                        capture?.row(4, System.nanoTime(), frame, info.presentationTimeUs,
                            releaseStartNs - outputNs, System.nanoTime() - releaseStartNs)
                    }
                    // Bounded dependency handoff after releasing codec output; network has a separate owner.
                    if (bytes != null && current(run)) {
                        if (!startupFirstFrame) {
                            startupFirstFrame = true
                            startup?.at(SourceStartupDiagnostic.Stage.FIRST_FRAME)
                        }
                        if (frame == 1L || frame % 60 == 0L) {
                            mark(link, run.id, "encode encoderOutputFrame=$frame ptsUs=${info.presentationTimeUs} bytes=${info.size}")
                        }
                        if (now >= nextResources) {
                            nextResources = now + 1_000
                            mark(link, run.id, probeResources(context))
                            media?.record(resourceMetric(context, processCpu = true))
                        }
                        media?.record(Metric(Phase.ENCODER, frame, info.size.toLong(), info.presentationTimeUs,
                            codec = 1))
                        val kind = RecoveryVideo.kind(bytes, info.flags)
                        if (NativeSourceEncodedEvidence.qualified(nativeSource, BuildConfig.DEBUG, component,
                                bound = capture != null, current = current(run))) {
                            run.encodedEvidence.get()?.frame(frame, info.presentationTimeUs, info.flags,
                                kind.ordinal, outputNs, bytes)
                        }
                        if (run.rebind.recovering()) {
                            run.rebindDrops++
                            if (run.rebindDrops == 1L || run.rebindDrops % 60 == 0L)
                                mark(link, run.id, "rebind_drop generation=${run.rebind.binding.generation} dropped=${run.rebindDrops} reason=UNSENT_GOP")
                        } else try { run.packets.offer(frame, info.presentationTimeUs, bytes, kind) }
                        catch (e: Exception) { requestRebind(link, run, run.rebind.binding.generation, MediaBinding.Cause.DECODER, e, Origin.PHONE_QUEUE_OFFER) }
                        capture?.row(5, System.nanoTime(), frame, info.presentationTimeUs, kind.ordinal.toLong(),
                            run.packets.currentEpoch, run.packets.retainedBytes.toLong())
                    }
                }
            }
            stopTarget(run, null)
        } catch (e: Exception) {
            startup?.fail(e)
            stopTarget(run, "TARGET_FAILURE", e)
        } finally {
            preparation?.let { prep ->
                mark(link, run.id, "source_preparation_final discardedAU=${prep.discardedAus} owner=encoder")
                prep.close()
            }
            run.displayTiming?.shutdownNow()
            stopTarget(run, null) // Intent must precede every normal video close path.
            run.packets.close()
            run.channel.getAndSet(null)?.close()
            run.connecting.getAndSet(null)?.close()
            run.writer?.let { it.interrupt(); it.join(1000) }
            if (run.writer?.isAlive == true) closeWithReason("视频发送线程清理失败", "cleanup_failure")
            capture?.recovery("source_pts_rejected=${run.sourceFrames.rejected} reason_codes=metadata_readme")
            capture?.close()
            val gpuStopped = run.gpu?.stopBounded() ?: true
            if (!gpuStopped) {
                // Keep codec/input/VD resources retained by the failed owner; the static GPU lease blocks successors.
                closeWithReason("GPU 清理未完成", "cleanup_failure")
                debug?.record("cleanup", run.id, JSONObject().put("released", false).put("gpu_cleanup_pending", true))
                return
            }
            val quiesceError = cleanup(run, Phase.WALL_QUIESCE) { shell.quiesce(run.owner) }
            val codecError = cleanup(run, Phase.WALL_CODEC_RELEASE) { try { codec?.release(); run.retainedCodec = null } finally { surface?.release() } }
            val releaseError = cleanup(run, Phase.WALL_TARGET_STOP) { shell.stop(run.owner) }
            if (diagnosticLoopbackPort != null) runCatching {
                check(!shell.input(run.owner, dev.tvlink.protocol.Control.DOWN.ordinal, 0.5f, 0.5f))
                mark(link, run.id, "DIAGNOSTIC_ONLY disconnect staleOwnerRejected=true")
            }.onFailure { stopTarget(run, "Diagnostic stale-owner rejection not observed") }
            val cleanupError = quiesceError ?: codecError ?: releaseError
            debug?.record("cleanup", run.id, JSONObject().put("released", cleanupError == null))
            if (cleanupError != null) closeWithReason("目标清理失败", "cleanup_failure")
            complete(link, run, cleanupError)
        }
    }

    private fun cleanup(run: Run, phase: Phase, action: () -> Unit): Throwable? {
        val start = System.nanoTime()
        val error = runCatching(action).exceptionOrNull()
        media?.record(Metric(phase, run.id, durationNs = System.nanoTime() - start,
            outcome = if (error == null) Outcome.OK else Outcome.FAILED))
        terminal(run.id, Stage.CLEANUP, if (error == null) Reason.SUCCESS else Reason.FAILURE, error)
        return error
    }

    private fun recordFormat(link: SecureLink, run: Run, format: MediaFormat): ProbeMedia.Size {
        val width = format.getInteger(MediaFormat.KEY_WIDTH)
        val height = format.getInteger(MediaFormat.KEY_HEIGHT)
        val crop = listOf("crop-left", "crop-top", "crop-right", "crop-bottom").map { key ->
            if (format.containsKey(key)) format.getInteger(key) else null
        }
        val fps = runCatching { format.getNumber(MediaFormat.KEY_FRAME_RATE) }.getOrNull()
        mark(link, run.id, "encoder_output_format width=$width height=$height crop=$crop formatFps=${fps ?: "absent"} requestedFps=60")
        check(crop.all { it == null } || crop == listOf(0, 0, width - 1, height - 1)) { "Incompatible encoder crop" }
        return ProbeMedia.Size(width, height)
    }

    private fun audioCurrent(run: Run, token: MediaBinding) = current(run) && !endRequested.get() && authorized() && paired!=null &&
        run.rebind.matches(token) && !run.rebind.recovering() && run.rebind.state!=MediaRebindState.Phase.PENDING_END && run.audioRecovery.owns(token) &&
        (token.generation==1L || (run.readiness.ready(run.id) && run.rebind.input(token)))

    private fun cancelAudio(run: Run) { run.audioStatus.cancel();run.audioRecovery.cancel();run.pendingAudioOffer.getAndSet(null)?.erase();run.audio.getAndSet(null)?.close() }

    private fun requestAudio(link: SecureLink, run: Run, token: MediaBinding) {
        if(!audioEnabled || !run.audioRecovery.request(token,current(run) && authorized() && paired!=null && !endRequested.get(),
                run.readiness.ready(run.id) && run.rebind.input(token))) return
        if(!audioCurrent(run,token) || !run.audioStatus.begin(token.generation)) return
        if(debug?.audioAac==true && (debug?.audioUdp==true || token.generation>1)) { emitAudio(run, Event.Audio(run.id,token.generation,"UNSUPPORTED_AAC_GENERATION_OR_UDP"));return }
        if(debug?.audioUdp==true && token.generation>1) { emitAudio(run, Event.Audio(run.id,token.generation,"UNSUPPORTED_UDP_GENERATION"));return }
        try { audioWorker.execute {
            try {
                if(!audioCurrent(run,token)) return@execute
                if(previousAudio?.closeAndAwait()==false) { emitAudio(run, Event.Audio(run.id,token.generation,"FAILED_AUDIO_CLEANUP"));return@execute }
                if(!audioCurrent(run,token)) return@execute
                if(!shell.targetPresent(run.owner)) { emitAudio(run, Event.Audio(run.id,token.generation,"FAILED_AUDIO_TARGET_NOT_PRESENT"));return@execute }
                emitAudio(run, Event.Audio(run.id,token.generation,"INITIALIZING_PHONE_ALSO_PLAYS"))
                if(audioCurrent(run,token)) link.write(if(debug?.audioAac==true) Type.AAC_REQUEST else if(debug?.audioUdp==true) Type.AUDIO_UDP_REQUEST else Type.AUDIO_REQUEST,run.id,token.encode())
            } catch(_: Exception) { if(audioCurrent(run,token)) emitAudio(run, Event.Audio(run.id,token.generation,"FAILED_AUDIO_RECOVERY")) }
        } } catch(_: RejectedExecutionException) { emitAudio(run, Event.Audio(run.id,token.generation,"FAILED_AUDIO_WORKER_BUSY")) }
    }

    @Synchronized private fun emitAudio(run: Run, value: Event.Audio, source: PhoneAudioStatusMerge.Source = PhoneAudioStatusMerge.Source.LOCAL) {
        if(target.get() !== run || !authorized() || endRequested.get() || !audioStatusCurrent(value.request,value.generation)) return
        val merged = run.audioStatus.merge(run.owner, value.request, value.generation, source, value.status) ?: return
        event(value.copy(status = merged))
    }
    fun audioStatusCurrent(request: Long, generation: Long): Boolean = target.get()?.let { current(it) && it.id==request && it.rebind.binding.generation==generation } == true

    private fun current(run: Run) = !closed.get() && target.get() === run && !run.stop.ended

    private fun scheduleSourceDisplayTiming(run: Run, displayId: Int) {
        if (!BuildConfig.DEBUG || !nativeSource || !current(run)) return
        // Native-source evidence exists even when the optional session-core recorder is not armed.
        val directory = runCatching {
            java.io.File(checkNotNull(context).filesDir, "source-display-timing/run-${java.util.UUID.randomUUID()}")
                .apply { check(mkdirs()) }
        }.getOrElse {
            Log.w("TvLinkProbe", "source timing metadata unavailable category=${it.javaClass.simpleName}")
            return
        }
        val session = currentLink?.sessionId
        val stableNs = System.nanoTime()
        val worker = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "tvlink-source-display-timing").apply { isDaemon = true }
        }
        run.displayTiming = worker
        for ((index, delay) in listOf(1L, 5L, 10L).withIndex()) worker.schedule({
            if (!current(run)) return@schedule
            val beginNs = System.nanoTime()
            val wire = runCatching { shell.sourceDisplayTiming(run.owner) }
            val endNs = System.nanoTime()
            // A late Binder result carries this Run's immutable owner/request and cannot enter a new run.
            if (!current(run)) return@schedule
            val snapshot = wire.getOrNull()?.let(SourceDisplayTiming::parse)
            val detail = JSONObject().put("schema", 1).put("clock", "same_phone_System.nanoTime_ns")
                .put("request", run.id).put("session", session ?: JSONObject.NULL)
                .put("stable_ns", stableNs).put("scheduled_delay_s", delay)
                .put("query_begin_ns", beginNs).put("query_end_ns", endNs)
                .put("owned_display_id", displayId).put("query_api", "IDisplayManager.getDisplayInfo")
                .put("query_caller_uid", 2000).put("evidence", "DisplayInfo_schedule_not_SF_composition_count_or_panel")
                .put("status", if (snapshot == null) "unknown" else if (snapshot.status == SourceDisplayTiming.MEASURED) "measured_object" else "unknown")
            if (snapshot != null) {
                val actualId = snapshot.values.getValue("displayId")
                if (snapshot.phoneUid != android.os.Process.myUid().toLong() ||
                    (actualId.state == SourceDisplayTiming.MEASURED && actualId.number?.toLong() != displayId.toLong())) return@schedule
                detail.put("snapshot_ns", snapshot.ns).put("source_uid", snapshot.sourceUid).put("phone_uid", snapshot.phoneUid)
                val fields = JSONObject()
                snapshot.values.forEach { (name, value) -> fields.put(name, JSONObject()
                    .put("state", when (value.state) { SourceDisplayTiming.MEASURED -> "measured"; SourceDisplayTiming.ABSENT -> "absent"; else -> "unknown" })
                    .put("value", value.number ?: JSONObject.NULL)) }
                detail.put("fields", fields)
            } else {
                detail.put("query_failure", wire.exceptionOrNull()?.javaClass?.simpleName ?: "invalid_wire")
                val fields = JSONObject()
                SourceDisplayTiming.fields.forEach { fields.put(it, JSONObject().put("state", "unknown").put("value", JSONObject.NULL)) }
                detail.put("fields", fields)
            }
            if (current(run)) runCatching {
                java.io.File(directory, "snapshot-${index + 1}.json").writeText(detail.toString(2) + "\n")
            }.onFailure { Log.w("TvLinkProbe", "source timing metadata write failed category=${it.javaClass.simpleName}") }
        }, delay, TimeUnit.SECONDS)
        // Exactly three scheduled attempts. No repetition, retries or waits in the media owner.
        worker.shutdown()
    }

    private fun complete(link: SecureLink, run: Run, cleanupError: Throwable?) {
        val error = listOfNotNull(run.stop.error, cleanupError?.let { "Shell cleanup failed: ${it.javaClass.simpleName}" })
            .joinToString("; ").ifEmpty { null }
        terminal(run.id, Stage.COMPLETE_RETURN, if (closed.get()) Reason.SESSION_CLOSED else if (error == null) Reason.NORMAL else Reason.FAILURE)
        mark(link, run.id, if (closed.get()) "target_session_closed" else if (error == null) "target_exit" else "target_failed category=FAILURE")
        returnInFlight.set(true)
        runCatching {
            returnGate.complete(clear = {
                if (!target.compareAndSet(run, null)) false
                else if (!closed.get()) true
                else {
                    media?.record(Metric(Phase.WALL_RETURN_TX, run.id, outcome = Outcome.CLOSED))
                    finishMedia()
                    false
                }
            }, write = {
                terminal(run.id, Stage.COMPLETE_RETURN, Reason.ATTEMPT)
                if (error != null) {
                    media?.record(Metric(Phase.WALL_RETURN_TX, run.id, outcome = Outcome.FAILED))
                    link.write(Type.ERROR, run.id, "手机目标失败；请查看手机诊断。".toByteArray())
                } else {
                    link.write(Type.RETURN, run.id, observe = { media?.record(it.evidence(Phase.WALL_RETURN_TX).copy(frame = run.id)) })
                }
            }, publish = {
                terminal(run.id, Stage.COMPLETE_RETURN, Reason.SUCCESS)
                if (!closed.get()) {
                    media?.record(Metric(Phase.WALL_CALLBACK, run.id))
                    event(Event.Wall(run.id, error))
                }
                finishMedia()
            })
        }.onFailure {
            finishMedia()
            closeWithReason("返墙通知写入失败：${it.javaClass.simpleName}", cause = it, stage = Stage.COMPLETE_RETURN)
        }
        returnInFlight.set(false)
        if (endRequested.get() && !closed.get() && error == null) endExchange(link).cleaned()
    }

    private fun mark(link: SecureLink, id: Long, detail: String) {
        Log.i("TvLinkProbe", "session=${link.sessionTag} request=$id clock=phone_monotonic ns=${System.nanoTime()} $detail")
    }

    private fun stopTarget(run: Run, error: String?, cause: Throwable? = null) = synchronized(run) {
        if (!run.stop.ended) terminal(run.id, Stage.STOP, if (closed.get()) Reason.SESSION_CLOSED else if (error == null) Reason.NORMAL else Reason.FAILURE, cause)
        run.stop.stop(if (closed.get()) "SESSION_CLOSED" else error, revoke = {
            run.gpuLive.revoke()
            run.gpu?.cancel()
            cancelAudio(run)
            run.rebind.cancel()
            run.readiness.stop()
            run.boundAck.getAndSet(null)?.second?.completeExceptionally(IllegalStateException("request_ended"))
            run.queueSwap.getAndSet(null)?.completeExceptionally(IllegalStateException("request_ended"))
            run.sourceFrames.close()
            run.encodedEvidence.getAndSet(null)?.close()
            run.packets.close()
        }, notifyNormal = {
            if (!closed.get() && target.get() === run) {
                try {
                    terminal(run.id, Stage.INTENT, Reason.ATTEMPT)
                    checkNotNull(currentLink).write(Type.TARGET_EXITING, run.id)
                    checkNotNull(currentLink).write(Type.END, run.id, run.rebind.binding.encode())
                    terminal(run.id, Stage.INTENT, Reason.SUCCESS)
                    mark(checkNotNull(currentLink), run.id, "target_exiting_intent outcome=ok")
                } catch (e: Exception) {
                    closeWithReason("退出意图写入失败：${e.javaClass.simpleName}", "cleanup_failure", e, Stage.INTENT)
                }
            } else terminal(run.id, Stage.INTENT, Reason.SKIPPED)
        }, endMedia = {
            run.channel.getAndSet(null)?.close()
            run.connecting.getAndSet(null)?.close()
            TerminalReceipt.discardOffer(run.offer) { it.erase() }
            terminal(run.id, Stage.MEDIA_CLOSE, Reason.SUCCESS)
        }, publish = {
            debug?.record("reset", run.id, JSONObject().put("failed", error != null))
            media?.record(Metric(Phase.WALL_EXITING, run.id, outcome = if (error == null) Outcome.OK else Outcome.FAILED))
            event(Event.Exiting(run.id))
        })
    }

    private fun finishMedia() {
        media?.finish()
        media = null
    }

    override fun close() = closeWithReason(null)

    private fun closeWithReason(reason: String?, terminal: String = if (reason == null) "closed" else "session_failure", cause: Throwable? = null, stage: Stage = Stage.CLOSE) {
        if (!closed.compareAndSet(false, true)) return
        val category = when (terminal) {
            "closed" -> Reason.CLOSED
            "authorization_lost" -> Reason.AUTHORIZATION_LOST
            "cleanup_failure" -> Reason.CLEANUP_FAILURE
            else -> Reason.SESSION_FAILURE
        }
        this.terminal(target.get()?.id ?: lastRequest, Stage.CLOSE, category, cause)
        if (stage != Stage.CLOSE) this.terminal(target.get()?.id ?: lastRequest, stage, Reason.FAILURE, cause)
        // Revoke the wire before waiting on an in-flight owner/input callback.
        runCatching { socket.close() }
        debug?.end(terminal)
        val run = target.get()
        run?.let { stopTarget(it, null) }
        audioWorker.shutdownNow()
        rebinder.shutdownNow()
        heartbeat.shutdownNow()
        control.shutdownNow()
        sessionEnd?.close()
        if (run == null && !returnInFlight.get()) media?.finish()
        stopped(reason)
    }
}
