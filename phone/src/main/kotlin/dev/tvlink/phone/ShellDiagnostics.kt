package dev.tvlink.phone

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import dev.tvlink.diagnostics.LinkTelemetry
import dev.tvlink.protocol.Control
import dev.tvlink.protocol.TargetGesture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Shizuku-managed Shell process; no arbitrary command execution or primary-display fallback. */
class ShellDiagnostics : IShellDiagnostics.Stub() {
    private val main = Handler(Looper.getMainLooper())
    private val platform by lazy { ShellPlatform() }
    @Volatile private var current: Target? = null
    private var isolationFailure: String? = null
    // Retain the failed Target and original receipt latch after explicit observation-only recovery.
    private var recoveredSourceFailure: Pair<Target, String>? = null

    private data class Snapshot(
        val running: List<SessionTaskPolicy.Task>, val packages: Map<Int, Int>, val ids: Set<Int>,
        val documentConflicts: Set<Int>,
        val sourceCleanupTasks: List<SourceCleanupPolicy.Task> = emptyList(),
    )

    private class Target(
        val owner: IBinder, val death: IBinder.DeathRecipient, val vd: VirtualDisplay,
        val launch: SessionTaskPolicy.Launch, val uid: Int, val before: Snapshot, val diagnostic: Boolean, val source: Boolean,
        val sourceSignature: Set<String>? = null, val audioFixture: Boolean = false,
    ) {
        val id = vd.display.displayId
        val sourcePost = SourcePostGate(uid, id)
        val gesture = TargetGesture()
        var audio: TargetAudioCapture? = null
        var audioIncarnation: IBinder? = null
        var appOpsObserved = false
        var surface: Surface? = null
        var taskId: Int? = null
        @Volatile var acceptingInput = true
        var timingQueries = 0
        var sourceCleanup: SourceCleanupPolicy? = null
        var sourceDeathCleanup: SourceOwnerDeathCleanupPolicy? = null
        var sourceLaunchVerified = false
        var sourceCleanupStartedMs = 0L
        var sourceCleanupReceipts = 0
        val sourceCleanupStageReceipts = mutableMapOf<SourceCleanupPolicy.Stage, Int>()
        var sourceDetachQualified = false
        var sourceDetachRecorded = false
        var sourceCleanupFirstFailure = false
        var sourceDisplayReleased = false
        var downAt = 0L
        var moves = 0
        var x = 0f
        var y = 0f
    }

    private val audioOwnership=dev.tvlink.protocol.AudioCaptureOwnership<IBinder,TargetAudioCapture>()
    private val sourceAppOpsLock = Any()
    @Volatile private var sourceAppOpsLease: SourceAppOpsRuntimeLease.Lease? = null
    @Volatile private var sourceAppOpsGuard: java.util.concurrent.ScheduledExecutorService? = null
    private var sourceAppOpsUnlink: (() -> Unit)? = null
    private var sourceAudioRenew: ((IBinder, IBinder, Long, Long, Long) -> Boolean)? = null
    private var sourceAudioIdentity: List<Any>? = null
    private var sourceAudioFirstRenewFailure = false
    private val sourceAppOpsRetiringGuards=java.util.concurrent.ConcurrentLinkedQueue<java.util.concurrent.ScheduledExecutorService>()
    private fun retireSourceAppOpsGuard() {
        sourceAppOpsGuard?.let { it.shutdown();sourceAppOpsRetiringGuards.add(it) }
        sourceAppOpsGuard=null
    }
    private fun awaitSourceAppOpsGuards(timeoutMs: Long): Boolean {
        val deadline=System.nanoTime()+timeoutMs*1_000_000L
        for(guard in sourceAppOpsRetiringGuards) {
            val remaining=(deadline-System.nanoTime()).coerceAtLeast(0)
            if(!runCatching { guard.awaitTermination(remaining,TimeUnit.NANOSECONDS) }.getOrDefault(false)) return false
            sourceAppOpsRetiringGuards.remove(guard)
        }
        return true
    }
    private fun endSourceAppOps(expected: SourceAppOpsRuntimeLease.Lease? = null): Boolean {
        val identity=Binder.clearCallingIdentity()
        try { return synchronized(sourceAppOpsLock) {
        val lease=sourceAppOpsLease ?: return@synchronized true
        if(expected!=null && expected!==lease) return@synchronized true
        val result=lease.restore()
        sourceAudioRenew=null
        sourceAudioIdentity=null
        Log.i("TvLinkAudio","sourceAppOps=$result operationHistoryMayRemain=true")
        val released=result=="RESTORED_READBACK"
        if(released) sourceAppOpsLease=null
        retireSourceAppOpsGuard()
        sourceAppOpsUnlink?.invoke();sourceAppOpsUnlink=null
        released
        } } finally { Binder.restoreCallingIdentity(identity) }
    }
    private fun scheduleSourceAppOpsEnd() {
        val lease=sourceAppOpsLease ?: return
        sourceAppOpsGuard?.let { runCatching { it.execute { endSourceAppOps(lease) } } }
    }
    override fun applySourceAppOps(owner: IBinder, incarnation: IBinder, request: Long, generation: Long,
        admitted: Boolean, sent: Long, nonzero: Long, journal: ISourceAppOpsJournal): String {
        return startSourceAppOps(owner,incarnation,request,generation,admitted,sent,nonzero,journal,false)
    }
    override fun applySourceAudioSession(owner: IBinder, incarnation: IBinder, request: Long, generation: Long,
        sent: Long, nonzero: Long, journal: ISourceAppOpsJournal): String =
        startSourceAppOps(owner,incarnation,request,generation,true,sent,nonzero,journal,true)

