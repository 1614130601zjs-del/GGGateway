package com.gggateway.app

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.gggateway.gateway.Appearance
import com.gggateway.gateway.CaptureCategory
import com.gggateway.gateway.CaptureTextFilterOptions
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.InvocationStatus
import com.gggateway.gateway.LogLevel
import com.gggateway.gateway.OverlayStyle
import com.gggateway.gateway.cleanCapturedText
import com.gggateway.gateway.decodeCapturedText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class GatewayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val runtime get() = (application as BridgeApplication).runtime
    private val owner = Any()
    private val systemDark = MutableStateFlow(false)
    private var running: Job? = null
    private var notificationUpdates: Job? = null
    private var overlayUpdates: Job? = null
    private var overlay: FloatingOverlayController? = null
    private var overlayOpListener: AppOpsManager.OnOpChangedListener? = null
    private var cleanup: Job? = null
    private var receivedCommand: Long? = null
    private var latestStartId = 0

    // 生成结束提示音：悬浮球状态颜色太小/太容易被忽略，靠它才能在没盯着屏幕时也知道"结束了"。
    private var chimeUpdates: Job? = null
    private var toneGenerator: ToneGenerator? = null
    private var previousActiveInvocationIds: Set<String> = emptySet()
    // 提示音有时会被其他声音盖掉，补一个悬浮球变绿的视觉信号：一直停留在绿色，直到下一次重roll才恢复。
    private val completionFlash = MutableStateFlow(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        systemDark.value = isSystemNight(resources.configuration)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "本地服务", NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.gateway_service_description)
                setShowBadge(false)
            }
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        systemDark.value = isSystemNight(newConfig)
        overlay?.onConfigurationChanged(newConfig)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val action = intent?.action
        if (action !in setOf(START, STOP)) {
            if (running == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val command = intent!!.getLongExtra(COMMAND, -1).takeIf { it >= 0 } ?: runtime.requestService(action == START)
        if (action == START) {
            try {
                val message = if (running?.isActive == true && runtime.gateway.phase.value == GatewayPhase.RUNNING) {
                    "运行中 · ${runtime.state.snapshot.config.baseUrl}"
                } else "正在启动本地服务…"
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(message),
                    if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
            } catch (error: Exception) {
                if (runtime.isServiceCommand(command)) {
                    runtime.serviceOwner = owner
                    runtime.reportStartupFailure(error)
                    shutDown(runtime.requestService(false))
                }
                return START_NOT_STICKY
            }
        }
        if (runtime.isServiceCommand(command)) {
            runtime.serviceOwner = owner
            if (action == START) start(command) else shutDown(command)
        }
        return START_NOT_STICKY
    }

    private fun start(command: Long) {
        if (receivedCommand == command && running?.isActive == true) return
        receivedCommand = command
        val previous = running?.also { it.cancel() }
        val stopping = cleanup
        running = scope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.join()
                stopping?.join()
                runtime.awaitInitialization()
                runtime.serviceOperations.withLock {
                    if (!owns(command)) return@launch
                    closeGateway()
                    if (!owns(command)) return@launch
                    runtime.signers.start()
                }
                runtime.state.state.map { Triple(it.config.port, it.config.ipv6Loopback, it.config.allowLan) }.distinctUntilChanged()
                    .collectLatest {
                        runtime.serviceOperations.withLock {
                            if (!owns(command)) return@withLock
                            if (runtime.gateway.phase.value != GatewayPhase.STOPPED) runtime.gateway.stop()
                            runtime.gateway.start()
                            if (owns(command)) runtime.transitioning.value = false
                        }
                    }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (owns(command)) {
                    runtime.reportStartupFailure(error)
                    shutDown(runtime.requestService(false))
                }
            }
        }
        notificationUpdates?.cancel()
        notificationUpdates = scope.launch {
            runtime.gateway.phase.combine(runtime.state.state) { phase, settings ->
                when {
                    settings.regionPause != null -> "调用已暂停，检查出口网络"
                    phase == GatewayPhase.RUNNING && settings.config.allowLan -> "运行中 · ${settings.config.baseUrl}（含局域网）"
                    phase == GatewayPhase.RUNNING -> "运行中 · ${settings.config.baseUrl}"
                    else -> "正在启动本地服务…"
                }
            }.distinctUntilChanged().collect { text ->
                if (owns(command)) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
            }
        }
        overlayUpdates?.cancel()
        watchOverlayPermission(true)
        runtime.refreshOverlayPermission()
        overlayUpdates = scope.launch {
            combine(
                runtime.gateway.phase,
                runtime.state.state,
                runtime.invocations.visible,
                systemDark,
                runtime.overlayPermissionGranted,
            ) { phase, settings, visible, sysDark, permitted ->
                val enabled = settings.config.floatingOverlay
                val orbState = when {
                    settings.regionPause != null -> OverlayOrbState.ERROR
                    phase == GatewayPhase.RUNNING && visible.values.any { it.status == InvocationStatus.ACTIVE } -> OverlayOrbState.GENERATING
                    phase == GatewayPhase.RUNNING -> OverlayOrbState.RUNNING
                    else -> OverlayOrbState.STARTING
                }
                val dark = when (settings.config.appearance) {
                    Appearance.DARK -> true
                    Appearance.LIGHT -> false
                    Appearance.SYSTEM -> sysDark
                }
                OverlaySpec(enabled && permitted, orbState, dark, settings.config.overlayStyle)
            }.combine(completionFlash) { spec, flashing ->
                if (flashing && spec.state == OverlayOrbState.RUNNING) spec.copy(state = OverlayOrbState.COMPLETED) else spec
            }.distinctUntilChanged().collect { spec ->
                if (!owns(command)) return@collect
                if (spec.active) {
                    val controller = overlay ?: FloatingOverlayController(
                        this@GatewayService,
                        onError = { message -> runtime.logs.log("Overlay", message, LogLevel.WARN) },
                        onFetchLatestCapture = ::fetchLatestCaptureText,
                    ).also { overlay = it }
                    controller.show(spec.state, spec.dark, spec.style)
                } else {
                    overlay?.hide()
                }
            }
        }
        chimeUpdates?.cancel()
        previousActiveInvocationIds = emptySet()
        chimeUpdates = scope.launch {
            combine(runtime.invocations.visible, runtime.state.state) { visible, settings ->
                visible.values.filter { it.status == InvocationStatus.ACTIVE }.map { it.id }.toSet() to settings.config.completionChime
            }.collect { (activeIds, chimeEnabled) ->
                if (!owns(command)) return@collect
                val justFinished = previousActiveInvocationIds - activeIds
                previousActiveInvocationIds = activeIds
                if (activeIds.isNotEmpty()) {
                    // 新一轮生成（重roll）开始了，清掉上一轮留下的绿色。
                    completionFlash.value = false
                } else if (justFinished.isNotEmpty()) {
                    if (chimeEnabled) playCompletionChime()
                    completionFlash.value = true
                }
            }
        }
        running?.start()
    }

    // 悬浮球卡片的"复制正文"：找最近一条已落盘的对话捕获记录，按协议把它解析成可读正文。
    // 和"保存请求与响应"开关共用同一份数据——没开那个开关，或者还没攒下记录，就如实告诉她。
    private fun fetchLatestCaptureText(callback: (LatestCaptureResult) -> Unit) {
        scope.launch(Dispatchers.Main.immediate) {
            if (!runtime.state.snapshot.config.saveCaptures) {
                callback(LatestCaptureResult.Disabled)
                return@launch
            }
            val summary = runtime.captures.summaries.value.firstOrNull { it.category == CaptureCategory.CHAT }
            if (summary == null) {
                callback(LatestCaptureResult.Empty)
                return@launch
            }
            val merged = withContext(Dispatchers.IO) { runtime.captures.detail(summary.id) }?.clientMergedResponse
            val options = CaptureTextFilterOptions.from(runtime.state.snapshot.config)
            val decoded = merged?.let { decodeCapturedText(summary.protocolKind, it) }?.let { cleanCapturedText(it, options) }
            if (decoded.isNullOrBlank()) {
                callback(LatestCaptureResult.Empty)
            } else {
                val label = runCatching {
                    java.time.Instant.parse(summary.createdAt).atZone(java.time.ZoneId.systemDefault())
                        .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
                }.getOrDefault(summary.createdAt)
                callback(LatestCaptureResult.Ready(decoded, label))
            }
        }
    }

    private fun playCompletionChime() {
        runCatching {
            val tone = toneGenerator ?: ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80).also { toneGenerator = it }
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
        }
    }

    private fun shutDown(command: Long) {
        receivedCommand = command
        val previous = running?.also { it.cancel() }
        running = null
        notificationUpdates?.cancel()
        overlayUpdates?.cancel()
        chimeUpdates?.cancel()
        completionFlash.value = false
        toneGenerator?.release()
        toneGenerator = null
        watchOverlayPermission(false)
        overlay?.hide()
        val earlierCleanup = cleanup
        cleanup = runtime.scope.launch(Dispatchers.Main.immediate) {
            previous?.join()
            earlierCleanup?.join()
            runtime.serviceOperations.withLock {
                if (owns(command)) runCatching { closeGateway() }.onFailure(runtime::report)
            }
            if (owns(command) && stopSelfResult(latestStartId)) {
                runtime.serviceOwner = null
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        }
    }

    override fun onDestroy() {
        val previous = running
        val stopping = cleanup
        val command = receivedCommand
        scope.cancel()
        watchOverlayPermission(false)
        overlay?.hide()
        overlay = null
        toneGenerator?.release()
        toneGenerator = null
        if (command != null && owns(command)) runtime.scope.launch(Dispatchers.Main.immediate) {
            previous?.join()
            stopping?.join()
            runtime.serviceOperations.withLock {
                if (!owns(command)) return@withLock
                runCatching { closeGateway() }.onFailure(runtime::report)
                if (owns(command)) {
                    runtime.serviceOwner = null
                    runtime.requestService(false)
                }
            }
        }
        super.onDestroy()
    }

    private fun watchOverlayPermission(active: Boolean) {
        val appOps = getSystemService(AppOpsManager::class.java) ?: return
        if (!active) {
            overlayOpListener?.let { listener ->
                runCatching { appOps.stopWatchingMode(listener) }
            }
            overlayOpListener = null
            return
        }
        if (overlayOpListener != null) return
        val listener = AppOpsManager.OnOpChangedListener { op, pkg ->
            if ((op == null || op == AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW) && (pkg == null || pkg == packageName)) {
                runtime.refreshOverlayPermission()
            }
        }
        if (runCatching { appOps.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, listener) }.isSuccess) {
            overlayOpListener = listener
        }
    }

    private fun isSystemNight(config: Configuration): Boolean =
        (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun owns(command: Long): Boolean = runtime.serviceOwner === owner && runtime.isServiceCommand(command)

    private suspend fun closeGateway() = withContext(NonCancellable) {
        try { runtime.gateway.stop() } finally { runtime.signers.stop() }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, GatewayService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification).setContentTitle(getString(R.string.app_name))
            .setContentText(text).setContentIntent(open).addAction(R.drawable.ic_notification, "停止服务", stop)
            .setOngoing(true).setOnlyAlertOnce(true).setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE).build()
    }

    private data class OverlaySpec(
        val active: Boolean,
        val state: OverlayOrbState,
        val dark: Boolean,
        val style: OverlayStyle,
    )

    companion object {
        const val START = "com.gggateway.app.START"
        const val STOP = "com.gggateway.app.STOP"
        const val COMMAND = "service-command"
        private const val CHANNEL = "local-gateway"
        private const val NOTIFICATION_ID = 18080
    }
}
