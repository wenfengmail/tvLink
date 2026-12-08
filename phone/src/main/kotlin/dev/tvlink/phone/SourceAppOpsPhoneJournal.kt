package dev.tvlink.phone

import android.content.Context
import android.os.Binder
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** App-private write-before journal. No credentials, PCM or global/system data. */
internal class SourceAppOpsPhoneJournal(context: Context, private val shell: IShellDiagnostics, private val session: Boolean = false) : ISourceAppOpsJournal.Stub() {
    private val file=AtomicFile(File(context.filesDir,"source-appops-lease.json"))
    private var record: String?=null
    private var renewal: SourceAudioSessionPolicy?=null
    @Volatile var firstRenewFailure=false; private set
    private val metadata=AtomicFile(File(context.filesDir,"source-appops-renewal.json"))
    @Volatile var status="PRE"; private set
    private val guard=Executors.newSingleThreadScheduledExecutor { r -> Thread(r,"tvlink-appops-phone-guard") }
    private fun validateCaller() { check(Binder.getCallingUid()==2000) }
    @Synchronized override fun save(text: String): Boolean {
        validateCaller()
        return runCatching {
            val r=SourceAppOpsRecord.decode(text)
            check(!file.baseFile.exists() && !File(file.baseFile.path+".bak").exists() && record==null)
            check(r.deadline-SystemClock.elapsedRealtime() in 1..8000)
            val out=file.startWrite()
            try { out.write(text.toByteArray(Charsets.UTF_8));file.finishWrite(out) }
            catch(e: Exception) { file.failWrite(out);throw e }
            record=text
            if(session) renewal=SourceAudioSessionPolicy(r.deadline-8000)
            status="DURING_EFFECT_UNVERIFIED"
            scheduleGuard(text,r.deadline)
            Log.i("TvLinkAudio","sourceAppOps=JOURNAL_PERSISTED deadline=${r.deadline} generation=${r.generation}")
            true
        }.getOrDefault(false)
    }
    private fun scheduleGuard(text: String, deadline: Long) {
        guard.schedule({
            val next=synchronized(this) {
                if(record!=text) return@schedule
                val p=renewal
                if(p!=null && !p.expired(SystemClock.elapsedRealtime())) p.deadline else null
            }
            if(next!=null) {
                if(!runCatching { scheduleGuard(text,next) }.isSuccess) recoverNow()
            } else recoverNow()
        },(deadline-SystemClock.elapsedRealtime()).coerceAtLeast(0),TimeUnit.MILLISECONDS)
    }
    @Synchronized override fun renew(text: String, sequence: Long, now: Long, deadline: Long): Boolean {
        var phase="caller_uid"
        var error: Throwable?=null
        val values=linkedMapOf<String,Any>("callerUidAllowed" to (Binder.getCallingUid()==2000),"session" to session,"guardShutdown" to guard.isShutdown,"metadataWritten" to false)
        fun checked(name: String, value: Boolean) { phase=name;values[name]=value;check(value) }
        fun failed() {
            if(BuildConfig.DEBUG && session && record!=null && renewal!=null && !firstRenewFailure) {
                firstRenewFailure=true
                Log.i("TvLinkAudio","FIRST_RENEW_RESULT side=phone phase=$phase ${renewal?.numbers(now,sequence)} requestedDeadline=$deadline ${values.entries.joinToString(" ") { "${it.key}=${it.value}" }} errorClass=${error?.javaClass?.simpleName ?: "none"}")
            }
        }
        try { validateCaller() } catch(e: Exception) { error=e;failed();throw e }
        val ok=try {
            checked("record_match",record==text)
            phase="record_read"
            checked("durable_record_match",file.openRead().use { it.readBytes().toString(Charsets.UTF_8) }==text)
            val p=renewal ?: run { phase="session_policy";failed();return false }
            val actual=SystemClock.elapsedRealtime()
            values["actual"]=actual;values["binderDelta"]=actual-now;values["guardExpired"]=actual>=p.deadline
            checked("phone_time_metadata",now<=actual && actual-now<=1000 && actual<deadline && deadline==minOf(now+8000,p.limit))
            phase="phone_policy_seq_time";values["policyAccepted"]=p.accepts(now,sequence,actual<p.deadline)
            p.commit(now,sequence,actual<p.deadline, { SystemClock.elapsedRealtime() }) { next ->
                try {
                checked("metadata_deadline",next==deadline)
                phase="metadata_write"
                val out=metadata.startWrite()
                try {
                    out.write(org.json.JSONObject().put("record",text).put("sequence",sequence).put("deadline",deadline).toString().toByteArray())
                    metadata.finishWrite(out)
                } catch(e: Exception) { error=e;metadata.failWrite(out);throw e }
                values["metadataWritten"]=true;phase="phone_commit_deadline"
                true
                } catch(e: Exception) { error=e;throw e }
            }
        } catch(e: Throwable) { error=e;false }
        if(!ok) failed()
        return ok
    }
    @Synchronized override fun clear(text: String): Boolean {
        validateCaller()
        return clearLocal(text)
    }
    @Synchronized private fun clearLocal(text: String): Boolean = runCatching {
        if(record==null && !file.baseFile.exists()) {
            val receipt=AtomicFile(File(file.baseFile.parentFile,"source-appops-restored.json"))
            check(receipt.openRead().use { it.readBytes().toString(Charsets.UTF_8) }==text+"\nRESTORED_READBACK\n")
            return@runCatching true
        }
        check(file.openRead().use { it.readBytes().toString(Charsets.UTF_8) }==text)
        // Retain a durable readback receipt, without deleting AppOps operation history.
        val receipt=AtomicFile(File(file.baseFile.parentFile,"source-appops-restored.json"))
        val out=receipt.startWrite()
        try { out.write((text+"\nRESTORED_READBACK\n").toByteArray());receipt.finishWrite(out) }
        catch(e: Exception) { receipt.failWrite(out);throw e }
        file.delete();check(!file.baseFile.exists());record=null;renewal?.close();metadata.delete()
        status="RESTORED_READBACK"
        Log.i("TvLinkAudio","sourceAppOps=RESTORED_READBACK operationHistoryMayRemain=true")
        true
    }.getOrDefault(false)
    fun recoverNow(): Boolean {
        val text=synchronized(this) { renewal?.close();record ?: return true }
        val result=runCatching { shell.recoverSourceAppOps(text,this) }.getOrDefault("RECOVERY_PENDING_SHELL_DISCONNECTED")
        status=result
        Log.i("TvLinkAudio","sourceAppOps=$result")
        return result=="RESTORED_READBACK"
    }
    fun closeAndAwait(): Boolean {
        guard.shutdownNow()
        return guard.awaitTermination(2,TimeUnit.SECONDS)
    }
    companion object {
        fun validPendingRecord(context: Context): String? = runCatching {
            val file=AtomicFile(File(context.filesDir,"source-appops-lease.json"))
            if(!BuildConfig.DEBUG || (!file.baseFile.exists() && !File(file.baseFile.path+".bak").exists())) return@runCatching null
            file.openRead().use { it.readBytes().toString(Charsets.UTF_8) }.also { SourceAppOpsRecord.decode(it) }
        }.getOrNull()

        fun recoverPending(context: Context, shell: IShellDiagnostics, expectedRecord: String? = null): Boolean {
            // Ordinary fresh entry: filesystem check only; no guard or AppOps Binder calls.
            val file=AtomicFile(File(context.filesDir,"source-appops-lease.json"))
            if(!file.baseFile.exists() && !File(file.baseFile.path+".bak").exists()) {
                if(expectedRecord == null) return true
                return runCatching {
                    AtomicFile(File(context.filesDir,"source-appops-restored.json")).openRead().use {
                        it.readBytes().toString(Charsets.UTF_8) == expectedRecord+"\nRESTORED_READBACK\n"
                    }
                }.getOrDefault(false)
            }
            val journal=SourceAppOpsPhoneJournal(context,shell)
            return try {
                journal.record=file.openRead().use { it.readBytes().toString(Charsets.UTF_8) }
                check(expectedRecord == null || journal.record == expectedRecord)
                SourceAppOpsRecord.decode(journal.record!!)
                journal.recoverNow()
            } catch(_: Exception) { Log.w("TvLinkAudio","sourceAppOps=RECOVERY_PENDING_JOURNAL_UNKNOWN");false }
            finally { journal.closeAndAwait() }
        }
    }
}