    override fun renewSourceAudioSession(owner: IBinder, incarnation: IBinder, request: Long, generation: Long, sequence: Long): Boolean {
        check(BuildConfig.DEBUG && Binder.getCallingUid()==platform.clientUid && Process.myUid()==2000)
        val identity=Binder.clearCallingIdentity()
        try { return synchronized(sourceAppOpsLock) {
            fun rejected(phase: String, error: Throwable? = null) {
                if(sourceAudioIdentity!=null && !sourceAudioFirstRenewFailure) {
                    sourceAudioFirstRenewFailure=true
                    Log.i("TvLinkAudio","FIRST_RENEW_RESULT side=shell phase=$phase seq=$sequence phoneCalled=false errorClass=${error?.javaClass?.simpleName ?: "none"}")
                }
            }
            if(sourceAudioIdentity!=listOf(owner,incarnation,request,generation)) {
                rejected("identity_tuple");return@synchronized false
            }
            val renew=sourceAudioRenew ?: run { rejected("lease_current");return@synchronized false }
            val ok=try { renew(owner,incarnation,request,generation,sequence) }
                catch(e: Throwable) { rejected("exception",e);false }
            if(!ok) endSourceAppOps()
            ok
        } } finally { Binder.restoreCallingIdentity(identity) }
    }
    private fun startSourceAppOps(owner: IBinder, incarnation: IBinder, request: Long, generation: Long,
        admitted: Boolean, sent: Long, nonzero: Long, journal: ISourceAppOpsJournal, session: Boolean): String {
        check(BuildConfig.DEBUG && admitted && SourceAppOpsRuntimeLease.baselineAllowed(sent,nonzero) && request>0 && generation>0 &&
            Binder.getCallingUid()==platform.clientUid && Process.myUid()==2000)
        val t=call {
            val target=owned(owner)
            check(target.source && target.audioFixture && target.sourceSignature!=null && !target.appOpsObserved)
            check(owner.isBinderAlive && incarnation.isBinderAlive && target.acceptingInput && target.id>0 && hasTask(target))
            check(target.sourcePost.live(System.nanoTime()) && target.audio!=null && target.audio===audioOwnership.owned(owner,incarnation))
            val verified=platform.validate(ComponentName(DebugSourcePolicy.PACKAGE,DebugSourcePolicy.ACTIVITY),false,true)
            check(verified.uid==target.uid && verified.identity==target.launch && verified.sourceSignature==target.sourceSignature)
            target.appOpsObserved=true
            target
        }
        val identity=Binder.clearCallingIdentity()
        try { return synchronized(sourceAppOpsLock) {
            if(sourceAppOpsLease!=null) return@synchronized "BLOCKED_RECOVERY_PENDING"
            val android=SourceAppOpsAndroid(platform.context,t.uid)
            val s=android.read()
            val captureObservation: ((String) -> Unit)?=if(session) { evidence ->
                Log.i("TvLinkAudio","SOURCE_CAPTURE phase=pre_apply $evidence")
            } else null
            if(!android.captureEligible(captureObservation)) return@synchronized "BLOCKED_PLAYER_CAPTURE_POLICY_OR_UNKNOWN"
            if(!SourceAppOpsRuntimeLease.originalAllowed(s)) return@synchronized "BLOCKED_ORIGINAL_OR_UID_RULE"
            val r=SourceAppOpsRuntimeLease.Record(t.uid,s.signature,s.packageMode,s.defaultMode,request,
                (System.identityHashCode(incarnation).toLong() and 0xffffffffL).coerceAtLeast(1),generation,SystemClock.elapsedRealtime()+8000)
            val text=SourceAppOpsRecord.encode(r)
            val port=object: SourceAppOpsRuntimeLease.Port {
                override fun read()=android.read()
                override fun write(mode: Int)=android.write(mode)
                override fun save(record: SourceAppOpsRuntimeLease.Record)=journal.save(text)
                override fun clear()=journal.clear(text)
                override fun now()=SystemClock.elapsedRealtime()
                override fun current(): Boolean {
                    Binder.restoreCallingIdentity(identity)
                    try { return call { current===t && owner.isBinderAlive && incarnation.isBinderAlive &&
                        t.acceptingInput && hasTask(t) && t.audio!=null && t.audio===audioOwnership.owned(owner,incarnation) &&
                        t.audioIncarnation==incarnation && t.sourcePost.live(System.nanoTime()) } }
                    finally { Binder.clearCallingIdentity() }
                }
            }
            val lease=SourceAppOpsRuntimeLease.Lease(r,port)
            sourceAppOpsLease=lease
            val guard=java.util.concurrent.ScheduledThreadPoolExecutor(1,
                java.util.concurrent.ThreadFactory { run -> Thread(run,"tvlink-appops-shell-guard") }).apply {
                removeOnCancelPolicy=true
                setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
            }
            sourceAppOpsGuard=guard
            val renewal=if(session) SourceAudioSessionPolicy(r.deadline-8000) else null
            val death=IBinder.DeathRecipient { scheduleSourceAppOpsEnd() }
            owner.linkToDeath(death,0);incarnation.linkToDeath(death,0)
            sourceAppOpsUnlink={ runCatching { owner.unlinkToDeath(death,0) };runCatching { incarnation.unlinkToDeath(death,0) };Unit }
            fun schedule(deadline: Long) {
                guard.schedule({
                    synchronized(sourceAppOpsLock) {
                        if(sourceAppOpsLease===lease) {
                            if(renewal!=null && !renewal.expired(SystemClock.elapsedRealtime())) {
                                if(!runCatching { schedule(renewal.deadline) }.isSuccess) endSourceAppOps(lease)
                            }
                            else endSourceAppOps(lease)
                        }
                    }
                },(deadline-SystemClock.elapsedRealtime()).coerceAtLeast(0),TimeUnit.MILLISECONDS)
            }
            schedule(r.deadline)
            val result=lease.apply()
            if(renewal!=null && result=="APPLIED_CAPTURE_EFFECT_UNVERIFIED") {
                sourceAudioIdentity=listOf(owner,incarnation,request,generation)
                sourceAudioFirstRenewFailure=false
                var captureRenewObserved=false
                sourceAudioRenew={ o,i,q,g,seq ->
                    val observeCapture=!captureRenewObserved
                    captureRenewObserved=true
                    val now=SystemClock.elapsedRealtime()
                    val values=linkedMapOf<String,Any>("phoneCalled" to false,"phoneReturned" to -1,"policyAccepted" to -1,
                        "identity_tuple" to -1,"lease_current" to -1,"port_current" to -1,"player_capture_eligible" to -1,
                        "targetCurrent" to -1,"ownerAlive" to -1,"incarnationAlive" to -1,"acceptingInput" to -1,
                        "taskCurrent" to -1,"audioPresent" to -1,"audioOwnership" to -1,"audioIncarnation" to -1,"sourcePostLive" to -1)
                    var phase="identity_tuple"
                    var error: Throwable?=null
                    fun checked(name: String, block: () -> Boolean): Boolean {
                        phase=name
                        return block().also { values[name]=it }
                    }
                    // Identical port.current guard/order, observed only in this claimed Debug session.
                    fun renewCurrent(): Boolean {
                        Binder.restoreCallingIdentity(identity)
                        try { return call {
                            checked("targetCurrent") { current===t } && checked("ownerAlive") { owner.isBinderAlive } &&
                            checked("incarnationAlive") { incarnation.isBinderAlive } && checked("acceptingInput") { t.acceptingInput } &&
                            checked("taskCurrent") { hasTask(t) } && checked("audioPresent") { t.audio!=null } &&
                            checked("audioOwnership") { t.audio===audioOwnership.owned(owner,incarnation) } &&
                            checked("audioIncarnation") { t.audioIncarnation==incarnation } && checked("sourcePostLive") { t.sourcePost.live(System.nanoTime()) }
                        } } finally { Binder.clearCallingIdentity() }
                    }
                    val numbers=renewal.numbers(now,seq)
                    val ok=try {
                        val valid=checked("identity_tuple") { o==owner && i==incarnation && q==request && g==generation } &&
                            checked("lease_current") { sourceAppOpsLease===lease } && checked("port_current") { renewCurrent() }
                        phase="snapshot_read"
                        val snapshot=android.read()
                        values["complete"]=snapshot.complete;values["uidMatch"]=snapshot.uid==r.uid
                        values["signatureMatch"]=snapshot.signature==r.signature
                        values["packageMode"]=snapshot.packageMode ?: -1;values["uidMode"]=snapshot.uidMode ?: -1;values["defaultMode"]=snapshot.defaultMode
                        val expected=checked("mode_uid_signature_complete") { SourceAppOpsRuntimeLease.safe(snapshot) && snapshot.uid==r.uid && snapshot.signature==r.signature && snapshot.packageMode==1 }
                        val capture=valid && expected && checked("player_capture_eligible") {
                            android.sourceSessionCaptureEligible(if(observeCapture) { evidence ->
                                Log.i("TvLinkAudio","SOURCE_SESSION_CAPTURE phase=first_renew $evidence")
                            } else null)
                        }
                        values["policyAccepted"]=renewal.accepts(now,seq,valid && expected && capture)
                        phase=if(!valid) values.entries.first { it.value==false && it.key!="phoneCalled" }.key else if(!expected) "mode_uid_signature_complete" else if(!capture) "player_capture_eligible" else "policy_seq_time"
                        renewal.commit(now,seq,valid && expected && capture, { SystemClock.elapsedRealtime() }) { next ->
                            try {
                            phase="phone_binder";values["phoneCalled"]=true
                            val phone=try { journal.renew(text,seq,now,next) } catch(e: Exception) { error=e;throw e }
                            values["phoneReturned"]=phone
                            if(!phone) false
                            else if(!checked("shell_commit_deadline") { SystemClock.elapsedRealtime()<renewal.deadline }) false
                            else if(!checked("shell_post_port") { renewCurrent() }) false
                            else {
                                phase="shell_post_read"
                                val post=android.read()
                                checked("shell_postcheck") { SourceAppOpsRuntimeLease.safe(post) && post.uid==r.uid && post.signature==r.signature && post.packageMode==1 }
                            }
                            } catch(e: Exception) { error=e;throw e }
                        }.also { if(!it && phase=="shell_postcheck" && values[phase]==true) phase="shell_policy_commit_deadline" }
                    } catch(e: Throwable) { error=e;throw e }
                    finally {
                        if(error!=null && !sourceAudioFirstRenewFailure) {
                            sourceAudioFirstRenewFailure=true
                            Log.i("TvLinkAudio","FIRST_RENEW_RESULT side=shell phase=$phase $numbers ${values.entries.joinToString(" ") { "${it.key}=${it.value}" }} errorClass=${error?.javaClass?.simpleName}")
                        }
                    }
                    if(!ok && !sourceAudioFirstRenewFailure) {
                        sourceAudioFirstRenewFailure=true
                        Log.i("TvLinkAudio","FIRST_RENEW_RESULT side=shell phase=$phase $numbers ${values.entries.joinToString(" ") { "${it.key}=${it.value}" }} errorClass=none")
                    }
                    ok
                }
            }
            if(result!="APPLIED_CAPTURE_EFFECT_UNVERIFIED") endSourceAppOps()
            result
        } } catch(_: Exception) { scheduleSourceAppOpsEnd();return "RECOVERY_PENDING_API_UNKNOWN" }
        finally { Binder.restoreCallingIdentity(identity) }
    }
    override fun recoverSourceAppOps(record: String, journal: ISourceAppOpsJournal): String {
        check(BuildConfig.DEBUG && Binder.getCallingUid()==platform.clientUid && Process.myUid()==2000)
        val r=SourceAppOpsRecord.decode(record)
        val identity=Binder.clearCallingIdentity()
        try { return synchronized(sourceAppOpsLock) {
            if(sourceAppOpsLease?.let { SourceAppOpsRecord.encode(it.record)!=record }==true)
                return@synchronized "RECOVERY_PENDING_DIFFERENT_ACTIVE_OWNER"
            val android=SourceAppOpsAndroid(platform.context,r.uid)
            val port=object: SourceAppOpsRuntimeLease.Port {
                override fun read()=android.read()
                override fun write(mode: Int)=android.write(mode)
                override fun save(record: SourceAppOpsRuntimeLease.Record)=false
                override fun clear()=journal.clear(record)
                override fun now()=SystemClock.elapsedRealtime()
                override fun current()=false
            }
            val result=SourceAppOpsRuntimeLease.recover(r,port)
            if(result=="RESTORED_READBACK") {
                sourceAudioRenew=null
                sourceAudioIdentity=null
                sourceAppOpsLease=null;retireSourceAppOpsGuard()
                sourceAppOpsUnlink?.invoke();sourceAppOpsUnlink=null
            }
            result
        } } catch(_: Exception) { return "RECOVERY_PENDING_API_UNKNOWN" }
        finally { Binder.restoreCallingIdentity(identity) }
    }

    override fun runtimeUid(): Int = call { Process.myUid() }

    override fun openTargetAudio(owner: IBinder): ParcelFileDescriptor = openTargetAudioIncarnation(owner, owner)

