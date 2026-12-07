package dev.tvlink.protocol

/** Player owner only. Frame ranges and timestamps, never PCM or an additional audio queue. */
class PcmFreshQueue(bufferFrames: Int, private val generation: Long) {
    // One frame is the smallest legal stereo PCM write. Fragmentation beyond 128 fails closed.
    val capacity = bufferFrames.coerceIn(1, 128)
    private val starts = LongArray(capacity)
    private val ends = LongArray(capacity)
    private val receipts = LongArray(capacity)
    private val writes = LongArray(capacity)
    private var first = 0
    private var size = 0
    private var epoch = -1L
    private var submitted = 0L
    private var lastHead = 0L
    private var lastSequence = -1L
    private var lastReceipt = -1L
    private var chunkBytes = 0
    private var lastWrite = -1L
    private var poison = Reason.NONE
    private var closed = false

    enum class Reason(val code: Long) {
        NONE(0), EPOCH(1), CURRENT(2), HEAD(3), COVERAGE(4), FULL(5),
        WRITE(6), CLOCK(7), STALE(8), REPLAY(9)
    }
    enum class Action(val code: Long) { DROP_LATE_KEEP_FRESH(1), DROP_LATE_EMPTY(2), RESET_LATE(3) }
    data class Proof(val action: Action, val reason: Reason, val head: Long, val submitted: Long,
        val queued: Long, val oldestReceipt: Long, val covered: Boolean, val ranges: Int)

    fun reset(newEpoch: Long) {
        starts.fill(0); ends.fill(0); receipts.fill(0); writes.fill(0)
        first=0;size=0;epoch=newEpoch;submitted=0;lastHead=0
        lastSequence=-1;lastReceipt=-1;chunkBytes=0;lastWrite=-1;poison=if(closed)Reason.CURRENT else Reason.NONE
    }
    fun close() { closed=true;reset(-1) }
    private fun fail(reason: Reason) { if(poison==Reason.NONE)poison=reason }
    fun prune(actualHead: Long, actualSubmitted: Long, currentEpoch: Long) {
        if(closed) { fail(Reason.CURRENT);return }
        if(currentEpoch!=epoch) { fail(Reason.EPOCH);return }
        if(actualHead<lastHead || actualHead<0 || actualHead>actualSubmitted || actualSubmitted!=submitted) {
            fail(Reason.HEAD);return
        }
        lastHead=actualHead
        while(size>0 && ends[first]<=actualHead) {
            starts[first]=0;ends[first]=0;receipts[first]=0;writes[first]=0
            first=(first+1)%capacity;size--
        }
        if(size>0 && starts[first]<actualHead)starts[first]=actualHead
    }
    /** Called for each actual n>0; offsets are prior/current AudioPlaybackEpoch submissions. */
    fun written(currentEpoch: Long, chunkGeneration: Long, sequence: Long, start: Long,
        bytes: Int, receiptNs: Long, writeNs: Long, current: Boolean, chunkOffset: Int=0) {
        if(closed)fail(Reason.CURRENT)
        if(currentEpoch!=epoch)fail(Reason.EPOCH)
        if(!current || chunkGeneration!=generation)fail(Reason.CURRENT)
        if(bytes<=0 || bytes%4!=0 || start!=submitted || start>Long.MAX_VALUE-bytes/4)fail(Reason.WRITE)
        if(sequence<lastSequence || (sequence==lastSequence && receiptNs!=lastReceipt))fail(Reason.REPLAY)
        if(sequence!=lastSequence)chunkBytes=0
        if(chunkOffset!=chunkBytes || bytes>AudioPcm.FRAME_BYTES-chunkBytes)fail(Reason.REPLAY)
        if(bytes>0 && bytes<=AudioPcm.FRAME_BYTES-chunkBytes)chunkBytes+=bytes
        if(receiptNs<0 || writeNs<receiptNs || writeNs<lastWrite || receiptNs<lastReceipt)fail(Reason.CLOCK)
        if(bytes>0 && bytes%4==0 && start<=Long.MAX_VALUE-bytes/4)submitted=start+bytes/4
        lastSequence=sequence;lastReceipt=receiptNs;lastWrite=writeNs
        if(poison!=Reason.NONE)return
        if(size==capacity) { fail(Reason.FULL);return }
        val i=(first+size)%capacity
        starts[i]=start;ends[i]=submitted;receipts[i]=receiptNs;writes[i]=writeNs;size++
    }
    fun prove(actualHead: Long, actualSubmitted: Long, currentEpoch: Long,
        nowNs: Long, current: Boolean): Proof {
        prune(actualHead,actualSubmitted,currentEpoch)
        var reason=poison
        if(!current)reason=Reason.CURRENT
        var oldest=-1L
        var cursor=actualHead
        if(reason==Reason.NONE)for(n in 0 until size) {
            val i=(first+n)%capacity
            if(starts[i]!=cursor || ends[i]<=starts[i]) { reason=Reason.COVERAGE;break }
            if(oldest<0 || receipts[i]<oldest)oldest=receipts[i]
            if(nowNs<receipts[i] || nowNs<writes[i] || writes[i]<receipts[i]) { reason=Reason.CLOCK;break }
            if(nowNs-receipts[i]>=AudioPcm.MAX_AGE_NS || nowNs-writes[i]>=AudioPcm.MAX_AGE_NS) {
                reason=Reason.STALE;break
            }
            cursor=ends[i]
        }
        if(reason==Reason.NONE && cursor!=actualSubmitted)reason=Reason.COVERAGE
        val covered=reason==Reason.NONE
        val queued=if(actualHead>=0 && actualSubmitted>=actualHead)actualSubmitted-actualHead else -1
        val action=if(!covered)Action.RESET_LATE else if(queued==0L)Action.DROP_LATE_EMPTY else Action.DROP_LATE_KEEP_FRESH
        return Proof(action,reason,actualHead,actualSubmitted,queued,oldest,covered,size)
    }
}
