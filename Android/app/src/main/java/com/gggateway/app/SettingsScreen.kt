package com.gggateway.app

import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gggateway.gateway.Appearance
import com.gggateway.gateway.GatewayConfig
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.InvocationStatus
import com.gggateway.gateway.LocalApiKey
import com.gggateway.gateway.OverlayStyle
import com.gggateway.gateway.ReleaseUpdateCoordinator
import com.gggateway.gateway.SignerMode

private enum class ClearData(val label: String, val detail: String) {
    INVOCATIONS("清空调用记录", "将清空已结束的调用记录。"),
    LOGS("清空运行日志", "将清空本次和历史启动批次的运行日志。"),
    CAPTURES("清空请求与响应", "将清空已保存的请求与响应。"),
}

@Composable
internal fun SettingsScreen(runtime: BridgeRuntime, nav: BridgeNavigation, config: GatewayConfig) {
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    val context = LocalContext.current
    val about = remember(context) {
        val info = context.installedPackageInfo()
        "v${info.versionName ?: "—"} (${info.longVersionCode})"
    }
    val storageIssue by runtime.storageFailure.collectAsStateWithLifecycle()
    val needsRecovery by runtime.settingsRecoveryRequired.collectAsStateWithLifecycle()
    val phase by runtime.gateway.phase.collectAsStateWithLifecycle()
    val requested by runtime.serviceRequested.collectAsStateWithLifecycle()
    var clear by remember { mutableStateOf<ClearData?>(null) }
    var showReset by remember { mutableStateOf(false) }
    var recovering by remember { mutableStateOf(false) }
    fun save(change: (GatewayConfig) -> GatewayConfig) { scope.perform(runtime) { runtime.saveConfig(change) } }
    fun recover(reset: Boolean) {
        recovering = true
        scope.perform(runtime) {
            try {
                runtime.recoverSettings(reset)
                toast(if (reset) "已重置本地设置" else "已恢复本地设置")
            } finally {
                recovering = false
            }
        }
    }

    LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        storageIssue?.let { problem ->
            settingsSection("本地设置") {
                Text(problem, color = MaterialTheme.colorScheme.error)
                if (needsRecovery) {
                    val stopped = phase == GatewayPhase.STOPPED && !requested
                    if (!stopped) SettingsDescription("停止本地服务后即可恢复设置。")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { recover(false) }, enabled = stopped && !recovering) {
                            Text(if (recovering) "处理中" else "重试读取")
                        }
                        TextButton(onClick = { showReset = true }, enabled = stopped && !recovering,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("重置设置") }
                    }
                }
            }
        }
        settingsSection("外观") {
            FunctionChoices(Appearance.entries, config.appearance, title = { it.label }, icon = { mode ->
                when (mode) {
                    Appearance.SYSTEM -> BridgeIcons.Phone
                    Appearance.LIGHT -> BridgeIcons.Sun
                    Appearance.DARK -> BridgeIcons.Moon
                }
            }) { mode -> save { it.copy(appearance = mode) } }
        }
        settingsSection("服务与接入参数") {
            NumberSetting("服务端口", config.port, GatewayConfig.PORT_RANGE, step = 0) { port -> save { it.copy(port = port) } }
            ToggleSetting("兼容 localhost 访问", config.ipv6Loopback) { enabled -> save { it.copy(ipv6Loopback = enabled) } }
            ToggleSetting("兼容非标准请求路径", config.compatibleRoutes) { enabled -> save { it.copy(compatibleRoutes = enabled) } }
            SettingsDescription("开启后，客户端地址多填或漏填 /v1、/v1beta 时仍可正常调用。")
            ToggleSetting("允许局域网访问", config.allowLan) { enabled -> save { it.copy(allowLan = enabled) } }
            SettingsDescription("开启后，同局域网设备（含 Wi-Fi、个人热点、Tailscale 等私网 IPv4）可通过局域网地址与 API Key 接入（明文 HTTP，仅建议在可信网络使用）。")
            HorizontalDivider()
            val key = LocalApiKey.normalize(config.apiKey).takeIf { !needsRecovery && LocalApiKey.valid(it) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("API Key")
                    Text(if (needsRecovery) "暂不可用" else maskedApiKey(key),
                        fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = {
                    if (key != null) {
                        copyText(context, "API Key", key, sensitive = true)
                        toast("已复制 API Key")
                    }
                }, enabled = key != null) {
                    Icon(BridgeIcons.Copy, "复制 API Key")
                }
                TextButton(onClick = { nav.keyDraft = key ?: config.apiKey; nav.open(Page.Key) }, enabled = !needsRecovery) { Text("编辑") }
            }
            val support by runtime.signers.webViewSupport.collectAsStateWithLifecycle()
            val fullPage = support?.fullPage == true
            val mode = if (fullPage) config.signerMode else SignerMode.WAA_BRIDGE
            if (fullPage) {
                ChoiceSetting("签名模式", mode, SignerMode.entries, { it.label }) { selected -> save { it.copy(signerMode = selected) } }
            } else {
                val label = when {
                    support == null -> "正在检查"
                    support?.signerIssue != null -> "不可用"
                    else -> mode.label
                }
                DetailValue("签名模式", label)
            }
            val summary = support?.let {
                if (fullPage) mode.summary else it.signerIssue ?: "当前系统 WebView 仅支持轻量 WAA 桥接模式。"
            }
            summary?.let { SettingsDescription(it) }
            if (mode == SignerMode.FULL_PAGE) {
                ChoiceSetting("最大活跃网页数", config.activeWebViews, (1..4).toList(), { "$it 个" }) { count -> save { it.copy(activeWebViews = count) } }
            }
        }
        settingsSection("后台运行", "若锁屏或切后台后仍被系统清理，建议同时在多任务界面锁定应用并开启自启动。") {
            BatteryOptimizationSetting(runtime)
            HorizontalDivider()
            FloatingOverlaySetting(
                runtime = runtime,
                enabled = config.floatingOverlay,
                style = config.overlayStyle,
                onEnabledChange = { enabled -> save { it.copy(floatingOverlay = enabled) } },
                onStyleChange = { style -> save { it.copy(overlayStyle = style) } },
            )
            HorizontalDivider()
            ToggleSetting("生成完成提示音", config.completionChime) { enabled -> save { it.copy(completionChime = enabled) } }
        }
        settingsSection("自动重试", "启用后，上游高负载或临时限流时，在输出前用同一账号重试。") {
            ToggleSetting("启用自动重试", config.autoRetry) { enabled -> save { it.copy(autoRetry = enabled) } }
            if (config.autoRetry) {
                NumberSetting("重试次数", config.retryCount, 1..5, unit = "次") { count -> save { it.copy(retryCount = count) } }
                NumberSetting("重试间隔", config.retryIntervalMs, 0..60_000, unit = "毫秒", step = 100) { ms -> save { it.copy(retryIntervalMs = ms) } }
            }
        }
        settingsSection("模型配额", "每日调用次数与 Token 上限用于模型额度估算。") {
            val quotaState by runtime.quotas.state.collectAsStateWithLifecycle()
            Row(
                Modifier.fillMaxWidth().clickable { nav.open(Page.QuotaSettings) }.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("配额上限", Modifier.weight(1f))
                Text(
                    runtime.quotas.sourceLabelFor(quotaState),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Icon(
                    Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        settingsSection(
            "调用记录",
            "本周期调用按额度刷新周期统计。关闭保留后，新记录仅在本次 App 启动期间可见。超过保留时间或存储上限的旧记录会自动清理。",
        ) {
            val bytes by runtime.invocations.savedBytes.collectAsStateWithLifecycle()
            val count by runtime.invocations.savedCount.collectAsStateWithLifecycle()
            val invocations = runtime.invocations.visible.collectAsStateWithLifecycle()
            val hasCompleted by remember { derivedStateOf { invocations.value.values.any { it.status != InvocationStatus.ACTIVE } } }
            ToggleSetting("保留调用记录", config.retainInvocations) { enabled -> save { it.copy(retainInvocations = enabled) } }
            ChoiceSetting("存储上限", config.invocationLimitMB, listOf(10, 20, 50, 100, 200, 500), { "$it MB" }) { mb ->
                save { it.copy(invocationLimitMB = mb) }
            }
            ChoiceSetting("保留时间", config.invocationDays, listOf(1, 3, 7, 14, 30, 60, 90), { "$it 天" }) { days -> save { it.copy(invocationDays = days) } }
            StorageUsageRows(count = count.toLong(), bytes = bytes, limitMB = config.invocationLimitMB)
            HorizontalDivider()
            TextButton(onClick = { clear = ClearData.INVOCATIONS }, enabled = bytes > 0 || hasCompleted,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                Text(ClearData.INVOCATIONS.label)
            }
        }
        settingsSection(
            "运行日志",
            "按 App 启动批次保存。关闭保留后，新日志仅在本次 App 启动期间可见。超过保留时间或存储上限的旧日志会自动清理。",
        ) {
            val bytes by runtime.logs.savedBytes.collectAsStateWithLifecycle()
            val count by runtime.logs.savedCount.collectAsStateWithLifecycle()
            val logs = runtime.logs.latest.collectAsStateWithLifecycle()
            val hasLogs by remember { derivedStateOf { logs.value.isNotEmpty() } }
            ToggleSetting("保留运行日志", config.retainLogs) { enabled -> save { it.copy(retainLogs = enabled) } }
            ChoiceSetting("存储上限", config.logLimitMB, listOf(25, 50, 100, 200, 500, 1024), { "$it MB" }) { mb -> save { it.copy(logLimitMB = mb) } }
            ChoiceSetting("保留时间", config.logDays, listOf(1, 3, 7, 14, 30, 60, 90), { "$it 天" }) { days -> save { it.copy(logDays = days) } }
            StorageUsageRows(count = count, bytes = bytes, limitMB = config.logLimitMB)
            HorizontalDivider()
            TextButton(onClick = { clear = ClearData.LOGS }, enabled = bytes > 0 || hasLogs,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                Text(ClearData.LOGS.label)
            }
        }
        settingsSection(
            "请求与响应",
            "开启后保存请求与响应报文，可在「记录 → 请求与响应」查看。超过存储或保留上限时，最旧的记录会自动清理。",
        ) {
            val captureIndex by runtime.captures.summaries.collectAsStateWithLifecycle()
            val bytes = remember(captureIndex) { captureIndex.sumOf { it.byteSize } }
            ToggleSetting("保存请求与响应", config.saveCaptures) { enabled -> save { it.copy(saveCaptures = enabled) } }
            ChoiceSetting("存储上限", config.captureLimitMB, listOf(50, 100, 200, 300, 500, 1024), { "$it MB" }) { mb -> save { it.copy(captureLimitMB = mb) } }
            ChoiceSetting("保留时间", config.captureHours, listOf(1, 6, 12, 24, 72, 168, 336, 720), ::retentionHours) { hours -> save { it.copy(captureHours = hours) } }
            StorageUsageRows(count = captureIndex.size.toLong(), bytes = bytes, limitMB = config.captureLimitMB)
            HorizontalDivider()
            Text("复制正文时清洗", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ToggleSetting("去除思维链/状态标签", config.captureTextStripThinking) { enabled -> save { it.copy(captureTextStripThinking = enabled) } }
            ToggleSetting("去除生图思维链", config.captureTextStripImgthink) { enabled -> save { it.copy(captureTextStripImgthink = enabled) } }
            ToggleSetting("去除 HTML 注释", config.captureTextStripComments) { enabled -> save { it.copy(captureTextStripComments = enabled) } }
            ToggleSetting("去除生图标题/配图标签", config.captureTextStripImgTags) { enabled -> save { it.copy(captureTextStripImgTags = enabled) } }
            ToggleSetting("自动恢复挤压的换行", config.captureTextReflow) { enabled -> save { it.copy(captureTextReflow = enabled) } }
            HorizontalDivider()
            TextButton(onClick = { clear = ClearData.CAPTURES }, enabled = captureIndex.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                Text(ClearData.CAPTURES.label)
            }
        }
        settingsSection("关于") {
            DetailValue(stringResource(R.string.app_name), about)
            if (runtime.updateChecker.repositoryUrl != null || runtime.updateChecker.isEnabled) {
                HorizontalDivider()
                AboutUpdateRows(runtime.updateChecker)
            }
        }
    }
    clear?.let { target ->
        AlertDialog(onDismissRequest = { clear = null }, title = { Text(target.label) }, text = { Text(target.detail) },
            dismissButton = { TextButton(onClick = { clear = null }) { Text("取消") } }, confirmButton = {
            TextButton(onClick = {
                clear = null
                scope.perform(runtime) {
                    when (target) {
                        ClearData.INVOCATIONS -> runtime.invocations.clearCompleted()
                        ClearData.LOGS -> {
                            runtime.logs.clear(all = true)
                            nav.selectedLogLaunchId = null
                            nav.logListRevision++
                        }
                        ClearData.CAPTURES -> runtime.captures.clear()
                    }
                    toast("已${target.label}")
                }
            }) { Text("清空", color = MaterialTheme.colorScheme.error) }
        })
    }
    if (showReset) {
        AlertDialog(onDismissRequest = { showReset = false }, title = { Text("重置本地设置？") },
            text = { Text("重置会清除已保存的账号和本地设置，并生成新的 API Key。") },
            dismissButton = { TextButton(onClick = { showReset = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = { showReset = false; recover(true) }) {
                    Text("重置", color = MaterialTheme.colorScheme.error)
                }
            })
    }
}

@Composable
private fun AboutUpdateRows(checker: AppUpdateChecker) {
    val uriHandler = LocalUriHandler.current
    val toast = LocalToast.current
    checker.repositoryUrl?.let { repoUrl ->
        Row(
            Modifier.fillMaxWidth()
                .clickable { runCatching { uriHandler.openUri(repoUrl) }.onFailure { toast("无法打开页面") } }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                BridgeIcons.GitHub,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurface,
            )
            Text("GitHub", Modifier.weight(1f))
            Icon(
                Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (!checker.isEnabled) return

    val autoCheck by checker.autoCheckEnabled.collectAsStateWithLifecycle()
    val status by checker.status.collectAsStateWithLifecycle()
    val checking = status == ReleaseUpdateCoordinator.Status.Checking

    ToggleSetting("自动检查更新", autoCheck) { checker.setAutoCheckEnabled(it) }

    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = !checking) { checker.check(manual = true) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "检查更新",
            Modifier.weight(1f),
            color = if (checking) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
        )
        when (val current = status) {
            ReleaseUpdateCoordinator.Status.Checking -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            ReleaseUpdateCoordinator.Status.Current -> Text(
                "已是最新版本",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ReleaseUpdateCoordinator.Status.Failed -> Text(
                "检查失败",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            is ReleaseUpdateCoordinator.Status.Available -> Text(
                when {
                    current.checkFailed -> "检查失败"
                    current.skipped -> "已跳过 v${current.version}"
                    else -> "发现 v${current.version}"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ReleaseUpdateCoordinator.Status.Idle -> Unit
        }
    }

    val available = status as? ReleaseUpdateCoordinator.Status.Available
    if (available != null) {
        Row(
            Modifier.fillMaxWidth()
                .clickable { runCatching { uriHandler.openUri(available.url) }.onFailure { toast("无法打开下载页") } }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("查看新版 v${available.version}", Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
            Icon(
                Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun LazyListScope.settingsSection(title: String, description: String? = null, content: @Composable () -> Unit) {
    item(key = title) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionTitle(title)
            GatewayCard(content = content)
            description?.let { SettingsDescription(it) }
        }
    }
}

@Composable
private fun SettingsDescription(text: String) {
    Text(text, Modifier.padding(horizontal = 2.dp), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun ToggleSetting(title: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(title, Modifier.weight(1f))
        Switch(checked = value, onCheckedChange = change)
    }
}

@Composable
internal fun <T> ChoiceSetting(title: String, value: T, values: List<T>, label: (T) -> String, change: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(title, Modifier.weight(1f))
        Box {
            TextButton(onClick = { expanded = true }) { Text(label(value)) }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                for (choice in values) DropdownMenuItem(text = { Text(label(choice)) }, onClick = { expanded = false; change(choice) })
            }
        }
    }
}

@Composable
private fun NumberSetting(title: String, value: Int, range: IntRange, unit: String? = null, step: Int = 1, save: (Int) -> Unit) {
    var draft by remember(value) { mutableStateOf(value.toString()) }
    var focused by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val number = draft.trim().toIntOrNull()
    val valid = number != null && number in range
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            OutlinedTextField(value = draft, onValueChange = { draft = it.take(8) },
                modifier = Modifier.weight(1f).onFocusChanged {
                    if (focused && !it.isFocused) draft = value.toString()
                    focused = it.isFocused
                }, label = { Text(title) },
                suffix = unit?.let { { Text(it) } }, singleLine = true, isError = !valid,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (valid) number?.let(save); focus.clearFocus() }))
            if (step > 0) {
                IconButton(onClick = { save((value - step).coerceIn(range)) }, enabled = value > range.first) { Icon(BridgeIcons.Minus, "减少$title") }
                IconButton(onClick = { save((value + step).coerceIn(range)) }, enabled = value < range.last) { Icon(Icons.Outlined.Add, "增加$title") }
            }
            if (draft != value.toString()) TextButton(enabled = valid, onClick = { focus.clearFocus(); number?.let(save) }) { Text("保存") }
        }
        if (!valid) Text("请输入 ${range.first}–${range.last}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun BatteryOptimizationSetting(runtime: BridgeRuntime) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val power = remember(context) { context.getSystemService(PowerManager::class.java) }
    var exempt by remember(context) { mutableStateOf(power?.isIgnoringBatteryOptimizations(context.packageName) == true) }
    DisposableEffect(owner, power, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) exempt = power?.isIgnoringBatteryOptimizations(context.packageName) == true
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    DetailValue("电池优化", if (exempt) "已忽略" else "系统默认")
    if (!exempt) Text("锁屏后若连接中断，可允许应用忽略电池优化。", style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    HorizontalDivider()
    TextButton(
        onClick = {
            val settings = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            runCatching {
                if (exempt) context.startActivity(settings)
                else {
                    val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", context.packageName, null))
                    runCatching { context.startActivity(request) }.getOrElse { context.startActivity(settings) }
                }
            }.onFailure(runtime::report)
        },
        modifier = Modifier.fillMaxWidth(),
    ) { Text("设置电池优化") }
}

@Composable
private fun FloatingOverlaySetting(
    runtime: BridgeRuntime,
    enabled: Boolean,
    style: OverlayStyle,
    onEnabledChange: (Boolean) -> Unit,
    onStyleChange: (OverlayStyle) -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val granted by runtime.overlayPermissionGranted.collectAsStateWithLifecycle()
    var pendingEnable by rememberSaveable { mutableStateOf(false) }

    fun openOverlayPermission() {
        val packageIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.fromParts("package", context.packageName, null))
        val fallbackIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
        runCatching {
            runCatching { context.startActivity(packageIntent) }.getOrElse { context.startActivity(fallbackIntent) }
        }.onFailure(runtime::report)
    }

    DisposableEffect(owner, context, runtime) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                runtime.refreshOverlayPermission()
                val allowed = Settings.canDrawOverlays(context)
                if (pendingEnable) {
                    pendingEnable = false
                    if (allowed) onEnabledChange(true)
                }
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    ToggleSetting("悬浮窗保活", enabled) { want ->
        if (!want) {
            pendingEnable = false
            onEnabledChange(false)
        } else if (Settings.canDrawOverlays(context)) {
            runtime.refreshOverlayPermission()
            onEnabledChange(true)
        } else {
            pendingEnable = true
            openOverlayPermission()
        }
    }
    if (enabled) {
        ChoiceSetting("悬浮窗样式", style, OverlayStyle.entries, { it.label }, onStyleChange)
    }
    if (enabled && !granted) {
        Text(
            "未授予悬浮窗权限，服务运行时无法显示悬浮窗。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        TextButton(onClick = { pendingEnable = true; openOverlayPermission() }, modifier = Modifier.fillMaxWidth()) {
            Text("前往授予悬浮窗权限")
        }
    } else {
        val hint = when {
            !enabled -> "服务运行时显示轻量系统悬浮窗，可降低后台被系统冻结或清理的概率。"
            style == OverlayStyle.ORB -> "服务运行时在屏幕边缘显示可拖动状态悬浮球，无操作 3 秒后自动贴边半隐藏。"
            else -> "服务运行时在屏幕右上角显示几乎不可见的隐藏窗口。"
        }
        Text(
            hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun retentionHours(hours: Int): String = if (hours % 24 == 0) "${hours / 24} 天" else "$hours 小时"

@Composable
private fun StorageUsageRows(count: Long, bytes: Long, limitMB: Int) {
    DetailValue("已保存", "${number(count)} 条", monospaced = true)
    DetailValue("已占用", "${usedMegabytes(bytes)} / $limitMB MB", monospaced = true)
}

private fun usedMegabytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val mb = maxOf(0.01, bytes.toDouble() / (1024.0 * 1024.0))
    return if (mb < 10.0) {
        String.format(java.util.Locale.ROOT, "%.2f MB", mb)
    } else {
        String.format(java.util.Locale.ROOT, "%.1f MB", mb)
    }
}

@Composable
internal fun KeyEditorToolbar(runtime: BridgeRuntime, nav: BridgeNavigation) {
    val toast = LocalToast.current
    val key = nav.keyDraft.trim()
    TextButton(onClick = {
        nav.pageBusy = true
        runtime.scope.perform(runtime) {
            try {
                runtime.saveConfig { it.copy(apiKey = key) }
                nav.keyDraft = ""
                nav.pageBusy = false
                nav.back()
                toast("已保存 API Key")
            } finally { nav.pageBusy = false }
        }
    }, enabled = LocalApiKey.valid(key) && !nav.pageBusy) { Text("保存") }
}

@Composable
internal fun KeyEditor(nav: BridgeNavigation) {
    val context = LocalContext.current
    val toast = LocalToast.current
    Column(Modifier.fillMaxSize().padding(16.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(value = nav.keyDraft, onValueChange = { nav.keyDraft = it }, modifier = Modifier.fillMaxWidth().weight(1f),
            label = { Text("API Key") }, isError = !LocalApiKey.valid(nav.keyDraft.trim()), enabled = !nav.pageBusy,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
        if (!LocalApiKey.valid(nav.keyDraft.trim())) Text("API Key 只能使用英文字母、数字和英文符号", color = MaterialTheme.colorScheme.error)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = { nav.keyDraft = LocalApiKey.generate() }, enabled = !nav.pageBusy, modifier = Modifier.weight(1f)) { Text("随机生成") }
            FilledTonalButton(onClick = { copyText(context, "API Key", nav.keyDraft.trim(), sensitive = true); toast("已复制 API Key") },
                enabled = LocalApiKey.valid(nav.keyDraft.trim()), modifier = Modifier.weight(1f)) { Text("复制") }
        }
    }
}
