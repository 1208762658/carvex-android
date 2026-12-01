package io.github.iamr0s.carvex.session
import io.github.iamr0s.carvex.carplay.*
import io.github.iamr0s.carvex.sessioncore.*

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.SystemClock
import android.view.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import io.github.iamr0s.carvex.carplay.core.*
import io.github.iamr0s.carvex.pcm.*
import io.github.iamr0s.carvex.protocol.api.ProtocolStack
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.*

/** Splash duration before the host takes the encoder surface.
 *  VW-866F v14.8 (2026-11-03): 6s splash pushed audio SETUP to CONTROL_READY+5.3s; 866F
 *  closes RTSP at CONTROL_READY+~7.5s (session-activation timeout), so media audio never
 *  got its SETUP through (21device-log: cat=3 speech SETUP 200 @+5.4s, cat=2 alert
 *  SETUP 400 at the timeout instant, cat=1 media never sent). Cut to 1.5s so the audio
 *  phase starts ~1.5s after the video SETUP completes and every audio channel has time
 *  before the 7.5s deadline. */
private const val SPLASH_MILLIS=1_500L

private const val MIN_BITRATE=1_000_000

/** 连续这么多次 attempt 失败就停止重试。
 *  20008.1：54 秒内 9 次尝试把 866F 打到卡死重启，其中 6 次 peer matched 后立刻 EOF。
 *  退避到 30 秒后 5 次仍然全败，说明继续试只是继续打车机，而不是"再多一次机会就会成"。 */
private const val FAIL_STREAK_LIMIT=5

/** RECORD 刚过就被切断（对端崩溃重启）时，至少等这么久再碰它。 */
private const val PEER_CRASH_COOLDOWN_SEC=20

/** 按像素率估算码率。v124：乘数 186/1000 → 370/1000，把 866F 实测几何 1354x666@60 的默认
 *  从 10.06 Mbps 抬到 ≈20.0 Mbps（0.203 bit/像素 → 0.370，桌面与文字类内容的经验清晰线）。
 *  车机下发的 hint（本机为 11 Mbps）低于该值时以本值为准，高于时仍取车机值 —— 候选取最高。
 *  最低 1 Mbps。例：1080p30≈23.0 Mbps、720p30≈10.2 Mbps、1080p60≈46.0 Mbps。 */
private fun nominalBitrate(width:Int,height:Int,fps:Int):Int {
    val pixelFramesPerSecond=width.toLong()*height*fps
    return (pixelFramesPerSecond*370/1000).toInt().coerceAtLeast(MIN_BITRATE)
}