    override fun openTargetAudioIncarnation(owner: IBinder, incarnation: IBinder): ParcelFileDescriptor {
        // Resolve immutable owner/UID on the target handler, then register/read on the audio caller.
        val capture=call {
            val t=owned(owner)
            check(owner.isBinderAlive && t.acceptingInput && hasTask(t) && t.id > 0 && t.uid >= 10000)
            check(t.audio == null)
            audioOwnership.reserve(owner,incarnation) { TargetAudioCapture(platform.context,t.uid) }.also { t.audio=it;t.audioIncarnation=incarnation }
        }
        try { return AudioIdentityBoundary.open(
            validate = { check(Binder.getCallingUid() == platform.clientUid && Process.myUid() == SHELL_UID) },
            clear = Binder::clearCallingIdentity, restore = Binder::restoreCallingIdentity,
            open = capture::open, failed = capture::close) }
        catch(e: Exception) {
            capture.close()
            // Keep the slot occupied until cleanup is actually acknowledged.
            if(capture.closeAndAwait()) call { audioOwnership.released(capture,true); current?.takeIf { it.owner==owner && it.audio===capture }?.let { it.audio=null;it.audioIncarnation=null } }
            var root: Throwable=e
            while(root.cause!=null && root.cause!==root) root=root.cause!!
            val stage=(e as? AudioCaptureStageFailure)?.stage ?: 0
            val unsupported=root is SecurityException || root is ReflectiveOperationException ||
                root.message?.contains("UNSUPPORTED")==true
            Log.w("TvLinkAudio","captureInit=${if(unsupported) "UNSUPPORTED" else "FAILED"} category=${root.javaClass.simpleName} stage=$stage")
            throw IllegalStateException("${if(unsupported) "UNSUPPORTED_AUDIO" else "FAILED_AUDIO"}_STAGE_$stage")
        }
    }
    override fun closeTargetAudio(owner: IBinder) { closeTargetAudioIncarnation(owner, owner) }
    override fun closeTargetAudioIncarnation(owner: IBinder, incarnation: IBinder): Boolean {
        val capture=call { audioOwnership.owned(owner,incarnation) }
        val restored=if(sourceAppOpsLease!=null && call { current?.owner==owner && current?.audioIncarnation==incarnation }) endSourceAppOps() else true
        if(capture==null) return restored && awaitSourceAppOpsGuards(400)
        // No target/control lock across stop, unregister or worker join.
        val ok=capture.closeAndAwait()
        if(ok) call { audioOwnership.released(capture,true); current?.takeIf { it.owner==owner && it.audio===capture && it.audioIncarnation==incarnation }?.let { it.audio=null;it.audioIncarnation=null } }
        return ok && restored && awaitSourceAppOpsGuards(400)
    }

    private val wifiReadLock = Any()

    override fun observeLocalSuppressionCapability(owner: IBinder, incarnation: IBinder): String {
        check(BuildConfig.DEBUG && Binder.getCallingUid() == platform.clientUid && Process.myUid() == SHELL_UID)
        val t = call {
            val t = owned(owner)
            check(owner.isBinderAlive && incarnation.isBinderAlive && t.acceptingInput && hasTask(t) && t.id > 0)
            check(t.audio != null && t.audio === audioOwnership.owned(owner, incarnation) && t.audioIncarnation == incarnation)
            t
        }
        val identity = Binder.clearCallingIdentity()
        val observation = try { LocalSuppressionCapabilityProbe.observe(platform.context, t.uid) }
            finally { Binder.restoreCallingIdentity(identity) }
        return call {
            if (current !== t || !owner.isBinderAlive || !incarnation.isBinderAlive || !t.acceptingInput ||
                t.audio == null || t.audio !== audioOwnership.owned(owner, incarnation) || t.audioIncarnation != incarnation)
                "UNSUPPORTED_STALE_AUDIO_OWNER"
            else observation
        }
    }
    // Separate opt-in read endpoint. Never called by the normal audio/video path.
    override fun observeSourceAppOps(owner: IBinder, incarnation: IBinder,
        explicitOptIn: Boolean, newRunClaimed: Boolean): String {
        check(BuildConfig.DEBUG && explicitOptIn && newRunClaimed &&
            Binder.getCallingUid() == platform.clientUid && Process.myUid() == SHELL_UID)
        val t = call {
            val t = owned(owner)
            check(t.source && t.audioFixture && owner.isBinderAlive && incarnation.isBinderAlive &&
                t.acceptingInput && t.id > 0 && hasTask(t) && t.sourcePost.live(System.nanoTime()))
            check(t.audio != null && t.audio === audioOwnership.owned(owner, incarnation) && t.audioIncarnation == incarnation)
            val verified = platform.validate(ComponentName(DebugSourcePolicy.PACKAGE, DebugSourcePolicy.ACTIVITY), false, true)
            check(verified.uid == t.uid && verified.identity == t.launch && t.sourceSignature != null &&
                verified.sourceSignature == t.sourceSignature)
            check(!t.appOpsObserved)
            t.appOpsObserved = true
            t
        }
        val identity = Binder.clearCallingIdentity()
        val result = try { AppOpsPlaybackReadProbe.observe(platform.context, t.uid) }
            finally { Binder.restoreCallingIdentity(identity) }
        return call {
            if (current !== t || !owner.isBinderAlive || !incarnation.isBinderAlive || !t.acceptingInput ||
                !hasTask(t) || t.audio == null || t.audio !== audioOwnership.owned(owner, incarnation) ||
                t.audioIncarnation != incarnation) "APPOPS_READ_STALE writeEnabled=false"
            else {
                val verified = runCatching { platform.validate(ComponentName(DebugSourcePolicy.PACKAGE,
                    DebugSourcePolicy.ACTIVITY), false, true) }.getOrNull()
                if (verified == null || verified.uid != t.uid || verified.identity != t.launch ||
                    verified.sourceSignature != t.sourceSignature) "APPOPS_READ_IDENTITY_CHANGED writeEnabled=false"
                else result
            }
        }
    }
    private var lastWifiRead = -500L

    override fun wifiLinkSnapshot(): String {
        check(BuildConfig.DEBUG && Process.myUid() == 2000)
        check(Binder.getCallingUid() == platform.context.packageManager.getPackageUid("dev.tvlink.phone", 0))
        synchronized(wifiReadLock) {
            val now = SystemClock.elapsedRealtime()
            check(now - lastWifiRead >= 500)
            lastWifiRead = now
            // This is not the UserService main/target-input handler. No write-capable command is exposed.
            return LinkTelemetry.wifi()
        }
    }

    override fun probeRuntime(owner: IBinder): String = call {
        require(owner.isBinderAlive && current == null)
        val vd = platform.newDisplay()
        try {
            val mode = vd.display.mode
            val id = vd.display.displayId
            check(platform.tasks(id).isEmpty()) { "Preflight display is not empty" }
            "revision=PROBE-003 uid=${Process.myUid()} context=${platform.context.opPackageName} targetId=$id mode=${mode.physicalWidth}x${mode.physicalHeight}@${mode.refreshRate} displayFlags=0x${vd.display.flags.toString(16)} taskCount=0 lifecycleFirmware=${Build.FINGERPRINT == LIFECYCLE_FIRMWARE} internalSystemWindow=${platform.permission("INTERNAL_SYSTEM_WINDOW")} inputApi=resolved injection=not_attempted audioPermission=${platform.permission("CAPTURE_AUDIO_OUTPUT")} panelPermission=${platform.permission("DEVICE_POWER")}".also {
                Log.i(TAG, "shell probe $it")
            }
        } finally {
            val id = vd.display.displayId
            vd.release()
            Log.i(TAG, "shell probe empty display released id=$id")
        }
    }

    override fun launchEligible(component: String): Boolean = call {
        val c = ComponentName.unflattenFromString(component) ?: return@call false
        runCatching { checkLaunchScope(c, false) }.isSuccess
    }

    override fun launch(owner: IBinder, component: String): Int = call {
        val target = ComponentName.unflattenFromString(component) ?: error("Invalid component")
        startOwned(owner, target, diagnostic = false)
    }

    override fun sourceEligible(): Boolean = sourceCall {
        runCatching { checkLaunchScope(ComponentName(DebugSourcePolicy.PACKAGE, DebugSourcePolicy.ACTIVITY), false, true) }.isSuccess
    }

    override fun launchSource(owner: IBinder): Int = sourceCall {
        check(BuildConfig.DEBUG)
        startOwned(owner, ComponentName(DebugSourcePolicy.PACKAGE, DebugSourcePolicy.ACTIVITY), false, true)
    }

    override fun launchSourceAttached(owner: IBinder, surface: Surface): String = launchSourceAttachedInternal(owner,surface,false)
    override fun launchSourceAttachedAudio(owner: IBinder, surface: Surface): String = launchSourceAttachedInternal(owner,surface,true)
    private fun launchSourceAttachedInternal(owner: IBinder, surface: Surface, audioFixture: Boolean): String {
        Log.i("TvLinkAudio","stage=13 fixtureExplicit=${if(audioFixture) 1 else 0} serviceRevision=9")
        // Own the incoming Binder Surface even if authorization or dispatch is rejected.
        val startup = SourceAttachedStartup(surface) { it.release() }
        val target = java.util.concurrent.atomic.AtomicReference<Target?>()
        try {
            return sourceCall {
                val component = ComponentName(DebugSourcePolicy.PACKAGE, DebugSourcePolicy.ACTIVITY)
                var qualified: Pair<ValidatedLaunch, Snapshot>? = null
                startup.run(
                    validate = {
                        check(owner.isBinderAlive && surface.isValid) { "Invalid source owner or Surface" }
                        qualified = checkLaunchScope(component, diagnostic = false, source = true)
                    },
                    active = { owner.isBinderAlive },
                    create = {
                        val (launch, before) = checkNotNull(qualified)
                        val vd = platform.newDisplay(surface)
                        try {
                            val death = IBinder.DeathRecipient { main.post {
                                target.get()?.let { held -> if (current === held) runCatching { clear() }
                                    .onFailure { Log.w(TAG, "source owner death cleanup blocked", it) }
                                }
                            } }
                            Target(owner, death, vd, launch.identity, launch.uid, before, false, true, launch.sourceSignature, audioFixture).also {
                                target.set(it)
                                current = it
                            }
                        } catch (e: Exception) {
                            vd.release()
                            throw e
                        }
                    },
                    bind = { t, input ->
                        owner.linkToDeath(t.death, 0)
                        check(current === t && platform.tasks(t.id).isEmpty()) { "Source display not empty" }
                        check(input.isValid)
                        Log.i(TAG, "scope=NATIVE_SOURCE_ONLY surfaceAttachedBeforeLaunch=true display=${t.id}")
                    },
                    launchAndVerify = { t ->
                        launchAndVerify(t, component, diagnostic = false, source = true)
                        check(current === t && t.acceptingInput && hasTask(t)) { "Source launch revoked" }
                        "display=${t.id} task=${t.taskId} launcher=${t.launch.launcher} root=${t.launch.root}"
                    },
                    releaseDisplay = { t ->
                        // startActivity can throw after creating a task. Re-identify only a fresh owned task.
                        if (current === t) {
                            if (t.taskId == null) t.taskId = freshTask(t)?.id
                            clear()
                        }
                    },
                    transfer = { t, input -> t.surface = input },
                )
            }
        } catch (e: Exception) {
            startup.cancel()
            // A timed-out FutureTask may already be running or have just committed.
            // Identity guards prevent a late cleanup from touching a replacement request.
            check(main.post {
                target.get()?.let { t ->
                    if (current === t) runCatching {
                        if (t.taskId == null) t.taskId = freshTask(t)?.id
                        clear()
                    }.onFailure { Log.w(TAG, "source attached rollback blocked", it) }
                }
            })
            throw e
        }
    }

