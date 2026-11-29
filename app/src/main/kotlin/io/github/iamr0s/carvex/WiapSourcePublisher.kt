package io.github.iamr0s.carvex

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import io.github.iamr0s.carvex.sessioncore.BluetoothRoleGate
import io.github.iamr0s.carvex.sessioncore.BridgeStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 常驻 WiAP Source 发布器 —— 866F 适配的核心补丁。
 *
 * ## 为什么需要它（三份 btsnoop 实证）
 *
 * 866F（MIB3，VW BT 5384）的无线 CarPlay 是**发现驱动**的：
 * 蓝牙链路建立后约 0.3~1s 内，车机做一次 SDP 发现扫描，搜索手机侧的
 * WiAP Source 记录（plain legacy `…cafe`，以及 HiCar 0xFE35/0xFE36）。
 * 而 CarVeX 会话的 listener 只在用户点"连接"后才注册，必然晚于该窗口，
 * 手机对车机的每次发现查询都返回 0 条记录 → 车机判定"没有 WiAP Source"，
 * 其 WiAP Sink 服务器（通道 15）保持未绑定，随后对手机连入一律回 DM。
 *
 * 本类把 WiAP Source 记录（`…cafe` / `…0a77`）的发布提升到**进程生命周期**：
 * 蓝牙开启即注册、蓝牙关闭即释放、重开自动补注册。车机在任何时刻的发现
 * 查询都能命中手机记录。
 *
 * ## 公共 API 能做到什么 / 不能做什么（carvex research 71）
 *
 * - 能：`listenUsingRfcommWithServiceRecord` 发布的记录带 ServiceClassIDList
 *   （含该 UUID）+ L2CAP/RFCOMM 通道属性，**能被对端 SDP 搜索命中**，满足
 *   车机"发现 WiAP Source"的需求。
 * - 不能：legacy/v2 两条记录共享同一通道（Android 独立分配 SCN）；没有
 *   attribute 0x0009（BluetoothProfileDescriptorList）。这些平台缺口由会话内
 *   出站探测（连车机公告的 Sink 通道）继续兜底，本类只解决"被发现"。
 *
 * ## 与会话内 listener 的关系
 *
 * 常驻发布在线时，:protocol-carplay 的 Bootstrap 通过 [BluetoothRoleGate]
 * 感知状态并跳过会话内同名 listener 注册，避免同 UUID 双记录；出站探测不变。
 * 会话结束后常驻发布保持在线，供下一次会话与车机重复发现。
 *
 * ## 入站连接接收（866F 原生路径）
 *
 * 866F 的正常流程是**车机主动连接手机的 WiAP Source 通道**（而非手机连车机
 * Sink）。本类在发布记录的同时**常驻 accept**：车机连入的连接被缓存为
 * "入站预取 socket"，会话启动时经 [BluetoothRoleGate.takePendingInbound]
 * 优先取用，直接进入 iAP 握手。
 */
@SuppressLint("MissingPermission")
object WiapSourcePublisher {
    private val LEGACY = UUID.fromString("00000000-deca-fade-deca-deafdecacafe")
    private val V2 = UUID.fromString("02030302-1d19-415f-86f2-22a2106a0a77")
    private val LEGACY_NAME = "Wireless iAP"
    private val V2_NAME = "Wireless iAP v2"

    // v115：iPhone 侧暴露的第二条 iAP2 记录挂在标准 SPP UUID 0x1101 下（名字 "Wireless iAP v2"），
    // 见 research/protocol/bluetooth_rfcomm/runtime/observations/sdp-records-iap2.md §3。
    // 本机此前只发 …cafe 与 0x0a77，车机按 0x1101 搜"第二条 iAP2 入口"时命中 0 条。
    // v117(20141)：20140 日志（20140，10:06:34–10:06:56）证明这条记录一发出去车机就来连：
    //   SPP (1101) publication active 10:06:34.731 → SPP 1101 inbound 10:06:35.029（0.3 s）
    // 而我们按 v115 的策略立刻 close 了它，随后 10:06:39.7 反向出站探测 cafe，车机 iAP 服务
    // 连续 11 次静默 → NO_SYN 16200ms 拆链。也就是说车机已经把 iAP 服务挂在这条入站连接上等
    // 握手，门是**我们**关的。所以这里改成与 cafe/0a77 同等待遇：接住并进 pendingInbound，
    // 由会话优先取用（Bootstrap 的 persistent-inbound 分支）。
    // 兜底：只收已配对对端；已有有效入站 socket 时不覆盖（先到者优先），任何异常只记日志。
    private val SPP = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
    private val SPP_NAME = "Wireless iAP v2"

    @Volatile private var legacySocket: BluetoothServerSocket? = null
    @Volatile private var v2Socket: BluetoothServerSocket? = null
    @Volatile private var sppSocket: BluetoothServerSocket? = null
    private val started = AtomicBoolean(false)