class SessionController(
    private val context:Context,
    private val localContent:LocalVideoContentFactory?=null,
    /** 由 `:app` 注入的宿主编排工厂；编排层不再认识任何具体宿主模块。 */
    private val hostFactory:(Context,HostCallbacks)->CastHost,
    /** 由 `:app` 注入的协议栈；编排层只按它声明的能力决策，不认识具体协议实现。 */
    private val protocol:ProtocolStack) : CastSession {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var job:Job?=null
    @Volatile private var termination:SessionTermination?=null
    @Volatile private var host:CastHost?=null
    @Volatile private var audioBridge:HostAudioBridge?=null
    @Volatile private var activeAir:AirSession?=null
    /** 当前会话的导航下行入口；会话结束即置空，避免把旧快照发给下一次连接。 */
    private val navPush=java.util.concurrent.atomic.AtomicReference<((NavigationSnapshot)->Unit)?>(null)
    @Volatile private var micQueryLogged=false
    /** Wi-Fi parameters from the last successful handshake: a retry reuses them instead of asking the
     *  accessory again, and a re-handshake can tell from them that nothing changed. */
    @Volatile private var lastBootstrap:WifiBootstrap?=null
    private var carPlayAudioTestJob:Job?=null
    private var carWithAudioProbeJob:Job?=null
    private data class AudioProbeSample(val category:Int,val rate:Int,val channels:Int,val bytes:Int,val nonzero:Boolean)
    private val audioProbeSamples=Channel<AudioProbeSample>(64)
    /** Only while the CarWith audio probe is listening: the host PCM callback runs for every block. */
    @Volatile private var audioProbeListening=false
    @Volatile private var applyDynamicFps:((Int)->Unit)?=null
    @Volatile private var applyBitrate:((Int)->Unit)?=null
    /** 当前会话里"把一个 CarWith 键码按下/松开发给宿主"的入口；CarPlay 事件映射与手动模拟共用。 */
    @Volatile private var sendKey:((Int,Boolean)->Boolean)?=null
    private val timer=Executors.newSingleThreadScheduledExecutor{r->Thread(r,"session-deadline").apply{isDaemon=true}}
    @Volatile private var disconnecting=false
    override val active:Boolean get()=disconnecting||job?.isActive==true
    override fun start(fromHost:Boolean) {
        if(active)return
        val options=BridgeStore.options.value
        if(!options.experiment){reject("首次使用请在设置中了解并启用实验认证模式");return}
        if(!options.bindNetwork){reject("当前 CarPlay 模式需要绑定车机网络，请在设置中开启网络绑定");return}
        if(!BluetoothAdapter.checkBluetoothAddress(options.phoneMac)||options.phoneMac=="02:00:00:00:00:00"||options.phoneMac=="00:00:00:00:00:00"){
            reject("请在设置中填写手机真实蓝牙 MAC；系统占位地址不能作为协议身份");return
        }
        if(!BluetoothAdapter.checkBluetoothAddress(options.target)){reject("请先选择已配对车机");return}
        // Checked here so a disabled adapter fails before the host is bound and an audio route is requested.
        val adapter=context.getSystemService(BluetoothManager::class.java)?.adapter
        if(adapter==null||!adapter.isEnabled){reject("蓝牙未开启：请先在系统设置中打开蓝牙，再回到本页连接");return}
        job=scope.launch {
            var attempt=0
            // 连续失败计数：达到上限就停手。车机侧被反复握手打崩的代价远大于我们多试几次。
            var consecutiveFailures=0
            while(isActive){
                // 自动重置蓝牙那 40 秒里不要空转：每一轮都会在 OFF 状态下打一份完整的失败日志，
                // 还会和 reset 抢同一个适配器。这里只等，等重置收尾后立刻继续连。
                if(BluetoothSoftReset.isResetting()){
                    var waited=0L
                    while(isActive&&BluetoothSoftReset.isResetting()&&waited<60_000L){delay(1_000);waited+=1_000}
                    if(!isActive)break
                }
                if(attempt<Int.MAX_VALUE)attempt++
                if(!isActive)break
                // 只观测：把这次尝试那一刻的 Wi-Fi 状态固定下来，供事后统计成功率用。
                // adapter 状态由 bluetooth ready gate 记；这里补的是"车机热点是否已在"。
                BridgeStore.log("","wifi observation: "+WifiObservation.describe(context))
                val id=BridgeStore.begin(attempt)
                try { attempt(id,options,fromHost);break }
                catch(t:kotlinx.coroutines.CancellationException){throw t}
                catch(t:Exception){
                    currentCoroutineContext().ensureActive()
                    val stageAtFailure=BridgeStore.state.value.stage
                    BridgeStore.log(id,"failure: "+t.javaClass.simpleName+" "+(t.message?:""))
                    // 失败现场的 Wi-Fi 状态：与上面那条 attempt 时刻的观测配对，
                    // 才能看出"热点先连上"到底改变了多少。
                    BridgeStore.log(id,"wifi at failure: "+WifiObservation.describe(context))
                    // 空消息的异常（例如候选为空时抛的那条 IllegalStateException）只靠类型无法定位，把栈截断打出来。
                    BridgeStore.log(id,"failure stack: "+t.stackTraceToString().take(2048))
                    BridgeStore.log(id,ProtocolTrace.event(BridgeStore.state.value.stage.name,"session","local","attempt","failed",t.javaClass.simpleName))
                    val accessoryRejected=t is java.io.IOException&&t.message?.startsWith("Accessory rejected ")==true
                    // Digest 挑战是"此端点走不通"的确定信号，重试不会变好（见 DigestRequired）。
                    val terminalTransport=t is TransportException&&t.category in setOf(
                        TransportErrorCategory.PLATFORM_UNSUPPORTED,TransportErrorCategory.PERMISSION_DENIED,
                        TransportErrorCategory.INTERFACE_BIND_FAILED,
                        TransportErrorCategory.AUTH_FAILED,TransportErrorCategory.IDENTIFICATION_REJECTED)
                    // 自动重置蓝牙期间（adapter 处于 OFF）失败是必然的，不能按 terminal 收尾：
                    // 否则 SecurityException/IllegalStateException 会把整条重连流程 break 掉，
                    // 重置完成后也没人再去连车机。
                    val resetting=BluetoothSoftReset.isResetting()
                    val terminal=!resetting&&((t is IapStartupTimeout)||terminalTransport||t is PairUnsupported||t is SecurityException||t is IllegalArgumentException||t is IllegalStateException||
                        accessoryRejected||t is DigestRequired)
                    if(terminal){
                        BridgeStore.update(id){it.copy(stage=Stage.FAILED,detail="在 "+it.stage.title+" 阶段失败",error=BridgeStore.redact(t.message?:t.javaClass.simpleName))}
                        break
                    }
                    BridgeStore.update(id){it.copy(stage=Stage.RETRY,detail="资源已释放，等待恢复连接",error=BridgeStore.redact(t.message?:"连接中断"))}
                    // 20008.1 的现场：10:27:38 RECORD 后 65ms 断链，随后 54 秒里我们发起了 9 次尝试、
                    // 其中 6 次 peer matched 后立刻 EOF —— 车机被这串握手打崩重启。
                    // 所以重试绝不能固定 2 秒：失败按次数退避，连续多次就收手，等用户手动。
                    consecutiveFailures++
                    if(consecutiveFailures>=FAIL_STREAK_LIMIT){
                        BridgeStore.update(id){it.copy(stage=Stage.FAILED,detail="连续 "+consecutiveFailures+" 次连接失败，已暂停重试（避免车机反复握手重启）",
                            error=BridgeStore.redact(t.message?:t.javaClass.simpleName))}
                        BridgeStore.log(id,"retry halted after "+consecutiveFailures+" consecutive failures; manual retry required")
                        break
                    }
                    // 一次 attempt 失败算一次。出站失败与"连上之后立刻 EOF"在这里合并计数：
                    // 车机侧还挂着上一条链路时，这两种形态是同一种后果。连续两次就动手关蓝牙，
                    // 重置自己会占掉 40 秒，天然把下一轮隔开。
                    if(BluetoothSoftReset.claimAfterFailure{msg->BridgeStore.log(id,msg)})
                        adapter?.let{a->BluetoothSoftReset.launchReset(a){BridgeStore.log(id,it)}}
                    // 外部分析给出 MIB3 的 mediaDisconnectTimeout=15000ms：车机判定设备移除、释放会话
                    // 之前，短间隔重试会不断续上它的清理计时器。前两次重试因此压到 15 秒，不再在窗口内敲。
                    // 注意这是**必要不充分**条件：实测有一次隔 86 秒（远超窗口）仍全败，说明拉长间隔
                    // 单独不能解决；但它零风险，且能排除"重试污染"这一变量，便于归因。
                    val backoffSec=when(consecutiveFailures){
                        1->15;2->15;3->20;4->30;else->30
                    }
                    // RECORD 刚过就 EOF：对端在"准备收视频"那一刻把控制连接关掉，20008.2 里这种
                    // 形态后面紧跟着车机整机重启。把它当成对端崩溃，而不是普通断链 —— 多留一段时间，
                    // 别在它重启的过程中反复握手。
                    val peerCrash=t is java.io.EOFException&&stageAtFailure in setOf(Stage.SETUP,Stage.WAIT_FRAME)
                    var waitSec=maxOf(options.retryIntervalSeconds,backoffSec)
                    if(peerCrash)waitSec=maxOf(waitSec,PEER_CRASH_COOLDOWN_SEC)
                    BridgeStore.log(id,"retry backoff: attempt="+consecutiveFailures+" wait="+waitSec+"s"+
                        (if(peerCrash)" peer crashed after RECORD (stage="+stageAtFailure.name+")" else ""))
                    delay(waitSec*1000L)
                }
            }
        }
    }
    private suspend fun openLocalVideoContent(id:String,surface:Surface,width:Int,height:Int,fps:Int):LocalVideoContent? {
        val factory=localContent?:return null
        return try{factory.open(context,surface,width,height,fps)}
        catch(t:kotlinx.coroutines.CancellationException){throw t}
        catch(t:Throwable){BridgeStore.log(id,"Local display unavailable: "+t.javaClass.simpleName+" "+(t.message?:""));null}
    }
    private fun reject(s:String){val id=BridgeStore.begin(0);BridgeStore.update(id){it.copy(stage=Stage.FAILED,detail=s,error=s)};BridgeStore.log(id,s)}
    private suspend fun attempt(id:String,o:Options,fromHost:Boolean):Unit=withContext(Dispatchers.IO) {
        val r=Resources{trace->
            BridgeStore.log(id,"Resource close type="+trace.type+" elapsedMs="+trace.elapsedMs+" error="+trace.error)
        }
        val cleanup=SessionTermination{r.close()};termination=cleanup
        // 息屏后 CPU 进 suspend、WiFi 进省电档，iAP2/RTSP 线程会停摆。前台服务只抬优先级，
        // 挡不住这件事，所以整个 attempt 期间持锁，退出时在 finally 释放。
        SessionWakeLock.acquire(context,id)
        runCatching {
            val pm=context.getSystemService(android.os.PowerManager::class.java)
            BridgeStore.log(id,"attempt start env: interactive="+pm?.isInteractive+" deviceIdle="+pm?.isDeviceIdleMode+" powerSave="+pm?.isPowerSaveMode)
        }
        // 启动前闸门：UI 里两个可选项（启动前等蓝牙+Wi-Fi 就绪 / 延时 N 秒启动）。
        // 依据见 StartGate 注释（5.2：WLAN absent 时发起 RFCOMM → 车机 11.3s 后 peer-rejected
        // 并 ACL_DISCONNECTED；WLAN 已在时 peer matched 只要 0.29/0.48s）。
        // 默认开"等就绪"、延时 0s，行为等价于原流程 + 一次就绪检查。
        StartGate.await(context,id,o.target,fromHost,BluetoothRoleGate.pendingInboundReady?.invoke()==true)
        val failed=CompletableDeferred<Throwable>()
        val attemptJob=currentCoroutineContext().job
        val sessionScope=CoroutineScope(currentCoroutineContext())
        val ended=AtomicBoolean(false)
        val voiceToggle=r.own(VoiceButtonToggle())
        val receiverAudio=AtomicReference<List<AudioCapabilities.Entry>>(emptyList())
        val startAudio=AtomicReference<((Int,ByteArray,PcmFormat)->Boolean)?>(null)
        /** Siri/语音开始时按需建立 type100/speechRecognition（含麦克风输入）；固件没有启动预建。 */
        val startSpeech=AtomicReference<(() -> Boolean)?>(null)
        val observedAudio=ConcurrentHashMap.newKeySet<String>()
        val audio=r.own(HostAudioBridge(log={BridgeStore.log(id,it)}));audioBridge=audio
        val audioDemand=r.own(AudioDemandGate())
        val mediaPlayback=MediaPlaybackToggle()
        val frames=AtomicLong()
        val bytes=AtomicLong()
        val inputs=AtomicLong()
        val audioBytes=AtomicLong()
        val encoded=AtomicLong();val dropped=AtomicLong()
        val queueMs=AtomicLong();val writeMs=AtomicLong();val idr=AtomicLong()
        val idleRepeats=AtomicLong();val idleRepeatFailures=AtomicLong()
        // v124：编码器引用上移到 metrics 之前：5 秒日志要读策略当前档位，Kotlin 局部变量不能前向引用。
        var video:VideoEncoder?=null
        /** 协商出的帧率上限。动态帧率请求的 clamp 用它当天花板。 */
        val negotiatedFpsNow=AtomicInteger(60)
        var measuredAt=System.nanoTime();var measuredFrames=0L;var measuredBytes=0L;var measuredEncoded=0L
        // v122：实时帧率也要落盘。20145 那次"唯一次无感成功"的现场里，frames/encoded 每秒只进了
        // UI state，disk 上一行都没有，于是"感觉只有 30 帧"没法证实也没法证伪。
        var metricsTick=0
        var logAtNanos=System.nanoTime();var logFramesBase=0L;var logBytesBase=0L;var logEncodedBase=0L
        var logAudioReceivedBase=0L;var logAudioDroppedBase=0L;var logAudioRebuildBase=0L;var logAudioForwardedBase=0L
        val metrics=timer.scheduleAtFixedRate({
            val now=System.nanoTime();val f=frames.get();val b=bytes.get()
            val seconds=(now-measuredAt)/1_000_000_000.0
            val sound=audio.snapshot()
            if(!ended.get()&&seconds>0)BridgeStore.update(id){it.copy(frames=f,bytes=b,inputs=inputs.get(),audioBytes=audioBytes.get(),audioPackets=sound.received,audioUnsentPackets=sound.dropped,audioForwardedBytes=sound.forwardedBytes,microphoneBytes=sound.microphoneBytes,
                sentFps=(f-measuredFrames)/seconds,sentMbps=(b-measuredBytes)*8/seconds/1_000_000,
                encodedFps=(encoded.get()-measuredEncoded)/seconds,droppedFrames=dropped.get(),queueMs=queueMs.getAndSet(0),writeMs=writeMs.getAndSet(0),idrRequests=idr.get())}
            if(++metricsTick>=5){
                metricsTick=0
                val logSecs=(now-logAtNanos)/1_000_000_000.0
                if(!ended.get()&&logSecs>0&&(f>logFramesBase||encoded.get()>logEncodedBase)){
                    // v125：encFps 只说明编码器吐了多少帧，源静止时它靠 repeat-previous-frame 自己补。
                    // src 才是源真正提交的 buffer 率，是"60 帧的观感 vs 30 帧内容"的唯一判据。
                    val st=video?.takeFrontStats()
                    BridgeStore.log(id,"[carvex.video] fps="+((f-logFramesBase)/logSecs).toInt()+
                        " encFps="+((encoded.get()-logEncodedBase)/logSecs).toInt()+
                        " srcFps="+(if(st!=null)(st[0]/logSecs).toInt() else -1)+
                        " blitFps="+(if(st!=null)(st[1]/logSecs).toInt() else -1)+
                        " drained="+(st?.get(2)?:0L)+" repeat="+(st?.get(3)?:0L)+
                        " mbps="+((b-logBytesBase)*8/logSecs/1_000_000).toInt()+
                        " policy="+(video?.policyBitrate?.toString()?:"-")+" frames="+f+" dropped="+dropped.get()+
                        " idleRepeat="+idleRepeats.get())
                }
                // v124：音频落盘。"偶尔卡一下"只有这里能判死：丢块（发送被阻塞）还是
                // 重采样器重建（源节奏抖）还是都不是（网络重传）。received 不动时不出行，
                // 保证没有音频的会话不刷屏。
                if(!ended.get()&&logSecs>0&&sound.received>logAudioReceivedBase)
                    BridgeStore.log(id,"[carvex.audio] recv="+((sound.received-logAudioReceivedBase)/logSecs).toInt()+
                        " drop="+(sound.dropped-logAudioDroppedBase)+" rebuild="+(sound.rebuilds-logAudioRebuildBase)+
                        " queued="+sound.inflight+" maxLagMs="+sound.maxLagMs+
                        " srcGap="+sound.srcGaps+" srcGapMax="+sound.srcGapMaxMs+
                        " kbps="+((sound.forwardedBytes-logAudioForwardedBase)*8/logSecs/1000).toInt())
                audio.resetLagWindow()
                logAtNanos=now;logFramesBase=f;logBytesBase=b;logEncodedBase=encoded.get()
                logAudioReceivedBase=sound.received;logAudioDroppedBase=sound.dropped;logAudioRebuildBase=sound.rebuilds
                logAudioForwardedBase=sound.forwardedBytes
            }
            measuredAt=now;measuredFrames=f;measuredBytes=b;measuredEncoded=encoded.get()
        },1000,1000,TimeUnit.MILLISECONDS)
        fun failure(t:Throwable){if(attemptJob.isActive&&!ended.get()&&failed.complete(t)){
            BridgeStore.log(id,"channel failure "+t.javaClass.simpleName+" "+(t.message?:"no message"))
            if(false)t.stackTrace.take(4).forEach{BridgeStore.log(id,"${"channel origin "}${it}")};cleanup.close()}}
        suspend fun <T> phase(stage:Stage,millis:Long,block:suspend()->T):T {
            BridgeStore.update(id){it.copy(stage=stage,detail=stage.title,error=null)}
            BridgeStore.log(id,"stage "+stage.name)
            BridgeStore.log(id,ProtocolTrace.event(stage.name,"session","local","stage","start"))
            val timeout=timer.schedule({failure(java.net.SocketTimeoutException(stage.name+" deadline"))},millis,TimeUnit.MILLISECONDS)
            try {
                val result=block();if(failed.isCompleted)throw failed.await();return result
            }catch(t:Exception){
                currentCoroutineContext().ensureActive()
                // A channel may close resources while setup is still allocating them.
                // Preserve the initial failure instead of reporting the resulting Session closed.
                if(failed.isCompleted){
                    val original=failed.await()
                    if(original!==t)BridgeStore.log(id,"secondary setup error: "+t.javaClass.simpleName+" "+(t.message?:""))
                    throw original
                }
                throw t
            }finally{timeout.cancel(false)}
        }
        val phoneHasScreen=AtomicBoolean(true)
        // 自建投屏页：宿主没人接这个触摸时，事件要落到它上面。
        val localContentRef=AtomicReference<LocalVideoContent?>(null)
        val projectionGeometry=AtomicReference<ProjectionGeometry?>(null)
        val touchLock=Any()
        var touchClosed=false
        var pressed=false
        var downTime=0L
        var lastX=0f
        var lastY=0f
        // v123：「跳转车机」的整套让位修复已按用户要求回退（v113 让位 + v116 hold 窗口 +
        // v120 的 0x4300 wirelessAvailable 撤回）。实车上前两者都没能让车机拿回前台，v120 的
        // 0x4300 也从未被点亮。现在按钮回到 v113 之前的语义：车机端的请求只记一行日志、不改变
        // 任何会话状态 —— 不断开、不冻结画面、不发协议命令。
        // 注意：这里**不**恢复 v112 的"同点连点 4 次即 disconnect"，那条路径用户已明确否决。
        val keyLock=Any()
        val musicLock=Any()
        val latestMusic=AtomicReference<NowPlayingUpdate.Track?>(null)
        val musicAir=AtomicReference<AirSession?>(null)
        // v92(20106) 封面稳定闸状态：(上次提交时刻, 上次提交字节)。仅存于单会话作用域，
        // 会话结束自动作废；读写在 artwork IO 协程内串行发生，无需额外锁。
        val artworkGate=AtomicReference<Pair<Long,ByteArray>?>(null)
        // v157：返回发送结果。之前这里把 Boolean 丢掉，ticker 只证明"算出了值并调了函数"，
        // 而 0x5001 是否真的过闸门（0x5000 订阅/控制会话就绪）完全不可见——"进度条不动"分不清是
        // 我们没发还是车机不认。日志里必须能看到 ok=。
        fun deliverMusic(replaceMedia:Boolean=true):Boolean=synchronized(musicLock){
            if(ended.get())return false
            latestMusic.get()?.let{return musicAir.get()?.nowPlaying(it,replaceMedia=replaceMedia)?:false}
            return false
        }
        // v139：「进度条不动」在本会话里是纯数据缺口，不是协议问题——CarWith 的音乐广播实测
        // 569 条、每次只有 6 个键（album/artist/cover/coverUrl/duration/song），从不带进度；
        // AIDL notifyMusicProgress 也没被调用过（音乐 intent 归一化一直打印 elapsed=false）。
        // 车机进度条走 5001 的 group1 参数 1（elapsed），没值就永远停在 0；iPhone 正常是因为
        // iOS 每次 Now Playing 更新都带 elapsed。这里按墙钟插值：同一曲目（派生 id 不变）
        // 从上次锚点线性推进，host 回调若出现则以它为准（10 秒内的回调优先，不插值）。
        val progPid=java.util.concurrent.atomic.AtomicLong(0)
        val progBaseMs=java.util.concurrent.atomic.AtomicLong(0)
        val progAtMs=java.util.concurrent.atomic.AtomicLong(0)
        val hostProgAtMs=java.util.concurrent.atomic.AtomicLong(0)
        val progLogAtMs=java.util.concurrent.atomic.AtomicLong(0)
        fun currentElapsedMs():Long{
            val at=progAtMs.get()
            if(at==0L)return 0L
            return (progBaseMs.get()+(android.os.SystemClock.elapsedRealtime()-at)).coerceAtLeast(0L)
        }
        // v152：进度以"已转发音频字节"为时钟。宿主 intent 的 elapsed 恒 false、AIDL 偶发给 0、
        // duration 抖动都会让锚点归零；字节量单调，且与真正送进车机的声音同源。
        val byteClockBase=java.util.concurrent.atomic.AtomicLong(-1)
        val progDurHint=java.util.concurrent.atomic.AtomicLong(0)
        val progArtistHint=java.util.concurrent.atomic.AtomicReference<String?>(null)
        val byteClockOn=System.getProperty("carvex.np.byteClock")?.trim()!="0"
        fun audioBytesPerSec():Long=(audioBridge?.musicSampleRate()?:48_000).toLong()*4L
        fun audioClockElapsed():Long?{
            val base=byteClockBase.get();if(base<0L)return null
            val f=audioBridge?.snapshot()?.forwardedBytes?:return null
            if(f<=base)return 0L
            return ((f-base)*1000L/audioBytesPerSec()).coerceAtLeast(0L)
        }
        // v154：进度只走一个出口。宿主 intent 与 ticker 交替取值，之前两路各自算 elapsed
        // （intent 用插值 base、ticker 用字节时钟），同一首歌被两套时钟来回拽，就是"跳舞"。
        // 现在所有 5001 的 elapsed 都从这里出，并加单调锁：没有换曲不允许后退超过 1 秒。
        val lastSentElapsed=java.util.concurrent.atomic.AtomicLong(0)
        // v155：AIDL notifyMusicProgress 是唯一权威进度（VendorCastHost:141）。20174 日志里"0 次"
        // 是日志被 progLogAtMs 与 ticker 共用节流导致的假阴性，不是没回调。
        val aidlSeen=java.util.concurrent.atomic.AtomicInteger(0)
        // v156：拖动识别。aidlLast=上一次权威值，lastAnchorMs=上一次换曲清零时刻。
        val aidlLast=java.util.concurrent.atomic.AtomicLong(-1)
        val lastAnchorMs=java.util.concurrent.atomic.AtomicLong(0)
        fun aidlFresh():Boolean{val at=hostProgAtMs.get()
            return at>0L&&android.os.SystemClock.elapsedRealtime()-at<5_000L}
        val monotonicOn=System.getProperty("carvex.np.monotonic")?.trim()!="0"
        // v159：宿主 intent 锚点新鲜（5 秒内重锚过）时，插值就是手机上真实播放位置。
        // 20183 日志实证：CarWith 每 3~4 秒重发一次 intent，base 序列 1396→5399→9399→…
        // 单调递增，没有一次回跳；而字节时钟与它的偏差在 0.4~2.4 秒之间随机抖动。
        // 之前 progressNow 让字节时钟无条件压过插值，等于把"已转发"当成"已播放"，
        // 车机上的滑条于是永远领先手机一两秒且忽多忽少——这就是"不同步"。
        fun intentFresh():Boolean{val at=progAtMs.get()
            return at>0L&&android.os.SystemClock.elapsedRealtime()-at<5_000L}
        fun progressNow(dur:Long):Long{
            val clocked=if(byteClockOn)audioClockElapsed() else null
            // v155/v159：权威顺序 AIDL → 宿主 intent 插值 → 字节时钟 → 最后兜底插值。
            val hostFresh=aidlFresh()||intentFresh()
            var v=(if(hostFresh)currentElapsedMs() else (clocked?:currentElapsedMs())).coerceAtLeast(0L)
            // v156：AIDL 新鲜时禁止用单调锁——用户往后拖进度是合法"后退"，锁住就等于不响应拖动。
            if(monotonicOn&&dur>1L&&!aidlFresh()){
                val last=lastSentElapsed.get()
                if(last>0L&&v<last-1_000L)v=last
                v=v.coerceAtMost(dur)
            }
            lastSentElapsed.set(v)
            return v
        }
        val progressTickerStarted=java.util.concurrent.atomic.AtomicBoolean(false)
        // v160：车机上"最后一次收到的进度值"与时刻。组1 0xd 打开后车机会用本地计时器外推，
        // 我们只按这个点算"车机此刻应该走到哪"，偏差够大才补一条，不再每拍整卡重绘。
        val lastAirVal=java.util.concurrent.atomic.AtomicLong(-1)
        // v161：纯歌词刷新的日志节流（30 秒一条），避免把"去重生效"变成日志洪水。
        val dedupLogAtMs=java.util.concurrent.atomic.AtomicLong(0)
        // v162：music-info 的 extras 键集合，变了才 dump 一次完整键值
        val musicExtraKeys=java.util.concurrent.atomic.AtomicReference<String?>(null)
        val lastAirAt=java.util.concurrent.atomic.AtomicLong(0)
        val msLogAt=java.util.concurrent.atomic.AtomicLong(0)
        // v149：车机媒体卡按钮能控住 CarWith，但我们上报的状态永远停在"播放中"，
        // 于是车机图标不跟着变。以车机自己的 0xcd 按键为权威翻转本地状态。
        val localPlaying=java.util.concurrent.atomic.AtomicBoolean(true)
        var progFailLogged=false
        fun startProgressTicker(){
            if(!progressTickerStarted.compareAndSet(false,true))return
            val interp=System.getProperty("carvex.np.progressInterp")?.trim()!="0"
            if(!interp){BridgeStore.log(id,"[carvex.np] progress interpolation disabled");return}
            scope.launch(Dispatchers.IO){
                ticker@ while(!ended.get()){
                    runCatching{
                        // v156：每 10 秒探一次系统 MediaSession，确认能否从那里读到 CarWith 的真实 position。
                        val msAt=android.os.SystemClock.elapsedRealtime()
                        if(msAt-msLogAt.get()>10_000L){msLogAt.set(msAt)
                            BridgeStore.log(id,"[carvex.np] msession "+MediaSessionProbe.snapshot(context))}
                        val now=android.os.SystemClock.elapsedRealtime()
                        val track=latestMusic.get()
                        val dur=track?.durationMs?:0L
                        // 只在"还在被 CarWith 刷新"（8 秒内有过广播）且没有 host 回调接管时推进，
                        // 停播后进度自然停住，不会一路跑到终点骗人。
                        // v153：ticker 原来被两道"宿主新鲜度"闸门按住（8 秒内必须有 intent、10 秒内不能有 AIDL）。
                        // 字节时钟不依赖宿主广播，只要有音频在走就必须推；否则会出现"走几秒就冻住"。
                        // v153：字节时钟不等宿主广播——第一帧音频转发出去就 arm，elapsed 从 0 起算。
                        if(byteClockOn&&byteClockBase.get()<0L){
                            val fwd=audioBridge?.snapshot()?.forwardedBytes?:0L
                            if(fwd>0L){byteClockBase.set(fwd)
                                BridgeStore.log(id,"[carvex.np] byte clock armed forwarded="+fwd)}
                        }
                        val clockOk=aidlFresh()||(byteClockOn&&audioClockElapsed()!=null)
                        if(track!=null&&dur>1L&&localPlaying.get()&&
                            (clockOk||now-progAtMs.get()<8_000L)){
                            // 必须先把当前插值写回快照再发，deliverMusic 发的是 latestMusic 的对象本身。
                            val ticked=progressNow(dur)
                            val clocked=if(byteClockOn)audioClockElapsed() else null
                            // v159：src 标出真正生效的时钟，便于一眼分辨是"宿主重锚"还是"字节外推"。
                            val srcLabel=if(aidlFresh())"aidl" else if(intentFresh())"intent"
                                else if(clocked!=null)"audio-clock" else "interp"
                            // v160：组1 0xd（SetTimeElapsedAvailable）已置 true，车机会用自己的
                            // __continueElapsedTimeTimer 从"上次收到的 ElapsedTimeMS"起墙钟外推。
                            // 所以这里不再每秒发整卡——每拍重绘正是"跳"的来源。
                            // 只在"我们算的值 与 车机此刻应该走到哪 偏差 ≥800ms"时补一条纠偏；
                            // 另加 15 秒心跳，万一车机没采纳 0xd 也不会让进度彻底冻死（并留下判据）。
                            val airPos=if(lastAirAt.get()>0L) lastAirVal.get()+(now-lastAirAt.get()) else -1L
                            val driftMs=if(airPos>=0L) kotlin.math.abs(ticked-airPos) else -1L
                            val needPush=airPos<0L||driftMs>=800L||now-lastAirAt.get()>=15_000L
                            if(needPush){
                            if(ticked!=track.elapsedMs)latestMusic.set(track.copy(elapsedMs=ticked))
                            // v147：默认走组1 增量，避免每拍重绘整卡（"进度条一卡一卡"的直接原因）。
                            // carvex.np.progressDelta=0 回退成完整快照投递。
                            val air=musicAir.get()?:activeAir
                            val delta=System.getProperty("carvex.np.progressDelta")?.trim()=="1"
                            if(delta&&air!=null){
                                val ok=runCatching{air.nowPlayingProgress(ticked)}.getOrElse{false}
                                if(!ok){progAtMs.set(now)
                                    if(!progFailLogged){progFailLogged=true
                                        BridgeStore.log(id,"[carvex.np] progress delta rejected; skip tick")}
                                }
                                if(now-progLogAtMs.get()>10_000L){
                                    progLogAtMs.set(now)
                                    BridgeStore.log(id,"[carvex.np] progress ticked delta="+ok+" elapsed="+ticked+"ms of "+dur)
                                }
                                if(ok){lastAirVal.set(ticked);lastAirAt.set(now)}
                                continue@ticker
                            }
                            val sent=deliverMusic(replaceMedia=false)
                            if(sent){lastAirVal.set(ticked);lastAirAt.set(now)}
                            if(now-progLogAtMs.get()>10_000L){
                                progLogAtMs.set(now)
                                BridgeStore.log(id,"[carvex.np] progress ticked elapsed="+ticked+"ms src="+
                                    srcLabel+" ok="+sent+" drift="+driftMs+" of "+dur)
                            }
                            }else if(now-progLogAtMs.get()>10_000L){
                                progLogAtMs.set(now)
                                BridgeStore.log(id,"[carvex.np] progress held elapsed="+ticked+"ms src="+
                                    srcLabel+" drift="+driftMs+" (host clock extrapolating, no repaint)")
                            }
                        }
                    }
                    // v147：500ms 一拍，进度条不再整秒跳格；carvex.np.progressTickMs 可调（300~2000）。
                    Thread.sleep(System.getProperty("carvex.np.progressTickMs")?.trim()?.toLongOrNull()?.coerceIn(800L,2_000L)?:1_000L)
                }
            }
        }
        // 导航下行：5201（路线/剩余距离）+ 按需的 5202（机动点）。两者都只在车机订阅过
        // 5200 之后才发；未标定的枚举保持缺席，日志必须能回答"发没发、发了什么"。
        fun pushSnapshot(s:NavigationSnapshot){
            if(ended.get())return
            val air=musicAir.get()?:run{BridgeStore.log(id,"[carvex.nav] push dropped: no AirPlay session");return}
            if(!NavigationGuidance.active){BridgeStore.log(id,"[carvex.nav] push dropped: 5200 subscription inactive");return}
            val components=NavigationGuidance.components.ifEmpty{listOf(1)}
            val maneuverType=s.maneuverType
            val route=NavigationGuidance.route(NavigationGuidance.RouteUpdate(
                components=components,
                state=s.state,
                currentRoad=s.road?.takeIf{it.isNotEmpty()},
                distanceRemaining=s.remainMeters?.toLong()?.takeIf{it>=0},
                distanceDisplay=s.remainText(),
                distanceUnits=s.distanceUnits,
                distanceToManeuver=s.toManeuverMeters?.toLong()?.takeIf{it>=0},
                distanceToManeuverDisplay=s.maneuverText(),
                maneuverList=if(maneuverType!=null)listOf(0) else emptyList(),
                maneuverCount=if(maneuverType!=null)1 else null,
                beingShown=true,
                // v158：让车机知道"这条元数据可信"。缺这一位，仪表/HUD 会直接不渲染。
                sourceName="CarVeX",
                sourceSupports=true))
            scope.launch(Dispatchers.IO){
                val routeSent=air.navigationRouteUpdate(route)
                BridgeStore.log(id,"[carvex.nav] 5201 sent=$routeSent mask="+NavigationGuidance.mask+
                    " src=CarVeX supports=true road=${s.road?:"-"} remain=${s.remainMeters?.toString()?:"-"} display=${s.remainText()?:"-"} state=${s.state?.toString()?:"-"}")
                if(maneuverType==null){
                    BridgeStore.log(id,"[carvex.nav] 5202 skipped: turn=0 (no maneuver data)")
                    return@launch
                }
                val maneuver=NavigationGuidance.maneuver(NavigationGuidance.ManeuverUpdate(
                    components=components,
                    index=0,
                    type=maneuverType,
                    afterRoad=s.road?.takeIf{it.isNotEmpty()},
                    distance=s.toManeuverMeters?.toLong()?.takeIf{it>=0},
                    distanceDisplay=s.maneuverText(),
                    distanceUnits=s.distanceUnits,
                    drivingSide=1,
                    junctionType=0))
                val maneuverSent=air.navigationManeuverUpdate(maneuver)
                BridgeStore.log(id,"[carvex.nav] 5202 sent=$maneuverSent type=$maneuverType to=${s.toManeuverMeters?.toString()?:"-"} display=${s.maneuverText()?:"-"}")
            }
        }
        navPush.set(::pushSnapshot)
        // v92(20106) 自动标定回滚记录：v90 的合成轮播（types 1/2/3/5/8 各 6s）在 6.2 实车
        val navProbeStarted=java.util.concurrent.atomic.AtomicBoolean(false)
        // v158：CarWith 在本机从没发过 carlife_show_hud_info，没有导航数据时 5201 一次也不会出。
        // carvex.nav.probe=1 每 5 秒推一条固定快照，专门验证"通道是否被车机接受"，
        // 路名/机动类型可用 -Dcarvex.nav.road / -Dcarvex.nav.turn 覆盖。默认关，不污染真实会话。
        fun startNavProbeIfRequested(){
            if(System.getProperty("carvex.nav.probe")?.trim()!="1")return
            if(!navProbeStarted.compareAndSet(false,true))return
            BridgeStore.log(id,"[carvex.nav] probe started: fixed snapshot every 5s")
            scope.launch(Dispatchers.IO){
                val road=System.getProperty("carvex.nav.road")?:"CarVeX 导航测试"
                val turn=System.getProperty("carvex.nav.turn")?.trim()?.toIntOrNull()?:2
                while(!ended.get()){
                    runCatching{pushSnapshot(NavigationSnapshot(road,500,200,turn,1,0))}
                    Thread.sleep(5_000L)
                }
            }
        }
        // 四段会话（53154da5/1ca28e9f/0e5dc972/3ea013bd）全部 5202 sent=true，车机导航零反应，
        // "合成轮播可探出固件机动枚举"假设被否证；且合成"标定typeN"路名与真实 HUD 推送在
        // 5201 上互相穿插污染。真实转向改走 carlife_show_hud_info 的 navi_turn 透传
        // （见 HostCallbacks.optionalAction 的 HUD handler）。若真实数据仍无箭头，
        // 下一步反汇编 accessoryd 的 5202 handler 取真实枚举与必填参数。
        // Speech output activity is not proof that recognition is listening or has ended.
        // VoiceButtonToggle keeps local accepted requests until a verified host state is available.
        val heldKeys=mutableMapOf<Int,Long>()
        var keysClosed=false
        val pendingHostFps=AtomicInteger(0)
        // v123: 让位机制(g113 的 suspendVideo/resumeVideo、v116 的 hold 窗口、v120 的 0x4300
        // availability 声明)整体回退。按钮回到 v113 之前的语义: 只记日志, 不改会话状态.
        val h=r.own(hostFactory(context,object:HostCallbacks {
            override fun event(name:String,value:Int){
                if(ended.get())return
                BridgeStore.log(id,"host "+name+" "+value)
                when(name){
                    "host-display"->BridgeStore.update(id){it.copy(hostDisplay=value)}
                    "touch-listener"->BridgeStore.update(id){it.copy(touch=value==1)}
                    "host-binder-died","host-disconnected","host-binding-died","host-destroy","host-null-binding","host-bind-error"->failure(java.io.IOException(name))
                }
            }
            override fun pcm(data:ByteArray,category:Int,rate:Int,channels:Int,encoding:Int){
                if(ended.get())return
                audioBytes.addAndGet(data.size.toLong())
                audioProbeSamples.trySend(AudioProbeSample(category,rate,channels,data.size,data.any{it!=0.toByte()}))
                val pcmFormat=PcmFormat(rate,channels,encoding)
                val entries=receiverAudio.get()
                if(observedAudio.add("$category/$rate/$channels/$encoding")){
                    BridgeStore.log(id,"Audio host callback category=$category phase=first-format monoNs="+System.nanoTime()+
                        " bytes="+data.size+" source=$rate/$channels; before setup or queue admission")
                    val matches=AudioCapabilities.playback(entries,pcmFormat)
                    BridgeStore.log(id,"${"Audio category="}${category}${" PCM "}${rate}${" Hz channels="}${channels}${" playback matches="}"+matches.size+"; stream purpose and RTP profile still require verification")
                }
                if(startAudio.get()?.invoke(category,data,pcmFormat)!=true)audio.receive(data,category,pcmFormat)
            }
            override fun audioState(category:Int,state:Int){if(!ended.get()){
                audio.state(category,state)
                if(category==1)mediaPlayback.audioLaneActive(state==1)
                // category3 is an audio lane only. Prompt completion must not stop recognition.
            }}
            override fun music(info:HostMusic?){
                if(ended.get())return
                if(info==null){BridgeStore.log(id,"Host reported no current music item");return}
                BridgeStore.log(id,"${"Host music source="}${info.source}${" song="}${info.song}${" artist="}${info.artist}${" duration="}${info.duration}${" playlistSize="}${info.playlistSize}${" index="}${info.index}")
                BridgeStore.update(id){it.copy(hostMusic=BridgeStore.redact(
                    listOfNotNull(info.song,info.artist).filter{it.isNotBlank()}.joinToString(" - ").ifBlank{"(未命名)"}))}
                // The CarWith bridge exposes duration/index/progress as long/int values. The
                // current adapter treats them as the 5001 u32 millisecond/index fields, but
                // this unit mapping is an explicit local assumption until the same APK/vehicle
                // pair confirms it. Reject values outside the wire range instead of truncating.
                // CarWith 不给 persistentId，我们也就一直发 0——整段会话里车机看到的
                // 永远是"同一个媒体项"。封面是按媒体项缓存/取回的，若它按 persistentId 记忆
                // "这一项没有图"，后面的封面再成功也只有文字会变。
                // v128：派生不再吃 song。歌词模式把歌词行写进 song（title），每 2~4 秒一变，
                // 只要 title 参与派生，封面就永远挂在一个已被重建掉的媒体项上。改用艺人 + 时长：
                // 同一首歌恒定，换歌才换。歌词仍走 title 槽位，仪表照旧滚动。
                val titleText=NowPlayingUpdate.textOrNull(info.song)
                val artistText=NowPlayingUpdate.textOrNull(info.artist)
                val durationKey=info.duration.takeIf{it in 1..0xffffffffL}?:-1L
                val derivedId=java.security.MessageDigest.getInstance("SHA-256")
                    .digest((artistText.orEmpty()+"\u0000"+durationKey).toByteArray())
                    .let{ java.nio.ByteBuffer.wrap(it).long and 0x7fffffffffffffffL }
                val track=NowPlayingUpdate.Track(
                    title=titleText,artist=artistText,
                    durationMs=info.duration.takeIf{it in 1..0xffffffffL},
                    queueIndex=info.index.toLong().takeIf{it>=0},queueCount=info.playlistSize.toLong().takeIf{it>0},
                    persistentId=derivedId,
                    // v160：组1 参数 0xd。这是固件 __continueElapsedTimeTimer 的启动位：
                    // 866F 拿到 (1,0xd)=true 才会用"上次 ElapsedTimeMS + 墙钟"自己外推；
                    // 为 null/false 时它只显示静态数值，且每收到一条 5001 就整卡重绘——
                    // 那就是"跳"。此前这个字段一直是 null（data class 默认），从未发过。
                    setTimeElapsedAvailable=true)
                BridgeStore.log(id,"[carvex.artwork] nowplaying persistentId="+derivedId+" basis=artist+duration artist="+(artistText?:"")+" duration="+durationKey+" title="+(titleText?:""))
                val durMs=info.duration.takeIf{it in 1..0xffffffffL}
                var trackOut=track
                if(durMs!=null){
                    val nowMs=android.os.SystemClock.elapsedRealtime()
                    // 换曲（派生 id 变）从 0 重新计时；同曲沿用锚点，避免 CarWith 3 秒一次广播把进度来回拽。
                    // v152：宿主 duration 会抖（同曲不同毫秒），artist+duration 哈希一变就被判成新曲而归零。
                    // 3 秒内视为同曲；只有 artist 真变或时长大幅跳才重置。
                    val sameTrack=progPid.get()==derivedId||
                        (artistText==progArtistHint.get()&&progDurHint.get()>0L&&
                         kotlin.math.abs(durMs-progDurHint.get())<=3_000L)
                    // v153：首锚点（progPid 还是 0）不能用 0 重置——那会在"歌已经开始走了几秒"后
                    // 突然把进度打回 0，正是现场看到的"几秒后归零一次"。只有真换曲才归零。
                    val firstAnchor=progPid.get()==0L
                    val base=when{
                        sameTrack->currentElapsedMs().coerceAtMost(durMs)
                        firstAnchor->(if(byteClockOn)audioClockElapsed()?:0L else currentElapsedMs()).coerceAtMost(durMs)
                        else->0L
                    }
                    if(!sameTrack&&!firstAnchor&&byteClockOn)byteClockBase.set(audioBridge?.snapshot()?.forwardedBytes?:-1L)
                    progDurHint.set(durMs);progArtistHint.set(artistText)
                    progPid.set(derivedId);progBaseMs.set(base);progAtMs.set(nowMs)
                    if(!sameTrack)lastAnchorMs.set(nowMs)
                    if(!sameTrack&&!firstAnchor){lastSentElapsed.set(0L);lastAirVal.set(-1L)}
                    // v154：intent 只负责提供时长/曲目，elapsed 一律走统一出口，避免两套时钟打架。
                    val unified=progressNow(durMs)
                    trackOut=track.copy(elapsedMs=unified)
                    if(!sameTrack)BridgeStore.log(id,"[carvex.np] progress anchor reset pid="+derivedId+" duration="+durMs)
                    startProgressTicker()
                }
                // v161：CarWith 把"歌词推进"和"曲目信息"共用同一个广播——歌词每换一句就重发一次
                // carlife_vehicle_music_info，extras 里 album/artist/cover/coverUrl/duration/song 全都没变。
                // 20183 日志实证：04:2x 段 17 条 music_info -> 17 条 intent progress anchor，一一对应，
                // 间隔 3~4 秒，正是歌词句长；整段日志 742 次 action -> 740 条 anchor。
                // 而我们每收到一条就 deliverMusic()（replaceMedia=true，整卡带封面引用），
                // 车机每拍重绘整张媒体卡——这就是"歌词换一句、进度条跳一下"。
                // 现在只在这几项真的变了才发整卡；纯歌词触发只更新本地快照，进度交给 ticker 的纠偏。
                val prevTrack=latestMusic.get()
                val metaChanged=prevTrack==null||
                    prevTrack.persistentId!=trackOut.persistentId||
                    prevTrack.title!=trackOut.title||
                    prevTrack.artist!=trackOut.artist||
                    prevTrack.durationMs!=trackOut.durationMs||
                    prevTrack.status!=trackOut.status||
                    prevTrack.album!=trackOut.album
                latestMusic.set(trackOut)
                val dedupAt=android.os.SystemClock.elapsedRealtime()
                if(!metaChanged){
                    if(dedupAt-dedupLogAtMs.get()>30_000L){
                        dedupLogAtMs.set(dedupAt)
                        BridgeStore.log(id,"[carvex.np] intent dedup lyrics-only no repaint pid="+trackOut.persistentId+" title="+(trackOut.title?:""))
                    }
                }else{
                    scope.launch(Dispatchers.IO){
                        runCatching{deliverMusic()}
                            .onFailure{BridgeStore.log(id,"nowplaying send failed: "+it.javaClass.simpleName)}
                    }
                }
            }
            override fun musicProgress(progress:Long){
                if(ended.get())return
                if(progress !in 0..0xffffffffL){
                    BridgeStore.log(id,"Host music progress outside u32 ignored: "+progress);return
                }
                val nowMs=android.os.SystemClock.elapsedRealtime()
                val prev=aidlLast.getAndSet(progress)
                // v156：同曲偶发 0 是宿主抖动，丢掉；真换曲（刚清过锚点 5 秒内）才允许 0。
                if(progress==0L&&prev>=1_000L&&nowMs-lastAnchorMs.get()>5_000L){
                    BridgeStore.log(id,"[carvex.np] aidl zero ignored prev="+prev);return
                }
                // 大于 2 秒的跳变就是拖动（正常推进每秒才 1000ms 以内）。
                val isSeek=prev>=0L&&kotlin.math.abs(progress-prev)>2_000L
                if(isSeek){lastSentElapsed.set(progress);lastAirVal.set(-1L)}
                hostProgAtMs.set(nowMs)
                progBaseMs.set(progress);progAtMs.set(nowMs)
                // v155：不再每条回调都重发整卡 0x5001——CarWith 若秒级回传，会和控制链路抢轮次，
                // 与 20174 的 Broken pipe 属同一类风险。统一由 ticker 每秒发一次。
                val seen=aidlSeen.incrementAndGet()
                if(seen<=5||isSeek||nowMs-progLogAtMs.get()>10_000L){
                    if(seen<=5||isSeek)progLogAtMs.set(nowMs)
                    BridgeStore.log(id,"[carvex.np] host music progress="+progress+"ms src=aidl n="+seen+
                        (if(isSeek)" seek from="+prev+" delta="+(progress-prev) else""))}
                BridgeStore.update(id){it.copy(hostMusicProgress=progress)}
                latestMusic.get()?.let{latestMusic.set(it.copy(elapsedMs=progress))}
                // v156：拖动必须立刻同步到车机（等 1 秒 ticker 会看着"拖了没反应"）。
                // 普通推进仍由 ticker 每秒统一发，不回到"每条回调整卡重发"的高压路径。
                if(isSeek){
                    scope.launch(Dispatchers.IO){runCatching{deliverMusic()}.onFailure{
                        BridgeStore.log(id,"nowplaying seek send failed: "+it.javaClass.simpleName)}}
                }
                startProgressTicker()
            }
            override fun optionalAction(intent:android.content.Intent){
                if(ended.get())return
                startNavProbeIfRequested()
                val action=intent.action?:"null"
                BridgeStore.update(id){it.copy(hostOptionalActions=it.hostOptionalActions+1)}
                BridgeStore.log(id,"Host action "+action+" extras="+intent.extras?.keySet()?.sorted()?.joinToString(","))
                // v162：已知 key 里没有 lyric，但 CarWith 能按歌词句长重发，说明它内部有精确播放位置。
                // 这里把 extras 的键名+值完整 dump 一次（键集合变化才打），确认 song/coverUrl 等
                // 字段里有没有夹带位置、歌词时间轴或第二组进度键。纯观测，不改任何发送行为。
                if(action=="carlife_vehicle_music_info"){
                    val exKeys=intent.extras?.keySet()?.sorted()?.joinToString(",")?:"null"
                    if(musicExtraKeys.get()!=exKeys){
                        musicExtraKeys.set(exKeys)
                        try{
                            val sb=StringBuilder()
                            intent.extras?.keySet()?.sorted()?.forEach{k->
                                val v=runCatching{intent.extras?.get(k)}.getOrNull()
                                sb.append(k).append('=').append(when(v){
                                    null->"null"
                                    is ByteArray->"bytes["+v.size+"]"
                                    else->v.toString().take(90)
                                }).append(" | ")
                            }
                            BridgeStore.log(id,"[carvex.np] music-info extras full keys="+exKeys+" values: "+sb)
                        }catch(t:Throwable){
                            BridgeStore.log(id,"[carvex.np] music-info extras dump failed: "+t.javaClass.simpleName)
                        }
                    }
                }
                if(action=="carlife_vehicle_music_info"){
                    val parsed=CarLifeMusicIntent.parse(intent)
                    if(parsed!=null){
                        // v144：进度插值此前只挂在 musicInfo（AIDL）回调上，而 866F 现场 CarWith
                        // 走的是 carlife_vehicle_music_info 这条 Intent 路径（日志里从没有
                        // "[carvex.artwork] nowplaying persistentId" 那一行，AIDL 从未被调用），
                        // 所以 v139 的 ticker 一次都没启动、5001 里 elapsed 永远是空。
                        // 这里在 Intent 路径补同一套锚点：同曲沿用插值锚点，换曲从 0（或宿主给的
                        // elapsed）重新起算，然后拉起 ticker 每秒推一次 5001。
                        // v145：CarWith 的 music_info 不带任何播放状态（CarLifeMusicIntent 里没有
                        // status 字段），5001 组1/0x00 因此一直缺省，866F 把卡片停在"暂停"态
                        // ——22:15 现场录屏里音乐明明在播、进度条也在走，中间按钮却还是播放三角。
                        // 这里给正在广播媒体信息的曲目补 Playing；carvex.np.status=none 回退不发。
                        val forcedStatus=if(System.getProperty("carvex.np.status")?.trim()?.lowercase()=="none")null
                            else if(localPlaying.get())NowPlayingUpdate.PlaybackStatus.PLAYING
                            else NowPlayingUpdate.PlaybackStatus.PAUSED
                        val durMs=parsed.durationMs
                        if(durMs!=null&&durMs>1L){
                            val nowMs=android.os.SystemClock.elapsedRealtime()
                            val pid=parsed.persistentId
                            val same=pid!=null&&pid!=0L&&progPid.get()==pid
                            val base=if(same)currentElapsedMs().coerceAtMost(durMs)
                                else (parsed.elapsedMs?.coerceIn(0L,durMs)?:0L)
                            if(pid!=null)progPid.set(pid)
                            progBaseMs.set(base);progAtMs.set(nowMs)
                            latestMusic.set(parsed.copy(elapsedMs=base,status=forcedStatus?:parsed.status))
                            BridgeStore.log(id,"[carvex.np] intent progress anchor pid="+pid+" base="+base+
                                "ms dur="+durMs+" same="+same+
                                " interp="+(System.getProperty("carvex.np.progressInterp")?.trim()!="0"))
                            startProgressTicker()
                        }else latestMusic.set(parsed.copy(status=forcedStatus?:parsed.status))
                        BridgeStore.log(id,"CarLife music Intent normalized for 5001: title="+
                            (parsed.title!=null)+" artist="+(parsed.artist!=null)+" album="+
                            (parsed.album!=null)+" duration="+(parsed.durationMs!=null)+
                            " elapsed="+(parsed.elapsedMs!=null)+" persistentId="+parsed.persistentId)
                        // Intent payloads may be partial (for example progress-only); let the
                        // publisher merge them with its last accepted snapshot.
                        scope.launch(Dispatchers.IO){runCatching{deliverMusic(replaceMedia=false)}.onFailure{
                            BridgeStore.log(id,"CarLife music Intent send failed: "+it.javaClass.simpleName)
                        }}
                    }else BridgeStore.log(id,"CarLife music Intent had no recognized metadata fields")
                    if(CarLifeMusicIntent.hasArtwork(intent)){
                        // v51：封面从"只记日志"改成真发。取图/缩放放 IO，投递走 AirSession 的
                        // 文件传输线程；任一环节失败都只放弃这一张，不碰控制会话。
                        scope.launch(Dispatchers.IO){
                            val jpeg=runCatching{CarLifeArtwork.normalize(context,intent){line->BridgeStore.log(id,line)}}
                                .onFailure{BridgeStore.log(id,"CarLife artwork decode failed: "+it.javaClass.simpleName+" "+(it.message?:""))}
                                .getOrNull()
                            if(jpeg==null){
                                BridgeStore.log(id,"CarLife music artwork observed but no usable JPEG; nothing sent")
                                return@launch
                            }
                            // v92(20106) 封面稳定闸：6.2 实车日志（3ea013bd）实锤 CarWith/车机在
                            // 媒体页轮换曲目——persistentId 每 10-15s 变一次、music_info 每 2s 到、
                            // 封面字节在两张图之间每 5s 交替，旧逻辑每次新图都取消上一个传输，
                            // 119 次提交/118 次取消令传输永远在半途被打断，车机一张稳定完整的
                            // 封面都拿不到（用户实测：封面不显示）。闸规则：
                            // a) 与上次提交字节相同 → 跳过（不取消不重传）；
                            // b) 字节不同但距上次提交 <15s → 跳过（15s 远大于 321KB≈6s 的
                            //    传输时长，保证在途传输总能走完；真换歌封面最多延迟 15s）。
                            // v146：15 秒固定窗口是 321KB/6s 传输时代的产物。现在封面 250×250
                            // 只有 3~24KB，整条传输 <150ms，这条窗口只会把"新歌的新封面"一路拦到
                            // 15 秒边界——现场表现就是"有时切歌立刻更（距上次已超 15s），有时要等
                            // 好一会（刚发过一张，被窗口按住）"。内容相同时仍由 identical 拦掉
                            // CarWith 每 2~3 秒的重投，不需要再靠时间兜底。
                            val gateWindowMs=(System.getProperty("carvex.art.gateMs")?.trim()?.toLongOrNull()?:1_200L)
                            val gateNow=SystemClock.elapsedRealtime()
                            val gateOld=artworkGate.get()
                            if(gateOld!=null){
                                val identical=gateOld.second.contentEquals(jpeg)
                                if(identical||gateNow-gateOld.first<gateWindowMs){
                                    BridgeStore.log(id,"[carvex.art] gate skip: "+
                                        (if(identical)"identical-bytes" else "throttle "+(gateNow-gateOld.first)+"ms/"+gateWindowMs) +
                                        " bytes="+jpeg.size)
                                    return@launch
                                }
                            }
                            artworkGate.set(gateNow to jpeg)
                            val air=musicAir.get()?:activeAir
                            if(air==null){
                                BridgeStore.log(id,"CarLife artwork ready but no AirSession yet; nothing sent")
                                return@launch
                            }
                            val submitted=runCatching{air.artwork(jpeg)}
                                .onFailure{BridgeStore.log(id,"CarLife artwork submit failed: "+it.javaClass.simpleName+" "+(it.message?:""))}
                                .getOrDefault(false)
                            BridgeStore.log(id,"CarLife artwork bytes="+jpeg.size+" submitted="+submitted)
                        }
                    }
                    return
                }
                when(action){
                    "carlife_show_hud_info"->{
                        val road=intent.getStringExtra("road_name")?:""
                        val remain=intent.getIntExtra("remain_distance",-1)
                        val turn=intent.getIntExtra("navi_turn",0)
                        BridgeStore.update(id){it.copy(hostHud="${"kind="}${intent.getIntExtra("action",0)}${" turn="}${turn}${" remains="}${remain}${" total="}${intent.getIntExtra("total_distance",0)}${" road="}${road}")}
                        // v92(20106) 真实转向透传：CarWith 的 carlife_show_hud_info 自带 navi_turn
                        // （6.2 extras 实证含 navi_turn/turn_icon_data），是手机导航的真实转向值。
                        // v90 自动标定的合成 5 types 全部 sent=true 但车机零反应——合成路线+机动
                        // 上下文疑似被车机整体丢弃。改推真实 HUD 一套齐：真实路名+真实剩余距离+
                        // 原始 navi_turn。转向枚举仍未标定（可能错箭头，实车观察反馈即可）；
                        // turn=0 表示无转向信息，保持不推机动。
                        // v93(20107) 固件反汇编补字段：__convertRouteGuidanceStateTypeForFunc
                        // 证明 RouteGuidanceState 合法域 0-6（引导中=1）；5202 的 drivingSide
                        // 仅接受 0/1（中国右行=1），junctionType 0=普通路口。参数序已由
                        // keyForType 全表（5201 26 参/5202 13 参）证实与编码器一致。
                        pushSnapshot(NavigationSnapshot(
                            road=road.takeIf{it.isNotEmpty()},
                            remainMeters=remain.takeIf{it>=0},
                            toManeuverMeters=remain.takeIf{it>=0},
                            maneuverType=turn.takeIf{it!=0},
                            state=if(road.isNotEmpty()||turn!=0)1 else null))
                        BridgeStore.log(id,"[carvex.nav] hud road=$road remain=$remain turn=$turn")
                    }
                    "carlife_change_theme"->{
                        val mode=intent.getIntExtra("mode",-1)
                        BridgeStore.update(id){it.copy(hostNightMode=mode)}
                    }
                }
            }
            override fun musicSampleRate():Int?=audio.musicSampleRate()
            // Advertised capability alone cannot deliver microphone PCM to the host.
            override fun vehicleMicrophoneReady():Boolean{
                val hostMic=host?.capabilities()?.microphone==true
                val protocolMic=protocol.capabilities.microphone
                val carInput=activeAir?.microphoneInputAvailable()==true
                val inputReady=audio.microphoneReady()
                val ready=hostMic&&protocolMic&&carInput&&inputReady
                if(!micQueryLogged){micQueryLogged=true
                    BridgeStore.log(id,"CarWith mic query: host="+hostMic+" protocol="+protocolMic+
                        " carInput="+carInput+" inputReady="+inputReady+" -> "+ready)}
                return ready
            }
            override fun fps(value:Int){
                if(!ended.get()){
                    if(value<=0){BridgeStore.log(id,"${"Invalid host FPS request ignored: "}${value}");return}
                    // v125：20149 日志（1633d960，04:06:12–04:06:49）里车机每隔 1–2 秒在 30 与 60
                    // 之间来回拨 carlife_dynamic_params，我们每次都照办，于是输出帧率被自己砍到
                    // 21–37 —— 这就是"看着 30 帧"的直接来源。默认给一个下限（= 协商值），
                    // 低于它的下拨只记日志、不施加；carvex.video.fpsFloor 可显式回退到旧行为。
                    val floor=runCatching{System.getProperty("carvex.video.fpsFloor")?.trim()?.toIntOrNull()}
                        .getOrNull()?.takeIf{it>0}?:60
                    val cap=negotiatedFpsNow.get()
                    val effective=if(floor>cap)cap else maxOf(value,floor)
                    if(effective!=value)
                        BridgeStore.log(id,"[carvex.fps] host requested="+value+" applied="+effective+
                            " floor="+floor+" cap="+cap+"; lowering ignored to hold the frame rate")
                    else BridgeStore.log(id,"${"Dynamic FPS requested="}${value}")
                    pendingHostFps.set(effective)
                    applyDynamicFps?.invoke(effective)
                }
            }
        }));host=h;audio.bindHost(h)
        // 协议能力：编排层按协议栈声明决策，不把 CarPlay 的能力当通用能力。
        val protocolCaps=protocol.capabilities
        BridgeStore.log(id,"protocol="+protocol.id+" video="+protocolCaps.video+" audio="+protocolCaps.audio+
            " microphone="+protocolCaps.microphone+" wirelessHandoff="+protocolCaps.wirelessHandoff)
        // 宿主能力：未声明（null）时按"全能力 + 不限 FPS"处理，保持既有行为。
        val caps=h.capabilities()?:HostCapabilities()
        if(!caps.touch||!caps.keys||!caps.microphone)
            BridgeStore.log(id,"host capabilities: touch="+caps.touch+" keys="+caps.keys+" microphone="+caps.microphone+" displays="+caps.displayCount)
        fun hostTouch(event:MotionEvent):Boolean =
            if(caps.touch&&protocolCaps.touch) runCatching{h.touch(event)}.getOrDefault(false) else false
        // 宿主键码映射由宿主模块提供；`:session` 只保留语义（媒体 usage、UI 事件前缀、语音起停）。
        val keyMapper=h.keyMapper()
        val keyAdapter=CarPlayKeyAdapter(keyMapper)
        /** CarWith 键码的按下/松开：CarPlay 事件映射与手动模拟共用同一条发送路径。 */
        var keysUnsupportedLogged=false
        fun sendHostKey(code:Int,down:Boolean):Boolean = synchronized(keyLock){
            if(ended.get()||keysClosed)return@synchronized false
            // 宿主或协议栈未声明按键能力时不投递，只记一次，避免每条事件都刷日志。
            if(!caps.keys||!protocolCaps.keys){
                if(!keysUnsupportedLogged){keysUnsupportedLogged=true
                    BridgeStore.log(id,"host or protocol does not accept key events; key dispatch disabled")}
                return@synchronized false
            }
            val now=SystemClock.uptimeMillis()
            val started=if(down)heldKeys[code]?:now else heldKeys[code]?:return@synchronized true
            val action=if(down)KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
            val event=KeyEvent(started,now,action,code,0)
            val accepted=runCatching{h.key(event)}.getOrDefault(false)
            BridgeStore.log(id,"CarWith key code=$code action=${if(down)"DOWN" else "UP"} source=${event.source} accepted=$accepted")
            if(accepted){if(down)heldKeys[code]=started else heldKeys.remove(code);inputs.incrementAndGet()}
            accepted
        }
        /**
         * CarPlay protocol events are handled directly here.  The generic user binding/learning
         * sequence is intentionally bypassed: CarPlay usages have a protocol meaning and the
         * CarWith key contract is fixed, so a persisted binding must not change runtime behavior.
         * Events are still recorded while capture mode is active for diagnostics only.
         */
        // A single bounded consumer preserves car press order across both local backends.
        val mediaOutput=Channel<Pair<Int,Boolean>>(16)
        r.own(AutoCloseable{mediaOutput.cancel()})
        sessionScope.launch(Dispatchers.IO){
            for((code,system) in mediaOutput){
                if(ended.get())break
                try{
                    val accepted=if(system){
                        val manager=context.getSystemService(android.media.AudioManager::class.java)
                        if(manager==null)false else {
                            val at=SystemClock.uptimeMillis()
                            try{manager.dispatchMediaKeyEvent(KeyEvent(at,at,KeyEvent.ACTION_DOWN,code,0))}
                            finally{manager.dispatchMediaKeyEvent(KeyEvent(at,SystemClock.uptimeMillis(),KeyEvent.ACTION_UP,code,0))}
                            inputs.incrementAndGet();true
                        }
                    }else{
                        val down=sendHostKey(code,true)
                        val up=if(down)sendHostKey(code,false) else false
                        down&&up
                    }
                    BridgeStore.log(id,"HID press delivered; playback acceptance pending; code="+code+" systemRoute="+system+" delivered="+accepted)
                }catch(t:Exception){BridgeStore.log(id,"Media press dispatch failed code="+code+" "+t.javaClass.simpleName)}
            }
        }
        fun directHidUsage(eventId:String):Boolean{
            val prefix=when{
                eventId.startsWith("media:")->"media"
                eventId.startsWith("pageb:")->"pageb"
                else->return true
            }
            val usage=eventId.substringAfter(':').substringBefore(':').toIntOrNull(16)?:return false
            val down=eventId.endsWith(":down")
            // U2IW consumes Consumer/Telephony presses once; releases only update decoder state.
            if(!down)return true
            if(prefix=="media"&&usage==0xcd&&System.getProperty("carvex.np.status")?.trim()?.lowercase()!="none"){
                val playing=!localPlaying.get()
                localPlaying.set(playing)
                val st=if(playing)NowPlayingUpdate.PlaybackStatus.PLAYING else NowPlayingUpdate.PlaybackStatus.PAUSED
                latestMusic.get()?.let{latestMusic.set(it.copy(status=st))}
                val at=android.os.SystemClock.elapsedRealtime()
                if(playing){progBaseMs.set(currentElapsedMs());progAtMs.set(at)}
                scope.launch(Dispatchers.IO){runCatching{deliverMusic(replaceMedia=false)}}
                BridgeStore.log(id,"[carvex.np] hid toggle playing="+playing+" elapsed="+currentElapsedMs())
            }
            val systemCode=if(prefix=="media")keyAdapter.systemMediaUsage(usage)else null
            var useSystem=systemCode!=null
            // v148：866F 车机卡片的播放/暂停键一直无效——现场（22:33 录屏）点按后图标与进度都不动，
            // 而日志是 "code=8102 systemRoute=false delivered=true"：键被送成 host 侧自定义码，
            // CarWith 不认。改成默认走系统媒体键（dispatchMediaKeyEvent → KEYCODE_MEDIA_PLAY_PAUSE），
            // CarWith 的音乐播放器是当前活跃 MediaSession，系统键能直接命中。
            // carvex.hid.mediaRoute=host 回退旧路由。
            // v149：现场确认 host 路由本来就能控住 CarWith（"键是管用的"），v148 改系统键属于
            // 误判方向，默认回退 host；carvex.hid.mediaRoute=system 才走系统媒体键。
            val mediaRouteSystem=System.getProperty("carvex.hid.mediaRoute")?.trim()?.lowercase()=="system"
            val code=when{
                !mediaRouteSystem&&prefix=="media"&&usage==0xcd&&keyAdapter.mediaUsage(0xb0)!=null&&keyAdapter.mediaUsage(0xb1)!=null->
                    mediaPlayback.choose(requireNotNull(keyAdapter.mediaUsage(0xb0)),requireNotNull(keyAdapter.mediaUsage(0xb1))).also{
                        useSystem=false
                    }
                systemCode!=null->systemCode
                else->{
                    val mapped=keyAdapter.hidEvent(prefix,usage)?:return false
                    mediaPlayback.observeExplicitKey(usage)
                    mapped
                }
            }
            return mediaOutput.trySend(code to useSystem).isSuccess
        }
        /**
         * requestUI is a one-shot protocol action, rather than a user-configurable binding.
         * These three schemes are the CarWith actions documented by the existing bridge contract.
         * Unknown schemes stay diagnostic-only so a new CarPlay URL cannot press an unrelated key.
         */
        fun directUiRequest(eventId:String):Boolean{
            if(!eventId.startsWith("ui:"))return true
            val code=keyAdapter.uiEvent(eventId)?:return false
            val down=sendHostKey(code,true)
            val up=if(down)sendHostKey(code,false) else false
            return down&&up
        }
        // null toggles an accepted Siri activation; explicit manual START/STOP share order.
        val voiceOutput=Channel<Boolean?>(8)
        r.own(AutoCloseable{voiceToggle.close();voiceOutput.cancel()})
        sessionScope.launch(Dispatchers.IO){
            for(requestedStart in voiceOutput){
                if(ended.get())break
                val dispatchBegan=System.nanoTime()
                var dispatchOutcome="failed"
                BridgeStore.log(id,"Voice dispatch phase=begin requested="+(requestedStart?.toString()?:"toggle")+
                    " monoNs="+dispatchBegan)
                val dispatch:(Boolean)->Boolean={start->
                    keyMapper?.let{mapper->
                        val code=if(start)mapper.voiceStart() else mapper.voiceStop()
                        val down=sendHostKey(code,true)
                        val up=if(down)sendHostKey(code,false) else false
                        BridgeStore.log(id,"CarWith voice toggle key="+code+" downAccepted="+down+" cleanupUp="+up)
                        // CarWith acts on DOWN; failed UP cleanup must not misreport the opposite state.
                        down
                    }?:false
                }
                val accepted=try{
                    val result=if(requestedStart==null)voiceToggle.toggle(dispatch)
                        else voiceToggle.request(requestedStart,dispatch)
                    dispatchOutcome=if(result)"accepted" else "rejected"
                    result
                }finally{
                    BridgeStore.log(id,"Voice dispatch phase=end outcome=$dispatchOutcome elapsedMs="+(System.nanoTime()-dispatchBegan)/1_000_000+
                        "; local dispatch only, not host playback confirmation")
                }
                BridgeStore.log(id,"Voice local requestedActive="+voiceToggle.isRequestedActive+" hostRunningConfirmed=false requestAccepted="+accepted)
            }
        }
        fun directVoiceAction(action:String):Boolean{
            BridgeStore.log(id,"Voice trigger source=protocol action="+(action.toIntOrNull()?.toString()?:"unknown")+
                " monoNs="+System.nanoTime()+" speechSetupAvailable="+(startSpeech.get()!=null))
            BridgeStore.recordCarPlayKey(CarPlayEvents.voice(action))
            val raw=action.toIntOrNull()?:return false
            if(raw==1){
                // VW-866F v14.15: 866F sends Siri action=1 as a voice-key press notification.
                // Acknowledge it (200) without toggle state or speech SETUP - a 501 reply is
                // avoidable and CarWith voice is handled by the host, not a CarPlay channel.
                BridgeStore.log(id,"CarPlay Siri action=1 acknowledged (press event); no speech SETUP, no toggle")
                return true
            }
            if(raw==2){
                // VW-866F v14.15: never actively SETUP a speech (category 3) stream. 866F
                // rejects any second active audio channel initiated by the phone (v14.11
                // alert/speech same pattern: hang ~2s -> 400 -> EOF Truncated 0/2 kills the
                // whole RTSP session). The voice key still toggles the CarWith host below.
                BridgeStore.log(id,"Voice speech SETUP suppressed (VW-866F single active audio channel; 400+EOF) speechSetupAvailable="+(startSpeech.get()!=null))
            }
            val accepted=voiceToggle.button(raw){voiceOutput.trySend(null).isSuccess}
            BridgeStore.log(id,"CarPlay Siri action="+raw+" adapterAccepted="+accepted+
                " localRequestedActive="+voiceToggle.isRequestedActive+" hostRunningConfirmed=false")
            return accepted
        }
        sendKey={code,down->
            val mapper=keyMapper
            if(mapper!=null&&(code==mapper.voiceStart()||code==mapper.voiceStop()))
                !ended.get()&&(!down||voiceOutput.trySend(code==mapper.voiceStart()).isSuccess)
            else sendHostKey(code,down)
        }
        /** Direct event dispatch; no generic binding table or sequence state is consulted. */
        fun onCarPlayEvent(eventId:String):Boolean{
            BridgeStore.recordCarPlayKey(eventId)
            return directHidUsage(eventId)&&directUiRequest(eventId)
        }
        // Close audio before host; the original ownership remains idempotent.
        r.own(AutoCloseable{audio.close()})
        // Reverse resource order releases held input before the host Binder closes,
        // including deadline and channel failures that close resources immediately.
        r.own(AutoCloseable {
            synchronized(keyLock){
                keysClosed=true
                for((code,down) in heldKeys)runCatching{h.key(KeyEvent(down,SystemClock.uptimeMillis(),KeyEvent.ACTION_UP,code,0))}
                heldKeys.clear()
            }
            synchronized(touchLock){
                touchClosed=true
                if(pressed){
                    val cancel=MotionEvent.obtain(downTime,SystemClock.uptimeMillis(),MotionEvent.ACTION_CANCEL,lastX,lastY,0).apply{source=InputDevice.SOURCE_TOUCHSCREEN}
                    try{runCatching{hostTouch(cancel)}}finally{cancel.recycle();pressed=false}
                }
            }
        })
        try{
            if(fromHost){
                phase(Stage.HOST,12000){
                    h.bind()
                    h.selectCarLifePlusAudio()
                    BridgeStore.log(id,"CarWith audio route requested immediately after host binding; preferred source PCM=48000 Hz; actual callback format remains authoritative")
                }
            }else BridgeStore.log(id,"Session not started by CarWith; the app-owned display keeps the encoder surface")
        // A 方案：CarPlay 的握手与会话构造收进 :protocol-carplay；媒体仍由本类驱动。
        val carPlayHost=object:CarPlayHost{
            override fun log(message:String)=BridgeStore.log(id,message)
            override fun touch(sample:TouchSample):Boolean=synchronized(touchLock){
                if(ended.get()||touchClosed||!phoneHasScreen.get())return@synchronized false
                val mapped=projectionGeometry.get()?.map(sample)?:return@synchronized false
                val now=SystemClock.uptimeMillis()
                val action=when{sample.pressed&&!pressed->{downTime=now;MotionEvent.ACTION_DOWN};sample.pressed->MotionEvent.ACTION_MOVE;pressed->MotionEvent.ACTION_UP;else->return@synchronized true}
                pressed=sample.pressed;lastX=mapped.x;lastY=mapped.y
                val event=MotionEvent.obtain(downTime,now,action,mapped.x,mapped.y,0).apply{source=InputDevice.SOURCE_TOUCHSCREEN}
                try{
                    val accepted=hostTouch(event)||localContentRef.get()?.touch(event)==true
                    inputs.incrementAndGet();accepted
                }finally{event.recycle()}
            }
            override fun key(prefix:String,usage:Int,down:Boolean):Boolean=onCarPlayEvent(CarPlayEvents.key(prefix,usage,down))
            override fun failure(cause:Throwable)=failure(cause)
            override fun runtimeChanged(state:RuntimeIapState){
                if(!ended.get())BridgeStore.update(id){it.copy(runtimeIap=when(state){
                    RuntimeIapState.WAITING_DATA->"等待车机数据"
                    RuntimeIapState.SYNCHRONIZING->"正在同步"
                    RuntimeIapState.LINK_READY->"链路已同步 · 业务交接未确认"
                    RuntimeIapState.AUTHENTICATING->"运行时链路重新识别与认证"
                    RuntimeIapState.CONTROL_READY->"运行时识别与实验验签完成 · 未验证信任链"
                    RuntimeIapState.DEGRADED->"已降级 · 保留蓝牙与视频"
                    RuntimeIapState.CLOSED->"已关闭"
                })}
            }
            override fun ui(url:String):Boolean{
                BridgeStore.update(id){it.copy(hostUiRequest=url)}
                return onCarPlayEvent(CarPlayEvents.ui(url))
            }
            override fun nightMode(mode:Int){
                if(ended.get())return
                BridgeStore.update(id){it.copy(hostNightMode=mode)}
                scope.launch{
                    val reply=h.invoke("carlife_change_theme"){it.putExtra("mode",mode)}
                    BridgeStore.log(id,"Car night mode="+mode+" forwarded as carlife_change_theme reply="+(reply!=null))
                }
            }
            override fun focusOffer(){
                onCarPlayEvent(CarPlayEvents.FOCUS)
                if(!ended.get())BridgeStore.log(id,"Car offered focus; host keys 8114/8115 need an on-device check, recording only")
            }
            override fun voice(action:String):Boolean=directVoiceAction(action)
            override fun warn(message:String){BridgeStore.update(id){s->s.copy(warning=BridgeStore.redact(message))}}
        }
        val runner=CarPlayRunner(context,o,r,carPlayHost)
            val bt=r.own(phase(Stage.BLUETOOTH,90000){runner.openBluetooth()})
            val pendingSourceEof=AtomicReference<Throwable?>(null)
            val sourceFailure=AtomicReference<(Throwable)->Unit>({error->
                if(generateSequence(error){it.cause}.any{it is java.io.EOFException})pendingSourceEof.compareAndSet(null,error)
                else failure(error)
            })
            val link=r.own(IapLink(bt.inputStream,bt.outputStream,{BridgeStore.log(id,it)},{sourceFailure.get().invoke(it)}))
            phase(Stage.DETECT,25000){link.start(allowDirectSyn=true)}
            val identity=PairStore(context).identity()
            val handoffGeneration=link.generation
            val handoffEpoch=link.linkEpoch
            val networkHandoff=r.own(IapNetworkHandoff(handoffGeneration,handoffEpoch,o.experiment,
                {attemptJob.isActive&&!ended.get()&&!failed.isCompleted&&
                    link.generation==handoffGeneration&&link.linkEpoch==handoffEpoch},
                {BridgeStore.log(id,it)}))
            // The selected control schema owns the transaction order. Authentication failure
            // never retries another order or reuses the same socket's security state.
            var bootstrap=phase(Stage.AUTH,90000){
                runner.negotiate(link,o.phoneMac,o.carPlayName,identity,lastBootstrap,
                    experimentalIntegrityOnly=o.experiment,
                    networkHandoff=networkHandoff,
                    onNowPlayingCommand={command,fields->
                        // 发布器在 AirSession 建好后才有；先暂存订阅，建立后由 AirSession 取走。
                        NowPlayingUpdate.pendingSubscription=if(command==NowPlayingUpdate.START)fields else null
                        true
                    })
            }
            val sourceAuthentication=requireNotNull(bootstrap.authentication)
            val sourceBinding=SecurityBinding(sourceAuthentication.generation,id,sourceAuthentication.epoch)
            val sourceIdentification=bootstrap.identification
            r.own(AutoCloseable{sourceIdentification?.invalidate()})
            val sourceContextCurrent=AtomicBoolean(true)
            r.own(link.bindEpoch(sourceBinding.epoch){
                sourceContextCurrent.set(false)
                sourceIdentification?.invalidate()
                failure(SecurityFailure(SecurityDiagnostic("iAP2","source-link-restart",SecurityReason.STALE_CONTEXT)))
            })
            if(!sourceContextCurrent.get())securityFailure(SecurityReason.STALE_CONTEXT,phase="source-link-restart")
            val hasHandoffRoute=bootstrap.identification?.capabilities?.networkHandoff?.hasSupportedRoute==true
            val _netCaps=bootstrap.identification?.capabilities?.networkHandoff
            BridgeStore.log(id,"VW-866F handoff route gate: hasSupportedRoute="+hasHandoffRoute+
                " wifiAnnouncement="+(_netCaps?.wifiAnnouncement)+" carPlayStartSession="+(_netCaps?.carPlayStartSession)+
                " identificationPresent="+(bootstrap.identification!=null)+
                " generation="+link.generation+" handoffGeneration="+handoffGeneration+
                " epoch="+link.linkEpoch+" handoffEpoch="+handoffEpoch)
            if(hasHandoffRoute&&link.generation==handoffGeneration&&link.linkEpoch==handoffEpoch){
                networkHandoff.acceptBootstrap(bootstrap)
            }else{
                // 866F 无 Wi-Fi handoff 能力或重同步后 handoff 上下文已作废（绑定首次协商的
                // generation/epoch）。Bootstrap 侧同样置空跳过，866F 无 4301/5703 公告，
                // 跳过 attach 无副作用。
                BridgeStore.log(id,"Handoff context superseded (no route or resynchronized); skip bootstrap attach (VW-866F)")
            }
            lastBootstrap=bootstrap
            val handoff=HandoffSupervisor()
            val sourceRef=HandoffSupervisor.ResourceRef(id+"-bt",1,link.linkEpoch)
            val targetRef=HandoffSupervisor.ResourceRef(id+"-airplay",1)
            val leaseRef=HandoffSupervisor.ResourceRef(id+"-network",1)
            // A session-local correlation token follows the chosen endpoint pipeline. Pair/AA still
            // verifies the actual peer; this token is not a claimed authenticated device identity.
            val peerCandidate=id
            handoff.arm(sourceRef,targetRef,peerCandidate,leaseRef,System.nanoTime()+150_000_000_000L,
                requiresTargetIap=false) // This wireless schema treats runtime iAP as optional.
            val cutoverTimer=timer.schedule({
                val snapshot=handoff.checkDeadline()
                if(snapshot.state==HandoffSupervisor.State.HANDOFF_FAILED)
                    failure(TransportException(TransportErrorCategory.HANDOFF_FAILED,TransportErrorCategory.HANDOFF_FAILED.name))
            },150000,TimeUnit.MILLISECONDS)
            r.own(AutoCloseable{cutoverTimer.cancel(false)})
            sourceFailure.set{error->
                val detached=handoff.snapshot.sourceDetached
                val eof=generateSequence(error){it.cause}.any{it is java.io.EOFException}
                if(detached||eof){
                    val snapshot=handoff.sourceDetach(sourceRef)
                    // Publish detachment before invalidating the handler: a concurrent
                    // consumer must not turn a stale identity callback into a fatal
                    // non-EOF source failure while the handoff is still in progress.
                    sourceIdentification?.invalidate()
                    if(snapshot.state==HandoffSupervisor.State.HANDOFF_FAILED)failure(error)
                    else {
                        if(!detached)BridgeStore.log(id,"Bluetooth source detached during explicit handoff; target readiness remains independent")
                        // VW-866F requires the Bluetooth link to stay up after the Wi-Fi iAP
                        // tunnel synchronizes: "Runtime iAP link synchronized; business handoff
                        // NOT verified; retain Bluetooth" (session 84a2f770). Releasing the
                        // BluetoothSocket here was followed ~3s later by the receiver closing
                        // the RTSP control connection (EOFException Truncated 0/2). Keep the
                        // socket owned by the session (closed at teardown); release only the
                        // iAP link streams.
                        r.release(link)
                    }
                }else failure(error)
            }
            pendingSourceEof.getAndSet(null)?.let{sourceFailure.get().invoke(it)}
            launch {
                fun checkSourceLink(){
                    check(sourceContextCurrent.get()&&link.generation==sourceBinding.generation&&
                        link.linkEpoch==sourceBinding.epoch){"Post-bootstrap iAP link changed"}
                    // poll owns terminal errors and preserves their cause (notably EOF,
                    // which the handoff supervisor may classify as source detachment).
                }
                try{while(isActive){
                    if(handoff.snapshot.sourceDetached)break
                    checkSourceLink()
                    val command=link.poll()
                    if(handoff.snapshot.sourceDetached)break
                    checkSourceLink()
                    command?.let{
                    val fields=it.fields
                    when{
                        sourceIdentification?.handle(it,link.generation,link.linkEpoch){message->BridgeStore.log(id,message)}==true->Unit
                        networkHandoff.handle(it,link.generation,link.linkEpoch)->Unit
                        fields!=null->BridgeStore.log(id,"Unsupported post-bootstrap Bluetooth iAP command "+it.id.toString(16))
                        // lingo 载荷不再是异常，也不丢弃：记录 id 与解析出的 lingo/command 后继续。
                        else->{val lingo=(it as IapCommand.Lingo).message;BridgeStore.log(id,"Post-bootstrap iAP lingo message id="+it.id.toString(16)+" lingo="+lingo.lingo+" command="+lingo.command.toString(16)+"; answer not implemented, recorded and continuing")}
                    }
                }}}
                catch(t:Exception){if(isActive&&!ended.get())sourceFailure.get().invoke(t)}
            }
            // v13 (2026-11-02): session b1fa1893 实测 - 866F 配对完成后自动重连，identification
            // generation(3) 与 handoff 上下文绑定 generation(1) 不一致，612 已判 superseded
            // 跳过 attach；但旧 route 选择只按 hasHandoffRoute 判 PIPELINE → prepareNetwork 触碰
            // 已 retired 上下文崩 "Network handoff context retired"（配对后连不上的根因之一）。
            // route 选择必须与上下文有效性一致：context 无效 → DIRECT 直连 + Bonjour，不再触碰 handoff。
            // v127：866F 上 PIPELINE 三次实测 3/3 死在 source-link-restart（a016e4ab 2.7s、
            // ef7cbfb8 5.3s、3f9238c2 2.8s）——一进 prepareNetwork 触碰 handoff 上下文，车机
            // 立刻重同步整条 iAP 链路。DIRECT 才是能走到 SETUP/RECORD 的那条路，默认关掉
            // pipeline；setprop carvex.handoff.pipeline=1 可回退旧行为。
            val pipelineOn=runCatching{
                val raw=System.getProperty("carvex.handoff.pipeline")?.trim()
                    ?:(Class.forName("android.os.SystemProperties")
                        .getMethod("get",String::class.java,String::class.java)
                        .invoke(null,"carvex.handoff.pipeline","0") as? String)?.trim()
                raw=="1"
            }.getOrElse{false}
            val contextValid=pipelineOn&&hasHandoffRoute&&link.generation==handoffGeneration&&link.linkEpoch==handoffEpoch
            val networkReady=if(contextValid){
                BridgeStore.log(id,"VW-866F route chosen: PIPELINE (handoff route active)")
                runner.prepareNetwork(bootstrap,networkHandoff){configuration->
                    phase(Stage.WIFI,45000){runner.openNetwork(configuration,::failure)}
                }
            }else{
                // 866F quirk：handoff 上下文已作废/未就绪。Wi-Fi 配置由 Identify 参数直接给出，
                // 走直连 + Bonjour 发现，不触碰已作废的 handoff 上下文。
                if(!pipelineOn&&hasHandoffRoute){
                    BridgeStore.log(id,"[carvex.handoff] pipeline skipped by v127 (3/3 died on source-link-restart); contextValidButUnused route=DIRECT gen="+link.generation+" epoch="+link.linkEpoch)
                }else{
                    BridgeStore.log(id,"866F quirk: handoff context unavailable (superseded/retired); direct network join + Bonjour discovery")
                }
                BridgeStore.log(id,"VW-866F route chosen: DIRECT (context superseded)")
                runner.prepareNetworkDirect(bootstrap){configuration->
                    phase(Stage.WIFI,45000){runner.openNetwork(configuration,::failure)}
                }
            }
            val network=networkReady.network
            bootstrap=networkReady.bootstrap
            lastBootstrap=bootstrap


            val air=runner.openSession(network,bootstrap,sourceBinding,VideoEncoder.supportedFps(),
                {sourceContextCurrent.get()&&!ended.get()&&!failed.isCompleted&&
                    link.linkEpoch==sourceBinding.epoch&&link.generation==sourceBinding.generation},
                controlPublication=networkReady.publication,
                bluetoothLink=link)
            activeAir=air
            // Publication precedes this check: disconnect either captures this
            // AirSession, or prevents its preparation after an earlier null snapshot.
            if(disconnecting)throw CancellationException("User disconnect before AirPlay preparation")
            musicAir.set(air)
            deliverMusic()
            air.screenOwnership={phone->synchronized(touchLock){
                if(ended.get()||touchClosed)return@synchronized false
                if(!phone&&pressed){
                    val cancel=MotionEvent.obtain(downTime,SystemClock.uptimeMillis(),MotionEvent.ACTION_CANCEL,lastX,lastY,0).apply{source=InputDevice.SOURCE_TOUCHSCREEN}
                    val accepted=try{hostTouch(cancel)}finally{cancel.recycle()}
                    if(!accepted)return@synchronized false
                    pressed=false
                }
                phoneHasScreen.set(phone)
                true
            }}
            air.requestKeyFrame={video?.requestIdr()?:false}
            // v16：媒体 SETUP 之前先把编码器冷启动的代价付掉（见 VideoEncoder.warmup）。
            // 这里同步执行，不额外起线程——它必须发生在 video SETUP 与 RECORD 之前，
            // 报酬是 phase(Stage.SETUP) 里创建编码器不再需要 60–110 ms。
            val screen=phase(Stage.PAIR,90000){air.prepare({
                if(!ended.get())BridgeStore.update(id){it.copy(stage=Stage.SETUP,detail=Stage.SETUP.title,error=null)}
            },{s->
                val ok=runCatching{
                    val frame=minOf(s.fps,60)
                    // 钩子不是协程体，取不到宿主 format（h.format 是 suspend）；传 null 让
                    // candidates() 按"硬件优先"自己挑，落到的就是 c2.qti.avc.encoder，
                    // 与正式路径选中的是同一个码器。
                    VideoEncoder.warmup(s.width,s.height,frame,nominalBitrate(s.width,s.height,frame),null)
                }.getOrDefault(false)
                BridgeStore.log(id,"Encoder pre-roll before media SETUP: display="+s.width+"x"+s.height+
                    " fps="+s.fps+" warmed="+ok)
            })}
            handoff.targetAttach(targetRef,peerCandidate)
            check(handoff.airplayReady(targetRef).committed)
            cutoverTimer.cancel(false)

            receiverAudio.set(air.receiverAudio)
            BridgeStore.update(id){it.copy(receiverAudioEntries=air.receiverAudio.size)}
            phase(Stage.SETUP,15000){
                val activeScreen=screen
                if(activeScreen==null){
                    // 车机 /info 没给可用显示：跳过视频流、画面源与视频参数下发（docs §9.8 的降级）。
                    // 音频编排不依赖屏幕尺寸，它被放在本块之后，所以这条会话仍然能当音频端用。
                    BridgeStore.log(id,"receiver announced no usable display: this session sets up no video stream or touch binding; audio setup follows later")
                    return@phase
                }
                val format=h.format(activeScreen.width,activeScreen.height)
                val queriedWidth=if(format?.containsKey("width")==true)format.getInt("width") else activeScreen.width
                val queriedHeight=if(format?.containsKey("height")==true)format.getInt("height") else activeScreen.height
                val proportional=queriedWidth>0&&queriedHeight>0&&activeScreen.width.toLong()*queriedHeight==activeScreen.height.toLong()*queriedWidth
                // 「同步宿主分辨率」：宿主（CarWith）给的建议尺寸比车机 display 大（实测 1720x860 对
                // 1354x666，像素多 64%），严格等比判据会把它当"异比例"丢掉，于是 CarWith 只能按车机
                // 尺寸二次排版。开关打开时接受 ≤2% 的比例偏差，直接按宿主的尺寸开画布与编码器。
                val hostRatioPct=if(queriedWidth>0&&queriedHeight>0)
                    kotlin.math.abs(activeScreen.width.toLong()*queriedHeight-activeScreen.height.toLong()*queriedWidth)
                        .toDouble()*100.0/(activeScreen.height.toLong()*queriedWidth).toDouble() else 100.0
                val hostTolerance=if(o.syncHostResolution)2.0 else 0.0
                val followHost=proportional||(o.syncHostResolution&&queriedWidth>0&&queriedHeight>0&&hostRatioPct<=hostTolerance)
                val hostWidth=if(followHost)queriedWidth else activeScreen.width
                val hostHeight=if(followHost)queriedHeight else activeScreen.height
                if(!followHost&&format?.containsKey("width")==true&&format.containsKey("height"))BridgeStore.log(id,"${"CarWith encode suggestion "}${queriedWidth}${"x"}${queriedHeight}${" has different aspect ratio from receiver "}${activeScreen.width}${"x"}${activeScreen.height}${"; using receiver dimensions"}")
                BridgeStore.log(id,"[carvex.video] followHostSize="+followHost+" enabled="+o.syncHostResolution+" suggestion="+queriedWidth+"x"+queriedHeight+
                    " receiver="+activeScreen.width+"x"+activeScreen.height+" deltaPct="+String.format(java.util.Locale.US,"%.2f",hostRatioPct)+
                    " host="+hostWidth+"x"+hostHeight)
                BridgeStore.log(id,"${"Video geometry: receiver="}${activeScreen.width}${"x"}${activeScreen.height}${" host="}${hostWidth}${"x"}${hostHeight}${" proportional="}${proportional}")
                val geometry=ProjectionGeometry(activeScreen.width,activeScreen.height,hostWidth,hostHeight,
                    if(followHost&&!proportional)hostTolerance else 0.0)
                projectionGeometry.set(geometry)
                // 帧率：接收端 maxFPS 与车机建议都只是上限，取较小者；编码器再夹一次。
                val receiverFps=activeScreen.fps
                val hostFpsHint=(format?.getInt("fps") ?: format?.getInt("maxFPS"))?.takeIf{it>0}
                val limit=minOf(receiverFps,hostFpsHint?:Int.MAX_VALUE)
                // 默认不干预：按车机协商值走（20008.2 证明 60fps/7.03Mbps 能跑 82/142 秒，值本身没问题）。
                // 真要压负载时用 carvex.video.fps / carvex.video.maxBitrate 手动指定。
                val fpsCap=System.getProperty("carvex.video.fps")?.trim()?.toIntOrNull()?.takeIf{it>0}
                val negotiatedFpsLimit=limit
                val fpsLimit=if(fpsCap!=null&&fpsCap<negotiatedFpsLimit)fpsCap else negotiatedFpsLimit
                val supported=VideoEncoder.supportedFps(format)
                val fps=requireNotNull(supported(hostWidth,hostHeight,fpsLimit)){"No supported initial FPS"}
                negotiatedFpsNow.set(fps)
                BridgeStore.log(id,"Video limits: receiverFPS="+receiverFps+" hostFpsHint="+hostFpsHint+
                    " negotiated="+negotiatedFpsLimit+" cap="+fpsCap+" chosen="+fps)
                // 码率：取双方候选里的**最高**；车机建议若基于更大的画布，先按像素比缩到实际编码尺寸。
                // 编码器的 bitrateRange 只用于夹取上限，永远不当候选值。
                val videoCeiling=VideoEncoder.supportedBitrate(format)?.last?.takeIf{it>0}
                val actualPixels=hostWidth.toLong()*hostHeight
                val hintWidth=format?.getInt("width")?.takeIf{it>0}
                val hintHeight=format?.getInt("height")?.takeIf{it>0}
                val hintPixels=if(hintWidth!=null&&hintHeight!=null)hintWidth.toLong()*hintHeight else actualPixels
                val hostHint=format?.takeIf{it.containsKey("bitrate")}?.getInt("bitrate")?.takeIf{it>0}
                val normalizedHint=hostHint?.let{raw->
                    if(hintPixels>0&&hintPixels!=actualPixels)(raw.toLong()*actualPixels/hintPixels).toInt() else raw
                }
                val nominal=nominalBitrate(hostWidth,hostHeight,fps)
                val candidates=listOfNotNull(normalizedHint,nominal)
                var bitrate=candidates.max()
                // v89（码流 10M 实验）：adb shell setprop carvex.video.targetBitrate <bps>
                // 显式指定目标码率，绕过 nominal/host-hint 候选计算（画质上限测试用）。
                // 走 SystemProperties 反射读（adb setprop 可达），与 BluetoothReadyGate 同一惯例；
                // 读失败按 0=不干预处理，不影响默认行为。编码器能力上限与既有 maxBitrate 压制仍然生效。
                // v89 引入的覆盖旋钮；v90(20104) 增补 Settings.Global 通道并置为首选——
                // 5.9 实测证明部分机型 adb setprop 对非标准属性名会被 SELinux 静默拒绝，
                // 而 `adb shell settings put global carvex_video_target_bitrate <bps>` 可靠可达，
                // 应用侧 Settings.Global.getString 无需任何权限。两个通道任一非 0 即生效。
                val targetOverride=runCatching{
                    val viaSettings=android.provider.Settings.Global.getString(
                        context.contentResolver,"carvex_video_target_bitrate")
                    if(!viaSettings.isNullOrBlank())viaSettings
                    else Class.forName("android.os.SystemProperties")
                        .getMethod("get",String::class.java,String::class.java)
                        .invoke(null,"carvex.video.targetBitrate","0") as String
                }.getOrDefault("0").trim().toIntOrNull() ?: 0
                if(targetOverride>0){
                    BridgeStore.log(id,"Video bitrate override carvex.video.targetBitrate="+targetOverride+
                        " (computed candidates max="+bitrate+", codecCeiling="+videoCeiling+")")
                    bitrate=targetOverride
                }
                bitrate=videoCeiling?.let{bitrate.coerceAtMost(it)} ?: bitrate
                // 同理默认不设上限（0 = 不干预）；需要压时用 carvex.video.maxBitrate 显式指定。
                val bitrateCap=System.getProperty("carvex.video.maxBitrate")?.trim()?.toIntOrNull() ?: 0
                if(bitrateCap>0&&bitrate>bitrateCap){
                    BridgeStore.log(id,"Video bitrate capped for receiver: requested="+bitrate+" cap="+bitrateCap)
                    bitrate=bitrateCap
                }
                bitrate=bitrate.coerceAtLeast(MIN_BITRATE)
                BridgeStore.log(id,"Video bitrate="+bitrate+" candidates="+candidates+
                    " (hostHint="+hostHint+" normalized="+normalizedHint+" nominal="+nominal+
                    " hintPixels="+hintPixels+" actualPixels="+actualPixels+" codecCeiling="+videoCeiling+")")
                // v124：IDR 间隔默认改 2s，但 hostFormat 里若有 "i-frame-interval" 会覆盖它。
                // 这一行是"最终到底几个 IDR/秒"的唯一证据，避免又出现改完看不见的局面。
                val iFrameHint=format?.getInt("i-frame-interval")?.takeIf{it>0}
                BridgeStore.log(id,"Video encoder I-frame interval="+(iFrameHint?.toString()?:"2")+
                    "s source="+(if(iFrameHint!=null)"host hint" else "v124 default")+
                    " profileHint="+(format?.getInt("profile")?:"none")+
                    " bpp="+String.format(java.util.Locale.US,"%.3f",bitrate.toDouble()/(hostWidth.toDouble()*hostHeight*fps)))
                val videoStartedAt=android.os.SystemClock.elapsedRealtime()
                fun makeEncoder(rate:Int)=VideoEncoder(hostWidth,hostHeight,rate,bitrate,format,r,{b,config,pts->air.send(b,config,pts)},{n->
                    val count=frames.incrementAndGet();bytes.addAndGet(n.toLong())
                    if(count==1L&&!ended.get()){
                        // [carvex.firstframe]：车机在 RECORD 后等首帧的容忍窗口只有几秒，这一行是
                        // "到底有没有帧 / 多久才出帧"的唯一直接证据。
                        BridgeStore.log(id,"[carvex.firstframe] first encoded frame bytes="+n+
                            " elapsedMs="+(android.os.SystemClock.elapsedRealtime()-videoStartedAt)+
                            " stage="+BridgeStore.state.value.stage)
                    }
                    if(count==1L&&!ended.get())BridgeStore.update(id){
                        if(it.stage==Stage.WAIT_FRAME)it.copy(stage=Stage.STREAMING,frames=count,bytes=bytes.get(),detail="首个视频帧已写入通道；车机画面、触摸和持续运行尚待实机确认") else it
                    }
                },::failure,{name,value->when(name){
                    "encoded"->encoded.addAndGet(value)
                    "dropped"->dropped.addAndGet(value)
                    "idr"->idr.addAndGet(value)
                    "bitrate-applied"->{
                        BridgeStore.update(id){it.copy(targetBitrate=value.toInt())}
                        BridgeStore.log(id,"Encoder bitrate parameter accepted="+value+"; actual output measured separately")
                    }
                    "bitrate-rejected"->BridgeStore.log(id,"Encoder rejected dynamic bitrate="+value+"; keeping current session")
                    "idr-rejected"->BridgeStore.log(id,"Encoder rejected sync-frame parameter; awaiting periodic IDR")
                    "queue-ms"->queueMs.updateAndGet{maxOf(it,value)}
                    "write-ms"->writeMs.updateAndGet{maxOf(it,value)}
                    // Logged once per session: one line proves the heartbeat runs, while a line per
                    // second of a still picture would bury everything else.
                    "idle-repeat"->if(idleRepeats.getAndIncrement()==0L)BridgeStore.log(id,"still picture: encoder has no output, resending the last frame every second to keep the media stream alive")
                    "idle-repeat-failed"->if(idleRepeatFailures.getAndIncrement()==0L)BridgeStore.log(id,"still-picture resend failed: the frame source cannot resubmit the current frame")
                    "front-surface-on"->BridgeStore.log(id,"encoder front surface established; it resends P frames for still pictures")
                    "front-surface-off"->BridgeStore.log(id,"encoder front surface not established; frame source feeds the encoder directly")
                    "front-surface-rejected"->BridgeStore.log(id,"device refused the encoder front surface; frame source feeds the encoder directly")
                    "front-surface-draw-failed"->BridgeStore.log(id,"drawing into the encoder front surface failed; stopped repeating the log")
                    else->VideoDiagnosticLog.message(name,value)?.let{BridgeStore.log(id,it)}
                }},stopSend={air.closeVideo()},
                    // Opt-in latency trade: the front surface is the only way a still CarWith picture
                    // gets a P frame, and it costs a blit per frame plus a few frames of latency.
                    // v119：宿主接管画面时强制启用 front surface。20142 的入站场（车机自己连我们）
                    // 全部停在车机 App-Connect 加载页，CarWith 画布静止 -> 编码器没有输出 -> 车机
                    // 在 RECORD 后约 2.4 s 关掉 RTSP（control-transport EOF）。front surface 是静止
                    // 画面回到编码器的唯一通道，这里不再让它做可选开关，代价是几帧延迟。
                    frontSurface=fromHost||o.frontSurface)
                val v=r.own(makeEncoder(fps));video=v
                BridgeStore.log(id,"${"AVC selected name="}${v.encoderName}${" hardware="}${v.hardwareAccelerated}${" size="}${hostWidth}${"x"}${hostHeight}${" fps="}${fps}${" bitrate="}${v.initialBitrate}")
                BridgeStore.update(id){it.copy(width=hostWidth,height=hostHeight,targetFps=fps,maxFps=fpsLimit,targetBitrate=v.initialBitrate)}
                v.start()
                // Observation only, once per session: ask the host what it offers and record the replies.
                // Neither answer changes local behaviour yet - they are here to be read off a real car.
                sessionScope.launch{
                    val opengl=h.invoke("use_carlife_opengl")
                    BridgeStore.log(id,"Host opengl reply keys="+(opengl?.keySet()?.sorted()?.joinToString(",")?:"null"))
                    val device=h.invoke("carlife_request_device_id")
                    device?.getString("device_id")?.let{BridgeStore.log(id,"Host device_id="+BridgeStore.redact(it))}
                }
                // v16：车机自己会画的时候不摆 splash。原来的 1.5 s 过渡把「surface 交给车机」
                // 推到了 RECORD 之后 1.6 s——而车机在 RECORD 后几十毫秒就判定这条流（20008.2
                // 的 45–65 ms 断链）。这里有宿主接手，首帧越早到越好，不需要本地过渡页。
                if(fromHost){
                    BridgeStore.log(id,"host owns the frame source: splash skipped so the first frame can follow RECORD immediately")
                }else{
                    val local=openLocalVideoContent(id,v.surface,hostWidth,hostHeight,fps)
                    if(local!=null){
                        local.show(LocalVideoPhase.SPLASH)
                        BridgeStore.log(id,"${"Splash page shown for "}${SPLASH_MILLIS}${"ms; hostExpected=false"}")
                        delay(SPLASH_MILLIS)
                        // No host takes the surface, so the app-owned page stays for the whole session.
                        r.own(local);local.show(LocalVideoPhase.SCREEN)
                        // 画面留在这里，触摸的落点也登记上：宿主没人接时事件会落到这张页面上。
                        localContentRef.set(local)
                        // This page repaints on request, which is exactly what keeps the media stream
                        // alive while it stays still - and it never needed a front surface for that.
                        v.repeatFrame={local.heartbeat()}
                    }else{
                        // Neither a host nor an app-owned display: nothing can ever produce a frame, so
                        // report the real reason now instead of waiting for the first-frame deadline.
                        error("本地画面不可用：无法创建私有虚拟屏，请查看日志中的 Local display unavailable")
                    }
                }
                if(fromHost){
                    // The host renders into whatever surface it is handed and never repaints on its own,
                    // so it renders into the encoder's front surface: that is the only way a still host
                    // picture gets back into the encoder.
                    BridgeStore.log(id,if(fromHost||o.frontSurface)"CarWith host owns the frame source; still pictures are resent via the encoder front surface" else "CarWith host owns the frame source; front surface disabled, so no P frames while still (latency first)")
                    h.surface(v.surface,hostWidth,hostHeight,o.dpi)
                }
                // Both paths own the encoder surface at this point, so both must advance the stage;
                // previously only the host path did, which left sessions without CarWith stuck on SETUP.
                // MediaCodec may emit the first frame synchronously from start().  If that
                // happens before this stage handoff, the frame callback has already counted it
                // while the state was still SETUP, so the old `frames == 0` guard left the UI in
                // SETUP/"connecting" forever even though the car was already showing video.
                // Publish the terminal state for that early frame here; later frames are handled
                // by the callback above while WAIT_FRAME is visible.
                BridgeStore.update(id){state ->
                    if(frames.get()==0L)state.copy(stage=Stage.WAIT_FRAME,detail="编码器已就绪，等待首个视频帧写入通道")
                    else state.copy(stage=Stage.STREAMING,detail="首个视频帧已写入通道；车机画面、触摸和持续运行尚待实机确认")
                }
                val encoderLock=Mutex()
                applyBitrate={requested->
                    sessionScope.launch(Dispatchers.IO){
                        encoderLock.lock()
                        try{
                            if(!ended.get()){
                                if(video?.setBitrate(requested)==true){bitrate=requested;BridgeStore.log(id,"Bitrate queued="+requested)}
                                else BridgeStore.log(id,"Bitrate not applied: encoder unavailable or unsupported")
                            }
                        }finally{encoderLock.unlock()}
                    }
                }
                var currentFps=fps
                val requestRevision=AtomicLong()
                applyDynamicFps={requested ->
                    val revision=requestRevision.incrementAndGet()
                    sessionScope.launch(Dispatchers.IO){
                        delay(500)
                        encoderLock.lock()
                        try{
                            if(revision!=requestRevision.get()||ended.get())return@launch
                            // 宿主声明了最大帧率时先夹到该上限，再交给编码器支持表。
                            val bounded=caps.maxFps?.let{minOf(requested,it)}?:requested
                            val target=supported(hostWidth,hostHeight,bounded.coerceIn(1,limit))
                            if(target==null||target==currentFps)return@launch
                            val encoder=video?:return@launch
                            if(encoder.setFrameRate(target)){
                                currentFps=target
                                BridgeStore.update(id){it.copy(targetFps=target)}
                                BridgeStore.log(id,"${"Dynamic FPS parameter applied="}${target}${"; existing Surface and CarWith session retained"}")
                            }else BridgeStore.log(id,"${"Dynamic FPS unsupported by encoder; keeping "}${currentFps}${" FPS and existing Surface"}")
                        }catch(t:kotlinx.coroutines.CancellationException){throw t}
                        catch(t:Exception){BridgeStore.log(id,"${"Dynamic FPS parameter failed; keeping "}${currentFps}${" FPS: "}"+(t.message?:t.javaClass.simpleName))}
                        finally{encoderLock.unlock()}
                    }
                }
                pendingHostFps.get().takeIf{it>0}?.let{applyDynamicFps?.invoke(it)}

            }
            // Existing prewarm/demand policy; this is not a recovered firmware scheduling rule.
            // 这一档要容纳音频 SETUP 的 RTSP 往返：控制连接允许等 60 s（S-0121），所以这里必须比它长，
            // 否则 phase 会先判失败、socket 的 60 s 永远用不上。代价是这个阶段真失败时也要等更久。
            phase(Stage.SETUP,70000){
                val completions=ConcurrentHashMap<Int,CompletableDeferred<Unit>>()
                fun requestAudio(category:Int,firstPcm:ByteArray,pcmFormat:PcmFormat,prime:Boolean=false):Boolean {
                    val ticket=if(prime)audioDemand.prime(category,pcmFormat)
                        else audioDemand.claim(category,firstPcm.size,pcmFormat)
                    if(ticket!=null){
                        BridgeStore.log(id,"Audio activation category=$category phase=queued prime=$prime firstPcmBytes="+
                            firstPcm.size+" monoNs="+System.nanoTime())
                        val completed=CompletableDeferred<Unit>()
                        completions[category]=completed
                        val initial=firstPcm.copyOf()
                        val capturedAt=ticket.capturedAtNs
                        sessionScope.launch(Dispatchers.IO){
                            val setupBegan=System.nanoTime()
                            var setupOutcome="incomplete"
                            BridgeStore.log(id,"Audio activation category=$category phase=begin monoNs=$setupBegan")
                            try{
                                val transport=air.createAudio(category,pcmFormat){pcm,format->audio.microphone(pcm,format)}
                                if(!audioDemand.install(ticket,transport,audio::attach)){
                                    setupOutcome="not-installed";return@launch
                                }
                                setupOutcome="installed"
                                // Do not replay a short prompt after a slow network negotiation.
                                if(initial.isNotEmpty()){
                                    if(System.nanoTime()-capturedAt<=100_000_000L)audio.receive(initial,category,pcmFormat)
                                    else BridgeStore.log(id,"${"Audio category="}${category}${" first PCM expired during SETUP; awaiting fresh source"}")
                                }
                                BridgeStore.update(id){it.copy(audioStatus="音频通道 ${audio.categories().sorted()} 已建立 · 编码/传输见日志 · 发声待实测")}
                            }catch(t:kotlinx.coroutines.CancellationException){setupOutcome="cancelled";throw t}
                            catch(t:Exception){
                                setupOutcome="failed:"+t.javaClass.simpleName
                                BridgeStore.log(id,"${"CarPlay audio category="}${category}${" unavailable; other streams retained: "}"+t.javaClass.simpleName+" "+(t.message?:""))
                                BridgeStore.update(id){it.copy(audioStatus="音频通道 ${audio.categories().sorted()}；分类 $category 未启用："+(t.message?:t.javaClass.simpleName))}
                            }finally{
                                audioDemand.failed(ticket);completed.complete(Unit)
                                BridgeStore.log(id,"Audio activation category=$category phase=end outcome=$setupOutcome elapsedMs="+
                                    (System.nanoTime()-setupBegan)/1_000_000)
                            }
                        }
                    }
                    return ticket!=null
                }
                // Retain the existing serialized prewarm order while testing SETUP field changes.
                val plan=air.bootstrapAudioPlan()
                BridgeStore.log(id,"Audio bootstrap plan="+plan.joinToString(","){
                    "cat="+it.route.category+" type="+it.route.type+"/"+it.route.purpose+" codec="+it.format.codec
                }.ifEmpty{"empty"})
                for(selection in plan){
                    val category=selection.route.category
                    requestAudio(category,byteArrayOf(),selection.format.decodedPcm,prime=true)
                    // 串行：等这一条 SETUP 完成（或失败/超时）再建下一条。
                    withTimeoutOrNull(6000){completions[category]?.await()}
                }
                startAudio.set{category,pcm,format->requestAudio(category,pcm,format)}
                startSpeech.set{requestAudio(3,byteArrayOf(),PcmFormat(24000,1),prime=true)}
                BridgeStore.update(id){it.copy(audioStatus="音频通道 ${audio.categories().sorted()} 已建立 · 发声待实测")}
            }
            // A receiver may legitimately expose only audio/control. In that mode no video
            // encoder exists and a first-frame watchdog would turn the documented downgrade into
            // a false session failure.
            val firstFrameDeadline=video?.let{timer.schedule({if(frames.get()==0L)failure(java.net.SocketTimeoutException("No video frame written"))},15000,TimeUnit.MILLISECONDS)}
            try{throw failed.await()}finally{firstFrameDeadline?.cancel(false)}
        } finally {
            ended.set(true)
            // v121 可观测性：走到 finally 却没有任何 failure = attempt 是被取消的（宿主解绑 / 进程重建 /
            // 外部 stop）。20144 现场（device-log (8)）有 5 场这样静默收场（7ccba5c0 19.4s、
            // 5f140c10 3ms、0661ac08 18.3s…），日志里一条原因都没有，违反"没有日志等于没有代码"。
            if(!failed.isCompleted){
                BridgeStore.log(id,"[carvex.endevent] attempt cancelled without failure; host unbind/process restart likely")
            }
            SessionWakeLock.release(id,"attempt ended")
            voiceToggle.close();startAudio.set(null);startSpeech.set(null);audioDemand.close();metrics.cancel(false);applyDynamicFps=null;applyBitrate=null;sendKey=null;carPlayAudioTestJob?.cancel();carPlayAudioTestJob=null;carWithAudioProbeJob?.cancel();carWithAudioProbeJob=null
            cleanup.close()
            withContext(NonCancellable){cleanup.awaitClosed()}
            if(termination===cleanup)termination=null
            if(host===h)host=null;if(audioBridge===audio)audioBridge=null;activeAir=null;navPush.set(null)
            BridgeStore.log(id,"session resources released")
        }
    }
    override fun startCarWithAudioProbe(){
        if(carWithAudioProbeJob?.isActive==true)return
        val id=BridgeStore.state.value.id
        if(BridgeStore.state.value.stage!=Stage.STREAMING){BridgeStore.log(id,"CarWith audio probe rejected: session is not streaming");return}
        val h=host?:run{BridgeStore.log(id,"CarWith audio probe rejected: host unavailable");return}
        while(audioProbeSamples.tryReceive().isSuccess){}
        carWithAudioProbeJob=scope.launch(Dispatchers.IO){
            var mediaPackets=0L;var mediaBytes=0L;var nonzeroPackets=0L;var format:String?=null
            val categories=linkedSetOf<Int>()
            try{
                BridgeStore.update(id){it.copy(carWithAudioProbeRunning=true,carWithAudioProbeStatus="等待真实媒体 PCM 10 秒 · 请在手机播放音乐")}
                h.selectCarLifePlusAudio()
                val success=withTimeoutOrNull(10_000){
                    while(true){
                        val sample=audioProbeSamples.receive();categories+=sample.category
                        if(sample.category==1){
                            mediaPackets++;mediaBytes+=sample.bytes;if(sample.nonzero)nonzeroPackets++
                            format="${sample.rate}/${sample.channels}/PCM16"
                            if(mediaPackets>=10&&nonzeroPackets>0)return@withTimeoutOrNull true
                        }
                    }
                }==true
                if(success){
                    val message="已收到 CarWith 媒体 PCM：$format · $mediaPackets 包 · $mediaBytes 字节 · 非零 $nonzeroPackets 包"
                    BridgeStore.log(id,"${"CarWith audio probe success format="}${format}${" packets="}${mediaPackets}${" bytes="}${mediaBytes}${" nonzero="}${nonzeroPackets}${" categories="}${categories.joinToString()}")
                    BridgeStore.update(id){it.copy(carWithAudioProbeStatus=message)}
                }else{
                    val message="未收到可用媒体 PCM · 已见分类 "+(categories.joinToString().ifEmpty{"无"})
                    BridgeStore.log(id,"${"CarWith audio probe timeout mediaPackets="}${mediaPackets}${" bytes="}${mediaBytes}${" nonzero="}${nonzeroPackets}${" categories="}${categories.joinToString()}")
                    BridgeStore.update(id){it.copy(carWithAudioProbeStatus=message)}
                }
            }catch(t:CancellationException){throw t}
            catch(t:Exception){BridgeStore.log(id,"${"CarWith audio probe failed: "}${t.javaClass.simpleName}${" "}${t.message?:""}");BridgeStore.update(id){it.copy(carWithAudioProbeStatus="测试失败："+(t.message?:t.javaClass.simpleName))}}
            finally{BridgeStore.update(id){it.copy(carWithAudioProbeRunning=false)}}
        }
    }
    override fun pushNavigation(road:String?,remainMeters:Int?,toManeuverMeters:Int?,maneuverType:Int?,state:Int?,distanceUnits:Int?){
        val push=navPush.get()
        if(push==null){BridgeStore.log(BridgeStore.state.value.id,"[carvex.nav] push ignored: no active session");return}
        push(NavigationSnapshot(road,remainMeters,toManeuverMeters,maneuverType,state,distanceUnits))
    }
    override fun toggleCarPlayAudioTest(){
        val current=carPlayAudioTestJob
        if(current?.isActive==true){current.cancel();return}
        val id=BridgeStore.state.value.id
        if(BridgeStore.state.value.stage!=Stage.STREAMING){BridgeStore.log(id,"CarPlay audio test rejected: session is not streaming");return}
        val air=activeAir?:run{BridgeStore.log(id,"CarPlay audio test rejected: AirPlay session unavailable");return}
        carPlayAudioTestJob=scope.launch(Dispatchers.IO){
            var direct:NegotiatedAudioTransport?=null
            try{
                BridgeStore.update(id){it.copy(carPlayAudioTestRunning=true,carPlayAudioTestStatus="正在建立独立 CarPlay 测试音")}
                val bridge=audioBridge
                val existing=bridge?.testFormat(1)
                val format=existing?:run{direct=air.createAudio(1,PcmFormat(48000,2),null);requireNotNull(direct).formats.getValue(1)}
                val frames=(format.rate/50).coerceAtLeast(1);var sample=0L
                BridgeStore.log(id,"CarPlay audio test begin route="+(if(existing!=null)"active-media"else "independent-media")+"${" PCM="}${format.rate}${"/"}${format.channels}${" left=440Hz right=660Hz"}")
                BridgeStore.update(id){it.copy(carPlayAudioTestStatus="发送左右声道测试音 6 秒 · 左 440 Hz / 右 660 Hz")}
                repeat(300){chunk->
                    currentCoroutineContext().ensureActive()
                    val out=ByteBuffer.allocate(frames*format.channels*2).order(ByteOrder.LITTLE_ENDIAN)
                    repeat(frames){index->
                        val pos=sample+index;val edge=minOf((chunk+1)/10.0,(300-chunk)/10.0,1.0)
                        val left=(sin(2*PI*440.0*pos/format.rate)*3600*edge).toInt().toShort();val right=(sin(2*PI*660.0*pos/format.rate)*3600*edge).toInt().toShort()
                        if(format.channels==1)out.putShort(((left.toInt()+right.toInt())/2).toShort())else{out.putShort(left);out.putShort(right)}
                    }
                    val sent=if(direct!=null){direct!!.send(1,out.array(),format);true}else bridge?.sendTest(1,out.array(),format)==true
                    check(sent){"Media audio transport unavailable"};sample+=frames;delay(20)
                }
                delay(300);BridgeStore.log(id,"${"CarPlay audio test source complete chunks=300 samples="}${sample}${"; audible confirmation pending"}")
                BridgeStore.update(id){it.copy(carPlayAudioTestStatus="测试数据已发送 · 请确认车机是否听到左右声道")}
            }catch(t:CancellationException){BridgeStore.update(id){it.copy(carPlayAudioTestStatus="测试音已停止")};throw t}
            catch(t:Exception){BridgeStore.log(id,"${"CarPlay audio test failed: "}${t.javaClass.simpleName}${" "}${t.message?:""}");BridgeStore.update(id){it.copy(carPlayAudioTestStatus="测试失败："+(t.message?:t.javaClass.simpleName))}}
            finally{direct?.close();BridgeStore.update(id){it.copy(carPlayAudioTestRunning=false)}}
        }
    }
    override suspend fun disconnect(){
        if(disconnecting)return
        disconnecting=true
        val id=BridgeStore.state.value.id
        val stoppedJob=job;val stoppedCleanup=termination
        val normalStop=stoppedCleanup?.beginNormalStop()==true
        val stoppedAir=activeAir
        BridgeStore.log(id,"User disconnect; whole-session stop requested before local cleanup")
        try{
            // Socket/codec cleanup must not block the UI; cancellation cannot skip cleanup.
            withContext(NonCancellable+Dispatchers.IO){
                try{
                    if(normalStop)stoppedAir?.stopNormally()
                }finally{
                    stoppedJob?.cancel()
                    stoppedCleanup?.finishNormalStop()
                    stoppedJob?.join()
                    stoppedCleanup?.awaitClosed()
                }
            }
            BridgeStore.idle()
        }finally{
            // Keep the start guard until cancellation and resource teardown complete.
            if(stoppedJob!=null&&!stoppedJob.isCompleted)stoppedJob.invokeOnCompletion{disconnecting=false}
            else disconnecting=false
        }
    }
    /** 手动模拟一个 CarWith 键码：与 CarPlay 映射走同一条发送路径，一次完整短按。 */
    override fun triggerCarWithKey(code:Int) {
        scope.launch(Dispatchers.IO){
            val sender=sendKey?:return@launch
            runCatching{sender(code,true);sender(code,false)}
        }
    }
    /** Integration boundary for a real established downstream audio stream, never a fake readiness flag. */
    /** Host actions whose inputs do not exist on our side yet. The entry points live here so a future
     *  status source can use them; nothing invents a value today, because a wrong "driving" flag would
     *  put the host into its restricted UI mode. */
    suspend fun notifyDrivingStatus(driving:Boolean):Boolean{
        val host=host?:return false
        return host.invoke("carlife_other_notify_driving_status"){
            it.putExtra("params",org.json.JSONObject().put("driving_status",driving.toString()).toString())}!=null
    }
    suspend fun notifyVehicleChannel(channel:String):Boolean{
        val host=host?:return false
        return host.invoke("carlife_notify_vehicle_channel"){
            it.putExtra("params",org.json.JSONObject().put("vehicle_channel",channel).toString())}!=null
    }
    suspend fun attachAudioTransport(transport:NegotiatedAudioTransport){
        val audio=audioBridge
        if(audio==null){runCatching{transport.close()};error("No active audio session")}
        audio.attach(transport)
    }
    suspend fun deliverMicrophone(pcm:ByteArray,format:PcmFormat):Boolean=audioBridge?.microphone(pcm,format)?:false
    override fun setVideoBitrate(value:Int){
        require(value>0)
        applyBitrate?.invoke(value)?:BridgeStore.log(BridgeStore.state.value.id,"Bitrate saved for next connection")
    }
    override fun close(){applyBitrate=null;applyDynamicFps=null;carPlayAudioTestJob?.cancel();carWithAudioProbeJob?.cancel();job?.cancel();termination?.forceClose();activeAir=null;audioBridge=null;scope.cancel();timer.shutdownNow()}
}
