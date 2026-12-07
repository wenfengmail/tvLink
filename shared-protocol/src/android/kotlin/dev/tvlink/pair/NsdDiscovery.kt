package dev.tvlink.pair

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo

/** Android NSD/mDNS Discovery implementation.
 *  Registers the TV enrollment service (_tvlink._tcp) with a TXT record carrying
 *  only the public identity fingerprint (no secrets). Discovers peers on the LAN.
 *
 *  The discovery timeout is bounded by a Runnable posting on NsdManager — the caller
 *  should provide a timeout that drives stopDiscover(). */
class NsdDiscovery(private val context: Context, private val failure: (String,Int)->Unit = { _,_ -> }) : Discovery {
    private val retries=DiscoveryRetry()
    private var registrationGeneration=0L
    private val registrationRetries=DiscoveryRetry()
    private fun report(stage: String, code: Int) { android.util.Log.w("TvLinkNsd","stage=$stage errorCode=$code");failure(stage,code) }


    private val nsd: NsdManager by lazy {
        context.getSystemService(Context.NSD_SERVICE) as NsdManager
    }

    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private val seen = HashMap<String, Discovery.Device>()

    // =========================================================================
    //  Advertise (TV-side) — register _tvlink._tcp with identity TXT record
    // =========================================================================

    override fun advertise(identity: String, name: String, port: Int) {
        stopAdvertise()

        val epoch=registrationGeneration
        registrationRetries.begin(epoch)
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = name
            serviceType = Discovery.SERVICE_TYPE
            setPort(port)
            setAttribute("identity", identity)  // 32-char fingerprint, safe-to-public
        }

        registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) { handler.post {
                if(registrationGeneration==epoch && registration===this) failure("ADVERTISE_READY",0)
            } }
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) { handler.post {
                if(registrationGeneration != epoch || registration !== this) return@post
                report("ADVERTISE",errorCode)
                if(registrationRetries.allow(epoch,"register")) runCatching { nsd.registerService(serviceInfo,NsdManager.PROTOCOL_DNS_SD,this) }
                    .onFailure { report("ADVERTISE",-1) }
            } }
            override fun onServiceUnregistered(info: NsdServiceInfo) { /* ok */ }
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) { android.util.Log.w("TvLinkNsd","stage=UNREGISTER errorCode=$errorCode") }
        }
        nsd.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, registration)
    }

    override fun stopAdvertise() {
        registrationGeneration++
        val r = registration
        if (r != null) {
            runCatching { nsd.unregisterService(r) }
            registration = null
        }
    }

    // =========================================================================
    //  Discover (phone-side) — find _tvlink._tcp on LAN
    // =========================================================================

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var generation = 0L
    private val queue = java.util.ArrayDeque<NsdServiceInfo>()
    private val queued = mutableSetOf<String>()
    private val serviceIds = mutableMapOf<String,String>()
    private var resolving = false
    private var foundCallback: ((Discovery.Device)->Unit)? = null
    override fun discover(timeoutMs: Int, onFound: (Discovery.Device)->Unit, onLost: (String)->Unit) {
        stopDiscover()
        val epoch=generation
        retries.begin(epoch)
        foundCallback=onFound
        val listener=object: NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, error: Int) { handler.post {
                if(epoch != generation || discovery !== this) return@post
                report("DISCOVER",error)
                if(retries.allow(epoch,"start")) runCatching { nsd.discoverServices(Discovery.SERVICE_TYPE,NsdManager.PROTOCOL_DNS_SD,this) }
                    .onFailure { report("DISCOVER",-1);stopDiscover() }
                else stopDiscover()
            } }
            override fun onStopDiscoveryFailed(type: String, error: Int) { android.util.Log.w("TvLinkNsd","stage=STOP_DISCOVER errorCode=$error") }
            override fun onServiceFound(info: NsdServiceInfo) { handler.post {
                if(epoch != generation || info.serviceType != Discovery.SERVICE_TYPE || queued.size >= 64) return@post
                if(queued.add(info.serviceName)) { queue.add(info); next(epoch,onFound) }
            } }
            override fun onServiceLost(info: NsdServiceInfo) { handler.post {
                if(epoch != generation) return@post
                queued.remove(info.serviceName); queue.removeAll { it.serviceName == info.serviceName }
                serviceIds.remove(info.serviceName)?.let { seen.remove(it); onLost(it) }
            } }
        }
        discovery=listener
        nsd.discoverServices(Discovery.SERVICE_TYPE,NsdManager.PROTOCOL_DNS_SD,listener)
        handler.postDelayed({ if(epoch == generation) stopDiscover() },timeoutMs.coerceIn(1,60_000).toLong())
    }
    private fun next(epoch: Long, onFound: (Discovery.Device)->Unit) {
        if(epoch != generation || resolving || queue.isEmpty()) return
        val info=queue.removeFirst(); resolving=true
        val listener=object: NsdManager.ResolveListener {
            override fun onResolveFailed(service: NsdServiceInfo,error: Int) { handler.post {
                resolving=false
                if(epoch == generation) {
                    report("RESOLVE",error)
                    if(retries.allow(epoch,"resolve")) queue.addFirst(info) else queued.remove(info.serviceName)
                    next(epoch,onFound)
                }
                else foundCallback?.let { next(generation,it) }
            } }
            override fun onServiceResolved(service: NsdServiceInfo) { handler.post {
                resolving=false
                if(epoch != generation) { foundCallback?.let { next(generation,it) };return@post }
                if(info.serviceName in queued) {
                    val id=service.attributes["identity"]?.toString(Charsets.US_ASCII)
                    val host=service.host?.hostAddress
                    if(id != null && id.matches(Regex("[0-9a-f]{32}")) && host != null && service.port in 1..65535) {
                        val d=Discovery.Device(id,service.serviceName,host,service.port,ByteArray(0))
                        seen[id]=d;serviceIds[info.serviceName]=id;onFound(d)
                    }
                }
                queued.remove(info.serviceName);next(epoch,onFound)
            } }
        }
        runCatching { nsd.resolveService(info,listener) }.onFailure { resolving=false;report("RESOLVE",-1);queued.remove(info.serviceName);next(epoch,onFound) }
    }
    override fun stopDiscover() {
        generation++
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } };discovery=null
        queue.clear();queued.clear();foundCallback=null
    }
}