    override fun sourceReady(owner: IBinder): Boolean = sourceCall {
        check(BuildConfig.DEBUG)
        val t = owned(owner)
        t.source && t.acceptingInput && hasTask(t) && t.sourcePost.live(System.nanoTime())
    }

    override fun sourceBoundary(owner: IBinder): LongArray = sourceCall {
        check(BuildConfig.DEBUG)
        val t = owned(owner)
        if (t.source && t.acceptingInput && hasTask(t) && t.sourcePost.live(System.nanoTime())) t.sourcePost.boundary() else longArrayOf()
    }

    override fun sourceState(owner: IBinder): Int {
        check(Process.myUid() == SHELL_UID)
        check(DebugSourcePolicy.callerAllowed(BuildConfig.DEBUG, Binder.getCallingUid(), platform.clientUid))
        val t = current?.takeIf { it.owner == owner && owner.isBinderAlive && it.source } ?: return 2
        val state = if (t.acceptingInput) t.sourcePost.state(System.nanoTime()) else 2
        if (state == 2 && t.acceptingInput) {
            t.acceptingInput = false
            check(main.post { if (current === t) disableInput(t) })
        }
        return state
    }

    override fun sourceDisplayTiming(owner: IBinder): LongArray {
        check(Process.myUid() == SHELL_UID && Looper.myLooper() != Looper.getMainLooper())
        check(DebugSourcePolicy.callerAllowed(BuildConfig.DEBUG, Binder.getCallingUid(), platform.clientUid))
        val t = checkNotNull(current)
        fun live() = current === t && t.owner == owner && owner.isBinderAlive && t.source &&
            t.taskId != null && t.acceptingInput && t.sourcePost.live(System.nanoTime())
        synchronized(t) {
            check(live() && t.timingQueries < 3) { "Source timing scope rejected" }
            t.timingQueries++
        }
        // Named Android16 AIDL method, one owned ID only; bypass client DisplayInfo cache.
        // Runs on a Binder worker, never the target lifecycle/input handler.
        val info = runCatching { platform.sourceDisplayInfo(t.id) }.getOrNull()
        val result = SourceDisplayTiming.read(info, System.nanoTime(), t.uid, platform.clientUid)
        check(live()) { "Source timing late result rejected" }
        val snapshot = checkNotNull(SourceDisplayTiming.parse(result))
        check(snapshot.values.getValue("displayId").let { it.state != SourceDisplayTiming.MEASURED || it.number?.toLong() == t.id.toLong() })
        return result
    }

    override fun launchLifecycleFixture(owner: IBinder): Int = call {
        startOwned(owner, FIXTURE, diagnostic = true)
    }

    override fun killLifecycleDisplayOwner(owner: IBinder) = call {
        val t = owned(owner)
        check(t.diagnostic && hasTask(t)) { "Only the live Debug fixture owner can be killed" }
        disableInput(t)
        Log.i(TAG, "DIAGNOSTIC_ONLY ownerDeathArmed pid=${Process.myPid()} display=${t.id} task=${t.taskId}")
        // No detach or release: WindowManager must see the display callback binder die.
        check(main.postDelayed({ Process.killProcess(Process.myPid()) }, 250))
    }

    private fun checkLaunchScope(component: ComponentName, diagnostic: Boolean, source: Boolean = false): Pair<ValidatedLaunch, Snapshot> {
        check(current == null && isolationFailure == null) { "Target busy or isolation failure latched" }
        if (!diagnostic) check(Build.FINGERPRINT == LIFECYCLE_FIRMWARE) { "Task lifecycle not verified on this firmware" }
        val launch = platform.validate(component, diagnostic, source)
        val before = platform.snapshot(component.packageName)
        if (diagnostic) {
            check(before.running.any { it.display == 0 && it.base == component.flattenToString() }) {
                "Create a same-component Debug seed on display 0 before testing"
            }
        }
        check(before.documentConflicts.isEmpty()) { "Existing or unclassified document tasks cannot be protected" }
        return launch to before
    }

