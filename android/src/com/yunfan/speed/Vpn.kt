package com.yunfan.speed

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.widget.Toast
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.util.concurrent.Executors

/** 内核初始化（进程内只做一次）。 */
object CoreInit {
    @Volatile
    private var inited = false

    fun ensure(ctx: Context) {
        if (inited) return
        synchronized(this) {
            if (inited) return
            val app = ctx.applicationContext
            Seq.setContext(app)
            // xray.xudp.basekey 必须是 32 字节，否则内核初始化直接失败
            // 内核会把该值按 base64 解码，必须能解出 32 字节
            // 内核按 base64url 无填充解码，32 字节 → 43 个字符
            var key = ProxyStore.prefs(app).getString("xudp_key3", "") ?: ""
            if (key.length != 43) {
                val raw = ByteArray(32)
                java.security.SecureRandom().nextBytes(raw)
                key = android.util.Base64.encodeToString(
                    raw, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
                )
                ProxyStore.prefs(app).edit().putString("xudp_key3", key).apply()
            }
            Libv2ray.initCoreEnv(app.filesDir.absolutePath, key)
            inited = true
        }
    }
}

/** 连接控制：给界面用的薄封装（支持策略变更自动重连与快速操作防抖合并）。 */
object VpnController {
    const val ACTION_START = "com.yunfan.speed.START"
    const val ACTION_STOP = "com.yunfan.speed.STOP"

    @Volatile
    var connecting = false

    private val main = Handler(Looper.getMainLooper())
    private var pendingTask: Runnable? = null
    private var lastToast: Toast? = null

    fun isRunning(): Boolean = YunFanVpnService.running

    fun start(ctx: Context) {
        cancelPendingRestart()
        connecting = true
        val app = ctx.applicationContext
        val i = Intent(app, YunFanVpnService::class.java).setAction(ACTION_START)
        if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(i) else app.startService(i)
    }

    fun stop(ctx: Context) {
        cancelPendingRestart()
        connecting = false
        val app = ctx.applicationContext
        app.startService(Intent(app, YunFanVpnService::class.java).setAction(ACTION_STOP))
    }

    /** 若当前 VPN 正在运行或连接中，按最新连接策略自动重连生效（支持短防抖合并连续勾选）。 */
    fun restartIfActive(ctx: Context, toastMsg: String = "", debounceMs: Long = 0L) {
        if (!isRunning() && !connecting) return
        val app = ctx.applicationContext
        main.post {
            pendingTask?.let { main.removeCallbacks(it) }
            val task = Runnable {
                pendingTask = null
                if (!isRunning() && !connecting) return@Runnable
                RunLog.add("连接策略已变更，自动重连应用新配置")
                start(app)
                if (toastMsg.isNotBlank()) showSingleToast(app, toastMsg)
            }
            if (debounceMs <= 0L) {
                task.run()
            } else {
                pendingTask = task
                main.postDelayed(task, debounceMs)
            }
        }
    }

    /** 仅当 VPN 运行中且当前选中节点实际出站参数发生变化时自动重连（用于优选/撤销优选/订阅更新）。 */
    fun restartIfNodeChanged(ctx: Context, toastMsg: String = "") {
        if (!isRunning() && !connecting) return
        val activeSig = YunFanVpnService.activeNodeSig
        val nextSig = ProxyStore.selected(ctx)?.signature().orEmpty()
        if (nextSig.isNotBlank() && nextSig != activeSig) {
            restartIfActive(ctx, toastMsg, debounceMs = 0L)
        }
    }

    /** 离开设置/分应用页时立即触发尚未到期的防抖重连，保证退出即生效。 */
    fun flushPendingRestart() {
        main.post {
            val task = pendingTask ?: return@post
            main.removeCallbacks(task)
            pendingTask = null
            task.run()
        }
    }

    private fun cancelPendingRestart() {
        main.post {
            pendingTask?.let { main.removeCallbacks(it) }
            pendingTask = null
        }
    }

    private fun showSingleToast(app: Context, msg: String) {
        lastToast?.cancel()
        lastToast = Toast.makeText(app, msg, Toast.LENGTH_SHORT).also { it.show() }
    }
}

class YunFanVpnService : VpnService() {

    companion object {
        const val CHANNEL = "yunfan_vpn"
        const val NOTIFY_ID = 1001
        @Volatile
        var running = false
        @Volatile
        var activeNodeSig = ""
    }

    private var tun: ParcelFileDescriptor? = null
    private var core: CoreController? = null
    private val vpnExec = Executors.newSingleThreadExecutor()

    private val callback = object : CoreCallbackHandler {
        override fun startup(): Long {
            RunLog.add("core started")
            return 0
        }

        override fun shutdown(): Long {
            RunLog.add("core stopped")
            return 0
        }

        override fun onEmitStatus(code: Long, msg: String?): Long {
            if (!msg.isNullOrBlank()) RunLog.add(msg)
            return 0
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        RunLog.add("vpn service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            VpnController.ACTION_STOP -> {
                vpnExec.execute { stopAll() }
                return START_NOT_STICKY
            }
        }
        startForeground(NOTIFY_ID, notification("正在连接…"))
        vpnExec.execute { doStart() }
        return START_STICKY
    }

