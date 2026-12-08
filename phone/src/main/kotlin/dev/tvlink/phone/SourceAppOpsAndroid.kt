package dev.tvlink.phone

import android.content.Context
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Process
import android.os.Build
import org.json.JSONObject
import java.security.MessageDigest

/** Fixed package, fixed operation. Called only under cleared shell Binder identity. */
internal class SourceAppOpsAndroid(private val context: Context, private val uid: Int) {
    private val manager = Class.forName("android.app.AppOpsManager")
    private val op = manager.getField("OP_PLAY_AUDIO").getInt(null)
    private val api = Class.forName("com.android.internal.app.IAppOpsService")
    private val service: Any
    init {
        check(BuildConfig.DEBUG && Build.VERSION.SDK_INT == 36 && Process.myUid() == 2000)
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService",String::class.java).invoke(null,"appops") as IBinder
        service = checkNotNull(Class.forName("com.android.internal.app.IAppOpsService\$Stub").getMethod("asInterface",IBinder::class.java).invoke(null,binder))
    }
    private fun identity(): String {
        val pm=context.packageManager
        check(pm.getPackageUid(AppOpsPlaybackLease.PACKAGE,0)==uid && pm.getPackagesForUid(uid)?.toSet()==setOf(AppOpsPlaybackLease.PACKAGE))
        fun signatures(pkg: String): Set<String> = pm.getPackageInfo(pkg,PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo!!.apkContentsSigners.map { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
        val source=signatures(AppOpsPlaybackLease.PACKAGE)
        check(source.size==1 && source==signatures("dev.tvlink.phone"))
        return source.single()
    }
    fun read(): SourceAppOpsRuntimeLease.Snapshot {
        val signature=identity()
        fun raw(result: Any?, packageEntry: Boolean): Int? {
            if(result==null) return null // Normal API null means no operation, not reflection failure.
            val rows=result as List<*>
            check(rows.size<=1)
            val type=Class.forName("android.app.AppOpsManager\$PackageOps")
            val entries=rows.flatMap { row ->
                check(type.getMethod("getUid").invoke(row)==uid)
                if(packageEntry) check(type.getMethod("getPackageName").invoke(row)==AppOpsPlaybackLease.PACKAGE)
                (type.getMethod("getOps").invoke(row) as List<*>).filterNotNull()
            }
            check(entries.size<=1)
            val entry=entries.singleOrNull() ?: return null
            val e=Class.forName("android.app.AppOpsManager\$OpEntry")
            check(e.getMethod("getOp").invoke(entry)==op)
            return e.getMethod("getMode").invoke(entry) as Int
        }
        val pkg=raw(api.getMethod("getOpsForPackage",Int::class.javaPrimitiveType,String::class.java,IntArray::class.java)
            .invoke(service,uid,AppOpsPlaybackLease.PACKAGE,intArrayOf(op)),true)
        val u=raw(api.getMethod("getUidOps",Int::class.javaPrimitiveType,IntArray::class.java).invoke(service,uid,intArrayOf(op)),false)
        val default=manager.getMethod("opToDefaultMode",Int::class.javaPrimitiveType).invoke(null,op) as Int
        check(identity()==signature)
        return SourceAppOpsRuntimeLease.Snapshot(uid,signature,pkg,u,default)
    }
    fun write(mode: Int) {
        identity()
        check(mode in setOf(0,1,3))
        api.getMethod("setMode",Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,String::class.java,Int::class.javaPrimitiveType)
            .invoke(service,op,uid,AppOpsPlaybackLease.PACKAGE,mode)
    }
    fun captureEligible(observation: ((String) -> Unit)? = null): Boolean {
        val evidence=if(observation!=null) CaptureEvidence() else null
        var step="configurations"
        val result=runCatching {
        val configurations=android.media.AudioManager::class.java.getMethod("getActivePlaybackConfigurations")
            .invoke(context.getSystemService(android.media.AudioManager::class.java)) as List<*>
        evidence?.total=configurations.size
        step="configuration_bound"
        check(configurations.size<=256)
        step="configuration_type"
        val type=Class.forName("android.media.AudioPlaybackConfiguration")
        var active=0
        for(player in configurations) {
            step="client_uid"
            val playerUid=type.getMethod("getClientUid").invoke(player) as Int
            evidence?.let { it.uidRead++;if(playerUid<0) it.uidNegative++ }
            step="uid_nonnegative"
            check(playerUid>=0)
            if(playerUid!=uid) continue
            evidence?.let { it.target++ }
            step="is_active"
            val isActive=type.getMethod("isActive").invoke(player)==true
            evidence?.let { it.activeRead++;if(isActive) it.activeTrue++ }
            evidence?.let { runCatching { it.observe(type,player,isActive) } }
            if(!isActive) continue
            step="audio_attributes"
            val attributes=type.getMethod("getAudioAttributes").invoke(player) as android.media.AudioAttributes
            evidence?.let { runCatching { it.attributes(attributes) } }
            step="capture_policy_usage"
            check(attributes.allowedCapturePolicy==1 && attributes.usage in setOf(0,1,14))
            active++
        }
        step="complete"
        active>0
        }
        evidence?.let { e ->
            // Diagnostics must never turn a rejection into admission, or vice versa.
            runCatching { observation?.invoke(e.render(step,result.exceptionOrNull(),result.getOrDefault(false))) }
        }
        return result.getOrDefault(false)
    }

    /** Only called after the claimed source session's successful apply and mode/owner guards. */
    fun sourceSessionCaptureEligible(observation: ((String) -> Unit)? = null): Boolean {
        var total=-1
        val result=runCatching {
            val type=Class.forName("android.media.AudioPlaybackConfiguration")
            check(type.getField("PLAYER_STATE_STARTED").getInt(null)==SourceSessionCapturePolicy.STARTED)
            val configurations=android.media.AudioManager::class.java.getMethod("getActivePlaybackConfigurations")
                .invoke(context.getSystemService(android.media.AudioManager::class.java)) as List<*>
            total=configurations.size
            check(total<=256)
            val players=configurations.map { player ->
                check(type.isInstance(player))
                val playerUid=type.getMethod("getClientUid").invoke(player) as Int
                check(playerUid>=0)
                if(playerUid!=uid) SourceSessionCapturePolicy.Player(playerUid,null,null,null)
                else {
                    val state=type.getMethod("getPlayerState").invoke(player) as Int
                    val attributes=type.getMethod("getAudioAttributes").invoke(player) as android.media.AudioAttributes
                    SourceSessionCapturePolicy.Player(playerUid,state,attributes.allowedCapturePolicy,attributes.usage)
                }
            }
            SourceSessionCapturePolicy.evaluate(uid,players)
        }
        val d=result.getOrNull()
        runCatching { observation?.invoke("totalCount=$total targetCount=${d?.target ?: 0} startedCount=${d?.started ?: 0} allowedCount=${d?.allowed ?: 0} blockedCount=${d?.blocked ?: 0} complete=${d?.complete == true} errorClass=${result.exceptionOrNull()?.javaClass?.simpleName ?: "none"} eligible=${d?.eligible == true}") }
        return d?.eligible == true
    }

    /** Fixed numeric buckets; no player/UID/package identifiers or exception messages. */
    private class CaptureEvidence {
        var total=-1;var uidRead=0;var uidNegative=0;var target=0;var activeRead=0;var activeTrue=0
        private val counts=linkedMapOf<String,Int>()
        private val errors=linkedMapOf<String,String>()
        init {
            for(prefix in listOf("state","mute","policy","usage")) {
                val values=when(prefix) { "state" -> -1..4;"mute" -> -1..31;"policy" -> -1..3;else -> -1..16 }
                for(value in values) counts["${prefix}_$value"]=0
                counts["${prefix}_other"]=0
            }
            for(name in listOf("state","mute","attributes")) { counts["${name}Read"]=0;errors[name]="none" }
        }
        private fun bucket(prefix: String, value: Int) {
            val key="${prefix}_$value".takeIf { counts.containsKey(it) } ?: "${prefix}_other"
            counts[key]=counts.getValue(key)+1
        }
        fun observe(type: Class<*>, player: Any?, active: Boolean) {
            fun number(name: String, method: String) {
                val value=try {
                    (type.getMethod(method).invoke(player) as Int).also { counts["${name}Read"]=counts.getValue("${name}Read")+1 }
                } catch(e: Throwable) { errors[name]=e.javaClass.simpleName;-1 }
                bucket(name,value)
            }
            number("state","getPlayerState");number("mute","getMutedBy")
            // Inactive attributes are diagnostic only; active attributes use the original read below.
            if(!active) try {
                val a=type.getMethod("getAudioAttributes").invoke(player) as android.media.AudioAttributes
                attributes(a)
            } catch(e: Throwable) { errors["attributes"]=e.javaClass.simpleName;bucket("policy",-1);bucket("usage",-1) }
        }
        fun attributes(a: android.media.AudioAttributes) {
            counts["attributesRead"]=counts.getValue("attributesRead")+1
            bucket("policy",a.allowedCapturePolicy);bucket("usage",a.usage)
        }
        fun render(step: String,error: Throwable?,eligible: Boolean): String =
            "totalCount=$total uidReadCount=$uidRead uidNegativeCount=$uidNegative targetCount=$target activeReadCount=$activeRead activeTrueCount=$activeTrue startedCount=${counts.getValue("state_2")} complete=${step=="complete"} step=$step errorClass=${error?.javaClass?.simpleName ?: "none"} eligible=$eligible "+
                counts.entries.joinToString(" ") { "${it.key}=${it.value}" }+" "+errors.entries.joinToString(" ") { "${it.key}ErrorClass=${it.value}" }
    }
}

internal object SourceAppOpsRecord {
    fun encode(r: SourceAppOpsRuntimeLease.Record): String = JSONObject().put("package",AppOpsPlaybackLease.PACKAGE)
        .put("uid",r.uid).put("signature",r.signature).put("original",r.original ?: JSONObject.NULL)
        .put("default",r.defaultMode).put("owner",r.owner).put("incarnation",r.incarnation)
        .put("generation",r.generation).put("deadline",r.deadline).toString()
    fun decode(text: String): SourceAppOpsRuntimeLease.Record {
        check(text.length<=2048)
        val j=JSONObject(text);check(j.getString("package")==AppOpsPlaybackLease.PACKAGE)
        return SourceAppOpsRuntimeLease.Record(j.getInt("uid"),j.getString("signature"),if(j.isNull("original")) null else j.getInt("original"),
            j.getInt("default"),j.getLong("owner"),j.getLong("incarnation"),j.getLong("generation"),j.getLong("deadline")).also {
            check(it.uid>=10000 && it.signature.matches(Regex("[0-9a-f]{64}")) && it.defaultMode==0 &&
                it.original in listOf(null,0,3) && it.owner>0 && it.incarnation>0 && it.generation>0 && it.deadline>0)
        }
    }
}
