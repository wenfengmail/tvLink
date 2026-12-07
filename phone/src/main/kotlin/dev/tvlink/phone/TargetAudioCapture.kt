package dev.tvlink.phone

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import dev.tvlink.protocol.AudioPcm
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

internal class AudioCaptureStageFailure(val stage: Int, cause: Exception) : IllegalStateException("AUDIO_STAGE_$stage", cause)

/** Android 16 r1 exact hidden signatures. No microphone/global submix/capture-policy fallback. */
internal class TargetAudioCapture(shellResourceContext: Context, private val targetUid: Int) : Closeable {
    private val context: Context by lazy { ShellAudioAppContext.create(shellResourceContext) }
    private val ended=AtomicBoolean()
    private val released=java.util.concurrent.CompletableFuture<Boolean>()
    fun closeAndAwait(): Boolean {
        close()
        return runCatching { released.get(1500, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }
    private val initialization=Any()
    private var policy: Any?=null
    private var record: AudioRecord?=null
    private var sink: ParcelFileDescriptor?=null
    private var worker: Thread?=null
    private val manager by lazy { context.getSystemService(AudioManager::class.java) }
    private val policyClass=Class.forName("android.media.audiopolicy.AudioPolicy")
    fun open(): ParcelFileDescriptor = synchronized(initialization) {
        check(!ended.get()) { "AUDIO_CANCELLED" }
        var stage=1
        try {
            Log.i("TvLinkAudio","stage=1 permission=${context.checkCallingOrSelfPermission("android.permission.MODIFY_AUDIO_ROUTING")}")
            check(Build.VERSION.SDK_INT == 36 && Process.myUid() == 2000 && targetUid >= 10000) { "UNSUPPORTED_PLATFORM_OR_UID" }
            check(context.checkCallingOrSelfPermission("android.permission.MODIFY_AUDIO_ROUTING") == 0) { "UNSUPPORTED_MODIFY_AUDIO_ROUTING" }
            val attribution=context.attributionSource
            AudioSinkBinding.validateIdentity(Process.myUid(), attribution.uid, attribution.packageName,
                context.packageManager.getPackageUid("com.android.shell",0), context.packageName, context.opPackageName)
            Log.i("TvLinkAudio","stage=1 attributionUid=${attribution.uid} shellPackage=1 identityVerified=1")
            stage=2
            val ruleClass=Class.forName("android.media.audiopolicy.AudioMixingRule")
            val rbClass=Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val rb=rbClass.getConstructor().newInstance()
            rbClass.getMethod("allowPrivilegedPlaybackCapture",Boolean::class.javaPrimitiveType).invoke(rb,false)
            rbClass.getMethod("voiceCommunicationCaptureAllowed",Boolean::class.javaPrimitiveType).invoke(rb,false)
            rbClass.getMethod("addMixRule",Int::class.javaPrimitiveType,Any::class.java).invoke(rb,ruleClass.getField("RULE_MATCH_UID").getInt(null),targetUid)
            for (usage in intArrayOf(AudioAttributes.USAGE_MEDIA,AudioAttributes.USAGE_GAME,AudioAttributes.USAGE_UNKNOWN)) {
                rbClass.getMethod("addRule",AudioAttributes::class.java,Int::class.javaPrimitiveType).invoke(rb,
                    AudioAttributes.Builder().setUsage(usage).build(),ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null))
            }
            val rule=rbClass.getMethod("build").invoke(rb)
            val mixClass=Class.forName("android.media.audiopolicy.AudioMix")
            val mbClass=Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val mb=mbClass.getConstructor(ruleClass).newInstance(rule)
            // Render + loopback preserves normal phone playback; never globally mute a stream.
            mbClass.getMethod("setRouteFlags",Int::class.javaPrimitiveType).invoke(mb,
                mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null) or mixClass.getField("ROUTE_FLAG_RENDER").getInt(null))
            val format=AudioFormat.Builder().setSampleRate(AudioPcm.RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
            mbClass.getMethod("setFormat",AudioFormat::class.java).invoke(mb,format)
            val mix=mbClass.getMethod("build").invoke(mb)
            val pbClass=Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val pb=pbClass.getConstructor(Context::class.java).newInstance(context)
            pbClass.getMethod("addMix",mixClass).invoke(pb,mix)
            val built=pbClass.getMethod("build").invoke(pb)
            stage=3
            val result=AudioManager::class.java.getMethod("registerAudioPolicy",policyClass).invoke(manager,built) as Int
            Log.i("TvLinkAudio","policyRegister=$result privileged=false voice=false phoneAlsoPlays=true")
            check(result == 0) { "UNSUPPORTED_POLICY_REGISTER_$result" }; policy=built
            stage=4
            // Both objects are local: this exact mix was added to this successfully registered policy.
            val registration=policyClass.getMethod("getRegistration").invoke(built) as? String
            val mixAddress=mixClass.getMethod("getRegistration").invoke(mix) as? String
            val tag=AudioSinkBinding.addressTag(registration,mixAddress)
            val attributesBuilder=AudioAttributes.Builder()
            AudioAttributes.Builder::class.java.getMethod("setInternalCapturePreset",Int::class.javaPrimitiveType)
                .invoke(attributesBuilder,android.media.MediaRecorder.AudioSource.REMOTE_SUBMIX)
            AudioAttributes.Builder::class.java.getMethod("addTag",String::class.java).invoke(attributesBuilder,tag)
            AudioAttributes.Builder::class.java.getMethod("addTag",String::class.java).invoke(attributesBuilder,
                AudioRecord::class.java.getField("SUBMIX_FIXED_VOLUME").get(null) as String)
            val inputFormat=AudioFormat.Builder().setSampleRate(AudioPcm.RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
            val minimum=AudioRecord.getMinBufferSize(AudioPcm.RATE,AudioFormat.CHANNEL_IN_STEREO,AudioFormat.ENCODING_PCM_16BIT)
            check(minimum>0) { "UNSUPPORTED_RECORD_BUFFER" }
            val recordBuilder=AudioRecord.Builder().setContext(context).setAudioFormat(inputFormat).setBufferSizeInBytes(minimum)
            AudioRecord.Builder::class.java.getMethod("setAudioAttributes",AudioAttributes::class.java)
                .invoke(recordBuilder,attributesBuilder.build())
            Log.i("TvLinkAudio","stage=4 registeredMixAddress=1 explicitShellContext=1 globalFallback=0")
            val ar=recordBuilder.build()
            stage=5
            record=ar;Log.i("TvLinkAudio","stage=5 recordState=${ar.state}");check(ar.state == AudioRecord.STATE_INITIALIZED) { "UNSUPPORTED_RECORD_STATE" }
            stage=6
            ar.startRecording();check(ar.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            Log.i("TvLinkAudio","recordBufferFrames=${ar.bufferSizeInFrames} rate=${ar.sampleRate} channels=${ar.channelCount} recordState=${ar.recordingState} evidence=INITIALIZED_NOT_SOUND")
            check(!ended.get()) { "AUDIO_CANCELLED" }
            val pipes=ParcelFileDescriptor.createPipe();sink=pipes[1]
            worker=Thread({
                var count=0L;var nonzero=0L
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).use { out ->
                        val bytes=ByteArray(AudioPcm.FRAME_BYTES)
                        while (!ended.get()) {
                            var offset=0
                            while (offset<bytes.size && !ended.get()) {
                                val n=ar.read(bytes,offset,bytes.size-offset,AudioRecord.READ_BLOCKING)
                                check(n>0) { "AUDIO_READ_$n" };offset+=n
                            }
                            if (ended.get()) break
                            count++;if(bytes.any { it.toInt()!=0 }) nonzero++
                            out.write(bytes)
                            if(count%100==0L) {
                                val timestamp=AudioTimestamp()
                                val status=ar.getTimestamp(timestamp,AudioTimestamp.TIMEBASE_MONOTONIC)
                                Log.i("TvLinkAudio","captureChunks=$count framesRead=${count*480} nonzeroChunks=$nonzero audioTimestampStatus=$status captureTimestampFrame=${if(status==0) timestamp.framePosition else -1} captureTimestampNs=${if(status==0) timestamp.nanoTime else -1} clock=phone_MONOTONIC state=CAPTURE_ONLY_NOT_TV_SOUND")
                            }
                        }
                    }
                } catch(e: Exception) { if(!ended.get()) Log.w("TvLinkAudio","captureFailed=${e.javaClass.simpleName} stage=7") }
                finally { close() }
            },"tvlink-target-audio").apply { start() }
            pipes[0]
        } catch(e: Exception) { Log.w("TvLinkAudio","stage=$stage failed=true");close();throw AudioCaptureStageFailure(stage,e) }
    }
    override fun close() {
        if(!ended.compareAndSet(false,true))return
        Thread({
            var unregisterSucceeded: Boolean?=null
            var recordReleased=true
            synchronized(initialization) {
                runCatching { record?.stop() }
                runCatching { sink?.close() };sink=null
                recordReleased=runCatching { record?.release() }.isSuccess;record=null
                policy?.let { active ->
                    val result=runCatching { AudioManager::class.java.getMethod("unregisterAudioPolicy",policyClass).invoke(manager,active) }
                    unregisterSucceeded=result.isSuccess
                    result.onFailure { Log.w("TvLinkAudio","unregisterFailed=${it.javaClass.simpleName}") }
                }
                policy=null
                worker?.interrupt()
            }
            runCatching { worker?.join(1000) }
            released.complete(recordReleased && worker?.isAlive!=true && unregisterSucceeded!=false)
            Log.i("TvLinkAudio","cleanupWorkerAlive=${worker?.isAlive==true} unregisterSucceeded=${unregisterSucceeded ?: "not_registered"} cleanupEvidence=local_not_device_verified")
        },"tvlink-audio-capture-cleanup").apply { isDaemon=true;start() }
    }
}
