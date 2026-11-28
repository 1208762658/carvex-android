package io.github.iamr0s.carvex.session

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import io.github.iamr0s.carvex.sessioncore.BridgeStore

/**
 * v122：息屏待机锁 —— 让"手机在口袋里息屏、车机上电自己连进来"这条路径有 CPU 可用。
 *
 * 现有保活的两个缺口：
 *  1. SessionWakeLock 只在 attempt 存活期间持有；而车机连入（SPP 1101 inbound）发生在 attempt
 *     之前 —— 真正需要 CPU 的那几秒，一把锁都没有。
 *  2. 前台服务只抬进程优先级，不阻止内核 suspend；息屏后 accept 线程停摆，车机 iAP SYN 重试
 *     窗口（retryMs=1500 × 30）被白白烧掉。
 *
 * 所以这里在"屏幕关 + 蓝牙开 + 目标已配对"三个条件同时成立时持一把 PARTIAL_WAKE_LOCK。
 * 屏幕亮即释放；另设硬超时防止泄漏（锁本身也随进程死亡自动释放）。
 *
 * 开关：carvex.standby=0 关闭；carvex.standby.holdSec 调整持有上限（默认 600 秒）。
 * 只持 CPU 锁，不碰 Wi-Fi —— 待机阶段还没有 Wi-Fi 会话，加 WifiLock 只烧电。
 */
object StandbyWakeLock {
    private const val WAKE_TAG = "carvex:standby"
    private const val PREF_FILE = "options"
    private const val KEY_TARGET = "target"
    private const val DEFAULT_HOLD_SEC = 600

    private var app: Context? = null
    private var registered = false
    private var lock: PowerManager.WakeLock? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // 广播处理绝不能抛：系统会在主线程直接崩进程。
            runCatching {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> acquire(context, "screen off")
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> release("screen on")
                }
            }.onFailure {
                BridgeStore.log("", "[carvex.standby] receiver error " + it.javaClass.simpleName)
            }
        }
    }

    /** 常驻入口调用一次；重复调用幂等。 */
    fun install(context: Context) {
        val app = context.applicationContext
        if (registered && this.app === app) return
        runCatching {
            this.app = app
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(receiver, filter)
            }
            registered = true
            BridgeStore.log("", "[carvex.standby] watcher armed")
            // 注册时屏幕可能已经是关的（例如进程被宿主在口袋里拉起），立刻按当前状态对齐一次。
            val interactive = runCatching {
                app.getSystemService(PowerManager::class.java).isInteractive
            }.getOrDefault(true)
            if (!interactive) acquire(app, "already screen off")
        }.onFailure {
            BridgeStore.log("", "[carvex.standby] watcher failed " + it.javaClass.simpleName + " " + (it.message ?: ""))
        }
    }

    fun uninstall() {
        release("uninstall")
        runCatching { app?.takeIf { registered }?.unregisterReceiver(receiver) }
        registered = false
        app = null
    }

    /** 诊断用：当前是否持锁。 */
    fun held(): Boolean = lock?.isHeld == true

    private fun enabled(context: Context): Boolean {
        val forced = sysProp("carvex.standby", "")
        if (forced.isNotEmpty()) return forced != "0"
        return runCatching {
            context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).getBoolean("standby", true)
        }.getOrDefault(true)
    }

    private fun holdSec(context: Context): Long {
        val forced = sysProp("carvex.standby.holdSec", "").toLongOrNull()
        val sec = forced ?: DEFAULT_HOLD_SEC.toLong()
        return sec.coerceIn(60L, 3_600L)
    }

    private fun sysProp(key: String, def: String): String = runCatching {
        val c = Class.forName("android.os.SystemProperties")
        c.getMethod("get", String::class.java, String::class.java).invoke(null, key, def) as String
    }.getOrDefault(def)

    private fun acquire(context: Context, reason: String) {
        val app = context.applicationContext
        if (!enabled(app)) return
        if (lock?.isHeld == true) return
        val adapter = runCatching { app.getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()
        if (adapter == null || !adapter.isEnabled) {
            BridgeStore.log("", "[carvex.standby] skip ($reason): bluetooth off")
            return
        }
        val target = runCatching {
            app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).getString(KEY_TARGET, "") ?: ""
        }.getOrDefault("")
        // 866F 黑盒事实：车机只认已配对设备。没配对就持锁等于白烧电。
        if (target.isBlank() || !BluetoothAdapter.checkBluetoothAddress(target)) {
            BridgeStore.log("", "[carvex.standby] skip ($reason): no valid target")
            return
        }
        val paired = runCatching {
            adapter.getRemoteDevice(target).bondState == android.bluetooth.BluetoothDevice.BOND_BONDED
        }.getOrDefault(false)
        if (!paired) {
            BridgeStore.log("", "[carvex.standby] skip ($reason): target not paired")
            return
        }
        val sec = holdSec(app)
        val pm = runCatching { app.getSystemService(PowerManager::class.java) }.getOrNull()
        val wl = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG)?.apply {
                setReferenceCounted(false)
                acquire(sec * 1000L)
            }
        }.onFailure {
            BridgeStore.log("", "[carvex.standby] lock failed " + it.javaClass.simpleName + " " + (it.message ?: ""))
        }.getOrNull()
        lock = wl
        BridgeStore.log("", "[carvex.standby] lock acquired ($reason) holdSec=$sec held=" + (wl?.isHeld == true))
    }

    private fun release(reason: String) {
        val wl = lock
        lock = null
        if (wl == null) return
        runCatching { if (wl.isHeld) wl.release() }
        BridgeStore.log("", "[carvex.standby] lock released ($reason)")
    }
}
