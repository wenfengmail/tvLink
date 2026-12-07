package dev.tvlink.receiver

import android.os.Bundle
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class PairActivity : ComponentActivity() {
    private val vm: PairViewModel by viewModels()
    private lateinit var debugOptIn: PairDebugOptIn
    private var debugError by mutableStateOf(false)
    private var replayAvailable by mutableStateOf(false)
    private var localReplayLaunched = false

    private fun launchLocalReplay() {
        // Explicit Debug opt-in stays idle until a choice; enrollment has never started.
        if (!replayAvailable || vm.state !is PairViewModel.UiState.Idle) return
        replayAvailable = false
        try {
            val token = checkNotNull(debugOptIn.take())
            check(vm.state is PairViewModel.UiState.Idle)
            val factory = Class.forName("dev.tvlink.receiver.TvLocalReplayActivity")
                .getMethod("intent", android.content.Context::class.java, String::class.java)
            val next = factory.invoke(null, this, token) as Intent
            localReplayLaunched = true
            engine.launch(next)
        } catch (_: Exception) {
            debugOptIn.invalidate()
            debugError = true
        }
    }

    private fun launchEngine() {
        try {
            val token = debugOptIn.take()
            val next = Intent(this, TvProbeActivity::class.java)
            if (token != null) {
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.EXTRA, token)
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_TCP_EXTRA,intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_TCP_EXTRA,false))
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_UDP_EXTRA,intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_UDP_EXTRA,false))
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_AAC_EXTRA,intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_AAC_EXTRA,false))
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_RECEIVE_EXTRA,intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_RECEIVE_EXTRA,false))
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_NUMERIC_EXTRA,intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_NUMERIC_EXTRA,false))
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.VIDEO_TCP_EXTRA,intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.VIDEO_TCP_EXTRA,false))
            }
            engine.launch(next)
        } catch (error: Exception) {
            if (!BuildConfig.DEBUG || !intent.hasExtra(dev.tvlink.diagnostics.SessionDebug.EXTRA)) throw error
            debugOptIn.invalidate()
            vm.reset()
            debugError = true
        }
    }

    private val engine = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        debugOptIn.invalidate()
        intent.removeExtra(dev.tvlink.diagnostics.SessionDebug.EXTRA)
        debugOptIn = PairDebugOptIn(BuildConfig.DEBUG,false,null,false)
        // A local diagnostic exits this idle entry instead of starting enrollment during cleanup.
        if (localReplayLaunched) finish() else vm.reset()
    }
    override fun onStop() {
        if (replayAvailable) {
            replayAvailable = false
            debugOptIn.invalidate()
            debugError = true
        }
        super.onStop()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("local_replay_launched",localReplayLaunched)
        outState.putBoolean("debug_completed",!intent.hasExtra(dev.tvlink.diagnostics.SessionDebug.EXTRA))
        super.onSaveInstanceState(outState)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        localReplayLaunched=savedInstanceState?.getBoolean("local_replay_launched",false) ?: false
        if(savedInstanceState?.getBoolean("debug_completed",false)==true) intent.removeExtra(dev.tvlink.diagnostics.SessionDebug.EXTRA)
        val extra = dev.tvlink.diagnostics.SessionDebug.EXTRA
        val present = BuildConfig.DEBUG && intent.hasExtra(extra) && savedInstanceState?.getBoolean("debug_completed",false) != true
        val token = if (present) runCatching { intent.getStringExtra(extra) }.getOrNull() else null
        debugOptIn = PairDebugOptIn(BuildConfig.DEBUG, present, token, savedInstanceState != null)
        replayAvailable = PairEntryPolicy.localReplay(BuildConfig.DEBUG,intent.getBooleanExtra("tvlink_debug_local_replay",false),present,savedInstanceState != null,token)
        if(BuildConfig.DEBUG && intent.getBooleanExtra("tvlink_debug_local_replay",false) && !replayAvailable && !localReplayLaunched) debugError=true
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
        setContent { MaterialTheme {
            TvPairScreen(vm, cancelled = { replayAvailable = false; debugOptIn.invalidate() },
                localReplay = if (BuildConfig.DEBUG && replayAvailable) ::launchLocalReplay else null,
                startPairing = { replayAvailable = false; vm.startAdvertising() },
                connected = { replayAvailable = false; launchEngine() })
            if (debugError) AlertDialog(onDismissRequest = {},
                title = { Text("Debug 运行标识不可用") },
                text = { Text("请退出并使用全新运行标识从正常配对入口开始。") },
                confirmButton = { TextButton(onClick = { finish() }) { Text("退出") } })
        } }
        if (!replayAvailable && !debugError && !localReplayLaunched) vm.startAdvertising()
    }
}
@Composable
fun TvPairScreen(vm: PairViewModel, cancelled: () -> Unit = {}, localReplay: (() -> Unit)? = null, startPairing: () -> Unit = {}, connected: ()->Unit) {
    val state=vm.state
    BackHandler(enabled=state is PairViewModel.UiState.IncomingRequest) { cancelled(); vm.reject() }
    val deny=remember { FocusRequester() }
    var clock by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { while(true) { clock=java.text.SimpleDateFormat("HH:mm",java.util.Locale.CHINA).format(java.util.Date());kotlinx.coroutines.delay(30_000) } }
    LaunchedEffect(state) {
        if(state is PairViewModel.UiState.Error) cancelled()
        if(state is PairViewModel.UiState.Success) connected()
        if(state is PairViewModel.UiState.IncomingRequest) deny.requestFocus()
    }
    Box(Modifier.fillMaxSize()) {
        Image(painterResource(R.drawable.v9_sky),null,Modifier.fillMaxSize(),contentScale=ContentScale.Crop)
        Row(Modifier.fillMaxWidth().padding(48.dp),verticalAlignment=Alignment.CenterVertically) {
            Image(painterResource(R.drawable.v9_mark),"tvLink",Modifier.size(64.dp),contentScale=ContentScale.Fit)
            Text(android.os.Build.MODEL,Modifier.weight(1f).padding(start=20.dp),color=Color.White,fontSize=24.sp)
            Text(clock,color=Color.White,fontSize=24.sp)
        }
        Column(Modifier.align(Alignment.Center).padding(48.dp),horizontalAlignment=Alignment.CenterHorizontally) {
            when(val s=state) {
                is PairViewModel.UiState.IncomingRequest -> {
                    Text("${s.fromPhoneName} 请求连接",color=Color.White,fontSize=32.sp)
                    Text(s.sas,color=Color.White,fontSize=72.sp,modifier=Modifier.padding(24.dp))
                    Text("仅在双方数字一致时允许",color=Color.White,fontSize=20.sp)
                    Row(Modifier.padding(top=24.dp),horizontalArrangement=Arrangement.spacedBy(24.dp)) {
                        Button(onClick={cancelled();vm.reject()},modifier=Modifier.focusRequester(deny)) { Text("拒绝") }
                        Button(onClick=vm::allow) { Text("允许连接") }
                    }
                }
                is PairViewModel.UiState.Error -> { Text(s.message,color=Color.White,fontSize=26.sp);Button(onClick=vm::reset) { Text("重新等待连接") } }
                else -> {
                    Text("等待连接",color=Color.White,fontSize=40.sp)
                    Text("打开手机 tvLink，选择这台电视",color=Color.White,fontSize=22.sp,modifier=Modifier.padding(top=24.dp))
                    if (localReplay != null && s is PairViewModel.UiState.Idle) {
                        Button(onClick = localReplay, modifier = Modifier.padding(top=24.dp)) { Text("本机同源硬解诊断（非投屏）") }
                        Button(onClick = startPairing) { Text("等待手机连接") }
                    }
                }
            }
        }
    }
}
