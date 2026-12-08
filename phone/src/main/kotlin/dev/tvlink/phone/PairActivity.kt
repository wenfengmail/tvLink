package dev.tvlink.phone

import android.os.Bundle
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import android.util.Log
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class PairActivity : ComponentActivity() {
    private val vm: PairViewModel by viewModels()
    private lateinit var debugOptIn: PairDebugOptIn
    private var debugError by mutableStateOf(false)
    private var mediaAudio by mutableStateOf(false)
    private var audioFixture by mutableStateOf(false)

    private fun launchEngine() {
        try {
            val token = debugOptIn.take()
            Log.i("TvLinkAudio","stage=10 mediaRequested=${if(mediaAudio) 1 else 0} fixtureExplicit=${if(BuildConfig.DEBUG && audioFixture) 1 else 0}")
            val next = Intent(this, PhoneProbeActivity::class.java).putExtra("tvlink_media_audio",mediaAudio).putExtra("tvlink_debug_audio_fixture",BuildConfig.DEBUG && audioFixture)
            if (token != null) {
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.SOURCE_AUDIO_SESSION_EXTRA,
                    intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.SOURCE_AUDIO_SESSION_EXTRA,false))
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.SOURCE_APPOPS_PROBE_EXTRA,
                    intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.SOURCE_APPOPS_PROBE_EXTRA,false))
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.LOCAL_SUPPRESSION_PROBE_EXTRA,
                    intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.LOCAL_SUPPRESSION_PROBE_EXTRA, false))
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.EXTRA, token)
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_TCP_EXTRA,intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_TCP_EXTRA,false))
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_UDP_EXTRA,intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_UDP_EXTRA,false))
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_AAC_EXTRA,intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_AAC_EXTRA,false))
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_RECEIVE_EXTRA,intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_RECEIVE_EXTRA,false))
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_NUMERIC_EXTRA,intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_NUMERIC_EXTRA,false))
                next.putExtra(dev.tvlink.diagnostics.SessionDebug.CAPTURE_GPU_EXTRA,intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.CAPTURE_GPU_EXTRA,false))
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

    companion object {
        // Process-wide modal survives page recreation until the old native owner has cleaned up.
        private var directProbe: DebugDirectCodecProbe? = null
        private var directMessage by mutableStateOf<String?>(null)
        private var directBusy by mutableStateOf(false)
        private var directAttempted by mutableStateOf(false)
    }
    private val engine = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        debugOptIn.invalidate()
        intent.removeExtra(dev.tvlink.diagnostics.SessionDebug.EXTRA)
        debugOptIn = PairDebugOptIn(BuildConfig.DEBUG,false,null,false)
        vm.reset(); vm.startDiscovery()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("debug_completed",!intent.hasExtra(dev.tvlink.diagnostics.SessionDebug.EXTRA))
        outState.putBoolean("media_audio",mediaAudio)
        outState.putBoolean("audio_fixture",audioFixture)
        super.onSaveInstanceState(outState)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mediaAudio=savedInstanceState?.getBoolean("media_audio") ?: getPreferences(MODE_PRIVATE).getBoolean("media_audio",false)
        audioFixture=savedInstanceState?.getBoolean("audio_fixture") ?: false
        if(savedInstanceState?.getBoolean("debug_completed",false)==true) intent.removeExtra(dev.tvlink.diagnostics.SessionDebug.EXTRA)
        val extra = dev.tvlink.diagnostics.SessionDebug.EXTRA
        val present = BuildConfig.DEBUG && intent.hasExtra(extra) && savedInstanceState?.getBoolean("debug_completed",false) != true
        val token = if (present) runCatching { intent.getStringExtra(extra) }.getOrNull() else null
        debugOptIn = PairDebugOptIn(BuildConfig.DEBUG, present, token, savedInstanceState != null)
        setContent { MaterialTheme(colorScheme=lightColorScheme(primary=Color(0xFF247CC0),background=Color.White,surface=Color.White)) {
            PairScreen(vm, debugDirect = if (BuildConfig.DEBUG) ({ startDirectProbe() }) else null,
                debugDirectEnabled = !directBusy && !directAttempted,
                mediaAudio = mediaAudio, audioChanged = { mediaAudio=it;getPreferences(MODE_PRIVATE).edit().putBoolean("media_audio",it).apply() },
                audioFixture = BuildConfig.DEBUG && audioFixture, fixtureChanged = if(BuildConfig.DEBUG) ({ audioFixture=it }) else null,
                cancelled = debugOptIn::invalidate, connected = ::launchEngine)
            if (debugError) AlertDialog(onDismissRequest = {},
                title = { Text("Debug 运行标识不可用") },
                text = { Text("请退出并使用全新运行标识从正常配对入口开始。") },
                confirmButton = { TextButton(onClick = { finish() }) { Text("退出") } })
            directMessage?.let { message -> AlertDialog(onDismissRequest={},title={Text("编码器直连10秒诊断")},
                text={Text(message)},confirmButton={
                    TextButton(onClick={ if(directBusy) directProbe?.cancel() else { directMessage=null;vm.startDiscovery() } }) {
                        Text(if(directBusy) "取消诊断" else "关闭")
                    }
                }) }
        } }
        if (directMessage == null) vm.startDiscovery()
    }
    private fun startDirectProbe() {
        debugOptIn.invalidate()
        val state = vm.state
        if (!BuildConfig.DEBUG || directBusy || directAttempted ||
            state is PairViewModel.UiState.Connecting || state is PairViewModel.UiState.ShowSas ||
            state is PairViewModel.UiState.Success) return
        // Stop discovery and invalidate its callbacks before taking the modal diagnostic owner.
        vm.reset()
        directAttempted = true
        directBusy = true
        directMessage = "正在本机直连编码10秒；不计产品验收。离开页面会取消；本候选仅允许一次。"
        val probe = DebugDirectCodecProbe(applicationContext)
        directProbe = probe
        if (!probe.start(busy=false) { result -> runOnUiThread {
                if (directProbe === probe) { directBusy = !result.cleanupComplete;directMessage=result.message }
            } }) {
            directBusy=false
            directMessage="blocked：诊断正在清理或本候选唯一尝试已使用；不重试、不更换配置。"
        }
    }
    override fun onStop() {
        if (directBusy) directProbe?.cancel()
        super.onStop()
    }
    override fun onDestroy() {
        directProbe?.cancel()
        super.onDestroy()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PairScreen(vm: PairViewModel, debugDirect: (() -> Unit)? = null, debugDirectEnabled: Boolean = false, cancelled: () -> Unit = {}, mediaAudio: Boolean = false, audioChanged: (Boolean) -> Unit = {}, audioFixture: Boolean = false, fixtureChanged: ((Boolean) -> Unit)? = null, connected: ()->Unit) {
    val state=vm.state
    var forgetting by remember { mutableStateOf<PairViewModel.DeviceRow?>(null) }
    LaunchedEffect(state) {
        if (state is PairViewModel.UiState.Error) cancelled()
        if (state is PairViewModel.UiState.Success) connected()
    }
    Surface(Modifier.fillMaxSize(),color=Color(0xFFDBEDFF)) {
        Column(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFFDBEDFF),Color(0xFFEEF8FF),Color(0xFFD3EBFB)))).windowInsetsPadding(WindowInsets.systemBars).padding(24.dp)) {
            Text("tvLink",fontSize=28.sp,color=Color(0xFF247CC0))
            vm.discoveryMessage?.let { Text(it,color=Color(0xFF247CC0)) }
            Text("连接电视",fontSize=22.sp,modifier=Modifier.padding(top=24.dp,bottom=16.dp))
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text("媒体声音（影响下一会话；手机也播放）",modifier=Modifier.weight(1f))
                Switch(modifier=Modifier.testTag("media_audio").semantics { contentDescription="媒体声音" },checked=mediaAudio,onCheckedChange=audioChanged,enabled=state is PairViewModel.UiState.ShowingDevices)
            }
            if(fixtureChanged != null) Row(verticalAlignment=Alignment.CenterVertically) {
                Text("Debug：自制源音频测试（60秒）",modifier=Modifier.weight(1f))
                Switch(modifier=Modifier.testTag("source_audio_fixture").semantics { contentDescription="自制源音频测试" },checked=audioFixture,onCheckedChange=fixtureChanged,enabled=state is PairViewModel.UiState.ShowingDevices)
            }
            if(debugDirect != null) TextButton(onClick=debugDirect,enabled=debugDirectEnabled &&
                state !is PairViewModel.UiState.Connecting && state !is PairViewModel.UiState.ShowSas &&
                state !is PairViewModel.UiState.Success) { Text("编码器直连10秒诊断") }
            when(val s=state) {
                is PairViewModel.UiState.ShowingDevices -> {
                    LazyColumn(Modifier.weight(1f)) {
                        for(trusted in listOf(true,false)) {
                            item { Text(if(trusted) "已配对设备" else "新发现设备",color=Color.Gray,modifier=Modifier.padding(vertical=12.dp)) }
                            items(s.devices.filter { it.trusted == trusted },key={it.device.identity}) { row ->
                                Card(colors=CardDefaults.cardColors(containerColor=Color.White.copy(alpha=0.5f)),modifier=Modifier.fillMaxWidth().padding(bottom=12.dp)
                                    .combinedClickable(enabled=row.online || row.trusted,onClick={if(row.online) vm.connectTo(row.device)},onLongClick={if(row.trusted) forgetting=row})) {
                                    Column(Modifier.padding(20.dp)) {
                                        Text(row.device.name,fontSize=18.sp,color=if(row.online) Color(0xFF204A70) else Color.Gray)
                                        Text(if(row.online) "点击连接" else "等待设备响应",color=Color.Gray,fontSize=13.sp)
                                    }
                                }
                            }
                        }
                    }
                    TextButton(onClick=vm::startDiscovery) { Text("重新搜索") }
                }
                is PairViewModel.UiState.ShowSas -> {
                    Text("请与 ${s.deviceName} 核对数字")
                    Text(s.sas,fontSize=56.sp,color=MaterialTheme.colorScheme.primary,modifier=Modifier.padding(vertical=24.dp))
                    Text("双方数字一致后，确认连接。电视默认拒绝。")
                    TextButton(onClick={cancelled();vm.cancelSas()}) { Text("取消") }
                    Button(onClick=vm::matchSas) { Text("数字一致") }
                }
                is PairViewModel.UiState.Error -> { Text(s.message);Button(onClick={cancelled();vm.reset();vm.startDiscovery()}) { Text("重试") } }
                else -> {
                    CircularProgressIndicator()
                    Text(if(s is PairViewModel.UiState.Connecting) "正在连接 ${s.deviceName}" else if(s is PairViewModel.UiState.Success) "正在打开触摸板" else "正在寻找附近电视…",modifier=Modifier.padding(top=16.dp))
                    TextButton(onClick={cancelled();vm.reset();vm.startDiscovery()}) { Text("取消") }
                }
            }
        }
    }
    forgetting?.let { row -> AlertDialog(onDismissRequest={forgetting=null},title={Text("忘记 ${row.device.name}？")},text={Text("再次连接时需要双方重新授权。")},
        dismissButton={TextButton(onClick={forgetting=null}) { Text("取消") }},confirmButton={TextButton(onClick={vm.forget(row.device.identity);forgetting=null}) { Text("忘记设备") }}) }
}