    /** 车机主动连入、尚未被会话取用的 socket。 */
    @Volatile private var pendingInbound: BluetoothSocket? = null
    private val pendingLock = Any()

    /** v126：记录注册的补齐器。
     *  20150 日志（1633d960，04:06:59–04:07:03）：断开后系统蓝牙 OFF→ON，进程在 OFF 期间重启，
     *  ensureActive 读到 "Bluetooth off" 就返回了；等车机在 04:07:02 建立 ACL 时，sdp 里三条记录
     *  一条都没注册，车机查完服务 0.7 秒后自己断开 —— 这就是"连上马上断"。
     *  这里只做一件事：蓝牙没就绪时按 250ms 短间隔补注册（最多 6 秒），不碰蓝牙开关本身。 */
    private val RETRY_MAX = 24
    private val RETRY_DELAY_MS = 250L
    private val retryCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val retryExec = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "wiap-record-retry").apply { isDaemon = true }
    }

    private fun scheduleRetry(app: Context) {
        if (retryCount.get() >= RETRY_MAX) {
            BridgeStore.log("", "[carvex.sdp] record re-arm gave up after " + RETRY_MAX + " tries; waiting for the next Bluetooth event")
            return
        }
        retryCount.incrementAndGet()
        runCatching {
            retryExec.schedule({ ensureActive(app) }, RETRY_DELAY_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        }.onFailure {
            BridgeStore.log("", "[carvex.sdp] record re-arm schedule failed: " + it.message)
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> {
                    BridgeStore.log("", "Persistent WiAP source: Bluetooth ON, (re)registering records")
                    retryCount.set(0)
                    ensureActive(context)
                }
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF ->
                    releaseAll("bluetooth off")
            }
        }
    }

    /** Application 启动时调用一次：注册蓝牙状态监听并立即尝试激活。 */
    @Synchronized
    fun start(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        app.registerReceiver(stateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        BluetoothRoleGate.persistentSourceActive = { active() }
        BluetoothRoleGate.takePendingInbound = { takePending() }
        BluetoothRoleGate.pendingInboundReady = { peekPending() }
        // v122：息屏待机锁。车机连入发生在 attempt 之前，那几秒原本一把锁都没有。
        runCatching { io.github.iamr0s.carvex.session.StandbyWakeLock.install(app) }
        BridgeStore.log("", "Persistent WiAP source publisher started; waiting for Bluetooth")
        // BLE 拓扑观测挂在常驻入口：会话只有几秒，扫描/广播必须跨会话跑才能判阴性。
        runCatching { BleTopologyProbe.start(app) }
        // 车机蓝牙一有活动就扫一轮，抓"刚开机/开门"那个广播窗口。
        runCatching { BleTopologyProbe.watchCarActivity(app) }
        ensureActive(app)
    }

    /**
     * 幂等激活：蓝牙未开/缺权限时记日志并等待下一次触发（蓝牙开启广播、
     * MainActivity 回到前台）。已注册的 socket 保持不动。
     */
    @Synchronized
    fun ensureActive(context: Context) {
        val app = context.applicationContext
        if (legacySocket != null && v2Socket != null && sppSocket != null) {
            if (retryCount.get() > 0) {
                BridgeStore.log("", "[carvex.sdp] all three records active after " + retryCount.get() + " re-arm tries")
                retryCount.set(0)
            }
            return
        }
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            BridgeStore.log("", "Persistent WiAP source inactive: Bluetooth off; re-arming in " + RETRY_DELAY_MS + "ms")
            scheduleRetry(app)
            return
        }
        if (!Permissions.granted(context)) {
            BridgeStore.log("", "Persistent WiAP source inactive: required permissions missing (" + Permissions.missing(context).joinToString(",") + ")")
            return
        }
        if (legacySocket == null) {
            legacySocket = runCatching {
                adapter.listenUsingRfcommWithServiceRecord(LEGACY_NAME, LEGACY)
            }.onSuccess {
                BridgeStore.log("", "Persistent WiAP source LEGACY (cafe) publication active; car discovery will hit")
                spawnAcceptLoop(it)
            }.onFailure {
                BridgeStore.log("", "Persistent WiAP source LEGACY registration failed: ${it.message}")
            }.getOrNull()
        }
        if (v2Socket == null) {
            v2Socket = runCatching {
                adapter.listenUsingRfcommWithServiceRecord(V2_NAME, V2)
            }.onSuccess {
                BridgeStore.log("", "Persistent WiAP source V2 (0a77) publication active")
                spawnAcceptLoop(it)
            }.onFailure {
                BridgeStore.log("", "Persistent WiAP source V2 registration failed: ${it.message}")
            }.getOrNull()
        }
        // v115：第三条记录，对齐 iPhone 的 SPP 入口形态。失败只记日志，不影响 WiAP 主链路。
        if (sppSocket == null) {
            sppSocket = runCatching {
                adapter.listenUsingRfcommWithServiceRecord(SPP_NAME, SPP)
            }.onSuccess {
                BridgeStore.log("", "[carvex.sdp] SPP (1101) publication active as \"" + SPP_NAME + "\"; inbound is queued for the session")
                spawnSppAcceptLoop(it)
            }.onFailure {
                BridgeStore.log("", "[carvex.sdp] SPP (1101) registration failed: ${it.message}")
            }.getOrNull()
        }
        if (legacySocket == null || v2Socket == null || sppSocket == null) scheduleRetry(app)
    }

    /**
     * v115/v117 SPP 0x1101 通道的入站循环：与 cafe/0a77 同等，接住即进 pendingInbound。
     * 车机 20140 日志里在这条通道上 0.3 s 就来连，说明它把 iAP 服务挂在这里等握手；
     * 关掉它等于把车机自己的连接尝试判死，这正是"点一次不进、要再点一次"的最后一环。
     * 兜底：只收已配对对端（WiAP 只服务那台车机）；已排队有效入站时不覆盖；
     * read/close/accept 全部 runCatching，异常只写日志，绝不抛到进程。
     */
    private fun spawnSppAcceptLoop(socket: BluetoothServerSocket) {
        val thread = Thread {
            while (true) {
                val accepted = runCatching { socket.accept() }.getOrNull() ?: break
                val device = runCatching { accepted.remoteDevice }.getOrNull()
                val remote = runCatching { device?.address ?: "<none>" }.getOrDefault("<none>")
                val bonded = runCatching { device?.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
                if (!bonded) {
                    BridgeStore.log("", "[carvex.sdp] SPP 1101 inbound from " + remote + " rejected: not a paired peer")
                    runCatching { accepted.close() }
                    continue
                }
                var queued = false
                synchronized(pendingLock) {
                    val current = pendingInbound
                    if (current != null && current.isConnected) {
                        BridgeStore.log("", "[carvex.sdp] SPP 1101 inbound from " + remote + " dropped: an earlier inbound socket is already queued")
                    } else {
                        runCatching { current?.close() }
                        pendingInbound = accepted
                        queued = true
                    }
                }
                if (queued) {
                    BridgeStore.log("", "[carvex.sdp] SPP 1101 inbound from " + remote + " queued as WiAP inbound (iPhone second-entry semantics)")
                } else {
                    runCatching { accepted.close() }
                }
            }
        }
        thread.isDaemon = true
        thread.name = "sdp-spp-accept"
        thread.start()
    }

    /**
     * 常驻 accept 循环：车机主动连接 WiAP Source 通道时接住连接并缓存，
     * 供下一次会话优先取用。server socket 关闭（releaseAll）会令 accept
     * 抛异常而退出循环。
     */
    private fun spawnAcceptLoop(socket: BluetoothServerSocket) {
        val thread = Thread {
            // server socket 被 close（releaseAll / 蓝牙关闭）时 accept 抛异常 → 退出循环。
            while (true) {
                val accepted = runCatching { socket.accept() }.getOrNull() ?: break
                if (accepted.remoteDevice.address.isNullOrEmpty()) {
                    runCatching { accepted.close() }
                    continue
                }
                synchronized(pendingLock) {
                    pendingInbound?.takeIf { it.isConnected }?.let { runCatching { it.close() } }
                    pendingInbound = accepted
                }
                BridgeStore.log(
                    "",
                    "Persistent WiAP source accepted inbound connection from ${accepted.remoteDevice.address}; " +
                        "queued for session (866F native path)"
                )
            }
        }
        thread.isDaemon = true
        thread.name = "wiap-accept"
        thread.start()
    }

    /** 取走车机入站预取 socket（未连接/不存在则返回 null）。幂等，取走后清空槽位。 */
    fun takePending(): BluetoothSocket? = synchronized(pendingLock) {
        val s = pendingInbound
        pendingInbound = null
        s?.takeIf { it.isConnected }
    }

    /**
     * v121：只读探测，不取走。start gate 用它判断"车机是不是已经在敲门了"——
     * 20144 现场（device-log (8)）里每场都被 start_delay 5s 白烧，之后还要再等
     * 车机重同步 7s，CarWith 的连接窗口只剩几秒。
     */
    fun peekPending(): Boolean = synchronized(pendingLock) { pendingInbound?.isConnected == true }

    /** 至少一条 WiAP Source 记录在线（可被 SDP 命中）。 */
    @Synchronized
    fun active(): Boolean = legacySocket != null || v2Socket != null

    @Synchronized
    fun releaseAll(reason: String) {
        runCatching { legacySocket?.close() }
        runCatching { v2Socket?.close() }
        runCatching { sppSocket?.close() }
        legacySocket = null
        v2Socket = null
        sppSocket = null
        synchronized(pendingLock) {
            pendingInbound?.let { runCatching { it.close() } }
            pendingInbound = null
        }
        retryCount.set(0)
        BridgeStore.log("", "Persistent WiAP source publication released ($reason)")
    }
}
