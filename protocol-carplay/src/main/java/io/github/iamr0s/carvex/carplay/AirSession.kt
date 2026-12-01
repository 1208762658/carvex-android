package io.github.iamr0s.carvex.carplay
import io.github.iamr0s.carvex.sessioncore.*
import android.content.Context
import android.net.*
import android.os.Build
import io.github.iamr0s.carvex.carplay.core.*
import io.github.iamr0s.carvex.carplay.core.RtspClient.StatusException
import io.github.iamr0s.carvex.pcm.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import java.net.*
import java.io.*
import java.nio.*

data class Screen(val width:Int,val height:Int,val fps:Int,val uuid:String?,val touchId:String?,val touch:HidTouch?)
class AirSession(private val context:Context,private val path:NetworkPath,private val bootstrap:WifiBootstrap,
    private val options:Options,private val resources:Resources,private val log:(String)->Unit,
    private val input:(TouchSample)->Boolean,
    /** CarPlay 按键（HID usage）的按下/松开：prefix 是页面（media/keyboard），交由上层按协议映射。 */
    private val carPlayKey:(String,Int,Boolean)->Boolean,
    private val failure:(Throwable)->Unit,
    private val runtimeChanged:(RuntimeIapState)->Unit={},
    /** Car receiver-side requests that need a local reaction (界面切换/日夜/焦点). Defaults keep the
     *  session usable when a caller does not implement them. */
    private val uiRequest:(String)->Boolean={false},
    private val nightMode:(Int)->Unit={},
    private val focusOffer:()->Unit={},
    /** Car voice request: the raw action text, interpreted by the caller because its value set is not
     *  documented. Reports whether anything acted on it, which decides 200 vs 501. */
    private val voice:(String)->Boolean={false},
    /** Said at most once per session when the system refuses to pin a socket to the car network
     *  (VPN lockdown, WLAN restrictions). See [Bootstrap.bind]. */
    private val warn:(String)->Unit={},
    /** 本机可编的 (宽,高,上限)→实际帧率 查询，用于 display 能力过滤。
     *  注入而不是直接调用 VideoEncoder：编码器属于上层的会话编排层（:session），
     *  而本类在分层上位于它**下面**（:protocol-carplay）。直接引用会形成环。 */
    private val localFps:(Int,Int,Int)->Int?={_,_,_->null},
    private val securityBinding:SecurityBinding,
    private val sourceContextCurrent:()->Boolean,
    /** Selected internally for this peer; not inferred from physical transport. */
    private val setupInputProvider:SetupInputProvider?=null,
    private val pairedCapabilityGate:Boolean?=null,
    controlPublication:CarPlayControlPublication?=null,
    /** VW-866F (2026-11-03, v14.7): the BLUETOOTH iAP2 link stays up while the wireless
     *  iAP2 tunnel runs ("Runtime iAP link synchronized; business handoff NOT verified;
     *  retain Bluetooth"). WWDC17 717: "iAP2 is also still connected over Bluetooth.
     *  Then iPhone sends a disabled Bluetooth command and the head unit must disconnect
     *  all Bluetooth connections to this device." - the disabled-Bluetooth command
     *  (0x4e0b) belongs on the BLUETOOTH iAP2 link, which we never used across v8..v14.6
     *  (v14.4 sent it on the wireless tunnel; 866F silently accepted, no action). */
    private val bluetoothLink:IapLink?=null) {
    private val network=path.network
    @Volatile private var address=Bootstrap.address(path.properties,bootstrap.address)
    /** Current endpoint candidates also constrain timing/invitation peers. The
     * publication may already be listening on this attempt's selected Network. */
    @Volatile private var acceptablePeers:Set<java.net.InetAddress> =bootstrap.endpoint?.addresses.orEmpty().mapNotNull{runCatching{Bootstrap.address(path.properties,it)}.getOrNull()}.toSet()+address
    private val bindingRefused=java.util.concurrent.atomic.AtomicBoolean(false)
    /** Report once; permission refusal continues with a selected Wi-Fi source address. */
    private fun pinningRefused(t:SocketException){
        if(!bindingRefused.compareAndSet(false,true))return
        val message="Selected CarPlay network mark denied; continuing with selected Wi-Fi source binding. Actual routing pending: "+t.message
        log(message);warn(message)
    }
    /** 控制面读超时：固件对 AirPlay 控制消息的发送超时默认 60 s（`APSenderSessionMessageSendTimeout`，`S-0121`），
     *  teardown 另按 50 s 封顶（`S-0122`）；这里用 60 s 覆盖两者——TEARDOWN 也走这条连接。
     *  注意外层 phase 的上限仍然先起作用：Stage.SETUP 是 15 s，落在里面的请求实际由 phase 判失败。 */
    private val controlReadTimeoutMs=60_000
    private fun connectedSocket(peer:InetAddress,port:Int,readTimeoutMs:Int=10_000):Socket=Bootstrap.socket(network,peer,port,
        resources,options.bindNetwork,::pinningRefused,
        fallbackLocal={NetworkAddressCandidates.sourceFor(path.properties.linkAddresses.map{
            Bootstrap.address(path.properties,requireNotNull(it.address.hostAddress))},peer)},
        readTimeoutMs=readTimeoutMs)
    @Volatile private var client:RtspClient?=null
    @Volatile private var stopping=false
    @Volatile private var localMediaAddress:InetAddress?=null
    @Volatile private var screen:Screen?=null
    /** Owns teardown even if preparation fails before a video encoder exists. */
    @Volatile private var setupLifecycle:AirPlaySetupSession?=null
    /** 本次会话的连接 URL（`rtsp://<host>/<u64>`）：SETUP/RECORD/TEARDOWN/音频 SETUP 共用。 */
    @Volatile private var connectionPath:String?=null
    @Volatile var receiverAudio:List<AudioCapabilities.Entry> = emptyList();private set
    private var receiverAudioLatencies:List<AudioLatencyCapabilities.Entry> = emptyList()
    @Volatile var requestKeyFrame:(()->Boolean)?=null
    @Volatile var screenOwnership:((Boolean)->Boolean)?=null
    private val commandLock=Any()
    private val events=SessionEventGate(securityBinding){!stopping&&sourceContextCurrent()}
    private val hidKeys=HidKeyRegistry()
    private val controlSiri=SiriRequests{voice(it.toString())}
    private val eventSiri=SiriRequests(allowMissingCSeq=true){voice(it.toString())}
    private val screenModes=ScreenResourceModes()
    /** Main audio ownership has to be settled before a main stream exists; see [MainAudioOwnership]. */
    private val audioOwnership=MainAudioOwnership(log){phone->
        val control=client?:throw IllegalStateException("Main audio ownership needs a control session")
        val notification=synchronized(commandLock){screenModes.audio(phone);modes()}
        try{control.plist("POST","/command",notification);true}
        catch(t:Throwable){synchronized(commandLock){screenModes.audio(!phone)};throw t}
    }
    private val modeOutput=Channel<Map<String,Any?>>(16)
    private var shared:ByteArray?=null
    private var mfi:AccessoryAuth.Mfi?=null
    private val streamId=Crypto.random.nextLong().and(Long.MAX_VALUE).coerceAtLeast(1)
    private var video:Socket?=null
    // This observer has its own short state lock; polling never waits for the video monitor.
    private val videoDiagnostics=VideoSendDiagnostics(log=log,
        extraThreads={listOfNotNull(client?.diagnosticReaderThread())})
    /** `/info.hidDevices[].uuid` 里登记过的设备；SETUP 之后逐个武装（第 10 章 §2.6）。 */
    private val hidArmUuids=java.util.Collections.synchronizedList(mutableListOf<String>())
    /** HID 报告计数：用来在本次会话的第一条报告上留一条"通道已通"的痕迹。 */
    private val hidReportsSeen=java.util.concurrent.atomic.AtomicLong()
    /** 只记一次的日志键：触摸/未知设备报告很频繁，每次都记会把真正有用的行冲掉。 */
    private val hidLogSeen=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val iapEventSeen=java.util.concurrent.atomic.AtomicInteger(0)
    private fun logOnce(key:String,message:String){if(hidLogSeen.add(key))log(message)}
    /** 逐帧心跳类日志默认不落盘（见 core/LogGate）；carvex.log.quiet=0 可恢复。 */
    private fun logVerbose(message:String){
        if(io.github.iamr0s.carvex.carplay.core.LogGate.dropPerFrame(message))return
        log(message)
    }
    /** 未知设备的"内容组合"（uuid+长度+末字节）去重集：与 logOnce 的键同源，但用于放行
     *  同一个设备的**不同**报告。没有它，首见去重会把 03→00→04→00 这一串全吞掉，
     *  而"按键不来"要看的就是这串变化。 */
    private val hidUnknownObserved=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var videoCounter=0L
    private var lastVideoMonoUs:Long?=null
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val mainAudioUsers=java.util.concurrent.atomic.AtomicInteger(0)
    private val audioOwnershipLock=Mutex()
    private val audioSetupLock=Mutex()
    /** 本地按 (type, audioType) 查找；不代表对端允许同 type 的不同用途并发。 */
    private val audioStreams=AudioStreamLifecycle()
    /** 心跳用：按 category 记已建好的发送端，读它的包数与最后一包时刻。 */
    private val audioTransports=java.util.concurrent.ConcurrentHashMap<Int,NegotiatedAudioTransport>()
    @Volatile private var videoFrames=0L
    @Volatile private var lastVideoNanos=0L
    /** v163：车机点自己的"返回原生系统"图标时，会通过 RTSP 发 `requestUI` 且**不带 url**。
     *  那不是在请求某个 App 界面，而是"请停止向我发送投射画面"。iPhone 的做法是回 200、
     *  停发 UI 视频、但保留 iAP2/AirPlay 会话与音频通道——所以切回快、音频不断。
     *  这里照做：置一个带截止时间的视频闸门，只丢 `config=false` 的帧，
     *  keepAlive 与 config 帧照发（不丢 keepalive 就不会被判流丢失）。
     *  闸门必须有自动到期，否则车机若不切、我们又不恢复，就变成永久黑屏。 */
    @Volatile private var videoHold=false
    @Volatile private var videoHoldUntil=0L
    @Volatile private var videoHoldDropped=0L
    fun holdVideo(ms:Long,reason:String){
        videoHold=true;videoHoldUntil=System.currentTimeMillis()+ms;videoHoldDropped=0L
        log("carvex.ui video hold "+ms+"ms reason="+reason)
    }
    fun releaseVideo(reason:String){
        if(!videoHold)return
        videoHold=false
        log("carvex.ui video resumed reason="+reason+" dropped="+videoHoldDropped)
    }
    /** Local recovery policy: remember explicit navigation SETUP refusals for this session only. */
    private val rejectedPromptRoutes=java.util.concurrent.ConcurrentHashMap.newKeySet<CarPlayAudioPlan.Route>()
    /** 每条流响应里的 streamID，仅用于诊断；固件音频关闭路径不把它写入 TEARDOWN。 */
    private val audioStreamIds=java.util.concurrent.ConcurrentHashMap<String,Long>()
    private fun audioKey(type:Int,purpose:String)="$type/$purpose"
    private val runtimeOutput=Channel<ByteArray>(64)
    /** type=130 专用流；建立后手机→车机的 iAP2 字节改走这条 TCP（第 13 章 §2.6b）。 */
    @Volatile private var tunnel:IapTunnel?=null
    /** SETUP 响应里返回的 streamID：专用 RCS 消费者的登记身份；type130 关闭路径尚未闭合。 */
    @Volatile private var tunnelStreamId:Long?=null
    /** 麦克风 type100 响应的 streamID（可缺），仅保留诊断值。 */
    @Volatile private var micStreamId:Long?=null
    private fun micTeardownDescriptor():Map<String,Any?> = AudioTeardownDescriptor.forType(100)
    @Volatile private var runtimeCapabilities=CapabilityRegistry()
    /** v98：观测点——每条 5001 更新若携带 0x1a 封面引用则记日志（值变化时才记，防刷屏），
     *  用于验证"引用随状态持续在场"。 */
    @Volatile private var lastLoggedArtworkRef:Byte?=null
    private val nowPlayingPublisher=NowPlayingPublisher{fields->
        val ref=runCatching{fields.firstOrNull{it.first==0}?.second?.let{IapWire.parseFieldList(it)}
            ?.ordered?.firstOrNull{it.first==0x1a}?.second?.getOrNull(0)}.getOrNull()
        if(ref!=null&&ref!=lastLoggedArtworkRef){
            lastLoggedArtworkRef=ref
            log("[carvex.np] 5001 update carries artworkRef="+(ref.toInt() and 0xff))
        }
        runtime.send(NowPlayingUpdate.ID,fields)
    }
    /** v96(20110)：固件反汇编结论（accessoryd）——封面事件处理器（sub-feature 0xc9，
     *  _iap2_nowPlaying_mediaItemArtworkUpdateHandler@0x100145e70）入口有订阅闸门
     *  __isSubscribingForMediaItemAttribute@0x1000815ac：检查本端点订阅列表里是否有
     *  属性 0x1a（MediaItemArtworkFileTransferIdentifier），未订阅直接 bail（cbz→出口），
     *  根本走不到 findTransferEntry/建条目路径。订阅列表由 __startNowPlayingUpdatesHandler
     *  （入站 0x5000 处理器，带 addSubscribers block）解析手机发来的 5000 参数表后写入。
     *  我们从未发过自己的 5000 → 永远未订阅 → 传输再完美也不渲染（6.4 日志全吻合：
     *  元数据通=属性事件 0xc8 无闸门；传输 340/340 全绿=文件层无关；无车机拉取、
     *  无幽灵条目=创建路径从未执行）。车机订阅 group0 实测含 0x1a（6.4 日志
     *  NowPlaying subscribe group0=…,0x1a,…），我们 5001 的封面引用参数一直在发，
     *  唯一缺口就是自家 5000。修法：收到车机 5000 后把同一份参数表镜像回发
     *  （每个链接纪元一次；车机 addSubscribers 幂等，避免 5000 往复放大）。 */
    private fun sendOwnNowPlayingSubscribe(fields:IapFields){
        // v97(20118)：去掉"每纪元一次"去重。6.5 日志实证：车机的 5000/5002 订阅周期
        // 全部发生在 v96 镜像到达之前（09:49:02-03 三连 vs 镜像 09:49:08）——特性启动
        // 回调（addSubscribers→trigger 封面发布）跑的时候闸门还关着；之后 HMI 停在
        // 媒体页，车机不再发 5000，补发永远等不到。改为每收到一条 5000 就镜像一次。
        // 同日志实证镜像不引发车机 5000 回环（镜像后普查 5000 计数不再增长）。
        val ok=runCatching{runtime.send(NowPlayingUpdate.START,fields.ordered)}.getOrElse{
            log("[carvex.np] own 0x5000 subscribe send failed: "+(it.message?:it.javaClass.simpleName));false
        }
        log("[carvex.np] own 0x5000 subscribe mirrored groups="+fields.ordered.size+
            " attrsGate=0x1a result="+ok+" tx="+fields.ordered.joinToString("|"){
                String.format("%02x:",it.first)+it.second.joinToString(""){b->String.format("%02x",b)} })
    }
    private fun emitRuntime(bytes:ByteArray):Boolean{
        if(stopping||!options.experiment)return false
        tunnel?.let{return it.send(bytes)}
        return runtimeOutput.trySend(bytes).isSuccess
    }
    /** v133：iAP 重同步是否已落表。RECORD 后车机必做一次 65535 重同步，
     *  若这期间我们把音频 SETUP 塞进同一条控制通道，车机会先花 1.2 秒处理音频，
     *  把 SYN 的应答拖到 RECORD+1.5 秒（20157 87f1668d 就在 36.002 被关）。 */
    @Volatile private var iapReadyForMedia=false
    private val runtime:RuntimeIap=RuntimeIap({emitRuntime(it)},log,{state->
        log("Runtime iAP state="+state)
        iapReadyForMedia=state==RuntimeIapState.LINK_READY||state==RuntimeIapState.AUTHENTICATING||
            state==RuntimeIapState.CONTROL_READY
        if(state in setOf(RuntimeIapState.SYNCHRONIZING,RuntimeIapState.DEGRADED,RuntimeIapState.CLOSED))runtimeCapabilities=CapabilityRegistry()
        nowPlayingPublisher.linkReady(state==RuntimeIapState.CONTROL_READY)
        runtimeChanged(state)
    },message={command->
        // v97(20118)：拉取响应——入站 5001 的 group0/0x1a（u8）＝车机分配的封面传输号，
        // 收到即按该报号送当前封面（固件拉取架构：车机建槽→发引用→等文件）。
        if(command.id==NowPlayingUpdate.ID){
            // v102(20124)：入站 5001 全量原文（此前只有"无报号"一行，车机若以 5001
            // 形态报号（Path B 响应消息 id 未钉死）将完全不可见）。入站 5001 极罕见，
            // 无刷屏风险。
            val rawFields=command.fields
            if(rawFields!=null)log("[carvex.np] inbound 0x5001 raw="+rawFields.ordered.joinToString("|"){
                String.format("%02x:",it.first)+it.second.joinToString(""){b->String.format("%02x",b)} })
            val ref=runCatching{command.fields?.ordered?.filter{it.first==0}
                ?.mapNotNull{runCatching{IapWire.parseFieldList(it.second)}.getOrNull()}
                ?.firstOrNull()?.ordered?.firstOrNull{it.first==0x1a}?.second}.getOrNull()
            if(ref!=null&&ref.size==1)serveArtworkPull(ref[0])
            else log("[carvex.np] inbound 5001 seen (no single-byte 0x1a reference); ignored")
        }
        if(command.id in setOf(NowPlayingUpdate.START,NowPlayingUpdate.STOP,0x5003)&&
            runtimeCapabilities.sentByAccessory.any{it.value==command.id}&&
            runtimeCapabilities.receivedByAccessory.any{it.value==NowPlayingUpdate.ID}){
            if(command.id==0x5003){
                val infoFields=requireNotNull(command.fields)
                nowPlayingPublisher.setInfo(infoFields)
                // v102(20124)：同款报号检测兜底——Path B（mediaItemArtworkUpdateHandler
                // 0x100145e70）也构造带 AddU8Param(0x1a,carId) 的响应消息，其消息 id 未在
                // 反汇编中钉死（5000/5001/5003 皆可能）。命中即接线，serveArtworkPull
                // 自带单飞与缓存守卫，误触发无副作用。
                val ann=infoFields.ordered.filter{it.first==0}.mapNotNull{runCatching{
                    IapWire.parseFieldList(it.second)}.getOrNull()}.firstOrNull()?.ordered
                    ?.firstOrNull{(it.first==0x1a)&&it.second.size==1}
                val carId3=ann?.second?.getOrNull(0)
                if(carId3!=null){
                    log("[carvex.np] car 0x5003 carries artwork announce carId="+
                        (carId3.toInt() and 0xff)+" -> serve pull")
                    serveArtworkPull(carId3)
                }
            }
            else{
                val subscribeFields=requireNotNull(command.fields)
                if(command.id==NowPlayingUpdate.START){
                    // 866F 只订阅它自己列出来的子项；把它们逐组打出来，才能对齐封面参数编号。
                    val g0=subscribeFields.ordered.filter{it.first==0}.mapNotNull{runCatching{
                        IapWire.parseFieldList(it.second)}.getOrNull()}.firstOrNull()?.ordered?.map{it.first}
                    val g1=subscribeFields.ordered.filter{it.first==1}.mapNotNull{runCatching{
                        IapWire.parseFieldList(it.second)}.getOrNull()}.firstOrNull()?.ordered?.map{it.first}
                    val g2=subscribeFields.ordered.filter{it.first==2}.mapNotNull{runCatching{
                        IapWire.parseFieldList(it.second)}.getOrNull()}.firstOrNull()?.ordered?.map{it.first}
                    log("NowPlaying subscribe raw="+subscribeFields.ordered.joinToString("|"){
                        String.format("%02x:",it.first)+it.second.joinToString(""){b->String.format("%02x",b)} })
                    log("NowPlaying subscribe group0="+g0?.joinToString(","){String.format("0x%02x",it)})
                    log("NowPlaying subscribe group1="+g1?.joinToString(","){String.format("0x%02x",it)})
                    log("NowPlaying subscribe group2="+g2?.joinToString(","){String.format("0x%02x",it)})
                    // v102(20124)：Path A 报号检测。固件响应构造器（0x10014a53c）把车机分配
                    // 的封面号以 AddU8Param(msg, group0, 0x1a, carId) 塞进对 5000 的响应——
                    // 编码为 group0 内 0005 001a XX（带 1 字节载荷）。车机周期性订阅自身的
                    // 0x1a 是 void（0004 001a），size==1 过滤即可区分。v97 只挂了 5001 路，
                    // 这是真盲区。同时兜底扫顶层 0x1a u8。命中即自动接线 serveArtworkPull。
                    val annG0=subscribeFields.ordered.filter{it.first==0}.mapNotNull{runCatching{
                        IapWire.parseFieldList(it.second)}.getOrNull()}.firstOrNull()?.ordered
                        ?.firstOrNull{(it.first==0x1a)&&it.second.size==1}
                    val annTop=subscribeFields.ordered.firstOrNull{(it.first==0x1a)&&it.second.size==1}
                    val carId=annG0?.second?.getOrNull(0)?:annTop?.second?.getOrNull(0)
                    if(carId!=null){
                        log("[carvex.np] car 0x5000 carries artwork announce carId="+
                            (carId.toInt() and 0xff)+" inGroup0="+(annG0!=null)+" -> serve pull")
                        serveArtworkPull(carId)
                    }
                }
                nowPlayingPublisher.command(command.id,subscribeFields)
                if(command.id==NowPlayingUpdate.START){
                    // VW-866F v14.2 (2026-11-02): v14 sent 0x4e0d immediately at CONTROL_READY;
                    // 866F skipped the consent UI but still closed RTSP at +7.5s (5device-log
                    // (1).txt session 1cfe757e): it accepts WirelessCarPlayUpdate (0x4e0d) yet
                    // then waits for the transport channel id (0x4e0e, declared in its runtime
                    // receiverCanReceive) which has never been sent on the RTSP tunnel. Send
                    // both AFTER the query batch (NowPlaying 0x5000 is the last query 866F
                    // pushes), mimicking iOS order: queries answered -> confirm available
                    // (0x4e0d) -> transport channel (0x4e0e). v13 consent responses preserved.
                    val ok1=runtime.send(0x4e0d,listOf(0 to byteArrayOf(1)))
                    val identityId=PairStore(context).identity().id
                    val fields4e0e=buildList{
                        add(0 to IapWire.cstring(options.phoneMac))
                        if(identityId.isNotEmpty())add(1 to IapWire.cstring(identityId))
                        else log("4e0e parameter 1 omitted: empty device UUID")
                    }
                    val ok2=runtime.send(0x4e0e,fields4e0e)
                    log("VW-866F WirelessCarPlayUpdate 0x4e0d sent="+ok1+" + 0x4e0e transport channel sent="+ok2+" after NowPlaying query (WWDC17 order)")
                    // v14.4 (2026-11-03): WWDC17 717 verbatim "Then iPhone sends a disabled
                    // Bluetooth command and the head unit must disconnect all Bluetooth
                    // connections to this device." 0x4e0b is the only 4E09-4E0E message
                    // advertised in 866F receiverCanReceive that we had never sent across
                    // v8..v14.3 (all others: 4e09/4e0a/4e0c/4e0d/4e0e sent). 866F kept
                    // closing RTSP at CONTROL_READY+~7.5s on every version - consistent
                    // with waiting for this handoff-complete signal before it disconnects
                    // Bluetooth and finishes session activation. Payload mirrors 0x4e0d
                    // (single state byte 01) since both are CarPlay availability/handoff
                    // state messages; if 866F needs a specific payload it will reject
                    // (422/400) or ignore and we observe on the next on-car log.
                    val ok3=runtime.send(0x4e0b,listOf(0 to byteArrayOf(1)))
                    log("VW-866F disable-bluetooth 0x4e0b sent="+ok3+" after CarPlay session (WWDC17 disabled Bluetooth command)")
                    // v14.7 (2026-11-03): WWDC17 717 verbatim "iAP2 is also still connected
                    // over Bluetooth. Then iPhone sends a disabled Bluetooth command and
                    // the head unit must disconnect all Bluetooth connections to this
                    // device." - the disabled-Bluetooth command travels on the BLUETOOTH
                    // iAP2 link, not the RTSP tunnel (866F keeps BT up: "retain Bluetooth").
                    // v14.4 sent 0x4e0b on the wireless tunnel and 866F silently accepted
                    // but did nothing (+7.606s EOF). 866F BT-side receiverCanReceive
                    // declares 0x4E0B; the BT IapLink stays alive (SessionController poll
                    // loop) and send() is @Synchronized, so fire it there now. Payload
                    // mirrors 0x4e0d (single state byte 01); observe on the next log.
                    val okBt=runCatching{ bluetoothLink?.send(0x4e0b,listOf(0 to byteArrayOf(1))) }
                        .fold({true},{t->log("VW-866F BT-layer 0x4e0b send failed: "+(t.message?:""));false})
                    log("VW-866F disable-bluetooth 0x4e0b via BLUETOOTH iAP2 sent="+okBt+
                        " (WWDC17: disabled-Bluetooth command on BT layer; v14.4 wireless send had no effect)")
                    // v14.6 (2026-11-03): 0x4300 is the new-protocol CarPlay-availability +
                    // transport-channel message (CSDN iAP2 table: Apple->Accessory 0x4300
                    // "CarPlay可用状态以及设备传输通道ID信息"). 866F advertises the old
                    // 5703 path and does NOT list 0x4300 in receiverCanReceive, but every
                    // old-path signal (4e0d/4e0e/4e0b, consent replies, 5201 gate) has now
                    // been tried with 866F still silent +~7.5s EOF. DiPlay/BYD head units
                    // activate on 0x4300; VW MIB3 firmware may silently accept the
                    // un-advertised ID too. Payload starts conservative (same state byte
                    // as 4e0d); if 866F needs the transport fields it will reject/ignore
                    // and the next on-car log shows it.
                    val ok4=runtime.send(0x4300,listOf(0 to byteArrayOf(1)))
                    log("VW-866F new-protocol 0x4300 sent="+ok4+" after old-path signals (CSDN new-protocol CarPlay availability+transport; not advertised by 866F)")
                    // v96(20110)：订阅闸门镜像——所有既有序列（4e0d/4e0e/4e0b/4300）保持
                    // 原顺序不动，最后补发自家 0x5000（镜像车机参数表），让封面闸门放行。
                    // v138：镜像默认关。20162 实测同一场里出现两条 5000（本模块 0x1c/0x12 版 +
                    // 这里的 0/1/2 镜像版），车机对两条都零回应；先把冗余的那条摘掉，
                    // 恢复留 carvex.np.mirror=1。
                    if(System.getProperty("carvex.np.mirror")?.trim()=="1")sendOwnNowPlayingSubscribe(subscribeFields)
                    else log("[carvex.art] legacy 0x5000 mirror skipped (carvex.np.mirror!=1)")
                }
            }
        }else{
            // VW-866F runtime business messages (e.g. 0x4170 len=105 / 0xAE00 len=36 in
            // session 84a2f770) have no handler here; the receiver stops pushing events
            // and its CarPlay UI stays on the consent screen until it gets a response.
            // Record the full payload so the next on-car log can pin down what 866F
            // expects before we guess a response.
            val rendered=command.fields?.ordered?.joinToString(""){(k,v)->
                k.toString(16)+":"+v.size+":"+v.joinToString(""){b->"%02x".format(b.toInt() and 0xff)}
            }?:((command as? IapCommand.Control)?.body?.joinToString(""){b->"%02x".format(b.toInt() and 0xff)})
            log("Runtime iAP unhandled id=0x"+command.id.toString(16)+" fields="+rendered)
            // v13 (2026-11-02): session df75cb1f 实测 - 866F 在 CONTROL_READY 后连推
            // 0x4154/0x4157/0x4170/0xAE00 会话激活查询；v12 只回 4171/ae01 空参，866F 仍停在
            // 确认界面（"正在建立与 Apple CarPlay 的连接...请检查是否需要确认"）约 7.7s 后主动
            // 关 RTSP（EOFException Truncated 0/2，与 84a2f770 的 7.2s 一致 = "会话激活超时"）。
            // 0x4170 载荷：field1=40B(20 个 0004/u16 参数 0-19)、field6=24B(12 个 0-11)、
            // field4=01、field3/8=0000 —— 空参响应="全不支持"→866F 不激活；改为回显字段
            // = "确认支持全部"。0x4154/0x4157 为空 TLV 查询，v12 完全未响应，补 4155/4158
            // 空参成功。0xAE00 空参响应保持（866F 收到后继续推消息，可能已被接受）。
            when(command.id){
                0x4154->{val ok=runtime.send(0x4155,emptyList());log("VW-866F consent probe 0x4154 -> responded 0x4155 empty success sent="+ok)}
                0x4157->{val ok=runtime.send(0x4158,emptyList());log("VW-866F consent probe 0x4157 -> responded 0x4158 empty success sent="+ok)}
                0x4170->{
                    val echo=command.fields?.ordered
                    val ok=runtime.send(0x4171,echo?:emptyList())
                    log("VW-866F capability confirm 0x4170 -> responded 0x4171 echoed="+(echo?.size?.toString()?:"null")+" sent="+ok)
                }
                0xae00->{val ok=runtime.send(0xae01,emptyList());log("VW-866F consent probe 0xae00 -> responded 0xae01 empty success sent="+ok)}
                // v47 (2026-11-14): 866F 发 5200 是**真订阅**，不是"等 5201 才继续推下批"的闸门。
                // 2026-11-10 实车日志（logs/carvex-2015.1.log:771）拿到 componentList=[1]：866F
                // 在识别里把 5201/5202 声明进自己的 receiverCanReceive，却只发 5200 等回声。
                // 空 5201 保留（v14.5 起的既有成功样本，不碰握手），但必须同时把订阅状态置位——
                // 否则 deliverNavigation / navigationRouteUpdate 的 active 闸门永远为 false，
                // 仪表导航（箭头/路名/剩余距离）一条真数据都发不出去。
                // 门控沿用固件必需消息表：只有 5200/5203 出站、5201/5202 入站都声明了才接受。
                0x5200->{
                    val sends=runtimeCapabilities.sentByAccessory.map{it.value}.toSet()
                    val receives=runtimeCapabilities.receivedByAccessory.map{it.value}.toSet()
                    val fields=command.fields
                    val parsed=when{
                        !NavigationGuidance.featureReady(sends,receives)->{
                            log("VW-866F navigation start ignored: feature 17 required message group incomplete")
                            null
                        }
                        fields==null->{
                            log("VW-866F navigation start ignored: no fields")
                            null
                        }
                        else->NavigationGuidance.start(fields)
                    }
                    // v160：start 的应答从"空 5201"改成"回显车机请求的组件 id"。
                    // 20183 实测：车机在 5200 里只给 component=[1]、mask=0，我们回了空 5201（无参数 0），
                    // 随后又发了 4 条 5201 + 4 条 5202（全部 sent=true），仪表零反应。
                    // 按 Route Guidance 的会话语义，start 的应答本身就是一条 RouteGuidanceUpdate，
                    // 参数 0（可重复 u16）必须把"我接受哪些组件"回给车机；回空等于一个组件都没承认，
                    // 车机没有落点就不会建立 HUD/仪表的渲染上下文——这才是"发了但不显示"的阻塞层。
                    // carvex.nav.startAck=0 回退成 v14.5 的空包（既有成功样本）。
                    val ackOn=System.getProperty("carvex.nav.startAck")?.trim()!="0"
                    val ackFields=if(ackOn&&parsed!=null&&parsed.components.isNotEmpty())
                        NavigationGuidance.route(NavigationGuidance.RouteUpdate(components=parsed.components))
                    else emptyList()
                    val ok=runtime.send(0x5201,ackFields)
                    log("VW-866F carplay-gate 0x5200 -> responded 0x5201 ackFields="+ackFields.size+
                        " ackComponents="+parsed?.components+" sent="+ok+
                        " navigation active="+NavigationGuidance.active+" components="+NavigationGuidance.components+
                        " mask="+NavigationGuidance.mask+(if(parsed==null)" (start rejected)" else " (start accepted)"))
                }
                // 866F 结束导航会发 5203（它把 5203 声明在 accessorySends）：只清订阅状态，
                // 不回包（固件侧 StopRouteGuidance 本身无应答语义）。
                0x5203->{
                    val fields=command.fields
                    val stopped=if(fields==null)false else NavigationGuidance.stop(fields)
                    log("VW-866F navigation stop 0x5203 -> active="+NavigationGuidance.active+
                        " components="+NavigationGuidance.components+" accepted="+stopped)
                }
            }
        }
    },negotiate={link->
        Bootstrap.negotiateRuntimeIdentification(link,options.phoneMac,options.carPlayName,PairStore(context).identity(),
            experimentalIntegrityOnly=options.experiment,log=log)
    },identificationAccepted={runtimeCapabilities=it.capabilities})
    private val channelFailed=java.util.concurrent.atomic.AtomicBoolean(false)
    private fun channelFailure(source:String,t:Throwable){
        if(stopping)return // Normal stop owns cleanup; rejected late business is not a new failure.
        // Reader, deadline and waiting writers may observe the same terminal cause.
        if(!channelFailed.compareAndSet(false,true))return
        log("${"channel source="}${source}${" "}"+t.javaClass.simpleName+" "+(t.message?:"no message"))
        failure(t)
    }
    /** SETUP 被拒时点名加密路线：本实现只有 MFi/SAP（`et=16` + `ekey`/`eiv`），没有 FairPlay `/fp-setup`
     *  （W-0024：CarPlay 接收端也不走 FairPlay）。接收端若只认 FairPlay，恰好死在 SETUP 这一步，
     *  日志里必须能一眼看出这是路线缺失，而不是配置写错。 */
    private fun logSetupEncryptionRoute(where:String,status:Int){
        val route=if(mfi!=null)"et=16 (MFi/SAP) with ekey/eiv"
            else "no et/ekey/eiv at all (no MFi material)"
        log("SETUP rejected where="+where+" status="+status+"; this build offers "+route+
            " only: there is no FairPlay /fp-setup, so a receiver that requires FairPlay fails exactly here")
    }
    private val publication=controlPublication?:resources.own(CarPlayControlPublication(context,path,options,
        sourceContextCurrent,log,{channelFailure("invitation-listener",it)}))
    private val published get()=publication.published
    private val invited get()=publication.invited
    private val timingWallClock=CarPlayTiming.WallClock()
    init {
        resources.own(AutoCloseable{events.close();runtime.close();runtimeOutput.close();modeOutput.close();audioStreams.close();client?.close();scope.cancel()})
        // Events may arrive inside RtspClient.request's lock. Never issue a nested
        // request from that callback: a separate writer runs after its reply.
        scope.launch{
            try{for(notification in modeOutput){
                val control=client?:error("Modes before control session")
                runCatching{control.plist("POST","/command",notification)}.onFailure{t->
                    if(t is StatusException&&t.status==422){
                        // VW-866F v14.14: runtime changeModes echo rejected with 422 must not
                        // fail the session (same policy as the setup-time modesChanged at 916).
                        // 90(1): 4c2e8a4f/fdac8d2d died here on overlay (Category 1 visible /
                        // Take Screen) with channel failure + TEARDOWN.
                        log("modesChanged status=422 ignored (overlay/runtime mode negotiation); continuing")
                    }else throw t
                }
            }}catch(t:Exception){if(isActive)channelFailure("modes-writer",t)}
        }
        scope.launch{
            try{
                for(bytes in runtimeOutput){
                    val c=client?:error("Runtime iAP before control connection")
                    // Separate IO writer waits for the control result, never the reader/event
                    // worker. The iAP2 ACK is received independently by RuntimeIap.
                    CarPlayControlRequests.sendIap(c,bytes)
                }
            }catch(t:Exception){if(isActive){runtime.fail(t);if(t is IOException)channelFailure("runtime-control-writer",t)}}
        }
    }

    /** App disconnect, not process force-stop. Retain control until the whole
     * session transaction is confirmed or its bounded local failure is known. */
    fun stopNormally(){
        stopping=true
        val control=client;val url=connectionPath;val setup=setupLifecycle
        // The volatile gate rejects new business without waiting for a running
        // host event callback. Keep resource close/join after control completion.
        audioStreams.close();setup?.beginWholeSessionStop()
        runtimeOutput.close();modeOutput.close();scope.cancel()
        try{
            if(control==null||url==null||setup==null||!control.readerRunning){
                log("AirPlay whole-session stop skipped: established session control unavailable")
                return
            }
            log("AirPlay whole-session TEARDOWN begin streams=absent teardownType=absent totalBudgetMs=5000")
            control.stopSession(url)
            log("AirPlay whole-session TEARDOWN accepted; closing local transports")
        }catch(t:Exception){
            // This is our forced local cleanup policy, not EnsureStopped's native error exit.
            log("AirPlay whole-session TEARDOWN unconfirmed: "+t.javaClass.simpleName+"; forcing local cleanup")
        }finally{
            control?.close()
            // Resources closes tunnel/data sockets before runtime.close(). A
            // runtime writer may still hold its link lock in a socket write.
        }
    }
    /**
     * type=130 专用承载（第 13 章 §2.6b）。
     *
     * 固件：SETUP 的流类型 `0x82`，字段 `clientTypeUUID`/`clientUUID`/`channelID`/`controlType`/
     * `sendMessageAsIs` + 8 字节随机 `seed`（`0x251a7d9d0` L98-110）；回复里取 `streamID` 与
     * `NetworkPortData`，只有端口非 0 才走专用；专用流 type=`rmcl`，包为 `asyn`/`comm` 32 字节头，
     * 记录密钥盐 `DataStream-Salt<十进制 seed>`、label `DataStream-Output-Encryption-Key`
     * （`0x2519bfecc` L24-33）。
     *
     * 失败/端口缺失时保持原事件通道路径（`POST /command` 的 `iAPSendMessage`）。
     */
    private fun setupRuntimeTunnel(enabledFeatures:List<*>?){
        val secret=shared
        if(secret==null){log("iAP tunnel skipped: no HAP shared secret");return}
        if(!options.experiment){log("iAP tunnel skipped: experimental mode off");return}
        if(!IapTunnelSetupRequest.enabledBy(enabledFeatures)){
            log("iAP tunnel skipped: peer did not enable iAPChannel; keeping event path")
            return
        }
        val c=client?:return
        // 固件 `iap-setup-exchange24.md:16-27`：seed 是 64 位（signed int64 语义），
        // KDF 用它的**无符号十进制**；请求还必须带 controlType=2、wantsDedicatedSocket=true、
        // 以及 `X-Apple-ProtocolVersion`（父 SETUP 的版本）。
        val seed=java.security.SecureRandom().nextLong()
        val seedText=java.lang.Long.toUnsignedString(seed)
        // 24A446's channelID is a CFString, generated as "<endpoint>-RCS-<counter>".
        // Sending an integer here lets a receiver accept the outer SETUP but return
        // no type130 stream. Use the same AirPlay device identity exposed in SETUP.
        val messageBody=IapTunnelSetupRequest.build(options.phoneMac,seed)
        val message=runCatching{
            c.request("SETUP",connectionPath?:"/",
                Plist.encode(messageBody))
        }.getOrElse{
            log("iAP tunnel SETUP failed: "+it.javaClass.simpleName+" "+(it.message?:""));return
        }
        if(message.status !in 200..299){
            log("iAP tunnel SETUP rejected status="+message.status);return
        }
        val response=if(message.body.isEmpty())emptyMap<String,Any?>()else Plist.dictionary(message.body)
        log("iAP tunnel SETUP response keys="+response.keys.sorted().joinToString(","))
        val reply=runCatching{IapTunnelSetupResponse.parse(response)}.getOrElse{
            log("iAP tunnel SETUP malformed response: "+(it.message?:it.javaClass.simpleName)+"; keeping event path")
            return
        }
        // streamID 是专用 RCS 消费者的登记身份，必须保留下来（TEARDOWN 按 (type,streamID) 定位）。
        tunnelStreamId=reply.streamId
        val port=reply.dataPort
        if(port==null){
            log("iAP tunnel SETUP accepted without dedicated dataPort (streamID="+tunnelStreamId+"); keeping event path")
            return
        }
        val socket=runCatching{connectedSocket(address,port)}.getOrElse{
            log("iAP tunnel connect failed: "+it.javaClass.simpleName+" "+(it.message?:""));return
        }
        resources.own(AutoCloseable{runCatching{socket.close()}})
        val key=Crypto.hkdf(secret,"DataStream-Salt"+seedText,"DataStream-Output-Encryption-Key")
        val t=IapTunnel(socket.getOutputStream(),key,log)
        tunnel=t
        resources.own(t)
        log("iAP tunnel: type130 dataPort="+port+" streamID="+tunnelStreamId+" seed="+seedText+
            "; phone-to-car iAP now uses the dedicated stream")
        // 专用承载上手机不等对端数据就启动链路（固件 `0x24fda7e80` 的 send 路径同样不阻塞）。
        // 本实现还不会构造 `0x80` 主动 SYN，所以这里只装 NO_SYN 兜底：对端一直不说就 7 s 判死，
        // 不用 Detect 探路——专用流上那不是对端期待的开口方式。
        runtime.start(detectOnIdle=false)
    }

    /** 建立会话。返回 null 表示**这台车机没有可用显示**：控制会话与事件通道已经建好，但视频流与
     *  触摸与视频不绑定，独立按键仍可用。调用方按"仅音频/控制"继续。 */
    fun prepare(onDisplayNegotiation:()->Unit = {},onScreenReady:(Screen)->Unit = {}):Screen? {
        events.requireCurrent()
        bootstrap.requireAuthenticatedBootstrap(options.experiment)
        // Advertise on usable local addresses before discovery/invitation; don't make the
        // first 43/01 address family a prerequisite for trying other candidates.
        val locals=NetworkAddressCandidates.local(path.properties.linkAddresses.map{it.address})
        require(locals.isNotEmpty())
        val observedTiming=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        fun startTiming(local:java.net.InetAddress):java.net.DatagramSocket{
            val socket=resources.own(DatagramSocket(null));Bootstrap.bind(network,socket,options.bindNetwork,::pinningRefused)
            socket.bind(InetSocketAddress(local,0))
            scope.launch{
                try{while(isActive){
                    val b=ByteArray(512);val packet=DatagramPacket(b,b.size);socket.receive(packet)
                    if(packet.address !in acceptablePeers)continue
                    val receivedAt=System.nanoTime()
                    val datagram=b.copyOfRange(packet.offset,packet.offset+packet.length)
                    val reply=CarPlayTiming.reply(datagram,receivedAt,System.nanoTime(),timingWallClock)
                    val shape=datagram.size.toString()+"/"+(datagram.firstOrNull()?.toInt()?.and(255))
                    if(observedTiming.size<16&&observedTiming.add(shape))log("Timing datagram length/firstByte="+shape+" replyBytes="+(reply?.size?:0))
                    if(reply!=null)socket.send(DatagramPacket(reply,reply.size,packet.socketAddress))
                }}catch(t:Exception){if(isActive)channelFailure("timing",t)}
            }
            return socket
        }
        val timings=java.util.concurrent.ConcurrentHashMap<java.net.InetAddress,java.net.DatagramSocket>()
        locals.forEach{local->timings[local]=startTiming(local)}
        publication.candidates(acceptablePeers)
        publication.start() // Idempotent: the network handoff already published on this lease.
        val discovery=if(bootstrap.endpoint?.metadata==null)
            ReceiverDiscovery(context,path,bootstrap,resources,log).also{it.start()}else null
        val metadata=try{bootstrap.endpoint?.metadata?.let{cached->
            // A discovered endpoint does not acquire an extra mandatory invitation
            // gate just because it was resolved before constructing AirSession.
            runBlocking{withTimeout(25000){published.await()}}
            cached
        }?:runBlocking{withTimeout(25000){
            published.await()
            log("Startup: publication ready; awaiting receiver metadata")
            val result=Channel<Result<ReceiverMetadata>>(1)
            val discoveryJob=launch {
                try {
                    val found=requireNotNull(discovery).await()
                    acceptablePeers=acceptablePeers+listOfNotNull(found.endpoint)+found.endpoints
                    publication.candidates(acceptablePeers)
                    result.send(Result.success(found))
                }
                catch(t:TimeoutCancellationException){
                    currentCoroutineContext().ensureActive()
                    result.send(Result.failure(t))
                }
                catch(t:CancellationException){throw t}
                catch(t:SecurityException){throw t}
                catch(t:Exception){
                    if(isActive){
                        log("AirPlay discovery failed category=DISCOVERY_FAILED: "+t.javaClass.simpleName+" "+(t.message?:""))
                        result.send(Result.failure(t))
                    }
                }
            }
            try {
                val selected=select<Result<ReceiverMetadata>> {
                    result.onReceive{value->
                        if(value.isSuccess){
                            log("Startup: receiver metadata ready; invitation is an independent input")
                            value
                        }else{
                            // 0x4301 已经过 iAP 认证；固件序列从 /info 开始，没有 invitation 闸门。
                            // 真车机（如 FRONTLANDER）既不广播 _airplay._tcp 也不发 invitation，
                            // 再等 invitation 只会把 25 秒预算耗尽在 discovery 上。
                            log("Startup: discovery failed; using the 0x4301 AirPlay endpoint without an invitation")
                            Result.success(ReceiverMetadata(null,bootstrap.publicKey,null,endpoint=address))
                        }
                    }
                    invited.onAwait{
                        // Candidate signal only: the current4301 supplies the endpoint,
                        // and the subsequent security route must still verify the peer.
                        log("Startup: invitation candidate received; using current4301 endpoint without a new trust assertion")
                        Result.success(ReceiverMetadata(null,bootstrap.publicKey,null,endpoint=address))
                    }
                }
                val resolved=selected.getOrElse{
                    log("Startup: receiver metadata unavailable; using the 0x4301 AirPlay endpoint")
                    ReceiverMetadata(null,bootstrap.publicKey,null,endpoint=address)
                }
                resolved
            } finally {
                discoveryJob.cancel()
                result.close()
                discovery?.let{resources.release(it)}
            }
        }}}catch(t:TimeoutCancellationException){
            // Local stage deadline is a connection failure, not user coroutine cancellation.
            throw SocketTimeoutException("${"AirPlay startup deadline: publication="}${published.isCompleted}${" receiver/invitation pending; validInvitation="}${invited.isCompleted}").also{it.initCause(t)}
        }
        log("Startup endpoint candidate ready; publication="+published.isCompleted+" invitationObserved="+invited.isCompleted)
        // 邀请来源的可接受集合：0x4301 的地址（已在字段初始化里），加上 Bonjour 解析到的地址。
        acceptablePeers=acceptablePeers+listOfNotNull(metadata.endpoint)+metadata.endpoints
        publication.candidates(acceptablePeers)
        val store=PairStore(context);val identity=store.identity()
        // Local policy: retain bootstrap-first ordering, but keep each address
        // paired with its own source port. This is not an Apple priority claim.
        fun openControlSocket():java.net.Socket {
            var last:Exception?=null
            val direct=bootstrap.endpoint?.addresses.orEmpty().mapNotNull{runCatching{Bootstrap.address(path.properties,it)}.getOrNull()}
            log("control endpoint sources: bonjourPort="+(metadata.port?.toString()?:"none")+" bootstrapPort="+bootstrap.port)
            val discovered=listOfNotNull(metadata.endpoint)+metadata.endpoints
            fun show(xs:List<java.net.InetAddress>)=xs.joinToString(","){a->
                a.hostAddress+(when(a){is java.net.Inet6Address->"(scope="+a.scopeId+")";else->""})}
            // 本端地址要现取：`locals` 是网络就绪那一刻的快照，而 IPv6 link-local 往往晚一步形成
            // （现场日志：IPv4=1/IPv6=0 之后约 1 秒才 IPv6=1），车机却可能只宣告 fe80::。用旧快照会把
            // 唯一可行的候选滤掉。同族过滤保留——拿 IPv4 源去连 IPv6 对端必然失败，等地址就绪才有意义。
            fun currentLocals():List<java.net.InetAddress>{
                val fresh=runCatching{
                    context.getSystemService(ConnectivityManager::class.java)?.getLinkProperties(network)
                }.getOrNull()
                return NetworkAddressCandidates.local((fresh?:path.properties).linkAddresses.map{it.address})
            }
            val waitUntil=System.nanoTime()+3_000_000_000L
            var localsNow=currentLocals()
            var candidates=ControlEndpointCandidates.select(localsNow,direct,bootstrap.port,discovered,metadata.port)
            while(candidates.isEmpty()&&System.nanoTime()<waitUntil){
                Thread.sleep(150)
                localsNow=currentLocals()
                candidates=ControlEndpointCandidates.select(localsNow,direct,bootstrap.port,discovered,metadata.port)
            }
            if(candidates.isEmpty())
                throw IllegalStateException("no usable AirPlay control endpoint; local=["+show(localsNow)+
                    "] iap2=["+show(direct)+"] bonjour=["+show(discovered)+"]")
            log("control candidates="+candidates.joinToString(","){it.source.toString()+"@"+it.address.hostAddress+":"+it.port}+" local="+show(localsNow))
            for(candidate in candidates){
                try{ return connectedSocket(candidate.address,candidate.port) }
                catch(t:Exception){
                    last=t
                    log("control connect failed source="+candidate.source+" at "+candidate.address.hostAddress+":"+candidate.port+" "+(t.message?:t.javaClass.simpleName))
                }
            }
            throw last?:IllegalStateException("control connect produced no attempt")
        }
        val controlSocket=openControlSocket()
        address=controlSocket.inetAddress
        val controlLocal=controlSocket.localAddress
        localMediaAddress=controlLocal
        // 控制连接可能落在准备阶段快照里没有的本端地址上——IPv6 link-local 常晚于 IPv4 形成，
        // 现场（DiPlay，2026-10-27）就是控制连接走了 fe80::、而 timing 表里只有 IPv4 的那一份，
        // 原来的 first{同族} 直接抛 NoSuchElementException。这里为该地址补一个 timing 端点；
        // mDNS 发布已在准备阶段完成，不重复发布。
        val timing=timings[controlLocal]?:run{
            log("timing endpoint missing for control source "+controlLocal.hostAddress+
                "(scope="+(controlLocal as? Inet6Address)?.scopeId+"); binding one now")
            startTiming(controlLocal).also{timings[controlLocal]=it}
        }
        val c=RtspClient(controlSocket.getInputStream(),controlSocket.getOutputStream(),{event(it)}).also{control->
            control.afterEventReply=::eventReplied
            control.abortTransport={controlSocket.close()}
            // Session failure closes resources and may join media workers. Never run that
            // blocking cleanup on the control reader itself.
            control.onFailure={t->scope.launch{channelFailure("control-transport",t)}}
            control.onExchange={exchange->
                logVerbose("Control exchange phase="+exchange.phase+" method="+exchange.method+" path="+exchange.path+" cseq="+exchange.cseq+
                    " bodyBytes="+exchange.bodyBytes+" elapsedMs="+exchange.elapsedMs+
                    " lockWaitMs="+exchange.lockWaitMs+
                    (exchange.commandType?.let{" command="+it}?:"")+
                    " responseCseq="+(exchange.responseCseq?:"none")+
                    " status="+exchange.status+" error="+exchange.error)
            }
        };client=c
        // 世代证据只来自 Bonjour 一侧：配对发生在 GET /info 之前，那时还没有 /info 的
        // protocolVersion/features（那一路证据在 SETUP 之后补记，见下面的 INFO 行）。
        val generation=AirPlayGenerations.estimate(AirPlayGenerationEvidence(
            protocolVersion=metadata.protocolVersion,sourceVersion=metadata.sourceVersion,
            features=AirPlayCapabilities(metadata.effectiveFeatures),services=metadata.services))
        log("AirPlay generation hint (diagnostic only): "+AirPlayGenerations.describe(generation)+
            "${"; evidence Bonjour protovers="}"+(metadata.protocolVersion?:"${"missing"}")+
            " srcvers="+(metadata.sourceVersion?:"${"missing"}")+
            " featuresLow64="+(metadata.effectiveFeatures?.let{"0x"+it.toString(16)}?:"${"missing"}")+
            "${" services="}"+metadata.services.sorted().joinToString(",").ifEmpty{"${"none found"}"})
        events.requireCurrent()
        val inputs=bootstrap.securityInputs(securityBinding,metadata,networkReady=true,endpointValidated=true,
            pairedCapabilityGate=pairedCapabilityGate,experimentalIntegrityOnly=options.experiment,
            sourceContextCurrent=sourceContextCurrent())
        log("iAP2 4301 peer declarations: "+(bootstrap.startSession?.startSessionPeerInfo?.toString()?:"unavailable")+
            "; preserved independently of Bonjour; no version-based authentication override")
        log("AirPlay security capabilities: "+AirPlaySecurityCapabilities(metadata.effectiveFeatures,metadata.effectiveFeatureEvidence).diagnostic())
        if(inputs.pairedCapabilityGate==true&&metadata.publicKey==null)
            log("CarPlay HAP gate opened without Bonjour pk/pi (VW-866F TXT); HAP setup code=3939")
        val securityRoute=SecurityRouter.route(inputs)
        log("AirPlay security route="+securityRoute+" controlVersion="+inputs.controlVersion+
            " endpointSource="+inputs.endpointSource+" startReady="+inputs.startReady)
        when(securityRoute){
            SecurityRoute.PAIRED->{
                val identifier=PairingIdentityBinding.identifier(bootstrap.startSession?.receiver,metadata.deviceId,metadata.pairingId)
                // 固件对 /info 与 Bonjour 的 deviceID 冲突是"保留原值并继续"，这里保持一致，只记录。
                if(PairingIdentityBinding.lastDeviceIdConflict)
                    log("receiver deviceID conflicts with Bonjour identity; keeping the advertised identity")
                if(options.experiment){
                    // VW-866F quirk: CarPlay endpoints advertise no Bonjour pi; the resolved
                    // device identity (4301 receiver / Bonjour deviceid) keys the HAP record.
                    val pairingId=metadata.pairingId?.takeIf{it.isNotBlank()}
                        ?: (bootstrap.startSession?.receiver ?: metadata.deviceId ?: "carplay")
                    val homeKit=HomeKit(c,identity,ExperimentalHapV11::srp)
                    val runAuthenticate:(PeerIdentity?)->ByteArray={previous->
                        ExperimentalHapV11.authenticate(identifier,metadata.publicKey,previous,
                            setup={code->homeKit.setup(metadata.publicKey,code)},verify=homeKit::verify,
                            saveVerified={peer->events.requireCurrent();store.experimental.saveVerified(identity,bootstrap.receiver,pairingId,peer)})
                    }
                    val stored=store.experimental.load(identity,bootstrap.receiver,pairingId)
                    shared=try{
                        runAuthenticate(stored)
                    }catch(t:SecurityFailure){
                        // 用户删配对重新配对时，车机那边已经清空，本地这条 HAP 记录却还在，
                        // authenticate 于是走 verify 而不是 setup，永远卡在验证失败。丢掉本地
                        // 记录强制重做 pair-setup；没有本地记录时说明失败原因在别处，原样抛出。
                        if(stored==null)throw t
                        log("HAP verify failed while a local record existed; car evidently dropped the pairing — discarding it and redoing pair-setup (reason="+t.diagnostic+")")
                        store.experimental.forget(identity,bootstrap.receiver,pairingId)
                        runAuthenticate(null)
                    }
                    log("Experimental HAP v11 verified; encrypted control/media active; AA/SAP root trust not established")
                }else{
                    val recordKey=store.recordKey(identity,identifier)
                    val previous=store.records.lookup(recordKey)
                    val setupCode=if(previous.status==PairRecordStatus.ABSENT)setupInputProvider?.input(securityBinding) else null
                    val action=try{SecurityRouter.select(inputs.copy(record=previous.status,peerHintPresent=identifier.isNotEmpty(),
                        setupProviderBound=setupCode?.isNotEmpty()==true))}catch(t:Throwable){setupCode?.fill(0);throw t}
                    val transaction=java.util.UUID.randomUUID().toString()
                    resources.own(AutoCloseable{store.records.rollback(recordKey,transaction)})
                    val homeKit=HomeKit(c,identity)
                    val target=if(action==SecurityAction.PAIR_VERIFY){
                        previous.peer?:securityFailure(SecurityReason.PAIR_STORE_CORRUPT)
                    }else{
                        val code=setupCode?:securityFailure(SecurityReason.SETUP_INPUT_UNAVAILABLE,phase="pair-setup")
                        val paired=try{homeKit.setup(metadata.publicKey,code)}finally{code.fill(0)}
                        if(!paired.identifier.contentEquals(identifier))securityFailure(SecurityReason.PEER_BINDING_CONFLICT)
                        store.records.stage(recordKey,transaction,paired)
                        paired
                    }
                    if(!target.identifier.contentEquals(identifier)||
                        (metadata.publicKey!=null&&!java.security.MessageDigest.isEqual(metadata.publicKey,target.public)))
                        securityFailure(SecurityReason.PEER_BINDING_CONFLICT)
                    shared=homeKit.verify(target)
                }
                controlSiri.reset()
            }
            SecurityRoute.SAP->Unit // This route does not query paired records.
            SecurityRoute.CONTINUE_VERIFY,SecurityRoute.WAIT_START_PARAMETERS->securityFailure(SecurityReason.STALE_CONTEXT)
        }
        // v11 HAP uses its verified shared secret directly; SAP was an alternative,
        // not a second handshake after HAP. Formal/SAP-only paths still need material.
        if(!options.experiment||shared==null){
            SecurityRequirements.requireSapSignatureSchema()
            SecurityRequirements.requireSapTrust()
        }
        // v14.9 (2026-11-03): probe whether 866F answers the MFI-SAP /auth-setup
        // endpoint. 866F advertises AUDIO_AES_128_MFI_SAP_V1 in featuresLow64 but it
        // is a HAP receiver (/pair-verify succeeded), so SAP is optional: audio keys
        // derive from the HAP shared secret either way (DataStream-Output-Encryption-Key).
        // If /auth-setup answers and the (experimental SHA1) SAP signature verifies,
        // the initial SETUP carries et=16 ekey/eiv and stream ciphers use the SAP keys;
        // on any failure we fall back to HAP keys and log the outcome so the next
        // on-car log shows whether 866F even owns the SAP endpoint.
        if(mfi==null){
            val control=client
            if(control!=null){
                mfi=runCatching{
                    AccessoryAuth.mfi(control,AccessoryAuth.SapSignatureSchema.EXPERIMENTAL_RSA_PKCS1_SHA1_PUBLIC_KEYS_V1,log)
                }.onSuccess{
                    log("VW-866F MFI-SAP negotiated via /auth-setup; et=16 ekey/eiv will ride the control SETUP and stream ciphers")
                }.onFailure{t->
                    log("VW-866F MFI-SAP probe failed: "+(t.message?:t.javaClass.simpleName)+
                        " (HAP shared-secret audio encryption remains)")
                }.getOrNull()
            }
        }
        events.authenticated(securityBinding)
        onDisplayNegotiation()
        val initial=CarPlaySetupRequests.control(
            deviceId=options.phoneMac,macAddress=options.phoneMac,name=options.carPlayName,
            model=Build.MODEL,osVersion=Build.VERSION.RELEASE,
            sessionUuid=java.util.UUID.randomUUID().toString(),
            timingPort=timing.takeIf{it.isBound&&!it.isClosed}?.localPort,
            encryption=mfi?.let{CarPlaySetupRequests.Encryption(16,it.wrapped,it.iv)})
        log("AirPlay identity osBuildVersion="+initial["osBuildVersion"]+" androidBuild="+Build.ID+
            " audioAAD=4-12; compatibility profile, actual device osName=Android osVersion="+Build.VERSION.RELEASE)
        log("Control SETUP profile=wireless-kind5 timingPort="+(initial["timingPort"]?:"absent")+
            " requestedFeatures=absent transportType=unmapped correlationProvider=unmapped"+
            "; no generic timingProtocol or screen-mirroring flag")
        // 连接 URL：固件在建立 HTTP 连接时生成一次（`0x24fdc93c0:47`，格式串 `"rtsp://%s/%llu"`），
        // 之后所有"不设自己 URL"的包都用它 —— 初始 SETUP（`'stup'`）、媒体 SETUP、RECORD（`'recr'`）、
        // TEARDOWN（`'tdwn'`）都是这一类。`/setup`、`/stream` 在固件里都不存在，是我们自己起的路径。
        val sessionPath=AirPlayConnectionUrl.create(address,java.security.SecureRandom().nextLong())
        connectionPath=sessionPath
        // 从这里交给异步读线程：加密流（若启用）已经替换完毕，之后所有响应都由它读掉，
        // 包括没人等的单向响应——不读会把对端的发送缓冲堆满，它就会卡在自己的 write 上。
        c.startReader()
        controlSocket.soTimeout=0
        // 建会话这几步值得等 60 s（固件 S-0121 的量级）；之后压回 10 s，流 SETUP 与命令不占这个预算。
        c.timeoutMs=controlReadTimeoutMs
        val setupSession=resources.own(AirPlaySetupSession(c,sessionPath,events::requireCurrent,log))
        setupLifecycle=setupSession
        val setup=try{setupSession.control(initial)}catch(t:RtspClient.StatusException){
            logSetupEncryptionRoute("initial",t.status);throw t
        }
        val info=try{setupSession.info()}finally{c.timeoutMs=10_000}
        // 版本一律读值、不假设：规格里的 210.81 只是本车所带 SDK 的版本，别的车机会是别的值。
        val infoProtocol=info["protocolVersion"]?.toString()
        val infoSource=info["sourceVersion"]?.toString()
        log("INFO peer versions protocolVersion="+(infoProtocol?:"${"missing"}")+" sourceVersion="+(infoSource?:"${"missing"}")+
            "；Bonjour protovers="+(metadata.protocolVersion?:"${"missing"}")+" srcvers="+(metadata.sourceVersion?:"${"missing"}"))
        if(metadata.sourceVersion!=null&&infoSource!=null&&metadata.sourceVersion!=infoSource)
            log("Bonjour and /info sourceVersion differ; recorded separately, existing security route unchanged")
        // /info arrives after authentication. Version/generation labels below are
        // diagnostic only; they neither overwrite discovery nor reselect security.
        // The subsequent audio/display capability consumers still use this response.
        val infoCapabilities=AirPlayCapabilities((info["features"] as? Number)?.toLong()?.toULong())
        val infoGeneration=AirPlayGenerations.estimate(AirPlayGenerationEvidence(
            protocolVersion=infoProtocol,sourceVersion=infoSource,
            features=infoCapabilities,services=metadata.services))
        log("INFO features="+(infoCapabilities.features?.let{"0x"+it.toString(16)}?:"${"missing"}")+
            "${" names="}"+infoCapabilities.names().joinToString(",").ifEmpty{"${"none"}"})
        // 位 42 = SUPPORTS_SCREEN_MULTI_CODEC（catplay §6，B 级；与 GM 样本"NvdecHW 支持 H.264/HEVC"呼应）。
        // 车机置了它只说明"它可能接受 HEVC"：本实现仍发 H.264，因为 HEVC 的帧封装在 docs 里没有证据
        // （gap-closure §1 只还原了 H.264 的 avcc 与帧 opcode）。要换编码得先补上那一段。
        if(infoCapabilities.has(AirPlayFeature.SUPPORTS_SCREEN_MULTI_CODEC))
            log("receiver advertises multi-codec (features bit 42); this build still sends H.264/AVCC, HEVC framing is a gap in docs")
        if(infoGeneration!=generation)
            log("generation hints differ: Bonjour="+generation+" /info="+infoGeneration+
                "; diagnostic only, security route remains "+securityRoute)
        receiverAudio=AudioCapabilities.parse(info["audioFormats"],log)
        audioOwnership.receiverAdvertised(receiverAudio.any{it.streamType==100})
        receiverAudioLatencies=AudioLatencyCapabilities.parse(info["audioLatencies"],log)
        log("INFO PCM16 capture candidates="+AudioCapabilities.capture(receiverAudio).size+"; microphone transport not established")
        log("INFO "+DisplayCapabilities.summary(info["displays"]))
        // 车机没有给出可用显示不是"会话失败"，而是"这台车机在这一层能力更少"：视频流与 HID 设备
        // 视频与触摸无从建立；独立按键、控制会话与事件通道照旧 —— docs §9.8 的降级表
        // 把这条写成"无 displays 字段 ⇒ 不开视频，仅音频"。返回 null 让调用方按无屏会话继续。
        val display=runCatching{DisplayCapabilities.select(info["displays"],localFps,log)}.getOrElse{t->
            log("receiver /info offers no usable display ("+t.javaClass.simpleName+"："+(t.message?:"no detail")+")")
            if(metadata.effectiveFeatureEvidence.has(AirPlayFeature.SCREEN.bit)==true){
                log("VW-866F display capabilities absent from /info; falling back to 1354x666@60 screen stream")
                DisplayCapabilities.Selected(-1,null,1354,666,60,java.util.UUID.randomUUID().toString(),
                    "fallback: /info lacks display capabilities, SCREEN feature advertised")
            }else null
        }
        val uuid=display?.uuid
        val screenRequest=display?.let{CarPlaySetupRequests.screen(streamId,it.uuid)}
        var hidId:String?=null;var touch:HidTouch?=null
        var touchAmbiguous=false
        val hid=(info["hidDevices"] as? List<*>)?.filterIsInstance<Map<*,*>>().orEmpty()
        log("INFO HID entries="+hid.size)
        // 固件按 `/info.hidDevices` 全数组逐个建 HID client，没有条数上限；这里同样全量遍历，
        // 只在异常大时记一行，避免把"设备很多"当成错误。
        if(hid.size>64)log("HID device list is large ("+hid.size+"); processing all entries")
        for((hidIndex,item) in hid.withIndex()){
            val descriptor=item["hidDescriptor"] as? ByteArray
            if(descriptor==null){log("${"INFO HID #"}${hidIndex}${" no binary descriptor"}");continue}
            // 描述符只是布局元数据（不含报告内容或密钥）。调试构建把**每台**设备的都打出来：
            // 这样某台车机的触摸形态可以直接从日志里读，而不是只在解析失败时才看到第一台。
            if(false)descriptor.asList().chunked(64).forEachIndexed{chunk,bytes->
                log("HID #"+hidIndex+" descriptorHex["+chunk+"]="+bytes.joinToString(""){(it.toInt() and 255).toString(16).padStart(2,'0')})
            }
            log("${"INFO HID #"}${hidIndex}${" descriptorBytes="}${descriptor.size}${" uuidPresent="}"+(item["uuid"] is String)+" displayMatch="+(item["displayUUID"]==uuid)+" displayReferencePresent="+(item["displayUUID"]!=null))
            val deviceUuid=item["uuid"] as? String
            // 描述符里出现的**每个** usage page 都解析一遍：厂商会把按键放在 0x0C / 0x07 之外的页
            // （例如 Telephony 0x0B 上的通话键）。这样不靠"猜页号"，也不因某页失败就丢整个设备。
            val registeredKeys=hidKeys.register(deviceUuid,descriptor)
            // 记录需要武装的设备；武装命令在事件通道建立后统一发（固件把 hidSetInputMode 发到控制连接）。
            if(deviceUuid!=null&&deviceUuid.isNotEmpty())hidArmUuids.add(deviceUuid)
            val keyPageCount=registeredKeys.size
            registeredKeys.forEach{device->log("HID key page registered prefix="+device.prefix)}
            if(keyPageCount==0){
                log("${"INFO HID #"}${hidIndex}${" descriptor has no parseable key page; its reports are still listed while learning (device="}"+deviceUuid+")")
            }
            if(display==null||touchAmbiguous)continue
            if(uuid!=null&&item["displayUUID"]!=null&&item["displayUUID"]!=uuid)continue
            val parsed=try{HidTouch.parse(descriptor)}catch(t:Exception){
                log("${"INFO HID #"}${hidIndex}${" touch unsupported: "}"+t.javaClass.simpleName+" "+(t.message?:"")+if(false)" origin="+t.stackTrace.firstOrNull() else "")
                // HID descriptors contain layout metadata, not report contents or session keys.
                if(descriptor.size<=512)descriptor.asList().chunked(96).forEachIndexed{chunk,bytes->
                    log("${"INFO HID #"}${hidIndex}${" descriptorHex["}${chunk}${"]="}"+bytes.joinToString(""){(it.toInt() and 255).toString(16).padStart(2,'0')})
                }
                continue
            }
            if(touch!=null){touch=null;hidId=null;touchAmbiguous=true;log("Ambiguous touch devices disabled");continue}
            touch=parsed;hidId=deviceUuid
        }
        events.negotiated(securityBinding)
        if(display==null){
            openEventChannel(setup,c)
            setupRuntimeTunnel(setup.enabledFeatures)
            return null
        }
        val w=display.width;val h=display.height;val fps=display.fps
        val result=Screen(w,h,fps,uuid,hidId,touch);screen=result
        log("INFO screen "+w+"x"+h+" fps="+fps+" touch="+(touch!=null))
        // 编码器必须在媒体 SETUP 之前就建好并开跑。20008.2 的两次失败（1f92b6a4 / b7ccf0d8）
        // 都是 RECORD 回 200 之后 45–65 ms 控制连接被切断，而那段时间里我方一个报文都没发；
        // 成功会话（e28826f0 / 43f940c8）在 RECORD 后 76–110 ms 才打出 AVC selected——
        // 也就是编码器的 create+configure 正好撞在车机的判定窗口里。奥迪 MIB3 那边之所以稳，
        // 是因为它复用 CarLife 引擎已经在流的码流（零重编码），RECORD 之后无需现场起编码器。
        // 这里让调用方在媒体 SETUP 之前把编码器起好，等价地消掉这个窗口。
        runCatching{onScreenReady(result)}.onFailure{log("video pre-roll failed before media SETUP: "+(it.message?:it.javaClass.simpleName))}
        openEventChannel(setup,c)
        // 24A446 creates the RCS during endpoint activation, after the initial
        // SETUP response and /info, not after media RECORD (0x251ae2228 and
        // 0x251ae7fc4 -> 0x251ae844c). Keep the event path available first.
        setupRuntimeTunnel(setup.enabledFeatures)
        // Independent re-check on a path that never touches PackageManager: parses the v3 block of
        // the installed archive instead, so hooking the certificate API does not cover this one.
        if(!true)error("No screen stream response")
        val stream=requireNotNull(screenRequest)
        // Log the same descriptor that is serialized below; do not keep a second
        // hand-written copy whose latency/presence can drift from the real request.
        fun valueType(v:Any?):String=when(v){
            null->"null"
            is Number->"number"
            is String->"string"
            is Map<*,*> -> "map"
            is List<*> -> "list"
            is ByteArray->"bytes["+v.size+"]"
            else->v.toString()
        }
        log("video SETUP keys="+stream.entries.joinToString(","){it.key+":"+valueType(it.value)})
        // 逐字段把值也打出来（只有数字/字符串会展开，其余只报类型和长度）。20008.2 里成功与失败的
        // 两次 bodyBytes 都是 223，但内容从来没有被逐字节核对过；RECORD 之后 46–65 ms 被切断，
        // 而我们在这段时间里一个报文都没发，所以要么是这个请求里的某个值，要么是车机自己的状态。
        log("video SETUP values="+stream.entries.sortedBy{it.key.toString()}.joinToString(","){e->
            val v=e.value
            e.key+"="+when(v){is Number,is String->v.toString();is ByteArray->"bytes["+v.size+"]";else->valueType(v)}
        })
        // 四条请求共用会话开始时生成的连接 URL（见 initial SETUP 处的说明）。
        val mediaPath=sessionPath
        val screenReply=try{setupSession.screen(stream)}
            catch(t:RtspClient.StatusException){logSetupEncryptionRoute("video",t.status);throw t}
        // AMCar 的 MIB3 Frida 实证（1.0.51 在 4420 实测稳定）：屏幕流 SETUP 200 之后，真机会在
        // **控制通道**上发一条 iAP detect（POST /command iAPSendMessage），车机回 SYN，之后才 RECORD；
        // 它的原话是「写在事件通道上时 MIB3 根本不读」。
        // 我们这边 20008.2 / 20014 在 SETUP 与 RECORD 之间一个报文都没发，车机在 RECORD 后
        // 1.9–65 ms 关掉控制连接（20014 那次 RECORD 自己还卡了 49 ms，成功会话只要 4 ms）。
        // 补上这条 detect；失败只记日志，不影响后续 RECORD。carvex.iap.armOnAirPlay=0 可关。
        if(System.getProperty("carvex.iap.armOnAirPlay")?.trim()!="0"){
            runCatching{
                c.plist("POST","/command",mapOf(
                    "type" to "iAPSendMessage",
                    "params" to mapOf("data" to byteArrayOf(0xFF.toByte(),0x55,0x02,0x00,0xEE.toByte(),0x10))))
                log("iAP detect marker sent on control channel after screen SETUP; awaiting peer SYN before RECORD")
            }.onFailure{log("iAP detect marker failed: "+(it.message?:it.javaClass.simpleName))}
        }
        // 链路已可用于上行消息：打开 Now Playing 发布器，并把识别阶段暂存的 5000 订阅补上，
        // 否则车机的订阅在 Bootstrap 里被当未知命令丢弃，之后永远不会收到 5001。
        nowPlayingPublisher.linkReady(true)
        // v132(20157)：封面动工第一步。固件 __isSubscribingForMediaItemAttribute（0x1000815ac）
        // 的判定是 "会话订阅表里有没有 0x1a"（x1=0/x3=0x1a 调 containsAttribute），
        // 此前我们只"镜像"车机自己发来的 5000（v96），镜像成功也不足以让它建槽发号。
        // 这里补一条只列 0x1a 的自家 0x5000 订阅（iAP2 里 5000 是双向的，每端各自声明
        // 自己要收的属性），只发一次、失败只记日志，不动任何既有发送路径。
        // setprop carvex.np.ownArtworkSub=0 关闭。
        // v141：subMirror 默认开时，订阅形态由 Bootstrap 握手层"原样镜像对端 5000"负责，
        // 这里不再补发第二种形态，避免同一会话里出现两种 5000 方言。
        if(System.getProperty("carvex.np.subMirror")?.trim()!="0")
            log("[carvex.art] own 0x5000 skipped (subMirror on, bootstrap mirror owns subscription)")
        else if(System.getProperty("carvex.np.ownArtworkSub")?.trim()!="0"){
            // v132 只在 linkReady 处试了一次（20157 现场 ok=false：那一刻链路还在 2048 阶段，
            // dispatch 闸门不放行 5000），等于订阅从未发出、车机自然不给号。v134 改成
            // 后台重试到 CONTROL_READY 之后真正发出为止（最多 30 次 × 150ms），
            // 成功一次即退出；失败只记日志，不触碰任何既有发送路径。
            // v135：还原 iPhone 首订阅形态。iAP2 参数长度含自身 4 字节头（Wire.fields: len=data+4），
            // 所以 v132 的 group0=0004001a 是合法空值属性、不是编码错误——真正与 iPhone 的差异是
            // 内容：iPhone 首订阅发整套 Now Playing 属性位图（组0 17 项 + 组1 16 项），从不只列 0x1a。
            // 这里默认照 iPhone 发全套，窄订阅留 carvex.np.ownArtworkSub.narrow=1 回退。
            val narrow=System.getProperty("carvex.np.ownArtworkSub.narrow")?.trim()=="1"
            // v140(20165)：按 xcertplay（Android 车机端 iAP2 实现，实测能跑通 iPhone 的
            // NowPlaying/封面）的标准订阅模板收敛参数集：组0 媒体项 [1 标题,4 时长,6 专辑,
            // 12 艺术家,0x1a 封面文件传输号]、组1 播放态 [0 状态,1 已播,2 队列序号,3 队列总数,
            // 7 App名]，全部零长度（void，长度字段=4）。
            // v137 全量 17+15 项、v138 只发 0x1c 全量，车机均零回应；固件解析一旦撞到不认识
            // 的子参数会中止整条解析，0x1a 就不落表，发号闸门 __isSubscribingForMediaItemAttribute
            // 必然 false。carvex.np.subTpl=0 回退 v138 全量形态。
            val tpl=System.getProperty("carvex.np.subTpl")?.trim()!="0"
            val tplAttrs=listOf(
                0 to 1,0 to 4,0 to 6,0 to 12,0 to 0x1a,
                1 to 0,1 to 1,1 to 2,1 to 3,1 to 7
            ).map{NowPlayingUpdate.Attribute(it.first,it.second)}
            val attrs=if(narrow)listOf(NowPlayingUpdate.Attribute(0,0x1a))
                else if(tpl)tplAttrs
                else NowPlayingUpdate.implemented.orderedAttributes
            // v137：车机 5000 handler（0x100149fd4 起的"订阅集合落表"）读的是**顶层参数
            // 0x1c（媒体项属性）与 0x12（播放属性）**，不是 group0/group1；集合A 为空时
            // 0x10014a1c8 的 count<1 直接跳过发号主路径（0x10014a53c）→ 永不分配传输号。
            // 20161 实测：订阅 ok=true 但 0 条带值 0x1a，正对这条分支。
            // 现在同一份属性列表同时以 0x1c/0x12 发出，旧组 0/1 默认保留（carvex.np.subLegacyGroups=0 关）。
            val subs0=IapWire.fields(attrs.filter{it.group==0}.map{it.id to ByteArray(0)})
            val subs1=IapWire.fields(attrs.filter{it.group==1}.map{it.id to ByteArray(0)})
            // v138：20162 实测同时发 0/1 + 0x1c/0x12 四组，车机仍零回应（无 5001/5003 入站）。
            // 固件发号判据只看顶层 0x1c 集合是否非空（0x10014a1d0 cmp count,#1），0x12 是播放属性、
            // 与本路径无关。为把报文收到最短可验证形态：默认只发 0x1c 一组；
            // carvex.np.subPlayGroup=1 追加 0x12，carvex.np.subLegacyGroups=1 追加旧组 0/1。
            val legacy=System.getProperty("carvex.np.subLegacyGroups")?.trim()=="1"
            val playGroup=System.getProperty("carvex.np.subPlayGroup")?.trim()=="1"
            val subFields=buildList{
                if(legacy){
                    if(subs0.isNotEmpty())add(0 to subs0)
                    if(subs1.isNotEmpty())add(1 to subs1)
                }
                if(subs0.isNotEmpty())add(0x1c to subs0)
                if((playGroup||tpl)&&subs1.isNotEmpty())add(0x12 to subs1)
            }
            runCatching{
                val worker=Thread{
                    var tries=0
                    while(tries<30){
                        tries++
                        val ok=runCatching{runtime.send(NowPlayingUpdate.START,subFields)}.getOrDefault(false)
                        if(ok){
                            // 组号摘要 + 每组字节数。20162 的 tx 全量十六进制撞上日志单行上限被截断，
                            // 无法确认 0x1c 是否真带出去；这里只留可判读的组号。
                            val tx=subFields.joinToString("|"){String.format("%02x:%d",it.first,it.second.size)}
                            val pids=attrs.joinToString(","){String.format("%02x/%02x",it.group,it.id)}
                            log("[carvex.art] own 0x5000 subscribe sent ok=true tries="+tries+
                                " mode="+(if(narrow)"narrow" else if(tpl)"tpl" else "full")+
                                " attrs="+attrs.size+" groups="+tx+" pids="+pids+
                                " legacy="+legacy+" playGroup="+playGroup);return@Thread
                        }
                        Thread.sleep(150)
                    }
                    log("[carvex.art] own artwork-only 0x5000 subscribe never dispatched after "+tries+" tries")
                }
                worker.isDaemon=true;worker.name="carvex-art-subscribe";worker.start()
            }.onFailure{log("[carvex.art] own artwork-only subscribe spawn failed: "+(it.message?:it.javaClass.simpleName))}
        }
        NowPlayingUpdate.pendingSubscription?.let{
            // v96：先补自家 5000 订阅（闸门放行），再回放车机订阅并推默认态/快照。
            if(System.getProperty("carvex.np.mirror")?.trim()=="1")sendOwnNowPlayingSubscribe(it)
            nowPlayingPublisher.command(NowPlayingUpdate.START,it)
            NowPlayingUpdate.pendingSubscription=null
            log("Now Playing subscription replayed from bootstrap")
        }
        video=connectedSocket(address,screenReply.dataPort)
        // RECORD 没有正文（第 06 章）；发空 plist 会让对端把已配置的流当成无输入。
        // URL 用连接 URL（固件 0x24fda58ec：'recr' 包不设自己的 URL，落到连接 URL
        // `rtsp://<host>/<u64>`），与控制连接同一条会话，不能用 "/"。
        log("RECORD request body=empty; video socket local="+(video?.localPort)+" remote="+(video?.port)+
            " closed="+video?.isClosed+" connected="+video?.isConnected)
        setupSession.start()
        // 屏幕流保活帧（第 07 章 §2.6.1）：固件在同一个生产者里发 128 字节明文头、`0x04 = 2`、
        // 无正文；它是屏幕数据口上的独立存活信号，不是视频流量的备份。周期未在固件中还原，取 1 s。
        // 单次写失败只记日志：保活失败不该把整个会话判死，拆除由对端决定。
        scope.launch{
            while(isActive){
                delay(1000)
                runCatching{keepAliveFrame()}.onFailure{if(isActive)log("video keepalive failed: "+it.javaClass.simpleName)}
            }
        }
        // 心跳：每秒一行，把"谁停了"直接摆出来。卡顿时一眼就能看出是视频不再出帧、
        // 某条音频不再出包，还是控制面还有请求挂着（ctrlPending>0）。
        scope.launch{
            var loggedAt=System.nanoTime()
            var readLoggedAt:Long?=null
            var signature=""
            while(isActive){
                delay(1000)
                val now=System.nanoTime()
                videoDiagnostics.poll()
                if(readLoggedAt?.let{now-it>=5_000_000_000L}!=false){
                    readLoggedAt=now
                    client?.let{log("Control read "+it.readDiagnostics(now))}
                }
                fun age(ns:Long)=if(ns==0L)"-" else ((now-ns)/1_000_000).toString()+"ms"
                val pending=client?.pendingCount?:0
                val audio=audioTransports.entries.sortedBy{it.key}.joinToString(","){ (cat,t)->
                    "c"+cat+"="+t.packetsSent+"/"+age(t.lastPacketNanos)
                }
                // 只看计数（不看时延）：任一计数前进就每秒记，全都停住则降到每 5 s——
                // 这样"停了"既有最后一条活跃记录，也不会把 2000 行历史刷没。
                val next=videoFrames.toString()+"/"+pending+"/"+
                    audioTransports.entries.sortedBy{it.key}.joinToString(","){ it.key.toString()+":"+it.value.packetsSent }
                if(next!=signature||now-loggedAt>=5_000_000_000L){
                    signature=next;loggedAt=now
                    val control=client
                    log("hb video="+videoFrames+"/"+age(lastVideoNanos)+" ctrlPending="+pending+
                        " ctrlReader="+(control?.readerRunning?:false)+
                        " ctrlRxAge="+age(control?.lastMessageNanos?:0L)+
                        " ctrlResponseAge="+age(control?.lastResponseNanos?:0L)+
                        " ctrlTxAge="+age(control?.lastWriteNanos?:0L)+
                        " ctrlOneWayUnanswered="+(control?.oneWayPendingCount?:0)+" audio["+audio+"]")
                }
            }
        }
        return result
    }
    /** 控制会话的事件通道、初版资源模式上报与 feedback 心跳 —— **与有没有屏幕无关**：无屏会话同样要有
     *  地方应答车机的 setNightMode / requestUI / iAPSendMessage，否则车机面对的是一个不说话的端点。
     *  两种结局（有屏 / 无屏）都调用它。 */
    private fun openEventChannel(setup:AirPlaySetupSession.ControlReply,c:RtspClient){
        val eventPort=setup.eventPort
        if(eventPort!=null){
            val events=connectedSocket(address,eventPort);events.soTimeout=0
            var ei:InputStream=events.getInputStream();var eo:OutputStream=events.getOutputStream()
            shared?.let{
                ei=RecordInput(ei,Crypto.hkdf(it,"Events-Salt","Events-Write-Encryption-Key"))
                eo=RecordOutput(eo,Crypto.hkdf(it,"Events-Salt","Events-Read-Encryption-Key"))
            }
            scope.launch {
                try{while(isActive){val r=RtspWire.read(ei);require(r.status==0){"${"Unexpected response on event connection status="}${r.status}"};val (status,b)=event(r,eventSiri);if(!r.headers.containsKey("cseq"))logVerbose("Event notification omitted CSeq; replying without synthetic sequence");RtspClient.reply(eo,r,status,b,allowMissingCSeq=true);eventReplied(r,status,b)}}
                catch(t:Exception){if(isActive)channelFailure("event-reader",t)}
            }
        }else log("SETUP supplied no event channel; control request handler remains active")
        // 低功耗保活（第 13 章 §2.4b）：SETUP 响应带 keepAlivePort 时，另建一条 UDP 流，
        // 按 10 s 发 4 字节包 [type=0x00][len=0x04][2 字节未约束]。
        // 固件：端口读取 _apsession_ensureControlStreamSetup 0x251b5cfe0:66-77；
        //       周期 ___lowPowerKeepAliveController_Resume_block_invoke 0x24fe36730（10s/leeway 1s）；
        //       包布局 _APTPackageLowPowerKeepAliveCreateWithBBuf 0x24fdca3e8 + 0x24fdca744。
        val keepAlivePort=setup.keepAlivePort
        if(keepAlivePort!=null){
            log("low-power keepalive port="+keepAlivePort+" interval=10s")
            scope.launch{
                val socket=try{java.net.DatagramSocket()}catch(t:Exception){channelFailure("keepalive-socket",t);return@launch}
                resources.own(AutoCloseable{socket.close()})
                try{
                    while(isActive){
                        // 类型 0x00、总长 0x04；后两字节固件不校验，置 0。
                        runCatching{socket.send(java.net.DatagramPacket(byteArrayOf(0,4,0,0),4,address,keepAlivePort))}
                            .onFailure{if(isActive)log("low-power keepalive send failed: "+it.javaClass.simpleName)}
                        delay(10_000)
                    }
                }catch(t:Exception){if(isActive)channelFailure("keepalive",t)}
            }
        }else{
            log("low-power keepalive absent (SETUP response has no keepAlivePort)")
        }
        c.plist("POST","/command",modes())
        // HID 武装（第 10 章 §2.6）：固件把 `hidSetInputMode` 发到**传输控制流**，字段是
        // `{uuid, hidInputMode}`；没有武装过的触摸设备，报告可能根本不来。这里逐设备发一次。
        val armTargets=hidArmUuids.distinct()
        var armed=0
        var unsupported=false
        for(uuid in armTargets){
            if(unsupported)break
            val body=mapOf("type" to "hidSetInputMode","params" to mapOf("uuid" to uuid,"hidInputMode" to 0))
            val response=runCatching{c.request("POST","/command",Plist.encode(body))}.getOrElse{
                log("hidSetInputMode transport failure for "+uuid+": "+it.javaClass.simpleName);null
            }?:continue
            when{
                // 501 = 接收端没有实现该命令（例如 RustCarPlay）。不是错误：HID 报告是否可用
                // 取决于对端广告的描述符，不取决于这次“武装”。
                response.status==501->{
                    unsupported=true
                    log("receiver does not implement hidSetInputMode (501); HID reports rely on advertised descriptors")
                }
                response.status in 200..299->armed++
                else->log("hidSetInputMode rejected status="+response.status+" uuid="+uuid)
            }
        }
        if(armed>0)log("HID input mode armed for "+armed+" device(s)")
        // Standard keepalive waits for a reply; low-power UDP above is independent.
        // A control deadline invalidates/aborts the old client before session cleanup,
        // so teardown cannot spend another timeout writing to an already dead socket.
        scope.launch{try{
            CarPlayControlRequests.keepAlive(c)
        }catch(t:Exception){if(isActive)channelFailure("feedback",t)}}
    }
    private fun modes()=mapOf("type" to "modesChanged","params" to screenModes.params())
    /** Compact view of an unsupported command: binary payloads are described, never printed. */
    private fun summarize(values:Map<*,*>):String=values.entries.sortedBy{it.key.toString()}
        .joinToString(",",prefix="{",postfix="}"){
            val value=it.value
            it.key.toString()+"="+when(value){
                // 20015 那轮活了 10.03 秒后车机主动关闭，而它在这 10 秒里反复推的
                // iAPSendMessage 只记了 bytes[26]，内容全丢。小载荷直接打 hex，
                // 才能看出车机到底在要什么（需要 ack 的指令还是 NowPlaying 更新）。
                is ByteArray->"bytes["+value.size+"]"+(if(value.size<=80)" "+hex(value,80) else "")
                is Map<*,*>->summarize(value)
                is List<*>->"list["+value.size+"]"
                else->value.toString().take(64)
            }
        }
    /** Hex preview of a report, for the observation lines: enough to recognise a device's format later. */
    private fun hex(data:ByteArray,limit:Int)=data.take(limit).joinToString(""){(it.toInt() and 255).toString(16).padStart(2,'0')}
    private fun eventReplied(request:RtspMessage,status:Int,body:ByteArray){
        if(status!=200||body.isEmpty())return
        val command=Plist.dictionary(request.body)
        if(command["type"]!="changeModes")return
        val reply=Plist.dictionary(body)
        val params=reply["params"]
        if(params==null){
            // VW-866F v14.14: a rejected changeModes (status:1, no params) must not be echoed
            // as modesChanged with a null body - 866F answers that with 422 and the old
            // modes-writer turned the 422 into a channel failure (TEARDOWN). Overlay
            // negotiations must stay quiet instead of killing the session.
            log("changeModes reply carries no params (reasonStr="+(command["params"] as? Map<*,*>)?.get("reasonStr")+"); modesChanged echo suppressed")
            return
        }
        val notification=mapOf("type" to "modesChanged","params" to params)
        if(modeOutput.trySend(notification).isFailure)throw IOException("Modes notification queue unavailable")
    }
    private fun event(r:RtspMessage,replays:SiriRequests=controlSiri):Pair<Int,ByteArray> =
        events.dispatch{authenticatedEvent(r,replays)}
    private fun authenticatedEvent(r:RtspMessage,replays:SiriRequests):Pair<Int,ByteArray>{
        val path=r.first.split(' ').getOrNull(1)
        if(path=="/feedback")return 200 to byteArrayOf()
        if(path!="/command")return 400 to byteArrayOf()
        logVerbose("RTSP event method="+r.first.substringBefore(" ")+" command="+(path=="/command")+" cseqPresent="+r.headers.containsKey("cseq")+" bodyBytes="+r.body.size)
        // Business dispatch is open only after verification and capability registration. A rejected command
        // body is not a broken transport and must receive a reply on this connection.
        return CommandBoundary.handle(r.body,{log(it)}){decoded->
            if(decoded["type"]=="requestSiri"){
                val params=decoded["params"] as? Map<*,*>
                val raw=params?.get("siriAction")
                val result=replays.handle(r)
                log("RTSP Siri action="+raw+" valueType="+(raw?.javaClass?.simpleName?:"null")+
                    " topLevelAction="+decoded["siriAction"]+" triggerTimestamp="+params?.get("siriTriggerTimestamp")+
                    " cseq="+r.headers["cseq"]+" eventConnection="+(replays===eventSiri)+" status="+result.first)
                result
            } else command(decoded)
        }
    }
    private fun command(p:Map<String,Any?>):Pair<Int,ByteArray> {
        // Every event the car sends leaves one observable line: for a message that is not mapped yet the
        // payload is the only evidence a later mapping can be built on, whether or not a branch below
        // handles its type.
        logVerbose("OBSERVE rtsp command type="+(p["type"] as? String)+" payload="+summarize(p))
        return synchronized(commandLock){when(p["type"]){
            "changeModes"->{
                val params=p["params"] as? Map<*,*>?:return 400 to byteArrayOf()
                val reasonStr=(params["reasonStr"] as? String)?.take(80)
                val resourcesDesc=(params["resources"] as? List<*>)
                    ?.joinToString(","){e->when(e){is Map<*,*>->e.entries.joinToString(";"){(k,v)->"$k=$v"};else->e.toString()}}
                    ?.take(120) ?: "null"
                val proposed=screenModes.propose(params)
                if(proposed==null){
                    log("changeModes not applied reasonStr=$reasonStr resources=[$resourcesDesc] keys=${params.keys}")
                    return 200 to Plist.encode(mapOf("status" to 1))
                }
                val resource=screenModes.requestedResource(params)?:return 400 to byteArrayOf()
                if(resource==1&&screenOwnership?.invoke(proposed.owner==1)!=true){
                    log("changeModes ownership refused resource=$resource owner=${proposed.owner} reasonStr=$reasonStr")
                    return 200 to Plist.encode(mapOf("status" to 1))
                }
                screenModes.commit(proposed)
                val changedAudio=resource==2
                if(changedAudio)audioOwnership.receiverDeclaredModes(proposed)
                log("Resource modes applied resource=${resource} screenOwner=${proposed.owner} audioOwner=${proposed.audioOwner} reasonStr=$reasonStr; receiver acceptance pending")
                200 to Plist.encode(mapOf("status" to 0,"params" to screenModes.params()))
            }
            "forceKeyFrame"->{
                val requested=(p["params"] as? Map<*,*>)?.get("uuid")
                // 固件：未知非空 uuid 不回退、返回成功但不重启（ch10 §2.9）。
                if(requested!=null&&(requested !is String||requested!=screen?.uuid))
                    log("forceKeyFrame for unknown display uuid; acknowledged without restart")
                else requestKeyFrame?.invoke()
                200 to byteArrayOf()
            }
            "iAPSendMessage"->{
                val params=p["params"] as? Map<*,*>?:return 400 to byteArrayOf()
                val data=params["data"] as? ByteArray?:return 400 to byteArrayOf()
                // 200 acknowledges queue acceptance, not completed business handoff.
                val accepted=options.experiment&&runtime.accept(data)
                if(iapEventSeen.getAndIncrement()<5)
                    log("iAP event rx len="+data.size+" accepted="+accepted+" tunnel="+(tunnel!=null))
                (if(accepted)200 else 400) to byteArrayOf()
            }
            "hidSendReport"->{
                val s=screen
                val data=p["hidReport"] as? ByteArray
                // v163：车机在原生界面里点回 CarPlay 时，第一条触摸就会走到这里。
                // 有人碰屏幕就说明它已经回到投射画面，立刻撤掉视频闸门，不等 6 秒到期。
                runCatching{releaseVideo("hid-report")}
                val reportUuid=p["uuid"] as? String
                // 通道确认：本会话第一条 HID 报告先留一行（不管认不认识、有没有屏）。
                // 没有这一行，就是"报告根本没进来"——这是分辨"车机没发"与"我们没认"的分界线。
                if(hidReportsSeen.getAndIncrement()==0L)
                    log("OBSERVE hid report first uuid="+reportUuid+" len="+(data?.size?:-1))
                // 每条报告都留原始字节：此前只打首条，所以"车机到底发了哪些索引值"无从判断。
                // 车机侧的发送端只声明了 Shuffle/Repeat（固件 sendCarPlayMusicCmd 仅引用
                // kHIDMediaButtonIndexShuffle / kHIDMediaButtonIndexRepeat），
                // 实测字节才能确认"上一曲/下一曲"是否真的走 HID，以及它用哪个索引。
                log("OBSERVE hid report uuid="+reportUuid+" len="+(data?.size?:-1)+
                    " hex="+(data?.let{hex(it,32)}?:"-"))
                // Report validation is independent of display availability.
                if(data==null){
                    logOnce("hid:bad-report:"+reportUuid,"OBSERVE hid report not-bytes uuid="+reportUuid)
                    return 400 to byteArrayOf()
                }
                val result=hidKeys.report(reportUuid,data,
                    s?.takeIf{it.touchId==reportUuid}?.touch,s?.width?:1,s?.height?:1,input,carPlayKey)
                if(result.recognized){
                    log("OBSERVE HID dispatch uuid="+reportUuid+" touch="+result.touchMatched+" keys="+
                        result.decoded.joinToString("|"){(prefix,usages)->prefix+":"+usages.sorted().joinToString(","){it.toString(16)}}+
                        " forwarded="+result.accepted+" decoderMisses="+result.decodeFailures)
                    // The report is supported and decoded. Local consumer availability is a
                    // separate delivery result, not an unsupported wire command.
                    return 200 to byteArrayOf()
                }
                // An unrecognised device or report is logged with its bytes: the car decides what it
                // sends, so this line is the only evidence of it before someone presses that key.
                // 同时把它记进监听列表，学习模式里能看到"哪个设备在发"（方向键可能就在这里）。
                // 首见才记：未知设备的报告可能很频繁。
                val unknownKey="hid:unknown:"+reportUuid+"|"+data.size+"|"+(data.lastOrNull()?.toInt()?.and(255)?:0)
                logOnce(unknownKey,"OBSERVE hid unknown uuid="+reportUuid+" bytes="+data.size+" hex="+hex(data,48))
                // 但仍要按"内容"再放行一次：首见去重会把同一设备后续**不同**的报告吞掉，
                // 而"按键不来"恰恰要看的就是那一串变化（例如 03→00→04→00）。
                if(hidUnknownObserved.add(unknownKey))
                    log("OBSERVE hid unknown repeat uuid="+reportUuid+" hex="+hex(data,48))
                BridgeStore.recordCarPlayKey(CarPlayEvents.unknownHid(reportUuid))
                return 400 to byteArrayOf()
            }
            // Car -> phone requests observed in the receiver-side reference material. The fields are
            // confirmed there; what they map to locally is decided by the caller, so a request that
            // nobody acts on is answered 501 rather than silently accepted.
            "requestUI"->{
                val nested=p["params"] as? Map<*,*>
                val url=(nested?.get("url") as? String)?.takeIf{it.isNotBlank()}
                    ?:(nested?.get("urls") as? List<*>)?.filterIsInstance<String>()?.firstOrNull()
                    ?:(p["url"] as? String)?.takeIf{it.isNotBlank()}
                // 固件：params/url 可缺，无 URL 仍通知并成功（ch10 §2.5）。
                if(url==null){
                    // v163：这是车机本地"返回原生系统"图标的语义——它要我们停止投射画面，
                    // 而不是要某个 App 的界面。旧代码回了 200 就什么都不做，车机等不到画面停，
                    // 原生界面自然出不来（现场就是"点了没反应"）。
                    // 20183 日志里这类无 url 的 requestUI 共 7 次，全部走到这条空分支。
                    log("RTSP requestUI without url -> hold video 6s (leave CarPlay UI)")
                    holdVideo(6_000L,"requestUI")
                    runCatching{uiRequest("")}
                    return 200 to byteArrayOf()
                }
                log("${"RTSP requestUI url="}${url}")
                // v163：带 url 的 requestUI 是"切到某个界面"，画面还得继续，撤掉闸门。
                runCatching{releaseVideo("requestUI-url")}
                (if(uiRequest(url))200 else 400) to byteArrayOf()
            }
            "setNightMode"->{
                val nested=p["params"] as? Map<*,*>
                val mode=(p["nightMode"] as? Number)?.toInt()?:(nested?.get("nightMode") as? Number)?.toInt()
                    ?:return 400 to byteArrayOf()
                log("${"RTSP setNightMode mode="}${mode}")
                nightMode(mode)
                200 to byteArrayOf()
            }
            "deviceOfferFocus"->{
                val nested=p["params"] as? Map<*,*>
                fun field(key:String)=(p[key] as? Number)?.toInt()?:(nested?.get(key) as? Number)?.toInt()?:0
                log("RTSP deviceOfferFocus origin=("+field("originXPixels")+","+field("originYPixels")+
                    ") size="+field("widthPixels")+"x"+field("heightPixels"))
                focusOffer()
                200 to byteArrayOf()
            }
            // The voice request carries the action and its trigger time; what the action's values mean
            // is decided by the caller, so an unreadable one is answered 501 rather than guessed at.
            // An event nobody handles is logged with its payload: the field names and shapes the car
            // actually sends are what a later mapping has to be built on.
            else->{log("Unsupported event "+(p["type"] as? String)+" payload="+summarize(p));400 to byteArrayOf()}
        }
    }
    }
    suspend fun createMediaAudio(format:PcmFormat):NegotiatedAudioTransport=createAudio(1,format)
    fun bootstrapAudioPlan():List<CarPlayAudioPlan.Selection> =
        CarPlayAudioPlan.bootstrapPlayback(receiverAudio,PcmFormat(48000,2)){format->
            runCatching{AudioCodecSupport.encoders(format).isNotEmpty()}.getOrDefault(false)
        }
    /** Who owns main audio right now, for status and logs. */
    fun mainAudioOwner()=audioOwnership.state()
    /** 会话是否具备车机麦克风能力（/info 里 type100 的输入掩码），与“流是否已建立”无关。
     *  CarWith 询问“车机麦克风可用吗”时回答的是能力；流仍按需在语音开始时建立。 */
    fun microphoneInputAvailable():Boolean =
        receiverAudio.any{entry->entry.streamType==100&&entry.inputMask!=null&&entry.inputMask!=0L}
    /** Cache real metadata until this Link subscribes. False means no selected update was sent. */
    fun nowPlaying(track:NowPlayingUpdate.Track,replaceMedia:Boolean=false):Boolean =
        nowPlayingPublisher.update(track,replaceMedia)
    /** 封面数据面单帧上限：远小于车机常规 2048 MTU，保证每块都在它的接收预算内。 */
    private val ARTWORK_MAX_FRAME_BYTES=1024
    /** 同一张封面在该窗口内不重发；超过就重发一次，避免"内容没变永远不发"。 */
    private val ARTWORK_RESEND_MS=5_000L          // 探针版：5 秒就允许重发，尽快把 9 种文件类型跑一遍
    /** 文件类型探针：每张封面换一个 fileType（0..8），日志里带出来，用来定位 866F 认哪一种。 */
    private val artworkTypeProbe=java.util.concurrent.atomic.AtomicInteger(0)
    private val artworkTransferId=java.util.concurrent.atomic.AtomicInteger(0)
    private val lastArtworkFingerprint=java.util.concurrent.atomic.AtomicReference<String?>(null)
    @Volatile private var lastArtworkAtMs=0L
    @Volatile private var skipLoggedFor:String?=null
    /** 封面是数据面工作：单独一条线程排队，绝不占事件线程，也不与控制会话的发送顺序混在一起。 */
    private val artworkSender=java.util.concurrent.Executors.newSingleThreadExecutor{task->
        Thread(task,"carvex-artwork").apply{isDaemon=true}
    }
    /** 封面"晚渲染"补报用的定时线程：不能让发送线程 sleep，否则会卡住下一张封面。 */
    private val artworkReannouncer=java.util.concurrent.Executors.newSingleThreadScheduledExecutor{task->
        Thread(task,"carvex-artwork-reannounce").also{it.isDaemon=true}
    }
    /** 交替实验：偶数 ID 不立即发结束包，等下一张封面到来时才补发，
     *  让传输对象保持"接收中"状态，车机想过多久来读都能读到。 */
    // v94(20108)：deferredComplete（奇偶挂"待补发 complete"实验）已删除，见 artwork() 注释。
    /** v94(20108)：上一张传输是否已 inline complete 并收到车机 complete ACK。
     *  6.2 实证（119 次传输 60/59 严格交替）：cancel 一个"已完成"的传输会把车机
     *  封面槽打进死状态，下一张 start 必 1200ms 超时；真 iPhone（固件日志串
     *  `cancel previous transfer: id=%d(%d) type=%d(%d) state=%d` 带 state 反推）
     *  只 cancel 未完成传输、从不 cancel 已完成传输。 */
    @Volatile private var lastArtworkCompleted=false
    /** v97：最近一次投递的归一化 JPEG。车机拉取响应（serveArtworkPull）从这里取数。 */
    @Volatile private var lastArtworkJpeg:ByteArray?=null
    /** v97(20118)：车机拉取响应。固件证据链（accessoryd）：
     *  - 封面发布唯一入口 triggerMediaItemArtworkUpdate→invokeHandler(0,0xc9,data)
     *    （_ACCNowPlayingPlatformDelegate.nowPlayingMediaItemArtworkDidUpdate: 就是这个尾调用）；
     *  - 处理器建条目路径：分配 bufferId → 发 5001(group0/0x1a=新id) → 等手机按这个 id 送文件；
     *  - __handleFileTransferEnd 校验 currentTransferInfo(transferID,valid,type)，只有车机
     *    自己发起的拉取才置位；我们自选报号的推送数据永远 valid=0 被丢弃。
     *  6.5 日志：车机从未发过入站 5001（拉取从未发生）——车机的订阅周期全部早于 v96 镜像。
     *  纪律：不带 5001 报号（车机已记 currentTransferInfo，再报号会走它的 cancel-previous
     *  路径把刚建的拉取槽拆掉）；不带指纹去重（车机点名要，必须给）。 */
    private fun serveArtworkPull(carId:Byte):Boolean {
        val idStr=(carId.toInt() and 0xff).toString()
        val jpeg=lastArtworkJpeg
        if(jpeg==null){log("[carvex.np] pull id=$idStr: no artwork cached yet; ignored");return false}
        if(pendingArtworkAck!=null){log("[carvex.np] pull id=$idStr: another transfer in flight; skipped");return false}
        val sessionId=runtime.fileTransferSession()
        if(sessionId==null){log("[carvex.np] pull id=$idStr: no file-transfer session");return false}
        val negotiated=runtime.maxSessionPacketBytes()
        val mtu=minOf(negotiated,ARTWORK_MAX_FRAME_BYTES)
        val perPacket=mtu-2
        if(perPacket<8){log("[carvex.np] pull skipped: iAP session MTU too small mtu=$mtu");return false}
        artworkSender.execute{
            runtime.resetSessionDataFailure()
            val start=ArtworkFileTransfer.start(carId,jpeg.size.toLong(),
                fileType=2,bufferId=(carId.toLong() and 0xff),fileName="artwork.jpg")
            runtime.sessionInboundListener={sid,payload->onArtworkInbound(sid,payload)}
            val ack=ArtworkAck(carId)
            pendingArtworkAck=ack
            log("[carvex.np] pull serve id=$idStr bytes="+jpeg.size+
                " chunks="+((jpeg.size+perPacket-1)/perPacket)+" start sent")
            var failure=sendArtworkPacket(sessionId,start)
            if(failure==null){
                val t0=System.nanoTime()
                val gotStart=try{ack.start.await(1200,java.util.concurrent.TimeUnit.MILLISECONDS)}
                    catch(e:InterruptedException){Thread.currentThread().interrupt();false}
                log("[carvex.np] pull start ack got=$gotStart ms="+((System.nanoTime()-t0)/1_000_000))
                if(gotStart){
                    var offset=0;var sent=0
                    val total=(jpeg.size+perPacket-1)/perPacket
                    while(offset<jpeg.size&&failure==null){
                        val end=minOf(jpeg.size,offset+perPacket)
                        // v99：末块带 0x40 触发车机 Success（缓存填充的唯一完成信号），
                        // 首块带 0x80 对齐车机自家发送约定。
                        failure=sendArtworkPacket(sessionId,ArtworkFileTransfer.chunk(carId,
                            jpeg.copyOfRange(offset,end),first=sent==0,last=sent+1==total))
                        if(failure==null){
                            offset=end;sent++
                            if(sent%4==0)Thread.sleep(20)
                        }
                    }
                }
                if(failure==null){
                    failure=sendArtworkPacket(sessionId,ArtworkFileTransfer.complete(carId))
                    if(failure==null){
                        val t1=System.nanoTime()
                        val gotComplete=try{ack.complete.await(1200,java.util.concurrent.TimeUnit.MILLISECONDS)}
                            catch(e:InterruptedException){Thread.currentThread().interrupt();false}
                        log("[carvex.np] pull complete ack got=$gotComplete ms="+((System.nanoTime()-t1)/1_000_000))
                    }
                }
            }
            pendingArtworkAck=null
            log("[carvex.np] pull serve done id=$idStr failure="+(failure?.let{it.javaClass.simpleName}?:"none"))
        }
        return true
    }
    private fun nextArtworkTransferId():Byte {
        // 0 留给"没有传输"，其余循环使用；同一时刻只跑一条传输。
        val next=artworkTransferId.updateAndGet{value->if(value>=255)1 else value+1}
        return next.toByte()
    }
    /** 发出的数据面帧要等链路 ACK 才算"进去了"：异步提交 + 有界等待。 */
    /**
     * 车机在会话 2 上回的 `[id]01` / `[id]02` 是它对本次文件传输的应答。
     * 2.9 的时间线里这两帧是在我们把 16 块数据全轰完、并发出结束包之后才回来的
     * （start .196 → chunks … → complete .224 → `01` .226 → `02` .359）：
     * 也就是它在数据到齐之后才把传输对象建好，数据自然被丢掉。
     * 现在改成真正等它：发完开始包，等 `01`，再送块，再等 `02`。
     */
    private class ArtworkAck(val id:Byte){
        val start=java.util.concurrent.CountDownLatch(1)
        val complete=java.util.concurrent.CountDownLatch(1)
        /** v143：0x05=SUCCESS（车机已入库），0x02=CANCEL（它放弃了这次传输）。 */
        @Volatile var success=false
        @Volatile var cancelled=false
    }
    @Volatile private var pendingArtworkAck:ArtworkAck?=null
    private fun onArtworkInbound(sessionId:Int,bytes:ByteArray){
        val ack=pendingArtworkAck?:return
        if(bytes.size<2||bytes[0]!=ack.id)return
        // v143：v142 现场四条传输全是 [id]01 → [id]05 → [id]02。0x05 是 SUCCESS（文件已入库），
        // 0x02 是 CANCEL。此前只认 1/2，于是把 CANCEL 当成完成确认，SUCCESS 反而从未被识别。
        when(bytes[1].toInt() and 0x0f){
            1->if(ack.start.count>0)ack.start.countDown()
            5->{ack.success=true;if(ack.complete.count>0)ack.complete.countDown()}
            2->{ack.cancelled=true;if(ack.complete.count>0)ack.complete.countDown()}
        }
    }
    private fun sendArtworkPacket(sessionId:Int,packet:ByteArray,timeoutMs:Long=8000):Throwable? {
        val done=java.util.concurrent.CountDownLatch(1)
        val failure=java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        if(!runtime.sendSessionRaw(sessionId,packet){t->failure.set(t);done.countDown()})
            return IOException("iAP session data submit rejected")
        val finished=try{done.await(timeoutMs,java.util.concurrent.TimeUnit.MILLISECONDS)}
            catch(e:InterruptedException){Thread.currentThread().interrupt();false}
        if(!finished)return java.net.SocketTimeoutException("iAP session data not acknowledged in "+timeoutMs+"ms")
        return failure.get()
    }
    /**
     * 封面投递：建立文件传输 → 在 5001 里报出封面传输 ID → 分块送 JPEG → 结束。
     *
     * 两道门控，保证不会乱来：
     *  1. 车机 SYN 里没有 kind=1（文件传输）会话 → 整段 no-op，一帧都不发；
     *  2. `carvex.artwork.transfer=0` → 退回"只出 id 不出图"的原行为。
     * 失败只作废这一张封面，控制会话（正在播放的媒体/视频/音频）不受影响。
     */
    /**
     * 5001 里"当前封面 = 这个传输 ID"。只发 group0 子参数这一种层级：
     * 3.1 的数据证明加上顶层 0x1a 之后车机连"开始确认"(`[id]01`) 都不再回了，
     * 而 group0 形状能拿回 `01`+`02`——顶层那条会把它弄没，已删。
     */
    private fun announceArtwork(transferId:Byte,stage:String):Boolean {
        // v95(20109) 报号宽度恒定 u8（规范形态 MediaItemArtworkFileTransferIdentifier=uint8）：
        // v76 的奇偶对照实验（偶数张 u16）从未关闭。6.4 实车（20108，槽位纪律已生效）证明
        // u16 报号的传输 start ack 必超时（id=2/4 全败），u8 报号全绿（id=1/3/5 全过）——
        // 车机按 u8 匹配报号 id 与建立包，u16 的 "0002" 匹配不上，fileTransfer 对象建不起来。
        // 与 v94 的 cancel 纪律合并后，传输序列不再有任何交替变量。
        val param=byteArrayOf(transferId)
        val child=IapWire.fields(listOf(0x1a to param))
        // 3.6 抓到过 sent=false：取件码根本没送出去，车机自然无从取件。
        // 发送失败必须重试，否则"以为报了其实没报"。
        var sent=false
        for(attempt in 1..3){
            sent=runCatching{runtime.send(NowPlayingUpdate.ID,listOf(0 to child))}.getOrElse{false}
            if(sent)break
            log("artwork announce $stage retry attempt=$attempt failed")
            try{Thread.sleep(100)}catch(e:InterruptedException){Thread.currentThread().interrupt();break}
        }
        log("artwork announce $stage 5001 group0/0x1a id="+(transferId.toInt() and 0xff)+
            " width=u8 param="+param.joinToString(""){String.format("%02x",it)}+" sent=$sent")
        return sent
    }

    /** 交替探针已废弃（v93 关闭，见 artwork() 内注释）：恒定 JPEG。 */
    @Volatile private var lastArtworkTransferId:Byte? = null

    fun artwork(jpegIn:ByteArray):Boolean {
        // v93(20107) 关闭 v69 的 JPEG/PNG 交替实验（commit 1f6efe9）：6.2 实车日志
        // （3ea013bd，transferId 2..6）证明 55337/321056 字节交替不是两张不同封面，
        // 而是本函数把同一张图轮流编成两种格式、fileName 随之在 artwork.jpg/artwork.png
        // 之间切换——车机封面槽每 15 秒换一次解码格式，永远拿不到稳定形态。
        // 恒定 JPEG（归一管线的原生输出），字节形态与文件名一致，不再引入第二种编码。
        val jpeg=jpegIn
        val fileName="artwork.jpg"
        log("artwork payload form=jpeg bytes="+jpeg.size+" name="+fileName+
            " dataPlane="+(if(ArtworkFileTransfer.DATA_PLANE_V99) "v99(type2+0x80/0x40)" else "v98gate-off(type3,peer-drops)"))
        lastArtworkJpeg=jpeg
        if(System.getProperty("carvex.artwork.transfer")?.trim()=="0"){
            log("artwork transfer disabled by carvex.artwork.transfer=0; id only")
            return false
        }
        val sessionId=runtime.fileTransferSession()
        if(sessionId==null){
            log("artwork id ready but the peer proposed no kind1 (file-transfer) session; nothing sent")
            return false
        }
        // 协商 MTU 在个别重同步里会冲到 65535（车机自己提的），照它切块会把整张 21KB 图
        // 塞进一帧发出去——866F 的常规 MTU 只有 2048。这里给分块加一个保守上限，
        // 片数多一点但每帧都在车机吃得住的大小内。
        val negotiated=runtime.maxSessionPacketBytes()
        val mtu=minOf(negotiated,ARTWORK_MAX_FRAME_BYTES)
        val perPacket=mtu-2
        if(perPacket<8){log("artwork transfer skipped: iAP session MTU too small mtu=$mtu");return false}
        // CarWith 会隔几秒重发同一张封面。同一份字节没必要反复传：只在内容变化时发，
        // 否则每次都在链路里刷 20 多 KB，既浪费窗口也淹没日志。
        val fingerprint=java.security.MessageDigest.getInstance("SHA-256").digest(jpegIn)
            .joinToString(""){String.format("%02x",it)}
        // CarWith 每 2–4 秒就把同一首歌、同一张封面再递一次。原来"只要同内容就永久跳过"，
        // 顺手每来一次打一行 skipped —— 2000 行环形缓冲十几分钟就被这类噪声刷满，
        // 真正那次发送的证据被挤掉，日志等于白导。改成：
        //   1) 同内容只在 ARTWORK_RESEND_MS 内跳过，之后允许重发一次（也顺便当探针用）；
        //   2) 跳过这件事每张封面只记一行，不再刷屏。
        val nowMs=android.os.SystemClock.elapsedRealtime()
        if(fingerprint==lastArtworkFingerprint.get()&&nowMs-lastArtworkAtMs<ARTWORK_RESEND_MS){
            if(skipLoggedFor!=fingerprint){
                skipLoggedFor=fingerprint
                log("artwork unchanged fingerprint="+fingerprint.take(16)+
                    "; skipped until "+(ARTWORK_RESEND_MS/1000)+"s or a new cover")
            }
            return false
        }
        lastArtworkFingerprint.set(fingerprint)
        lastArtworkAtMs=nowMs
        skipLoggedFor=null
        val transferId=nextArtworkTransferId()
        val chunkCount=(jpeg.size+perPacket-1)/perPacket
        log("artwork transfer submitted session=$sessionId transferId=$transferId chunks=$chunkCount"+
            " bytes="+jpeg.size+" mtu=$mtu")
        artworkSender.execute{
            runtime.resetSessionDataFailure()
            // v94(20108) cancel 纪律（6.2 日志 119 次传输实证）：
            // - 上一张已完成（inline complete + ACK）→ 绝不 cancel。cancel 已完成传输
            //   会把车机槽位打进死状态，下一张 start 1200ms 超时（id2/4/6/8 全部如此）。
            // - 上一张 start 失败/发送失败 → 照 iOS 语义 cancel（slot 还挂在未完成态）。
            // complete 一律 inline 且不再奇偶挂"待补发"（v5x 遗留实验：偶数张重复
            // complete 恰好把槽位捋顺才造成 60/59 交替——删掉后序列恒定，不再靠运气）。
            if(lastArtworkTransferId!=null&&!lastArtworkCompleted){
                val prev=lastArtworkTransferId!!
                lastArtworkTransferId=null
                val r=sendArtworkPacket(sessionId,ArtworkFileTransfer.cancel(prev))
                log("artwork cancel unfinished id=$prev failure="+r)
            }else if(lastArtworkTransferId!=null){
                log("artwork previous completed id=$lastArtworkTransferId; no cancel (slot auto-replace)")
            }
            lastArtworkTransferId=transferId
            lastArtworkCompleted=false
            // v57 那次 0..8 全扫是在 bufferId=0 的无效状态下做的（车机连 01 都不给），结论作废。
            // 现在建立包已被正常接受，文件类型重新成为未验证变量：按封面依次换 0..8。
            // iOS artwork 路径调用 `iAP2FileTransferTypeData(record, 0)`，参数是 0。
            // 3.9 决定性证据：fileType=0..8 各试三轮，只有 2 能拿到 `[id]01`（3ms），
            // 其余全部 1200ms 超时无确认；且 type=2 时结束包确认只要 2ms（其余 0ms 但传输对象没建起来）。
            // 说明对端只把 2 当成可用的文件类型——之前所有版本填的 4 其实一直被拒，
            // "传输对象没被创建"才是封面永远空白的根因。
            val probeType=2
            log("artwork start type=$probeType probe=done")
            // 4.4 证明 type=2 已经是唯一可用的布局（车机对 2 的解析是"无文件名、无 bufferID"），
            // 而 iOS 自身在"数据型"传输里用的是 10 字节短包：[id][4][4B][总长BE32]，不带类型/尾/名字。
            // v72 起奇数张发 full32、偶数张发短包，单变量对照"布局"这一维。
            // 4.6 暴露：short10 走偶数、post-only 也走偶数，两个实验叠在一组，
            // 结果偶数张全是"被拒的 short10 + 没报号"，等于什么都没测到。
            // v74 起 short10 彻底停用（4.5/4.6 已证明它必被拒），奇偶只留给"报号时机"。
            val useShort=false
            val start=if(useShort)
                ArtworkFileTransfer.start(transferId,jpeg.size.toLong(),
                    fileType=probeType,bufferId=0,fileName=fileName,short=true)
            else
                ArtworkFileTransfer.start(transferId,jpeg.size.toLong(),
                    fileType=probeType,bufferId=(transferId.toLong() and 0xff),fileName=fileName)
            log("artwork start form="+(if(useShort)"short10" else "full32")+
                " bufferId="+(if(useShort)0L else (transferId.toLong() and 0xff))+" fileType=$probeType")
            log("artwork start datagram bytes="+start.size+" hex="+
                start.joinToString(""){String.format("%02x",it)})
            // 3.6 证明 `[id]01` 是建立包的确认，不是"点单"：报号成功后车机并不主动取件。
            // 所以回到 push：先报号，再建传输，再分块。
            log("artwork ordering=pre id=$transferId")
            runtime.sessionInboundListener={sid,payload->onArtworkInbound(sid,payload)}
            val ack=ArtworkAck(transferId)
            pendingArtworkAck=ack
            // 4.5 里 full32 + type2 依旧全绿却不出图。剩下唯一没动过的维度是报号时机：
            // iOS 是先建 transfer、再把 0x1a 报给车机；而我们在建包之前就报了号，
            // 车机可能先登记"这张封面等文件"，等不到就把它挂成空白。
            // v73 起偶数张改成"只在传完之后报号"，奇数张维持现状做对照。
            // 5.0 决定性证据：不先报号的偶数张（post-only 臂）start 全部 got=false ms=1200，
            // 先报号的奇数张全部 got=true ms=2~3。说明车机只接受"它已经被通知过 ID"的建立包，
            // 报号必须在 start 之前。v76 恢复为始终先报号。
            announceArtwork(transferId,"pre-start")
            var failure=sendArtworkPacket(sessionId,start)
            if(failure!=null){
                log("artwork transfer abandoned at start: "+failure.javaClass.simpleName+" "+(failure.message?:""))
                lastArtworkFingerprint.set(null)
                return@execute
            }
            val started=System.nanoTime()
            val gotStart=try{ack.start.await(1200,java.util.concurrent.TimeUnit.MILLISECONDS)}
                catch(e:InterruptedException){Thread.currentThread().interrupt();false}
            log("artwork start ack got=$gotStart ms="+((System.nanoTime()-started)/1_000_000))
            var offset=0
            var sent=0
            val total=(jpeg.size+perPacket-1)/perPacket
            while(offset<jpeg.size){
                val end=minOf(jpeg.size,offset+perPacket)
                // v99：分块 type 3→2 + 末块 0x40（车机 Success 触发位）+ 首块 0x80。
                val packet=ArtworkFileTransfer.chunk(transferId,jpeg.copyOfRange(offset,end),
                    first=sent==0,last=sent+1==total)
                failure=sendArtworkPacket(sessionId,packet)
                if(failure!=null){
                    log("artwork transfer abandoned at chunk="+sent+" offset="+offset+"/"+jpeg.size+
                        ": "+failure.javaClass.simpleName+" "+(failure.message?:""))
                    lastArtworkFingerprint.set(null)
                    return@execute
                }
                offset=end;sent++
                // 车机 ack 结束包只用 0~2ms，说明它只确认"收到了这一帧"，
                // 真正的落盘/解码是之后异步做的。给它 20ms 的喘息窗口，避免 23 块在 100ms 内砸完。
                if(sent%4==0)Thread.sleep(20)
                if(sent==1||sent==chunkCount||sent%8==0)
                    log("artwork chunk progress "+sent+"/"+chunkCount+" bytes="+offset)
            }
            // v143：v142 现场每条 SUCCESS 之后紧跟一条 CANCEL，怀疑是我们末块之后多发的
            // 独立 COMPLETE(0x05) 被车机当成异常操作后清槽。真机链路只用末块 0x40 表示完成，
            // 没有独立成功包，故默认不发；carvex.art.completePacket=1 可回退。
            if(System.getProperty("carvex.art.completePacket")?.trim()=="1"){
            failure=sendArtworkPacket(sessionId,ArtworkFileTransfer.complete(transferId))
            if(failure!=null){
                log("artwork transfer abandoned at complete: "+failure.javaClass.simpleName+" "+(failure.message?:""))
                lastArtworkFingerprint.set(null)
                return@execute
            }
            }else log("[carvex.art] standalone complete skipped")
            val endAt=System.nanoTime()
            val gotComplete=try{ack.complete.await(1200,java.util.concurrent.TimeUnit.MILLISECONDS)}
                catch(e:InterruptedException){Thread.currentThread().interrupt();false}
            log("artwork complete ack got=$gotComplete kind="+(if(ack.success)"success" else if(ack.cancelled)"cancel" else "none")+
                " ms="+((System.nanoTime()-endAt)/1_000_000))
            pendingArtworkAck=null
            lastArtworkCompleted=ack.success
            log("artwork transfer complete session=$sessionId transferId=$transferId chunks=$sent"+
                " bytes="+jpeg.size+" ack=$gotComplete success="+ack.success+" cancel="+ack.cancelled)
            // iOS 的完成回调叫 _artworkFileTransferIDSent：ID 可能是在传送真正结束之后才作数，
            // 所以完成后再各发一遍同样两种层级。
            announceArtwork(transferId,"post-complete")
            // 关键：5001 是状态更新。之后每条标题/进度更新都必须继续带同一个 0x1a，
            // 否则刚挂上的封面会被下一条更新清掉。
            val stateful=runCatching{nowPlayingPublisher.artwork(transferId)}.getOrElse{false}
            log("artwork state set id=$transferId sent=$stateful")
            // v144：补报改成"完整媒体项快照"而不是只带 0x1a 的单字段增量。
            // 只带 0x1a 的 5001 在车机看来是一次"没有变化的属性更新"，往往被直接忽略，
            // 于是封面要等下一次真正重绘（下一条进度/下一首）才出现——这就是切歌后延迟的来源。
            // 发完整快照会强制它重建媒体项并重新取图；节奏也提前到 0.15s / 0.6s / 2s。
            // carvex.art.reannounceFull=0 回退旧形态。
            val fullReannounce=System.getProperty("carvex.art.reannounceFull")?.trim()!="0"
            for((n,delay) in listOf(600L).withIndex()){
                val id=transferId
                artworkReannouncer.schedule({
                    val full=if(fullReannounce)runCatching{nowPlayingPublisher.artwork(id)}.getOrElse{false} else false
                    if(!full)runCatching{announceArtwork(id,"reannounce"+(n+1))}
                    else log("[carvex.art] reannounce"+(n+1)+" full snapshot sent id="+(id.toInt() and 0xff))
                },delay,java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }
        return true
    }
    /** v147：进度增量。只带组1 的 0（播放状态）与 1（elapsed），不动媒体项属性。
     *  整卡完整快照每秒一推会让 866F 重绘整张卡片，观感就是"进度条一卡一卡"；
     *  真机在稳态下只推变化项。 */
    fun nowPlayingProgress(elapsedMs:Long,status:Int=1):Boolean =
        runCatching{
            val body=IapWire.fields(listOf(0 to byteArrayOf(status.toByte()),1 to IapWire.be32(elapsedMs)))
            runtime.send(NowPlayingUpdate.ID,listOf(1 to body))
        }.getOrElse{false}
    /** Firmware message 5201. The caller must have an active 5200 subscription. */
    fun navigationRouteUpdate(values:List<Pair<Int,ByteArray>>):Boolean =
        if(!NavigationGuidance.active) false
        else runtime.send(0x5201,NavigationGuidance.routeGuidanceUpdate(values))
    fun navigationManeuverUpdate(values:List<Pair<Int,ByteArray>>):Boolean =
        if(!NavigationGuidance.active) false else runtime.send(0x5202,NavigationGuidance.maneuverUpdate(values))
    fun navigationLaneUpdate(values:List<Pair<Int,ByteArray>>):Boolean =
        if(!NavigationGuidance.active) false else runtime.send(0x5204,NavigationGuidance.laneGuidance(values))
    /** Prefer implemented wireless codec from the announcement; PCM is an explicit compatibility fallback. */
    suspend fun createAudio(category:Int,source:PcmFormat,onMicrophone:(suspend (ByteArray,PcmFormat)->Boolean)?=null):NegotiatedAudioTransport = withContext(Dispatchers.IO){
        val began=System.nanoTime()
        log("Audio setup gate category=$category phase=wait monoNs=$began")
        audioSetupLock.lock()
        try{
            log("Audio setup gate category=$category phase=entered waitMs="+(System.nanoTime()-began)/1_000_000)
            createAudioLocked(category,source,onMicrophone)
        }finally{audioSetupLock.unlock()}
    }
    private suspend fun createAudioLocked(category:Int,source:PcmFormat,onMicrophone:(suspend (ByteArray,PcmFormat)->Boolean)?):NegotiatedAudioTransport {
        check(!stopping){"Audio session stopping"}
        val wantsInput=category==3&&onMicrophone!=null
        val selected=CarPlayAudioPlan.selectPlayback(receiverAudio,category,source,
            requireDuplex=wantsInput,supportsCapture={format->
                format.codec==CarPlayAudioPlan.Codec.PCM16||runCatching{AudioCodecSupport.decoders(format).isNotEmpty()}.getOrDefault(false)
            },excludedRoutes=if(category==2)rejectedPromptRoutes else emptySet()){format->
            val encoders=runCatching{AudioCodecSupport.encoders(format)}.getOrDefault(emptyList())
            log("Audio category="+category+" local "+format.codec+"/"+format.rate+"/"+format.channels+" encoders="+encoders.joinToString())
            encoders.isNotEmpty()
        }?:throw UnsupportedOperationException("No implemented local/receiver audio intersection for category="+category)
        val route=selected.route
        val candidate=selected.format
        log("Audio category="+category+" selected type="+route.type+"/"+route.purpose+" codec="+candidate.codec+"/"+candidate.rate+"/"+candidate.channels)
        if(category==1){
            // 抓包诊断：媒体优先 102/media；102 无格式或本机无编码器时回退 100/media。
            // 有的车机按 type 而不是 audioType 分类，回退到 100 时会把音乐显示成语音。
            val advertised102=CarPlayAudioPlan.playbackCandidates(receiverAudio,CarPlayAudioPlan.media,source)
            val encodable102=advertised102.count{format->
                runCatching{AudioCodecSupport.encoders(format).isNotEmpty()}.getOrDefault(false)}
            log("Audio category=1 route check: type102 advertised="+advertised102.size+" encodable="+encodable102+
                " selected="+route.type+"/"+route.purpose+
                (if(route.type==100)" (media fell back to type100; receiver may classify by type)" else ""))
        }
        val secret=shared?:throw UnsupportedOperationException("Audio RTP profile requires HomeKit; MFiSAP audio is not established")
        val control=client?:error("No control session")
        val format=candidate.decodedPcm
        val duplex=wantsInput&&CarPlayAudioPlan.duplexSupported(receiverAudio,route,candidate)
        val id=Crypto.random.nextLong().and(Long.MAX_VALUE).coerceAtLeast(1)
        val streamKey=audioKey(route.type,route.purpose)
        val udp=DatagramSocket(null)
        val rtcp=try{DatagramSocket(null)}catch(t:Throwable){udp.close();throw t}
        val lease=try{audioStreams.reserve(route.type,route.purpose,id)}catch(t:Throwable){udp.close();rtcp.close();throw t}
        var setupAttempted=false
        var microphone:CarPlayMicReceiver?=null
        val owned=java.util.concurrent.atomic.AtomicBoolean(false)
        val released=java.util.concurrent.atomic.AtomicBoolean(false)
        val transportRef=java.util.concurrent.atomic.AtomicReference<NegotiatedAudioTransport?>()
        suspend fun finishClose(needsTeardown:Boolean){
            // A cancelled SETUP must still return its main-audio reservation and finish
            // the closing barrier. RTSP retains its own bounded response timeout.
            withContext(NonCancellable){
            var closeError:Throwable?=null
            try{
                // Serialize ownership bookkeeping, but never hold this lock while waiting for TEARDOWN.
                if(category==1||category==3){
                    audioOwnershipLock.lock()
                    try{
                        // VW-866F v14.14: a healthy mid-session audio close must NOT announce
                        // main-audio release - 866F answers that with an RST (90(1) 2ca997d3/
                        // cf22ea8c SocketException right after releaseOwn). iPhone holds main
                        // audio until session end; reset locally only, announce nothing.
                        if(owned.compareAndSet(true,false)&&mainAudioUsers.decrementAndGet()==0)audioOwnership.releaseOwnSilent()
                    }finally{audioOwnershipLock.unlock()}
                }
            }catch(t:Throwable){closeError=t}
            try{
                if(needsTeardown&&!stopping)control.plist("TEARDOWN",connectionPath?:"/",mapOf("streams" to listOf(AudioTeardownDescriptor.forType(route.type))))
            }catch(t:Throwable){if(closeError==null)closeError=t else closeError.addSuppressed(t)}
            finally{
                transportRef.get()?.let{audioTransports.remove(category,it)}
                if(closeError==null)audioStreamIds.remove(streamKey)
                audioStreams.completeClose(lease,closeError)
            }
            closeError?.let{log("Audio category="+category+" release not confirmed: "+it.javaClass.simpleName+"; same-type replacement suppressed")}
            }
        }
        try{
            // Count a main-audio reservation before SETUP, not only after its first PCM packet.
            // Otherwise an older stream can release ownership while this one is still starting.
            if(category==1||category==3){
                val ownershipBegan=System.nanoTime()
                log("Audio ownership category=$category phase=wait monoNs=$ownershipBegan")
                audioOwnershipLock.lock()
                try{
                    log("Audio ownership category=$category phase=entered waitMs="+(System.nanoTime()-ownershipBegan)/1_000_000)
                    audioOwnership.takeOwn();mainAudioUsers.incrementAndGet();owned.set(true)
                    log("Audio ownership category=$category phase=reserved users="+mainAudioUsers.get())
                }
                finally{audioOwnershipLock.unlock()}
            }
            Bootstrap.bind(network,udp,options.bindNetwork,::pinningRefused);Bootstrap.bind(network,rtcp,options.bindNetwork,::pinningRefused)
            val localAddress=requireNotNull(localMediaAddress)
            udp.bind(InetSocketAddress(localAddress,0));rtcp.bind(InetSocketAddress(localAddress,0))
            val retransmit=AudioRtpRetransmit(rtcp,address,log)
            val key=Crypto.hkdf(secret,"DataStream-Salt$id","DataStream-Output-Encryption-Key")
            // Prepare the real input socket/decoder before advertising input=true.
            if(duplex){
                microphone=CarPlayMicReceiver.create(udp,address,0,
                    key=Crypto.hkdf(secret,"DataStream-Salt$id","DataStream-Input-Encryption-Key"),
                    alternateKey=key,format=candidate,controlPort=null,
                    output=requireNotNull(onMicrophone),log=log)
                check(requireNotNull(microphone).ready){"Microphone receiver stopped before SETUP"}
            }
            // Offer the implemented route capability, without a diagnostic override.
            // Writers receive only the validated result, never a second local override.
            val offeredRed=AudioRedundancyPolicy.offerFor(route)
            val description=AudioSetupDescription.playback(route,candidate,id,rtcp.localPort,
                inputPort=udp.localPort.takeIf{duplex},offerRedundancy=offeredRed)
            log("Audio latency category="+category+" requestedMs="+description["audioLatencyMs"]+
                " receiver="+AudioLatencyCapabilities.summary(receiverAudioLatencies,route.type,route.purpose)+
                "; declared values, not measured speaker delay")
            log("Audio SETUP fields category="+category+" spf="+(description["spf"]?:"absent")+
                " controlPort="+(description["controlPort"]?:"absent")+
                " input="+(description["input"]?:"absent")+" dataPort="+(description["dataPort"]?:"none")+
                " offeredRED="+offeredRed)
            log("${"CarPlay audio SETUP category="}${category}${" type="}${route.type}${"/"}${route.purpose}${" codec="}${candidate.codec}${" "}${format.rate}${"/"}${format.channels}${"; receiver raw-AU profile"}")
            // 音频流与屏幕流同一条连接 URL（固件：'stup' 不设自己的 URL，回落到连接 URL）。
            // v133(20158)：iAP 重同步优先。20157 现场 87f1668d：
            // 34.391 RECORD → 34.531 音频 SETUP 抢在 SYN 前面入队 → 车机 34.568 发的 SYN
            // 一直没人读，我们的 SYNACK 只能等定时器（35.570 才重传），
            // 车机 35.784 处理完音频才回 SYN ACK，35.841 才落表，36.002 直接把控制通道关掉。
            // 这里在发音频 SETUP 之前等 iAP 落表（上限 800ms），让 SYN 的应答排在音频前面。
            // setprop carvex.audio.setupGate=0 关闭。
            if(!iapReadyForMedia&&System.getProperty("carvex.audio.setupGate")?.trim()!="0"){
                val began=System.nanoTime()
                while(!iapReadyForMedia&&System.nanoTime()-began<800_000_000L) Thread.sleep(5)
                log("[carvex.audio] audio SETUP gated on iAP resync waitedMs="+
                    (System.nanoTime()-began)/1_000_000+" ready="+iapReadyForMedia)
            }
            setupAttempted=true
            val response=control.plist("SETUP",connectionPath?:"/",mapOf("streams" to listOf(description)))
            check(!stopping){"Audio session stopping"}
            val stream=(response["streams"] as? List<*>)?.filterIsInstance<Map<*,*>>()?.singleOrNull{(it["type"] as? Number)?.toInt()==route.type}
                ?:error("${"No unique audio SETUP response for category="}${category}")
            log("Audio SETUP accepted category="+category+" type="+route.type+" dataPort="+stream["dataPort"]+
                " controlPort="+stream["controlPort"]+" RED="+stream["supportsRTPPacketRedundancy"]+
                " highAccuracy="+stream["supportsHighAccuracyTimestamps"])
            // An offer in our request is not an enabled mode. Firmware treats a missing
            // or false reply as ordinary cumulative-sample timing for main/alt output.
            val receiverHighAccuracyTimestamps=AudioRtpTimestampClock.receiverSupportsHighAccuracy(stream)
            val clockFields=listOf("sampleTime","timestamp","timestampRawNs","audioLatencyMs")
                .mapNotNull{name->(stream[name] as? Number)?.let{"$name=$it"}}.joinToString(",").ifEmpty{"none"}
            log("Audio clock category="+category+" setupFields="+clockFields+
                "; local sample pacing only, receiver playback clock/flush not established")
            val port=(stream["dataPort"] as? Number)?.toInt()?:error("Missing audio dataPort")
            require(port in 1..65535)
            require(stream["streamConnectionID"]==null||(stream["streamConnectionID"] as? Number)?.toLong()==id){"Audio stream identity mismatch"}
            stream["audioType"]?.let{require(it==route.purpose){"Audio purpose mismatch"}}
            (stream["streamID"] as? Number)?.toLong()?.let{audioStreamIds[streamKey]=it
                log("Audio streamID category="+category+" type="+route.type+"/"+route.purpose+" id="+it)}
            microphone?.updateControlPort((stream["controlPort"] as? Number)?.toInt()?.takeIf{it in 1..65535})
            // A contradictory success is not an explicit RTSP refusal: clean up
            // this stream using the existing TEARDOWN path, without a route retry.
            val redEnabled=try{
                AudioRedundancyPolicy.responseEnables(route,stream,
                    offered=description["supportsRTPPacketRedundancy"]==true)
            }catch(t:UnsupportedOperationException){
                log("Audio category="+category+" type="+route.type+" RED negotiation rejected offeredRED="+offeredRed+
                    " responseRED="+stream["supportsRTPPacketRedundancy"]+
                    "; no output writer created; closing this stream")
                throw t
            }
            log("Audio category="+category+" type="+route.type+" RED offered="+offeredRed+" response="+
                stream["supportsRTPPacketRedundancy"]+" sendRED="+redEnabled)
            val takeOwnership:suspend ()->Unit={
                if(category==1||category==3){
                    audioOwnershipLock.lock()
                    try{
                        check(!released.get()){"Audio lease closed"}
                        check(owned.get()){"Main audio reservation was released"}
                    }finally{audioOwnershipLock.unlock()}
                }
            }
            val releaseStream:()->Unit={
                if(released.compareAndSet(false,true)&&audioStreams.beginClose(lease)){
                    scope.launch{finishClose(needsTeardown=true)}
                }
            }
            val transport=if(candidate.codec==CarPlayAudioPlan.Codec.PCM16)
                CarPlayMediaAudio(udp,address,port,format,category,route.type,key,retransmit,takeOwnership,releaseStream,log,redEnabled,
                    canSend={!stopping&&(category==2||audioOwnership.allowsMainSend())},
                    receiverHighAccuracyTimestamps=receiverHighAccuracyTimestamps)
            else CarPlayCompressedAudio.create(udp,address,port,category,route.type,candidate,key,retransmit,takeOwnership,releaseStream,log,
                canSend={!stopping&&(category==2||audioOwnership.allowsMainSend())},redEnabled=redEnabled,
                receiverHighAccuracyTimestamps=receiverHighAccuracyTimestamps)
            transportRef.set(transport)
            val combined=microphone?.let{DuplexAudioTransport(transport,it)}?:transport
            audioTransports[category]=transport
            check(transport.ready&&!released.get()){"Audio transport closed during setup"}
            resources.own(combined)
            return combined
        }catch(t:Exception){
            microphone?.close()
            udp.close();rtcp.close();transportRef.get()?.close();released.set(true)
            if(audioStreams.beginClose(lease)){
                // No teardown for an explicit refusal: another purpose may still use this type.
                // A timeout/malformed success is uncertain and requires an acknowledged teardown.
                finishClose(needsTeardown=setupAttempted&&t !is RtspClient.StatusException)
            }else runCatching{audioStreams.awaitClose(lease)}
            transportRef.get()?.let{audioTransports.remove(category,it)}
            // An explicit refusal is retryable on the next advertised prompt route. A timeout,
            // crypto error or malformed successful response must not trigger another SETUP.
            if(category==2&&t is RtspClient.StatusException&&t.status in setOf(400,406,415)&&rejectedPromptRoutes.add(route)){
                log("Audio prompt route refused type="+route.type+"/"+route.purpose+" status="+t.status+
                    "; local recovery tries the next advertised route")
                return createAudioLocked(category,source,onMicrophone)
            }
            throw t
        }
    }

    suspend fun createMicrophoneReceiver(onPcm:suspend (ByteArray,PcmFormat)->Boolean):Pair<CarPlayMicReceiver,PcmFormat>? = withContext(Dispatchers.IO){
        audioSetupLock.lock()
        try{createMicrophoneLocked(onPcm)}finally{audioSetupLock.unlock()}
    }
    private suspend fun createMicrophoneLocked(onPcm:suspend (ByteArray,PcmFormat)->Boolean):Pair<CarPlayMicReceiver,PcmFormat>? {
        check(!stopping){"Audio session stopping"}
        if(audioStreams.isActive(100,"speechRecognition")){log("Separate microphone SETUP skipped: type100/speechRecognition is reserved; duplex readiness must be checked on its transport");return null}
        // 麦克风与主音频共用 CarPlayAudioPlan 的一套优先序：此前这里自带的 `ELD -> 其它` 排序会让
        // "回退到 AAC-LC / OPUS" 在麦克风路径上静默失效（车机只广告 LC/OPUS 时被误判成无可用编码）。
        // 麦克风没有源 PCM 可对齐（与本改动前的排序一致：它也不看 source），故以 48k/2 作中性参考，
        // 拉平时序后仍按采样率降序取最高可用档。
        val candidates=CarPlayAudioPlan.microphoneCandidates(receiverAudio,PcmFormat(48000,2))
        // The receiver's input mask is only one half of the negotiation. Keep the
        // profile order while removing formats for which this phone has no decoder.
        val candidate=CarPlayAudioPlan.orderedIntersection(candidates){format->
            format.codec==CarPlayAudioPlan.Codec.PCM16||runCatching{AudioCodecSupport.decoders(format)}
                .getOrDefault(emptyList()).isNotEmpty()
        }.firstOrNull()?:return null
        val secret=shared?:return null;val control=client?:return null
        val id=Crypto.random.nextLong().and(Long.MAX_VALUE).coerceAtLeast(1)
        val udp=DatagramSocket(null)
        val lease=try{audioStreams.reserve(100,"speechRecognition",id)}catch(t:Throwable){udp.close();throw t}
        var setupAttempted=false
        fun finishClose(needsTeardown:Boolean){
            val failure=runCatching{if(needsTeardown&&!stopping)control.plist("TEARDOWN",connectionPath?:"/",mapOf("streams" to listOf(micTeardownDescriptor())))}.exceptionOrNull()
            audioStreams.completeClose(lease,failure)
            failure?.let{log("Microphone release not confirmed: "+it.javaClass.simpleName+"; same-type replacement suppressed")}
        }
        try{
            Bootstrap.bind(network,udp,options.bindNetwork,::pinningRefused)
            val localAddress=requireNotNull(localMediaAddress)
            udp.bind(InetSocketAddress(localAddress,0))
            val desc=mapOf("input" to true,"type" to 100,"audioType" to "speechRecognition",
                "audioFormat" to candidate.bit,"streamConnectionID" to id,"dataPort" to udp.localPort,
                "supportsHighAccuracyTimestamps" to true,"supportsRTPPacketRedundancy" to true)
            setupAttempted=true
            val response=control.plist("SETUP",connectionPath?:"/",mapOf("streams" to listOf(desc)))
            check(!stopping){"Audio session stopping"}
            val stream=(response["streams"] as? List<*>)?.filterIsInstance<Map<*,*>>()?.singleOrNull{(it["type"] as? Number)?.toInt()==100}?:error("No microphone stream response")
            // 响应 dataPort 对 sink-only 可省略，且不是麦克风监听/源端口（ch09 §2.3）：
            // 只校验范围，不拿它过滤来源；来源过滤交给 peerPort=0。
            (stream["dataPort"] as? Number)?.toInt()?.let{require(it in 1..65535){"Microphone response dataPort out of range"}}
            micStreamId=(stream["streamID"] as? Number)?.toLong()
            require(stream["streamConnectionID"]==null||(stream["streamConnectionID"] as? Number)?.toLong()==id)
            if(stream["supportsHighAccuracyTimestamps"]==true)
                log("Microphone response advertises high-accuracy timestamps; host clock mapping not established")
            val key=Crypto.hkdf(secret,"DataStream-Salt$id","DataStream-Input-Encryption-Key")
            val receiver=CarPlayMicReceiver.create(udp,address,0,key=key,format=candidate,
                controlPort=(stream["controlPort"] as? Number)?.toInt()?.takeIf{it in 1..65535},
                output=onPcm,log=log){
                if(audioStreams.beginClose(lease))scope.launch{finishClose(needsTeardown=true)}
            }
            resources.own(receiver);log("${"CarPlay microphone SETUP type100 input-only codec="}${candidate.codec}${" "}${candidate.rate}${"/"}${candidate.channels}")
            return receiver to candidate.decodedPcm
        }catch(t:Exception){
            udp.close()
            if(audioStreams.beginClose(lease))finishClose(needsTeardown=setupAttempted&&t !is RtspClient.StatusException)
            else runCatching{audioStreams.awaitClose(lease)}
            if(t is CancellationException)throw t
            log("CarPlay microphone unavailable: "+t.javaClass.simpleName+" "+(t.message?:""));return null
        }
    }
    /** 单调时钟 → 墙钟毫秒的偏移，只在首帧量一次。第 07 章 §2.6 要求 0x08 是"已转换的 presentation NTP"，
     *  而 0x10 才是原始单调时间戳；没有时钟同步时用这个偏移做一次保守换算。 */
    @Volatile private var wallOffsetMs:Long?=null
    private fun presentationWallMs(monotonicUs:Long):Long{
        val offset=wallOffsetMs?:run{
            val value=System.currentTimeMillis()-monotonicUs/1000
            wallOffsetMs=value;value
        }
        return monotonicUs/1000+offset
    }
    /** 屏幕流保活帧（第 07 章 §2.6.1）：128 字节明文头、`0x04=2`、无正文，不消耗帧 nonce。 */
    private fun keepAliveFrame():Unit=videoDiagnostics.trace("keepalive"){ticket->synchronized(this){
        if(stopping)return@synchronized
        videoDiagnostics.phase(ticket,VideoSendDiagnostics.Phase.ENCRYPT)
        val socket=video?:return@synchronized
        val packet=VideoWire.keepAlive()
        videoDiagnostics.phase(ticket,VideoSendDiagnostics.Phase.SOCKET_WRITE)
        socket.getOutputStream().write(packet)
        videoDiagnostics.phase(ticket,VideoSendDiagnostics.Phase.SOCKET_FLUSH)
        socket.getOutputStream().flush()
    }}
    fun send(packet:ByteArray,config:Boolean,ptsMonoUs:Long?):Unit=videoDiagnostics.trace(if(config)"config" else "frame"){ticket->synchronized(this){
        if(stopping)return@synchronized
        // v163：requestUI(无 url) 之后的一小段时间里不再投递画面帧；config 帧与 keepAlive 不受影响。
        if(!config&&videoHold){
            if(System.currentTimeMillis()<videoHoldUntil){videoHoldDropped++;return@synchronized}
            videoHold=false
            log("carvex.ui video hold expired after "+videoHoldDropped+" dropped frames")
        }
        videoDiagnostics.phase(ticket,VideoSendDiagnostics.Phase.ENCRYPT)
        check(screen!=null);val socket=video?:error("No video socket")

        val result=if(config)packet else {
            val sourceUs=requireNotNull(ptsMonoUs){"Missing encoded frame timestamp"}
            val previous=lastVideoMonoUs
            val monotonicUs=if(previous==null)sourceUs else maxOf(sourceUs,previous+1)
            lastVideoMonoUs=monotonicUs
            val timestamp=Math.multiplyExact(monotonicUs,1000L)
            val key=shared?.let{Crypto.hkdf(it,"DataStream-Salt"+streamId,"DataStream-Output-Encryption-Key")}
            val ntp=VideoWire.ntp(presentationWallMs(monotonicUs))
            if(key!=null)VideoWire.frame(packet,key,videoCounter++,timestamp,ntp,ntp)
            else {
                val cipher=aes?:mfi?.streamCipher(streamId)?.also{aes=it}?:error("Missing media crypto")
                val encrypted=cipher.update(packet)
                // 同一套头语义：0x08 是 presentation NTP，0x10 才是原始单调时间戳（第 07 章 §2.6）。
                ByteArray(128).also{ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(0,encrypted.size).putLong(8,ntp).putLong(16,timestamp)}+encrypted
            }
        }
        videoDiagnostics.phase(ticket,VideoSendDiagnostics.Phase.SOCKET_WRITE)
        socket.getOutputStream().write(result)
        videoDiagnostics.phase(ticket,VideoSendDiagnostics.Phase.SOCKET_FLUSH)
        socket.getOutputStream().flush()
        if(!config){videoFrames++;lastVideoNanos=System.nanoTime()}
    }}
    private var aes:javax.crypto.Cipher?=null
    /** 拆屏幕流：文档 06 章 §2.5 要求"先注销本地流、再发 TEARDOWN"，失败不回滚注销。
     *  正文是 `streams` 数组；`teardownType` 是固件里的**条件字段**（会话 `+0x10 != 0` 才写），
     *  其取值语义仍 `[OPEN]`，所以这里不发，避免发出猜的枚举值。 */
    fun teardownScreen(reason:String){
        setupLifecycle?.closeScreen()
    }
    fun closeVideo(){
        // 先拆流再关媒体 socket：顺序反了会让接收端把"连接断"当成异常而不是正常结束。
        teardownScreen("close")
        runCatching{video?.close()}
    }
}