    private fun doStart() {
        try {
            val node = ProxyStore.selected(this)
            if (node == null) {
                RunLog.add("没有可用节点")
                stopAll()
                return
            }
            // 热切换：若已有运行中的内核或 TUN，先干净关闭再按新节点重建
            if (core != null || tun != null) {
                running = false
                activeNodeSig = ""
                runCatching { core?.stopLoop() }
                core = null
                runCatching { tun?.close() }
                tun = null
            }

            val config = XrayConfig.build(this, node)
            val pqFlags = buildList {
                if (node.hasPqEnc) add("mlkem768")
                if (node.hasPqVerify) add("mldsa65")
                if (node.hasEch) add(if (node.ech.contains("://")) "ech:doh" else "ech:static")
            }.joinToString("+")
            val pqTag = if (pqFlags.isNotEmpty()) " [$pqFlags]" else ""
            RunLog.add("node: ${node.name} (${node.net}/${node.security})$pqTag")
            val perAppLog = if (!AppProxy.enabled(this)) "off"
            else (if (AppProxy.bypassMode(this)) "bypass" else "proxy") + "(${AppProxy.selected(this).size})"
            val customDns = RouteStore.directDns(this)
            val dnsLog = if (customDns.isBlank()) "auto(${DirectDns.lastChosenSummary()})" else "custom($customDns)"
            RunLog.add("route: ${RouteStore.modeLabel(RouteStore.mode(this))} · ${RouteStore.strategy(this)} · dns:$dnsLog · per-app:$perAppLog" +
                    if (!GeoAssets.available(this)) " · geo 资源缺失，已退化为局域网直连" else "")

            if (VpnService.prepare(this) != null) RunLog.add("VPN 权限未授予：需要用户确认一次")
            tun = buildTun()
            if (tun == null) {
                RunLog.add("建立 TUN 失败")
                stopAll()
                return
            }

            CoreInit.ensure(this)
            val c = Libv2ray.newCoreController(callback).also { core = it }
            c.startLoop(config, tun!!.fd)
            running = true
            activeNodeSig = node.signature()
            VpnController.connecting = false
            updateNotification("已连接 · ${node.name}")
            RunLog.add("connected")
        } catch (t: Throwable) {
            RunLog.add("连接失败：${t.message ?: t.javaClass.simpleName}")
            stopAll()
        }
    }

    private fun buildTun(): ParcelFileDescriptor? {
        // establish() 偶发返回 null（上一次会话刚释放 / 系统状态未收敛），补一次重试
        repeat(2) { attempt ->
            val fd = tryEstablish()
            if (fd != null) return fd
            if (attempt == 0) {
                RunLog.add("establish 首次失败，350ms 后重试")
                try {
                    Thread.sleep(350)
                } catch (_: InterruptedException) {
                }
            }
        }
        return null
    }

    private fun tryEstablish(): ParcelFileDescriptor? {
        val b = Builder()
        b.setSession("云帆")
        b.setMtu(1280)
        b.addAddress("10.0.0.2", 30)
        b.addRoute("0.0.0.0", 0)
        // TUN 侧统一指向虚拟网关 DNS（10.0.0.1），由 Xray 内置 dns-out 拦截做分流解析：
        // 国内域名与节点地址走直连 DNS（毫秒级本地 CDN），海外域名经代理走 1.1.1.1/8.8.8.8（无污染、无泄露），
        // 同时避免 Android netd 在单点 DNS 丢包时傻等 3 秒超时或回退到海外 DNS。
        b.addDnsServer("10.0.0.1")
        if (Build.VERSION.SDK_INT >= 29) b.setMetered(false)

        // 自身默认排除在 VPN 之外，否则内核自己的出站会绕回 TUN
        val self = packageName
        val perApp = AppProxy.enabled(this)
        val bypass = AppProxy.bypassMode(this)
        val autoAdded = if (perApp && !bypass) AppProxy.syncGoogleDepsIfNeeded(this) else emptyList()
        val apps = AppProxy.selected(this)
        if (!perApp || apps.isEmpty()) {
            try {
                b.addDisallowedApplication(self)
            } catch (_: PackageManager.NameNotFoundException) {
            }
        } else {
            val set = HashSet(apps)
            if (bypass) set.add(self) else set.remove(self)
            var applied = 0
            val missing = ArrayList<String>()
            for (p in set) {
                try {
                    if (bypass) b.addDisallowedApplication(p) else b.addAllowedApplication(p)
                    applied++
                } catch (_: PackageManager.NameNotFoundException) {
                    missing.add(p)
                }
            }
            if (autoAdded.isNotEmpty()) {
                RunLog.add("分应用自动一并勾选：${autoAdded.joinToString(",")}")
            }
            if (missing.isNotEmpty()) {
                RunLog.add("分应用未找到包：${missing.joinToString(",")}")
            }
            // 代理模式下若全部包均放行失败，establish 会退化为全局接管，兜底排除自身防止回环
            if (!bypass && applied == 0) {
                try {
                    b.addDisallowedApplication(self)
                } catch (_: PackageManager.NameNotFoundException) {
                }
            }
        }
        return try {
            val fd = b.establish()
            if (fd == null) RunLog.add("establish 返回 null")
            fd
        } catch (t: Throwable) {
            RunLog.add("establish 异常：${t.message ?: t.javaClass.simpleName}")
            null
        }
    }

    private fun stopAll() {
        running = false
        activeNodeSig = ""
        VpnController.connecting = false
        runCatching { core?.stopLoop() }
        core = null
        runCatching { tun?.close() }
        tun = null
        runCatching { stopForeground(true) }
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        activeNodeSig = ""
        VpnController.connecting = false
        runCatching { core?.stopLoop() }
        runCatching { tun?.close() }
        vpnExec.shutdownNow()
        super.onDestroy()
    }

    override fun onRevoke() {
        RunLog.add("VPN 权限被系统回收")
        vpnExec.execute { stopAll() }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "连接状态", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }

    private fun notification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        return builder
            .setContentTitle("云帆")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_cloud_bolt)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFY_ID, notification(text))
        }
    }
}