    private fun startOwned(owner: IBinder, component: ComponentName, diagnostic: Boolean, source: Boolean = false): Int {
        check(owner.isBinderAlive) { "Invalid owner" }
        val (launch, before) = checkLaunchScope(component, diagnostic, source)
        val vd = platform.newDisplay()
        val held = java.util.concurrent.atomic.AtomicReference<Target?>()
        val death = IBinder.DeathRecipient { main.post {
            if (source) {
                held.get()?.let { t -> if (current === t) runCatching { clear() }
                    .onFailure { Log.w(TAG, "source owner death cleanup blocked", it) } }
            } else if (current?.owner == owner) runCatching { clear() }.onFailure { Log.w(TAG, "owner death cleanup blocked", it) }
        } }
        val t = Target(owner, death, vd, launch.identity, launch.uid, before, diagnostic, source, launch.sourceSignature)
        held.set(t)
        current = t
        try {
            owner.linkToDeath(death, 0)
            check(platform.tasks(t.id).isEmpty()) { "Target display was not empty before start" }
            return launchAndVerify(t, component, diagnostic, source)
        } catch (e: Exception) {
            runCatching { clear() }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
    }

    private fun launchAndVerify(t: Target, component: ComponentName, diagnostic: Boolean, source: Boolean): Int {
        val result = platform.start(component, t.id, diagnostic, if (source) object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code !in IBinder.FIRST_CALL_TRANSACTION..IBinder.FIRST_CALL_TRANSACTION + 1)
                    return super.onTransact(code, data, reply, flags)
                val caller = Binder.getCallingUid()
                check(caller == t.uid && BuildConfig.DEBUG)
                if (current !== t || !t.owner.isBinderAlive || !t.acceptingInput) {
                    t.sourcePost.close()
                    return true
                }
                try {
                    if (code == IBinder.FIRST_CALL_TRANSACTION) {
                        data.enforceInterface("dev.tvlink.source.FIRST_NATIVE_POST.v2")
                        val display = data.readInt(); val width = data.readInt(); val height = data.readInt()
                        val hz = data.readInt(); val slot = data.readLong(); val vsync = data.readLong(); val post = data.readLong()
                        val end = data.readLong()
                        data.enforceNoDataAvail()
                        if (!t.sourcePost.post(caller, display, width, height, hz, slot, vsync, post, end, System.nanoTime()))
                            t.sourcePost.close()
                    } else {
                        data.enforceInterface("dev.tvlink.source.LIFECYCLE.v1")
                        val display = data.readInt(); val reason = data.readInt()
                        val slot = data.readLong(); val count = data.readLong(); val post = data.readLong()
                        data.enforceNoDataAvail()
                        if (reason == 0) t.sourcePost.heartbeat(caller, display, slot, count, post, System.nanoTime())
                        else { check(reason in 1..7); t.sourcePost.terminal(caller, display) }
                    }
                } catch (e: Exception) {
                    t.sourcePost.close()
                    t.acceptingInput = false
                    check(main.post { if (current === t) disableInput(t) })
                    throw e
                }
                if (!t.sourcePost.ready) {
                    t.acceptingInput = false
                    check(main.post { if (current === t) disableInput(t) })
                }
                // One-way callback: never waits for the Shell main handler or activity startup.
                return true
            }
        } else null, source && t.audioFixture)
        Log.i(TAG, "scope=${t.scope()} launchResult=$result display=${t.id} existing=${t.before.packages}")
        check(result == 0) { "Activity start did not create a fresh task (code=$result)" }
        val onDisplay = platform.tasks(t.id)
        val task = freshTask(t, onDisplay) ?: run {
            fun scoped(c: String?) = c?.takeIf { it.startsWith("${t.launch.packageName}/") } ?: "outside_or_absent"
            onDisplay.forEach {
                Log.i(TAG, "scope=${t.scope()} unmatched display=${it.display} task=${it.id} old=${it.id in t.before.ids} " +
                    "base=${scoped(it.base)} topSamePackage=${it.topPackage == t.launch.packageName} " +
                    "orig=${scoped(it.original)} real=${scoped(it.real)}")
            }
            error("No unique fresh task with expected component and display")
        }
        t.taskId = task.id
        check(platform.preserves(t.launch.packageName, t.before)) { "Pre-existing target task changed" }
        if (source) t.sourceLaunchVerified = true
        Log.i(TAG, "scope=${t.scope()} verified display=${t.id} task=${task.id} base=${task.base} orig=${task.original} real=${task.real} existing=${t.before.packages}")
        return t.id
    }


    override fun attach(owner: IBinder, surface: Surface): String = call {
        try {
            val t = owned(owner)
            check(surface.isValid && t.surface == null && t.acceptingInput && hasTask(t)) { "Invalid Surface or unsafe task" }
            t.vd.surface = surface
            t.surface = surface
            "display=${t.id} task=${t.taskId} launcher=${t.launch.launcher} root=${t.launch.root}"
        } catch (e: Exception) {
            surface.release()
            throw e
        }
    }

    override fun targetPresent(owner: IBinder): Boolean = call {
        val t = owned(owner)
        hasTask(t)
    }

    private fun Target.scope() = if (source) "NATIVE_SOURCE_ONLY" else if (diagnostic) "DIAGNOSTIC_ONLY" else "THIRD_PARTY"

    private fun freshTask(t: Target, tasks: List<SessionTaskPolicy.Task> = platform.tasks(t.id)) =
        SessionTaskPolicy.fresh(tasks, t.before.ids, t.id, t.launch)

    private fun hasTask(t: Target): Boolean = t.taskId != null && freshTask(t)?.id == t.taskId

    override fun input(owner: IBinder, control: Int, x: Float, y: Float): Boolean = call {
        val t = current?.takeIf { it.owner == owner } ?: run {
            Log.i(TAG, "targetInput staleOwner accepted=false")
            return@call false
        }
        if (!t.acceptingInput || (t.source && !t.sourcePost.live(System.nanoTime()))) return@call false
        var ok = false
        val kind = Control.entries.getOrNull(control)
        try {
            if (kind == null || x !in 0f..1f || y !in 0f..1f || t.surface == null || !hasTask(t)) return@call false
            val now = SystemClock.uptimeMillis()
            ok = t.gesture.dispatch(t.id, kind) { event ->
                when (event) {
                    Control.DOWN, Control.MOVE, Control.UP, Control.CANCEL -> {
                        if (event == Control.DOWN) {
                            t.downAt = now
                            t.moves = 0
                        }
                        t.x = x.coerceAtMost(0.9999f) * WIDTH
                        t.y = y.coerceAtMost(0.9999f) * HEIGHT
                        pointer(t, event, now).also { if (it && event == Control.MOVE) t.moves++ }
                    }
                    else -> {
                        val key = when (event) {
                            Control.BACK -> KeyEvent.KEYCODE_BACK
                            Control.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
                            Control.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
                            Control.SELECT -> KeyEvent.KEYCODE_DPAD_CENTER
                            else -> error("Unexpected key")
                        }
                        val sent = platform.inject(KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, 0), t.id, t.uid)
                        sent && platform.inject(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, key, 0), t.id, t.uid)
                    }
                }
            }
            ok
        } finally {
            if (!ok) t.acceptingInput = false
            if (kind != Control.MOVE || !ok) {
                val moves = if (kind == Control.UP) " moveEvents=${t.moves}" else ""
                Log.i(TAG, "targetInput kind=$kind display=${t.id} accepted=$ok$moves")
            }
        }
    }

    override fun quiesce(owner: IBinder) = call {
        current?.takeIf { it.owner == owner }?.let(::detach)
        Unit
    }

    override fun stop(owner: IBinder) = call { if (current?.owner == owner) clear() }

    override fun destroy() {
        check(Binder.getCallingUid() == SHELL_UID) { "Only Shizuku Shell can destroy this service" }
        val sourceTarget = current?.takeIf { it.source }
        if (sourceTarget != null) {
            val lease = sourceAppOpsLease
            // Restore outcome does not gate removal of an owned source picture. Never wait on main.
            main.post {
                if (current !== sourceTarget) return@post
                runCatching { clear() }.onSuccess {
                    Thread({
                        val restored = runCatching { (lease == null || endSourceAppOps(lease)) && awaitSourceAppOpsGuards(2000) }.getOrDefault(false)
                        Log.i(TAG, "sourceDestroy displayCleanup=success audioRestore=${if (restored) "success" else "pending"}")
                        if (restored) main.post {
                            // Restore may finish after a replacement request has arrived.
                            if (current == null && sourceAppOpsLease == null) exitProcess(0)
                            else Log.i(TAG, "sourceDestroy exitDeferred=replacement_or_pending_lease")
                        }
                    }, "tvlink-source-destroy").start()
                }.onFailure { Log.w(TAG, "source destroy displayCleanup=failed", it) }
            }
            return
        }
        if(sourceAppOpsLease!=null) {
            Thread({ if(endSourceAppOps() && awaitSourceAppOpsGuards(2000)) main.post { runCatching { clear() }.onSuccess { exitProcess(0) } } },"tvlink-appops-destroy").start()
            return
        }
        main.post {
            runCatching { clear() }.onSuccess { exitProcess(0) }.onFailure { Log.w(TAG, "service cleanup blocked", it) }
        }
    }

    private fun pointer(t: Target, kind: Control, now: Long): Boolean {
        val action = when (kind) {
            Control.DOWN -> MotionEvent.ACTION_DOWN
            Control.MOVE -> MotionEvent.ACTION_MOVE
            Control.UP -> MotionEvent.ACTION_UP
            else -> MotionEvent.ACTION_CANCEL
        }
        val event = MotionEvent.obtain(t.downAt, now, action, t.x, t.y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            return platform.inject(event, t.id, t.uid)
        } finally { event.recycle() }
    }

    private fun owned(owner: IBinder): Target = checkNotNull(current?.takeIf { it.owner == owner })

    private fun disableInput(t: Target) {
        scheduleSourceAppOpsEnd()
        t.audio?.close();t.audio=null
        t.sourcePost.close()
        t.acceptingInput = false
        if (t.gesture.down) {
            val cancelled = runCatching {
                t.gesture.cancel(t.id) { hasTask(t) && pointer(t, it, SystemClock.uptimeMillis()) }
            }.getOrDefault(false)
            Log.i(TAG, "targetInput cleanup kind=CANCEL display=${t.id} accepted=$cancelled")
        }
    }

    private fun detach(t: Target) {
        t.audio?.close();t.audio=null
        if (t.source && t.taskId != null) prepareSourceDetach(t)
        try {
            t.sourcePost.close()
            disableInput(t)
            if (t.surface != null) {
                t.vd.surface = null
                t.surface?.release()
                t.surface = null
            }
            if (t.sourceCleanup != null && !t.sourceDetachRecorded) {
                t.sourceDetachRecorded = true
                sourceCleanupReceipt(t, SourceCleanupPolicy.Stage.POST_DETACH_TASKS, SourceCleanupPolicy.Result.DETACHED)
            }
        } catch (e: Exception) {
            if (t.sourceCleanup != null) sourceCleanupReceipt(t, SourceCleanupPolicy.Stage.POST_DETACH_TASKS,
                SourceCleanupPolicy.Result.DETACH_FAILED, failure = true)
            throw e
        }
    }

    private fun clear() {
        val t = current ?: return
        if (t.source && t.taskId != null) {
            try { clearSource(t) } catch (e: Exception) {
                isolationFailure = e.message ?: e.javaClass.simpleName
                throw e
            }
            return
        }
        try {
            detach(t)
            val onDisplay = platform.tasks(t.id)
            val confirmed = onDisplay.isEmpty() || (hasTask(t) && onDisplay.singleOrNull()?.id == t.taskId)
            val fixtureOnly = t.diagnostic && onDisplay.all {
                it.display == t.id && it.id !in t.before.ids && it.base == FIXTURE.flattenToString() && it.topPackage == CLIENT
            }
            check(confirmed || fixtureOnly) { "Unexpected task on display ${t.id}; display retained" }
            t.vd.release()
            current = null
            runCatching { t.owner.unlinkToDeath(t.death, 0) }
            val deadline = SystemClock.elapsedRealtime() + 1_500
            while (platform.displayExists(t.id) || !platform.removed(t.taskId, t.launch.packageName, t.before)) {
                check(SystemClock.elapsedRealtime() < deadline) { "Target display/task residency or prior task changed: ${t.id}/${t.taskId}" }
                SystemClock.sleep(40)
            }
            Log.i(TAG, "scope=${t.scope()} released display=${t.id} task=${t.taskId} existing=${t.before.packages} displayGone=true targetGone=true preexistingPreserved=true")
        } catch (e: Exception) {
            isolationFailure = e.message ?: e.javaClass.simpleName
            throw e
        }
    }

    private fun sourceCleanupSnapshot(t: Target): Pair<Snapshot, SourceCleanupPolicy.Snapshot> {
        val snapshot = platform.snapshot(DebugSourcePolicy.PACKAGE, sourceCleanup = true)
        val state = SourceCleanupPolicy.Snapshot(snapshot.sourceCleanupTasks, current === t,
            t.owner.isBinderAlive, platform.context.packageManager.getPackageUid(DebugSourcePolicy.PACKAGE, 0),
            platform.preservesSnapshot(snapshot, t.before) &&
                (t.sourceDeathCleanup == null || snapshot.ids.containsAll(t.before.ids)))
        return snapshot to state
    }

    private fun sourceCleanupReceipt(t: Target, stage: SourceCleanupPolicy.Stage, result: SourceCleanupPolicy.Result,
                                     state: SourceCleanupPolicy.Snapshot? = null, failure: Boolean = false) {
        // Nine progress slots and one reserved first-failure slot, across quiesce/stop/destroy.
        if (failure && t.sourceCleanupFirstFailure) return
        if (!failure && (t.sourceCleanupReceipts >= 9 || (t.sourceCleanupStageReceipts[stage] ?: 0) >= 2)) return
        if (t.sourceCleanupReceipts >= 10) return
        if (failure) t.sourceCleanupFirstFailure = true
        else t.sourceCleanupStageReceipts[stage] = (t.sourceCleanupStageReceipts[stage] ?: 0) + 1
        val onDisplay = state?.tasks?.filter { it.display == t.id }
        val task = onDisplay?.singleOrNull()
        Log.i(TAG, "sourceCleanup scope=NATIVE_SOURCE_ONLY display=${t.id} task=${t.taskId ?: -1} " +
            "seq=${++t.sourceCleanupReceipts} stage=${stage.name} stageId=${stage.code} result=${result.name} " +
            "firstFailure=$failure elapsedMs=${SystemClock.elapsedRealtime() - t.sourceCleanupStartedMs} " +
            "snapshotKnown=${state != null} count=${onDisplay?.size ?: -1} identity=${task?.components?.any { it == DebugSourcePolicy.COMPONENT } == true} " +
            "emptyComponent=${task?.emptyComponent == true} currentOwner=${state?.currentOwner == true} " +
            "ownerAlive=${state?.ownerAlive == true} uidLocked=${state?.uid == t.uid} " +
            "preexistingPreserved=${state?.preexistingPreserved == true}")
    }

    private fun sourceCleanupDecision(t: Target, stage: SourceCleanupPolicy.Stage): Pair<Snapshot, SourceCleanupPolicy.Result> {
        val (snapshot, state) = try { sourceCleanupSnapshot(t) } catch (e: Exception) {
            sourceCleanupReceipt(t, stage, SourceCleanupPolicy.Result.SNAPSHOT_FAILED, failure = true)
            throw e
        }
        val result = t.sourceDeathCleanup?.let { policy ->
            val verified = runCatching { platform.validate(ComponentName(DebugSourcePolicy.PACKAGE,
                DebugSourcePolicy.ACTIVITY), false, true) }.getOrNull()
            policy.evaluate(stage, state, t.sourceSignature != null &&
                verified?.sourceSignature == t.sourceSignature && verified?.identity == t.launch &&
                verified?.uid == t.uid, SystemClock.elapsedRealtime())
        } ?: checkNotNull(t.sourceCleanup).evaluate(stage, state, SystemClock.elapsedRealtime())
        val allowed = result in setOf(SourceCleanupPolicy.Result.LIVE, SourceCleanupPolicy.Result.EMPTY,
            SourceCleanupPolicy.Result.TRANSITION)
        sourceCleanupReceipt(t, stage, result, state, failure = !allowed)
        check(allowed) { "Source cleanup ${stage.name}/${result.name}; display retained" }
        return snapshot to result
    }

    private fun prepareSourceDetach(t: Target) {
        check(!t.sourceCleanupFirstFailure) { "Source cleanup first failure latched; display retained" }
        if (t.sourceCleanup != null) {
            check(t.sourceDetachQualified) { "Source detach not qualified; display retained" }
            return
        }
        t.sourceCleanupStartedMs = SystemClock.elapsedRealtime()
        t.sourceCleanup = SourceCleanupPolicy(SourceCleanupPolicy.Scope(BuildConfig.DEBUG, t.source,
            t.taskId != null, t.uid, t.uid, t.id, t.taskId ?: -1, t.launch.root, t.before.ids),
            t.sourceCleanupStartedMs)
        sourceCleanupDecision(t, SourceCleanupPolicy.Stage.PRE_DETACH_TASKS)
        t.sourceDetachQualified = true
    }

    private fun awaitSourceCleanup(t: Target, stage: SourceCleanupPolicy.Stage) {
        val remaining = SourceCleanupPolicy.BUDGET_MS - (SystemClock.elapsedRealtime() - t.sourceCleanupStartedMs)
        if (remaining <= 0) {
            sourceCleanupReceipt(t, stage, SourceCleanupPolicy.Result.TIMEOUT, failure = true)
            error("Source cleanup ${stage.name}/TIMEOUT; cleanup incomplete")
        }
        // Poll only a classified transition or post-release residency; never an unconditional delay.
        SystemClock.sleep(minOf(40L, remaining))
    }

    private fun clearSource(t: Target) {
        if (!t.owner.isBinderAlive || t.sourceDeathCleanup != null) {
            clearDeadSource(t)
            return
        }
        check(!t.sourceCleanupFirstFailure) { "Source cleanup first failure latched; cleanup incomplete" }
        if (!t.sourceDisplayReleased) {
            try { detach(t) } catch (e: Exception) {
                sourceCleanupReceipt(t, SourceCleanupPolicy.Stage.PRE_DETACH_TASKS,
                    SourceCleanupPolicy.Result.DETACH_FAILED, failure = true)
                throw e
            }
            while (sourceCleanupDecision(t, SourceCleanupPolicy.Stage.POST_DETACH_TASKS).second ==
                SourceCleanupPolicy.Result.TRANSITION) {
                awaitSourceCleanup(t, SourceCleanupPolicy.Stage.POST_DETACH_TASKS)
            }
            // A fresh decision at release also checks owner, UID, prior tasks and migration on one snapshot.
            while (sourceCleanupDecision(t, SourceCleanupPolicy.Stage.RELEASE).second ==
                SourceCleanupPolicy.Result.TRANSITION) {
                awaitSourceCleanup(t, SourceCleanupPolicy.Stage.RELEASE)
            }
            try { t.vd.release(); t.sourceDisplayReleased = true } catch (e: Exception) {
                sourceCleanupReceipt(t, SourceCleanupPolicy.Stage.RELEASE,
                    SourceCleanupPolicy.Result.RELEASE_FAILED, failure = true)
                throw e
            }
            sourceCleanupReceipt(t, SourceCleanupPolicy.Stage.RELEASE, SourceCleanupPolicy.Result.RELEASED)
        }
        while (true) {
            val (snapshot, result) = sourceCleanupDecision(t, SourceCleanupPolicy.Stage.RESIDENCY)
            if (result == SourceCleanupPolicy.Result.EMPTY && !platform.displayExists(t.id) &&
                t.taskId !in snapshot.ids) break
            awaitSourceCleanup(t, SourceCleanupPolicy.Stage.RESIDENCY)
        }
        current = null
        runCatching { t.owner.unlinkToDeath(t.death, 0) }
        Log.i(TAG, "scope=NATIVE_SOURCE_ONLY released display=${t.id} task=${t.taskId} " +
            "preexistingCount=${t.before.packages.size} displayGone=true targetGone=true preexistingPreserved=true")
    }

    /** Only invoked on the already-bound target handler, not through sourceCall/Binder dispatch. */
    private fun clearDeadSource(t: Target) {
        check(current === t)
        // Failures in AppOps restoration are reported by its existing independent guard.
        t.acceptingInput = false
        t.sourcePost.close()
        disableInput(t)
        Log.i(TAG, "sourceOwnerDeath display=${t.id} task=${t.taskId} inputRevoked=true audioClosed=true audioRestore=${if (sourceAppOpsLease == null) "no_pending_lease" else "pending"}")
        check(!t.sourceCleanupFirstFailure) { "Source cleanup first failure retained" }
        if (t.sourceDeathCleanup == null) {
            // A death during an existing normal detach does not renew its 1.5s budget.
            if (t.sourceCleanup == null) t.sourceCleanupStartedMs = SystemClock.elapsedRealtime()
            t.sourceDeathCleanup = SourceOwnerDeathCleanupPolicy(SourceCleanupPolicy.Scope(BuildConfig.DEBUG,
                t.source, t.sourceLaunchVerified, t.uid, t.uid, t.id, t.taskId ?: -1, t.launch.root, t.before.ids),
                t.sourceCleanupStartedMs)
            sourceCleanupDecision(t, SourceCleanupPolicy.Stage.PRE_DETACH_TASKS)
        }
        if (!t.sourceDisplayReleased) {
            try {
                t.vd.surface = null
                t.surface?.release(); t.surface = null
            } catch (e: Exception) {
                t.sourceDeathCleanup?.failure(SourceCleanupPolicy.Result.DETACH_FAILED)
                sourceCleanupReceipt(t, SourceCleanupPolicy.Stage.POST_DETACH_TASKS,
                    SourceCleanupPolicy.Result.DETACH_FAILED, failure = true)
                throw e
            }
            sourceCleanupDecision(t, SourceCleanupPolicy.Stage.POST_DETACH_TASKS)
            sourceCleanupDecision(t, SourceCleanupPolicy.Stage.RELEASE)
            try { t.vd.release(); t.sourceDisplayReleased = true } catch (e: Exception) {
                t.sourceDeathCleanup?.failure(SourceCleanupPolicy.Result.RELEASE_FAILED)
                sourceCleanupReceipt(t, SourceCleanupPolicy.Stage.RELEASE,
                    SourceCleanupPolicy.Result.RELEASE_FAILED, failure = true)
                throw e
            }
            sourceCleanupReceipt(t, SourceCleanupPolicy.Stage.RELEASE, SourceCleanupPolicy.Result.RELEASED)
        }
        while (true) {
            val (snapshot, result) = sourceCleanupDecision(t, SourceCleanupPolicy.Stage.RESIDENCY)
            if (result == SourceCleanupPolicy.Result.EMPTY && !platform.displayExists(t.id) && t.taskId !in snapshot.ids) break
            awaitSourceCleanup(t, SourceCleanupPolicy.Stage.RESIDENCY)
        }
        check(current === t)
        current = null
        runCatching { t.owner.unlinkToDeath(t.death, 0) }
        Log.i(TAG, "sourceOwnerDeath displayCleanup=success display=${t.id} task=${t.taskId} displayGone=true targetGone=true preexistingPreserved=true")
    }

    /** Not exposed through AIDL/UI and never called automatically. Main must separately review any
     * future entry point. No force-stop, task deletion, display creation, or Shizuku restart here.
     */
    internal fun recoverFailedSource(owner: IBinder, oldDisplay: Int, oldTask: Int): String = sourceCall {
        val t = owned(owner)
        check(t.source && t.id == oldDisplay && t.taskId == oldTask && recoveredSourceFailure == null)
        val failure = checkNotNull(isolationFailure)
        val verified = platform.validate(ComponentName(DebugSourcePolicy.PACKAGE, DebugSourcePolicy.ACTIVITY), false, true)
        val (snapshot, state) = sourceCleanupSnapshot(t)
        val result = SourceCleanupPolicy.recover(
            SourceCleanupPolicy.Scope(BuildConfig.DEBUG, t.source, t.taskId != null, t.uid, t.uid,
                t.id, oldTask, t.launch.root, t.before.packages.keys),
            SourceCleanupPolicy.Recovery(explicit = true, firstFailure = t.sourceCleanupFirstFailure,
                signatureMatches = t.sourceSignature != null && verified.sourceSignature == t.sourceSignature &&
                    verified.identity == t.launch && verified.uid == t.uid,
                inputRevoked = !t.acceptingInput && !t.gesture.down && t.sourcePost.state(System.nanoTime()) == 2 &&
                    t.surface == null && t.sourceDisplayReleased,
                displayGone = !platform.displayExists(t.id), taskIds = snapshot.ids,
                packageTaskIds = snapshot.packages.keys, snapshot = state))
        Log.i(TAG, "sourceRecovery scope=NATIVE_SOURCE_ONLY display=${t.id} task=$oldTask result=$result originalFirstFailureRetained=true")
        check(result == SourceCleanupPolicy.Result.EMPTY) {
            "Source recovery blocked/$result; preserve seed and third-party tasks; normal phone restart may be required"
        }
        // One service-local explicit recovery only. The original failed object/latch is retained.
        recoveredSourceFailure = t to failure
        runCatching { t.owner.unlinkToDeath(t.death, 0) }
        current = null
        isolationFailure = null
        "sourceRecovery=idle display=$oldDisplay task=$oldTask originalFirstFailureRetained=true"
    }

    private fun <T> sourceCall(action: () -> T): T {
        check(DebugSourcePolicy.callerAllowed(BuildConfig.DEBUG, Binder.getCallingUid(), platform.clientUid))
        return call(sourceOnly = true, action = action)
    }

    private fun <T> call(sourceOnly: Boolean = false, action: () -> T): T {
        val caller = Binder.getCallingUid()
        check(Process.myUid() == SHELL_UID) { "Only non-root Shell user services are supported" }
        val job = FutureTask {
            check(caller == platform.clientUid) { "Unexpected Binder client" }
            action()
        }
        check(main.post(job))
        return try { job.get(5, TimeUnit.SECONDS) } catch (e: Exception) {
            job.cancel(false)
            var reason: Throwable = e
            while (reason.cause != null && reason.cause !== reason) reason = reason.cause!!
            if (sourceOnly) {
                Log.w(TAG, "Native source operation rejected category=${reason.javaClass.simpleName}")
                throw IllegalStateException("Native source operation rejected")
            }
            Log.w(TAG, "Shell operation rejected: ${reason.javaClass.simpleName}: ${reason.message}")
            throw IllegalStateException("${reason.javaClass.simpleName}: ${reason.message}")
        }
    }

    private data class ValidatedLaunch(val identity: SessionTaskPolicy.Launch, val uid: Int, val sourceSignature: Set<String>? = null)

    private class ShellPlatform {
        // Android 16 (IActivityTaskManager.aidl, ActivityThread and InputManagerGlobal).
        val context: Context = run {
            check(android.os.Build.VERSION.SDK_INT == 36) { "Shell interfaces verified only on Android 16" }
            val type = Class.forName("android.app.ActivityThread")
            val thread = type.getMethod("currentActivityThread").invoke(null) ?: type.getMethod("systemMain").invoke(null)
            val system = type.getMethod("getSystemContext").invoke(thread) as Context
            system.createPackageContext(SHELL, 0)
        }
        val clientUid = context.packageManager.getPackageUid(CLIENT, 0)
        private val userId = Process.myUserHandle().hashCode()
        private val displayManager = context.getSystemService(DisplayManager::class.java)
        private val taskApi = Class.forName("android.app.IActivityTaskManager")
        private val taskManager = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
        private val displayField = Class.forName("android.app.TaskInfo").getField("displayId")
        private val taskInfo = Class.forName("android.app.TaskInfo")
        private val userField = taskInfo.getField("userId")
        private val origField = taskInfo.getField("origActivity")
        private val realField = taskInfo.getField("realActivity")
        private val taskQuery = taskApi.getMethod("getTasks", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        private val recentsQuery = taskApi.getMethod("getRecentTasks", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        private val recentsList = recentsQuery.returnType.getMethod("getList")
        private val includeExcluded = ActivityManager::class.java.getField("RECENT_WITH_EXCLUDED").getInt(null)
        private val activityBinder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "activity") as IBinder
        private val displayAllowed = taskApi.getMethod("isActivityStartAllowedOnDisplay", Int::class.javaPrimitiveType,
            Intent::class.java, String::class.java, Int::class.javaPrimitiveType)
        private val startActivity = taskApi.getMethod("startActivityAsUser", Class.forName("android.app.IApplicationThread"),
            String::class.java, String::class.java, Intent::class.java, String::class.java, IBinder::class.java,
            String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Class.forName("android.app.ProfilerInfo"), Bundle::class.java, Int::class.javaPrimitiveType)
        private val inputType = Class.forName("android.hardware.input.InputManagerGlobal")
        private val input = inputType.getMethod("getInstance").invoke(null)
        private val injectInput = inputType.getMethod("injectInputEvent", InputEvent::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        private val setInputDisplay = InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
        private val getInputDisplay = InputEvent::class.java.getMethod("getDisplayId")

        fun permission(name: String): Int = context.checkSelfPermission("android.permission.$name")

        fun sourceDisplayInfo(id: Int): Any? {
            check(id > 0)
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                .invoke(null, "display") as IBinder
            val api = Class.forName("android.hardware.display.IDisplayManager")
            val service = Class.forName("android.hardware.display.IDisplayManager\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            return api.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(service, id)
        }

        fun newDisplay(initialSurface: Surface? = null): VirtualDisplay {
            fun flag(name: String) = DisplayManager::class.java.getField("VIRTUAL_DISPLAY_FLAG_$name").getInt(null)
            val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                flag("TRUSTED") or flag("OWN_FOCUS") or flag("STEAL_TOP_FOCUS_DISABLED") or flag("DESTROY_CONTENT_ON_REMOVAL")
            val configType = Class.forName("android.hardware.display.VirtualDisplayConfig")
            val builderType = Class.forName("android.hardware.display.VirtualDisplayConfig\$Builder")
            val builder = builderType.getConstructor(String::class.java, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).newInstance("tvLink target", WIDTH, HEIGHT, 240)
            builderType.getMethod("setFlags", Int::class.javaPrimitiveType).invoke(builder, flags)
            // All private targets use default requested=0 to avoid the extra VD phase filter.
            // VirtualDisplayAdapter's default mode remains 60 Hz; verify the actual mode below.
            val config = initialSurfaceConfig(initialSurface,
                isValid = { it.isValid },
                setSurface = { builderType.getMethod("setSurface", Surface::class.java).invoke(builder, it) },
                build = { builderType.getMethod("build").invoke(builder) })
            val display = DisplayManager::class.java.getMethod("createVirtualDisplay", configType,
                Handler::class.java, VirtualDisplay.Callback::class.java).invoke(displayManager, config, null, null) as VirtualDisplay
            try {
                val mode = display.display.mode
                check(mode.refreshRate == 60f) {
                    "Private target requires actual 1920x1080/60 mode; refreshRate=${mode.refreshRate}"
                }
                fun actual(name: String) = android.view.Display::class.java.getField("FLAG_$name").getInt(null)
                val required = actual("PRIVATE") or actual("TRUSTED") or actual("OWN_FOCUS") or actual("STEAL_TOP_FOCUS_DISABLED")
                val displayFlags = display.display.flags
                check(display.display.displayId > 0 && mode.physicalWidth == WIDTH && mode.physicalHeight == HEIGHT &&
                    displayFlags and required == required && displayFlags and actual("SECURE") == 0) { "Invalid private display configuration" }
                Log.i(TAG, "privateDisplay id=${display.display.displayId} configFlags=0x${flags.toString(16)} actualFlags=0x${displayFlags.toString(16)}")
                return display
            } catch (e: Exception) { display.release(); throw e }
        }

        fun validate(c: ComponentName, diagnostic: Boolean, source: Boolean): ValidatedLaunch {
            val pm = context.packageManager
            if (source) {
                check(BuildConfig.DEBUG && c.flattenToString() == DebugSourcePolicy.COMPONENT)
                fun signers(pkg: String): Set<String> {
                    val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
                    check(info != null && !info.hasMultipleSigners())
                    return info.apkContentsSigners.map {
                        java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray())
                            .joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
                    }.toSet()
                }
                check(pm.getApplicationInfo(CLIENT, 0).flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
                val info = pm.getActivityInfo(c, 0)
                val launcher = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setPackage(c.packageName), 0).any { it.activityInfo.packageName == c.packageName && it.activityInfo.name == c.className }
                val sourceSigners = signers(c.packageName)
                val identity = checkNotNull(DebugSourcePolicy.resolve(BuildConfig.DEBUG, info.sessionTaskEntry(), launcher,
                    clientUid, signers(CLIENT), sourceSigners)) { "Native source qualification rejected" }
                return ValidatedLaunch(identity, info.applicationInfo.uid, sourceSigners)
            }
            if (diagnostic) {
                check(c == FIXTURE)
                val info = pm.getActivityInfo(c, 0).also {
                    check(it.applicationInfo.uid == clientUid && it.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
                        it.enabled && it.exported && it.permission == "android.permission.DUMP" && it.targetActivity == null &&
                        it.launchMode == ActivityInfo.LAUNCH_MULTIPLE && it.documentLaunchMode == ActivityInfo.DOCUMENT_LAUNCH_NONE &&
                        it.flags and ActivityInfo.FLAG_ALLOW_TASK_REPARENTING == 0) { "Debug fixture manifest is not eligible" }
                }
                return ValidatedLaunch(SessionTaskPolicy.Launch(c.packageName, c.flattenToString(), c.flattenToString()),
                    info.applicationInfo.uid)
            }
            val filter = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(c.packageName)
            val info = pm.queryIntentActivities(filter, 0).map { it.activityInfo }
                .firstOrNull { it.packageName == c.packageName && it.name == c.className } ?: error("Not a launchable target")
            val launch = checkNotNull(pm.resolveSessionLaunch(info)) { "Launcher metadata does not guarantee a fresh task" }
            if (launch.launcher != launch.root) {
                Log.i(TAG, "aliasPreflight launcher=${launch.launcher} root=${launch.root} uid=${info.applicationInfo.uid} verifiedMetadata=true")
            }
            return ValidatedLaunch(launch, info.applicationInfo.uid)
        }

        fun start(c: ComponentName, id: Int, diagnostic: Boolean, sourcePost: IBinder?, audioFixture: Boolean = false): Int {
            check(id > 0 && Process.myUid() == SHELL_UID)
            // Normal MULTIPLE_TASK destroyed the live task but left a dormant Recents entry.
            // For DOCUMENT_LAUNCH_NONE, NEW_DOCUMENT without RETAIN_IN_RECENTS enables
            // autoRemoveRecents (AOSP Task.setIntent). MULTIPLE_TASK still prevents reuse.
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(c)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                    Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            if (sourcePost != null) intent.putExtras(Bundle().apply {
                putBinder("tvlink_source_post", sourcePost)
                putInt("tvlink_source_display", id)
            })
            if (sourcePost != null) {
                check(!audioFixture || BuildConfig.DEBUG)
                intent.putExtra("tvlink_debug_audio_fixture",audioFixture)
                Log.i("TvLinkAudio","stage=14 fixtureExtra=${if(audioFixture) 1 else 0} owner=${if(sourcePost.isBinderAlive) 1 else 0} display=$id")
            } else check(!audioFixture)
            if (diagnostic) intent.putExtra("expected_display", id)
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle()
            check(displayAllowed.invoke(taskManager, id, intent, null, userId) == true) { "Target display start is not permitted" }
            // No caller activity, result, inTask, or launchTaskId. AOSP resolveReusableTask
            // skips reuse with MULTIPLE_TASK for standard/singleTop on this empty display.
            return startActivity.invoke(taskManager, null, SHELL, null, intent, null, null, null, -1, 0, null, options, userId) as Int
        }

        private fun running(id: Int) = (taskQuery.invoke(taskManager, Int.MAX_VALUE, false, false, id) as List<*>)
            .map { it as ActivityManager.RunningTaskInfo }

        private fun structural(t: ActivityManager.RunningTaskInfo) = SessionTaskPolicy.Task(t.taskId,
            displayField.getInt(t), t.baseActivity?.flattenToString(), t.topActivity?.packageName,
            (origField.get(t) as ComponentName?)?.flattenToString(), (realField.get(t) as ComponentName?)?.flattenToString())

        fun tasks(id: Int): List<SessionTaskPolicy.Task> {
            check(id > 0)
            return running(id).map(::structural)
        }

        fun snapshot(pkg: String, sourceCleanup: Boolean = false): Snapshot {
            if (sourceCleanup) check(pkg == DebugSourcePolicy.PACKAGE && BuildConfig.DEBUG)
            check(permission("REAL_GET_TASKS") == PackageManager.PERMISSION_GRANTED) { "Full task visibility is unavailable" }
            val allRunning = running(android.view.Display.INVALID_DISPLAY)
            val running = allRunning.filter { userField.getInt(it) == userId }
            val recents = (recentsList.invoke(recentsQuery.invoke(taskManager, Int.MAX_VALUE, includeExcluded, userId)) as List<*>)
                .map { it as ActivityManager.RecentTaskInfo }.filter { userField.getInt(it) == userId }
            fun matched(vararg names: ComponentName?) = names.any { it?.packageName == pkg }
            val rawRecentIds = rawRecentIds(pkg)
            val packages = rawRecentIds.associateWith { android.view.Display.INVALID_DISPLAY }.toMutableMap()
            val flagsById = mutableMapOf<Int, Int>()
            for (t in recents) {
                if (t.persistentId in rawRecentIds || matched(t.baseActivity, t.topActivity, origField.get(t) as ComponentName?, realField.get(t) as ComponentName?, t.baseIntent?.component)) {
                    packages[t.persistentId] = android.view.Display.INVALID_DISPLAY
                    t.baseIntent?.let { flagsById[t.persistentId] = it.flags }
                }
            }
            for (t in running) {
                if (t.taskId in packages || matched(t.baseActivity, t.topActivity, origField.get(t) as ComponentName?, realField.get(t) as ComponentName?, t.baseIntent?.component)) {
                    packages[t.taskId] = displayField.getInt(t)
                    t.baseIntent?.let { flagsById[t.taskId] = it.flags }
                }
            }
            val conflicts = packages.keys.filterTo(mutableSetOf()) { id ->
                flagsById[id]?.let { it and Intent.FLAG_ACTIVITY_NEW_DOCUMENT != 0 } ?: true
            }
            return Snapshot(running.map(::structural), packages.toSortedMap(),
                (running.map { it.taskId } + recents.map { it.persistentId } + rawRecentIds).toSet(), conflicts,
                if (sourceCleanup) allRunning.map { t -> SourceCleanupPolicy.Task(t.taskId, displayField.getInt(t),
                    t.baseActivity?.flattenToString(), t.topActivity?.flattenToString(),
                    (origField.get(t) as ComponentName?)?.flattenToString(),
                    (realField.get(t) as ComponentName?)?.flattenToString(), userField.getInt(t) == userId) } else emptyList())
        }

        private fun rawRecentIds(pkg: String): Set<Int> {
            // getRecentTasks is a presentation API and can omit dormant/excluded entries.
            // Read just the fixed, package-scoped system dump headers; never retain intents or extras.
            check(permission("DUMP") == PackageManager.PERMISSION_GRANTED)
            val (read, write) = ParcelFileDescriptor.createPipe()
            val reader = FutureTask {
                ParcelFileDescriptor.AutoCloseInputStream(read).bufferedReader().use { stream ->
                    val lines = stream.lineSequence().iterator()
                    check(lines.asSequence().take(8).any { it == "ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)" }) {
                        "Package-scoped task inventory unavailable"
                    }
                    lines.asSequence().filter { it.startsWith("  * Recent #") }.map { row ->
                        checkNotNull(RECENT_TASK.matchEntire(row)) { "Unrecognized raw task metadata" }.groupValues[1].toInt()
                    }.toSet()
                }
            }
            Thread(reader, "tvlink-task-inventory").apply { isDaemon = true }.start()
            return try {
                write.use { activityBinder.dumpAsync(it.fileDescriptor, arrayOf("-p", pkg, "recents")) }
                reader.get(1, TimeUnit.SECONDS)
            } finally {
                reader.cancel(true)
                runCatching { read.close() }
            }
        }

        private fun Snapshot.keeps(before: Snapshot) = before.packages.all { (id, display) ->
            id in packages && (display < 0 || packages[id] == display)
        }

        fun preserves(pkg: String, before: Snapshot) = snapshot(pkg).keeps(before)

        fun preservesSnapshot(snapshot: Snapshot, before: Snapshot) = snapshot.keeps(before)

        fun removed(id: Int?, pkg: String, before: Snapshot): Boolean {
            val after = snapshot(pkg)
            return (id == null || id !in after.ids) && after.keeps(before)
        }

        fun displayExists(id: Int) = displayManager.getDisplay(id) != null

        fun inject(event: InputEvent, id: Int, uid: Int): Boolean {
            require(id > 0 && uid >= 10_000)
            setInputDisplay.invoke(event, id)
            check(getInputDisplay.invoke(event) == id)
            return injectInput.invoke(input, event, 1, uid) == true
        }
    }

    private companion object {
        const val SHELL_UID = 2000
        const val SHELL = "com.android.shell"
        const val CLIENT = "dev.tvlink.phone"
        // PROBE-002 verified all three removal paths only on this firmware.
        const val LIFECYCLE_FIRMWARE = "Xiaomi/houji/houji:16/BP2A.250605.031.A3/OS3.0.307.0.WNCCNXM:user/release-keys"
        val FIXTURE = ComponentName(CLIENT, "$CLIENT.LifecycleMarkerActivity")
        val RECENT_TASK = Regex("  \\* Recent #\\d+: Task\\{[^ ]+ #(\\d+)(?: |\\}).*")
        const val WIDTH = 1920
        const val HEIGHT = 1080
        const val TAG = "TvLinkProbe"
    }
}
