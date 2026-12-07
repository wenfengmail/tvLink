package dev.tvlink.receiver

import java.io.File
import java.util.UUID

/** Only numeric metadata and closed enums cross the diagnostic boundary. */
internal data class CryptoTaskMetadata(val current: Boolean, val activities: Int,
    val base: CryptoComponent, val top: CryptoComponent)
internal enum class CryptoComponent { SELF, NONSELF, NULL }
internal data class CryptoAdmissionSnapshot(val debug: Boolean, val restored: Boolean,
    val ownIdle: Boolean, val tasks: List<CryptoTaskMetadata>?, val resumeCount: Int,
    val taskQueryFailure: CryptoTaskQueryFailure=CryptoTaskQueryFailure.NONE) {
    fun denial(): String? = when {
        !debug -> "NOT_DEBUG"
        restored -> "RESTORED"
        !ownIdle -> "OWN_NOT_IDLE"
        resumeCount != 1 -> "REPEATED_RESUME"
        tasks == null || taskQueryFailure != CryptoTaskQueryFailure.NONE -> "TASK_QUERY_UNAVAILABLE"
        tasks.size != 1 -> "TASK_COUNT"
        !tasks.single().current -> "FOREIGN_TASK"
        tasks.single().activities != 1 -> "ACTIVITY_COUNT"
        tasks.single().base != CryptoComponent.SELF -> "BASE_NOT_SELF"
        tasks.single().top != CryptoComponent.SELF -> "TOP_NOT_SELF"
        else -> null
    }
}
internal class CryptoAdmissionGate {
    private var resumed=0
    private var ready=false
    private var started=false
    private var stopped=false
    val resumeCount get()=resumed
    val executed get()=started
    fun resume(snapshot: CryptoAdmissionSnapshot): String? {
        resumed++
        val reason=if(stopped) "STOPPED" else snapshot.copy(resumeCount=resumed).denial()
        ready=reason==null
        return reason
    }
    fun start(snapshot: CryptoAdmissionSnapshot): String? {
        val reason=when {
            stopped -> "STOPPED"
            started -> "DUPLICATE_START"
            !ready -> "NOT_ADMITTED"
            else -> snapshot.copy(resumeCount=resumed).denial()
        }
        if(reason==null) { started=true;ready=false }
        return reason
    }
    fun stop() { stopped=true;ready=false }
}

/** Admission exists independently of a claimed run, including rejected/old/missing tokens. */
internal class CryptoAdmissionJournal(base: File) {
    val directory=File(base,UUID.randomUUID().toString().replace("-",""))
    private var count=0
    init { check(base.mkdirs() || base.isDirectory);check(directory.mkdir()) }
    @Synchronized fun record(stage: String, snapshot: CryptoAdmissionSnapshot, reason: String,
        claimed: Boolean, executed: Boolean) {
        check(stage.matches(Regex("[A-Z_]+")) && reason.matches(Regex("[A-Z_]+")))
        check(count++<16)
        val tasks=snapshot.tasks
        val single=tasks?.singleOrNull()
        File(directory,"admission.jsonl").appendText("""{"schema":3,"task_query_failure":"${snapshot.taskQueryFailure}","stage":"$stage","reason":"$reason","task_count":${tasks?.size ?: -1},"current_match_count":${tasks?.count { it.current } ?: -1},"numActivities":${single?.activities ?: -1},"base":"${single?.base ?: CryptoComponent.NULL}","top":"${single?.top ?: CryptoComponent.NULL}","stateRestored":${snapshot.restored},"PairIdle":"${if(snapshot.ownIdle) "OWN_IDLE_NO_PAIR_VM" else "OWN_NOT_IDLE"}","Builddebug":${snapshot.debug},"resume_count":${snapshot.resumeCount},"claimed":$claimed,"probe_executed":$executed,"tasks":${tasks?.joinToString(prefix="[",postfix="]") { "{\"current\":${it.current},\"numActivities\":${it.activities},\"base\":\"${it.base}\",\"top\":\"${it.top}\"}" } ?: "null"}}
""")
    }
    fun consumeToken(base: File, token: String?): Boolean {
        if(token==null || !token.matches(Regex("[0-9a-f]{32}")))return false
        check(base.mkdirs() || base.isDirectory)
        return File(base,token).mkdir()
    }
}
