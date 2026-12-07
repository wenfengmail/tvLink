package dev.tvlink.testsource

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.IBinder
import android.util.Log
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sin

/** Self-created 440/880/1760 Hz pulse train; never writes waveform files. */
internal class SourceAudioFixture(private val owner: IBinder) : Closeable {
    private val closed=AtomicBoolean()
    private var worker: Thread?=null
    fun start() {
        if(worker!=null || closed.get())return
        worker=Thread({
            var track: AudioTrack?=null
            try {
                val t=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(7680).build()
                track=t;check(t.state==AudioTrack.STATE_INITIALIZED);t.play();Log.i("TvLinkSourceAudio","stage=2 fixtureStarted=1")
                var frame=0L
                while(!closed.get() && owner.isBinderAlive && frame<48000L*60) {
                    val pcm=ShortArray(960)
                    for(i in 0 until 480) {
                        val n=frame+i
                        val pulse=n%48000<12000
                        val sample=if(pulse) (2400*(sin(2*Math.PI*440*n/48000)+sin(2*Math.PI*880*n/48000)+sin(2*Math.PI*1760*n/48000))).toInt().toShort() else 0.toShort()
                        pcm[i*2]=sample;pcm[i*2+1]=sample
                    }
                    val written=t.write(pcm,0,pcm.size,AudioTrack.WRITE_BLOCKING);check(written==pcm.size)
                    frame+=480
                    if(frame%48000==0L)Log.i("TvLinkSourceAudio","selfFixtureFrames=$frame frequencies=440,880,1760 pulseMs=250 state=SOURCE_PLAYBACK_ONLY")
                }
            } catch(e: Exception) { if(!closed.get()) Log.w("TvLinkSourceAudio","fixtureFailed=${e.javaClass.simpleName}") }
            finally { track?.let { runCatching { it.stop() };runCatching { it.flush() };runCatching { it.release() } };closed.set(true);Log.i("TvLinkSourceAudio","stage=3 fixtureClosed=1") }
        },"tvlink-self-audio-fixture").apply { start() }
    }
    override fun close() { closed.set(true);worker?.interrupt() }
}
