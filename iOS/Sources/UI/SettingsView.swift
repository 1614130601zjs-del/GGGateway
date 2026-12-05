import Combine
import SwiftUI
import UIKit

struct SettingsView: View {
    enum FocusSection: Hashable {
        case backgroundKeepAlive
    }

    private enum Field: Hashable {
        case port, retryCount, retryInterval
    }

    private enum ClearStorage: String {
        case runtimeLogs = "清空运行日志"
        case captures = "清空请求和响应数据"
    }

    @Binding var scrollTarget: FocusSection?

    @EnvironmentObject private var container: AppContainer
    @EnvironmentObject private var quotaStore: ModelQuotaStore
    @EnvironmentObject private var updateChecker: AppUpdateChecker
    @EnvironmentObject private var server: LocalHTTPServer
    @EnvironmentObject private var keepAlive: BackgroundKeepAlive
    @Environment(\.openURL) private var openURL
    @FocusState private var focusedField: Field?

    private static let locationPrivacyMessage = "使用定位服务进行后台保活需要定位权限。应用不会使用或发送您的位置信息。"

    @State private var portDraft = ""
    @State private var retryCountDraft = ""
    @State private var retryIntervalDraft = ""
    @State private var toastMessage: TransientMessage?
    @State private var showsAPIKeyEditor = false
    @State private var storageToClear: ClearStorage?

    private var currentAPIKey: String { LocalAPIKey.normalized(container.config.localAPIKey) }

    private var appVersionText: String {
        let version = Bundle.main.gatewayShortVersion ?? "0.1.0"
        let build = Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "1"
        return "v\(version) (\(build))"
    }

    var body: some View {
        ScrollViewReader { proxy in
            Form {
                appearanceSection
                serverSection
                modelQuotaSection
                backgroundKeepAliveSection
                automaticRetrySection
                invocationSection
                runtimeLogSection
                rawCaptureSection

                Section("关于") {
                    LabeledContent("GG Gateway", value: appVersionText)
                    if let repositoryURL = updateChecker.repositoryURL {
                        Link(destination: repositoryURL) {
                            HStack(spacing: 10) {
                                GitHubMarkIcon()
                                    .fill(Color.primary)
                                    .frame(width: 18, height: 18)
                                Text("GitHub")
                                    .foregroundStyle(Color.primary)
                                Spacer()
                                Image(systemName: "arrow.up.right")
                                    .font(.footnote.weight(.semibold))
                                    .foregroundStyle(AppTheme.textSecondary)
                            }
                        }
                        .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
                    }
                    if updateChecker.isEnabled {
                        updateRows
                    }
                }
            }
            .onChange(of: scrollTarget, initial: true) { _, target in
                guard let target else { return }
                Task { @MainActor in
                    try? await Task.sleep(for: .milliseconds(60))
                    withAnimation {
                        proxy.scrollTo(target, anchor: .top)
                    }
                    if scrollTarget == target {
                        scrollTarget = nil
                    }
                }
            }
        }
        .tint(AppTheme.accent)
        .scrollContentBackground(.hidden)
        .background(AppTheme.background.ignoresSafeArea())
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle("设置")
        .toolbarTitleDisplayMode(.inlineLarge)
        .toolbar {
            if focusedField != nil {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("完成") { focusedField = nil }
                }
            }
        }
        .onSubmit { focusedField = nil }
        .onChange(of: focusedField) { previous, _ in
            finishEditing(previous)
        }
        .onDisappear {
            finishEditing(focusedField)
            focusedField = nil
        }
        .confirmationDialog(storageToClear.map { "\($0.rawValue)？" } ?? "", isPresented: Binding(
            get: { storageToClear != nil },
            set: { if !$0 { storageToClear = nil } }
        ), titleVisibility: .visible, presenting: storageToClear) { storage in
            Button(storage.rawValue, role: .destructive) {
                Task { await clearStorage(storage) }
            }
            Button("取消", role: .cancel) {}
        } message: { storage in
            if storage == .runtimeLogs { Text("将清空本次和历史启动批次的运行日志。") }
        }
        .navigationDestination(isPresented: $showsAPIKeyEditor) {
            APIKeyEditorView(key: currentAPIKey, allowEmpty: !container.config.allowLANAccess) { key in
                if container.config.localAPIKey != key {
                    container.config.localAPIKey = key
                    showToast("已保存 API Key")
                }
            }
        }
        .onChange(of: container.config.port, initial: true) { _, port in
            portDraft = String(port)
        }
        .alert(container.locationAlert?.title ?? "", isPresented: Binding(
            get: { container.locationAlert != nil },
            set: { if !$0 { container.locationAlert = nil } }
        ), presenting: container.locationAlert) { alert in
            switch alert {
            case .disclosure(let action):
                Button("继续使用") { container.acceptLocationDisclosure(action) }
                Button("不使用", role: .cancel) {}
            case .privacyHelp:
                Button("返回", role: .cancel) {}
            case .permission(let servicesDisabled):
                if servicesDisabled {
                    Button("好", role: .cancel) {}
                } else {
                    Button("去系统设置", action: openAppSettings)
                    Button("取消", role: .cancel) {}
                }
            }
        } message: { alert in
            switch alert {
            case .disclosure, .privacyHelp:
                Text(Self.locationPrivacyMessage)
            case .permission(let servicesDisabled):
                Text(servicesDisabled
                     ? "请在系统设置的「隐私与安全性」中打开「定位服务」。"
                     : "请打开系统设置，将本 App 的定位权限设为「使用 App 期间」。")
            }
        }
        .gatewayToast($toastMessage)
    }

    private var updateRows: some View {
        Group {
            Toggle("自动检查更新", isOn: $updateChecker.autoCheckEnabled)

            Button {
                Task { await updateChecker.check(manual: true) }
            } label: {
                HStack {
                    Text("检查更新")
                    Spacer()
                    switch updateChecker.status {
                    case .checking:
                        ProgressView()
                    case .current:
                        Text("已是最新版本").foregroundStyle(AppTheme.textSecondary)
                    case .failed:
                        Text("检查失败").foregroundStyle(AppTheme.textSecondary)
                    case let .available(version, _, isSkipped, checkFailed):
                        Text(checkFailed ? "检查失败" : (isSkipped ? "已跳过 v\(version)" : "发现 v\(version)"))
                            .foregroundStyle(AppTheme.textSecondary)
                    case .idle:
                        EmptyView()
                    }
                }
            }
            .disabled(updateChecker.status == .checking)

            if case let .available(version, url, _, _) = updateChecker.status {
                Link(destination: url) {
                    Label("查看新版 v\(version)", systemImage: "arrow.up.right.square")
                }
                .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
            }
        }
    }

    private var appearanceSection: some View {
        Section("外观") {
            FunctionChoices(
                options: AppAppearanceMode.allCases, selection: $container.config.appearanceMode, title: \.displayName
            ) { mode in
                switch mode {
                case .system: return "iphone"
                case .light: return "sun.max"
                case .dark: return "moon"
                }
            }
            .padding(.vertical, 4)
        }
    }

    private var serverSection: some View {
        Section {
            LabeledContent("服务端口") {
                HStack {
                    TextField("服务端口", text: $portDraft, prompt: Text("18080"))
                        .keyboardType(.numberPad)
                        .multilineTextAlignment(.trailing)
                        .monospacedDigit()
                        .focused($focusedField, equals: .port)
                    Button("应用", action: applyPort)
                        .buttonStyle(.bordered)
                }
            }

            HStack {
                VStack(alignment: .leading, spacing: 5) {
                    Text("API Key")
                    Text(currentAPIKey.isEmpty ? "未设置" : "••••••••••••••••")
                        .foregroundStyle(.secondary)
                        .font(.system(.body, design: .monospaced))
                        .accessibilityLabel(currentAPIKey.isEmpty ? "未设置" : "已设置")
                }
                Spacer()
                Button("编辑") {
                    focusedField = nil
                    showsAPIKeyEditor = true
                }
                .buttonStyle(.bordered)
            }
            Button(action: copyAPIKey) {
                Label("复制 API Key", systemImage: "doc.on.doc")
            }
            .buttonStyle(.borderless)
            .disabled(currentAPIKey.isEmpty)

            Picker("签名模式", selection: $container.config.signerMode) {
                ForEach(SignerMode.allCases) { mode in
                    Text(mode.displayName).tag(mode)
                }
            }

            if container.config.signerMode == .fullPage {
                Stepper(value: $container.config.maxActiveWebViews, in: ProxyConfig.activeWebViewRange) {
                    LabeledContent("最大活跃网页数", value: "\(container.config.maxActiveWebViews) 个")
                }
            }

            Toggle("兼容 localhost 访问", isOn: $container.config.bindIPv6Loopback)

            Toggle("兼容非标准请求路径", isOn: $container.config.compatibleRoutes)

            Toggle("允许局域网访问", isOn: Binding(
                get: { container.config.allowLANAccess },
                set: { enabled in
                    if enabled && currentAPIKey.isEmpty {
                        var updated = container.config
                        updated.localAPIKey = LocalAPIKey.generate()
                        updated.allowLANAccess = true
                        container.config = updated
                        showToast("已开启局域网访问并自动生成 API Key")
                    } else if container.config.allowLANAccess != enabled {
                        container.config.allowLANAccess = enabled
                    }
                }
            ))
        } header: {
            Text("服务与接入参数")
        } footer: {
            Text("开启「兼容非标准请求路径」后，客户端地址多填或漏填 /v1、/v1beta 时仍可正常调用。开启「允许局域网访问」后，同局域网设备（含 Wi-Fi、个人热点、Tailscale 等私网 IPv4）可通过局域网地址与 API Key 接入（明文 HTTP，仅建议在可信网络使用）。默认使用「轻量 WAA 桥接」，若遇签名异常可临时切回「完整网页兼容」。")
        }
    }

    private var modelQuotaSection: some View {
        Section {
            NavigationLink {
                QuotaSettingsView()
            } label: {
                LabeledContent("配额上限", value: quotaStore.sourceLabel)
            }
        } header: {
            Text("模型配额")
        } footer: {
            Text("按订阅等级配置每日次数与 Token 上限，用于计算账号池模型额度余量。")
        }
    }

    private var backgroundKeepAliveSection: some View {
        let location = keepAlive.location
        let selected = container.config.keepAliveMode
        return Section {
            Toggle("后台保持运行", isOn: Binding(
                get: { container.config.keepAliveEnabled },
                set: { container.setKeepAliveEnabledByUser($0) }
            ))
            .id(FocusSection.backgroundKeepAlive)

            LabeledContent("运行状态") {
                DotStatusText(title: keepAliveStatus, color: keepAlive.isRunning ? AppTheme.success : AppTheme.textMuted)
            }

            FunctionChoices(
                options: KeepAliveMode.allCases,
                selection: Binding(
                    get: { container.config.keepAliveMode },
                    set: { container.setKeepAliveModeByUser($0) }
                ),
                title: \.displayName, icon: keepAliveIcon
            )
            .padding(.vertical, 4)

            if selected == .location {
                LabeledContent("定位权限") {
                    Text(location.authorizationDescription)
                        .foregroundStyle(AppTheme.textSecondary)
                }
                if location.needsSystemSettingsUpgrade && !location.locationServicesDisabled {
                    Button("打开系统设置", action: openAppSettings)
                } else if !location.isAuthorized && !location.locationServicesDisabled {
                    Button("授予定位权限", action: container.requestLocationKeepAliveAuthorization)
                        .disabled(!container.canShowLocationPrivacyHelp || location.isAwaitingAuthorization)
                }
                Button("定位隐私说明", action: container.showLocationPrivacyHelp)
                    .disabled(!container.canShowLocationPrivacyHelp)
            } else if selected == .pictureInPicture, keepAlive.videoLayer != nil {
                Button("进入画中画", systemImage: "pip.enter") {
                    keepAlive.startPictureInPicture()
                }
                .disabled(!keepAlive.canStartPictureInPicture || keepAlive.isStarting || keepAlive.isRunning)
            }

            if let error = selected == .location ? location.lastError : keepAlive.lastError, !error.isEmpty {
                Text(error)
                    .font(.caption)
                    .foregroundStyle(AppTheme.danger)
            }
        } header: {
            Text("后台运行")
        } footer: {
            Text(keepAliveExplanation(selected))
        }
    }

    private func openAppSettings() {
        guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
        openURL(url)
    }

    private var keepAliveStatus: String {
        if keepAlive.location.isAwaitingAuthorization { return "等待授权" }
        if keepAlive.isRunning { return "运行中" }
        if keepAlive.isStarting { return "正在启动" }
        if keepAlive.isWaitingForForeground { return "回到前台后重试" }
        if container.config.keepAliveEnabled && !server.isRunning && !server.isStarting { return "等待服务运行" }
        if keepAlive.canStartPictureInPicture { return "切到后台可自动开启" }
        if keepAlive.videoLayer != nil { return "正在准备画中画" }
        return "未运行"
    }

    private func keepAliveIcon(_ mode: KeepAliveMode) -> String {
        switch mode {
        case .silentAudio: return "speaker.wave.2"
        case .pictureInPicture: return "pip"
        case .location: return "location"
        }
    }

    private func keepAliveExplanation(_ mode: KeepAliveMode) -> String {
        switch mode {
        case .silentAudio: return "播放无声音频以维持后台运行。"
        case .pictureInPicture: return "切到后台时可以自动开启画中画。"
        case .location: return "使用定位服务维持后台运行。"
        }
    }

    private var automaticRetrySection: some View {
        Section {
            Toggle("启用自动重试", isOn: $container.config.autoRetryEnabled)
            retryNumberRow(
                "重试次数", unit: "次", field: .retryCount, draft: $retryCountDraft,
                value: $container.config.autoRetryCount, range: ProxyConfig.autoRetryCountRange
            )
            retryNumberRow(
                "重试间隔", unit: "毫秒", field: .retryInterval, draft: $retryIntervalDraft,
                value: $container.config.autoRetryIntervalMilliseconds,
                range: ProxyConfig.autoRetryIntervalMillisecondsRange, step: 100
            )
        } header: {
            Text("自动重试")
        } footer: {
            Text("启用后，上游高负载或临时限流时，在输出前用同一账号重试。")
        }
    }

    private func retryNumberRow(
        _ title: String, unit: String, field: Field, draft: Binding<String>,
        value: Binding<Int>, range: ClosedRange<Int>, step: Int = 1
    ) -> some View {
        let stepperValue = Binding(
            get: {
                if focusedField == field,
                   let number = Int(draft.wrappedValue.trimmingCharacters(in: .whitespacesAndNewlines)),
                   range.contains(number) {
                    return number
                }
                return value.wrappedValue
            },
            set: { number in
                if value.wrappedValue != number { value.wrappedValue = number }
                draft.wrappedValue = String(number)
                focusedField = nil
            }
        )
        let increment: (() -> Void)? = stepperValue.wrappedValue < range.upperBound ? {
            stepperValue.wrappedValue = min(range.upperBound, stepperValue.wrappedValue + step)
        } : nil
        let decrement: (() -> Void)? = stepperValue.wrappedValue > range.lowerBound ? {
            stepperValue.wrappedValue = max(range.lowerBound, stepperValue.wrappedValue - step)
        } : nil

        return LabeledContent(title) {
            HStack(spacing: 6) {
                TextField(title, text: draft)
                    .keyboardType(.numberPad)
                    .multilineTextAlignment(.trailing)
                    .monospacedDigit()
                    .frame(minWidth: 44)
                    .focused($focusedField, equals: field)
                Text(unit)
                    .foregroundStyle(.secondary)
                Stepper(title, onIncrement: increment, onDecrement: decrement)
                    .labelsHidden()
                    .controlSize(.small)
                    .accessibilityValue("\(stepperValue.wrappedValue) \(unit)")
            }
        }
        .onChange(of: value.wrappedValue, initial: true) { _, number in
            if focusedField != field {
                draft.wrappedValue = String(number)
            }
        }
    }

    private func finishEditing(_ field: Field?) {
        switch field {
        case .retryCount:
            commitRetryNumber(
                "重试次数", unit: "次", draft: $retryCountDraft,
                value: $container.config.autoRetryCount, range: ProxyConfig.autoRetryCountRange
            )
        case .retryInterval:
            commitRetryNumber(
                "重试间隔", unit: "毫秒", draft: $retryIntervalDraft,
                value: $container.config.autoRetryIntervalMilliseconds, range: ProxyConfig.autoRetryIntervalMillisecondsRange
            )
        case .port:
            portDraft = String(container.config.port)
        case .none:
            break
        }
    }

    private func commitRetryNumber(
        _ title: String, unit: String, draft: Binding<String>, value: Binding<Int>, range: ClosedRange<Int>
    ) {
        let input = draft.wrappedValue.trimmingCharacters(in: .whitespacesAndNewlines)
        if let number = Int(input), range.contains(number) {
            if value.wrappedValue != number { value.wrappedValue = number }
        } else if !input.isEmpty {
            showToast("\(title)范围为 \(range.lowerBound)–\(range.upperBound) \(unit)")
        }
        draft.wrappedValue = String(value.wrappedValue)
    }

    private var invocationSection: some View {
        Section {
            Toggle("保留调用记录", isOn: $container.config.retainInvocationHistory)
            Picker("存储上限", selection: $container.config.invocationMaxStorageMB) {
                ForEach([10, 20, 50, 100, 200, 500], id: \.self) { size in
                    Text("\(size) MB").tag(size)
                }
            }
            Picker("保留时间", selection: $container.config.invocationRetentionDays) {
                ForEach([7, 30, 90, 180], id: \.self) { days in
                    Text("\(days) 天").tag(days)
                }
            }
            InvocationStorageUsage(store: container.invocations, limitMB: container.config.invocationMaxStorageMB)
        } header: {
            Text("调用记录")
        } footer: {
            Text("本周期调用按额度刷新周期统计。关闭后，新记录仅在本次 App 启动期间可见。超过保留时间或存储上限的旧记录会自动清理。")
        }
    }

    private var runtimeLogSection: some View {
        Section {
            Toggle("保留运行日志", isOn: $container.config.retainRuntimeLogs)

            Picker("存储上限", selection: $container.config.runtimeLogMaxStorageMB) {
                ForEach([20, 50, 100, 200, 500, 1_024], id: \.self) { size in
                    Text("\(size) MB").tag(size)
                }
            }

            Picker("保留时间", selection: $container.config.runtimeLogRetentionDays) {
                ForEach([1, 7, 14, 30, 60, 90], id: \.self) { days in
                    Text("\(days) 天").tag(days)
                }
            }

            RuntimeLogStorageUsage(logger: container.logger, limitMB: container.config.runtimeLogMaxStorageMB) {
                focusedField = nil
                storageToClear = .runtimeLogs
            }
        } header: {
            Text("运行日志")
        } footer: {
            Text("按 App 启动批次保存。关闭后，新日志仅在本次 App 启动期间可见。超过保留时间或存储上限的旧日志会自动清理。")
        }
    }

    private var rawCaptureSection: some View {
        Section {
            Toggle("保存请求与响应", isOn: $container.config.rawCaptureEnabled)

            Picker("存储上限", selection: $container.config.rawCaptureMaxStorageMB) {
                ForEach([5, 10, 20, 50, 100, 200, 500, 1_024], id: \.self) { size in
                    Text("\(size) MB").tag(size)
                }
            }

            Picker("保留时间", selection: $container.config.rawCaptureRetentionHours) {
                Text("1 小时").tag(1)
                Text("6 小时").tag(6)
                Text("24 小时").tag(24)
                Text("3 天").tag(72)
                Text("7 天").tag(168)
                Text("14 天").tag(336)
                Text("30 天").tag(720)
            }

            RawCaptureStorageUsage(store: container.rawCaptures, limitMB: container.config.rawCaptureMaxStorageMB) {
                focusedField = nil
                storageToClear = .captures
            }
        } header: {
            Text("请求与响应")
        } footer: {
            Text("开启后保存请求与响应报文，可在「记录 → 请求与响应」查看。超过存储或保留上限时，最旧的记录会自动清理。")
        }
    }

    private func clearStorage(_ storage: ClearStorage) async {
        switch storage {
        case .runtimeLogs:
            let cleared = await container.logger.clearAll()
            showToast(cleared ? "已清空运行日志" : "有运行日志未能清空")
        case .captures:
            await container.rawCaptures.clearAll()
            showToast("已清空请求和响应数据")
        }
    }

    private func applyPort() {
        let input = portDraft.trimmingCharacters(in: .whitespacesAndNewlines)
        focusedField = nil
        guard let port = UInt16(input), port > 1024 else {
            portDraft = String(container.config.port)
            showToast("请输入大于 1024 的有效端口号")
            return
        }

        container.config.port = port
        portDraft = String(port)
        showToast("已更新端口为 \(port)")
    }

    private func copyAPIKey() {
        focusedField = nil
        let key = currentAPIKey
        guard !key.isEmpty else { return }
        UIPasteboard.general.string = key
        showToast("已复制 API Key")
    }

    private func showToast(_ message: String) {
        withAnimation(.snappy) { toastMessage = TransientMessage(text: message) }
    }
}


private struct StorageUsageRows: View {
    let savedCount: Int
    let savedBytes: Int64
    let limitMB: Int

    var body: some View {
        LabeledContent("已保存", value: "\(savedCount.formatted()) 条")
            .monospacedDigit()
        LabeledContent("已占用", value: "\(Self.megabytesText(savedBytes)) / \(limitMB) MB")
            .monospacedDigit()
    }

    private static func megabytesText(_ bytes: Int64) -> String {
        guard bytes > 0 else { return "0 MB" }
        let mb = max(0.01, Double(bytes) / (1024.0 * 1024.0))
        if mb < 10 {
            return String(format: "%.2f MB", locale: Locale(identifier: "en_US_POSIX"), mb)
        }
        return String(format: "%.1f MB", locale: Locale(identifier: "en_US_POSIX"), mb)
    }
}

private struct InvocationStorageUsage: View {
    let store: InvocationStore
    let limitMB: Int
    @State private var savedCount = 0
    @State private var savedBytes: Int64 = 0
    @State private var hasInMemoryLatest = false
    @State private var showsClear = false

    private struct UsageSnapshot: Equatable {
        let count: Int
        let bytes: Int
        let hasLatest: Bool
    }

    var body: some View {
        Group {
            StorageUsageRows(savedCount: savedCount, savedBytes: savedBytes, limitMB: limitMB)
            Button("清空调用记录", role: .destructive) { showsClear = true }
                .disabled(savedBytes == 0 && !hasInMemoryLatest)
                .confirmationDialog("清空调用记录？", isPresented: $showsClear, titleVisibility: .visible) {
                    Button("清空调用记录", role: .destructive) { store.clear() }
                    Button("取消", role: .cancel) {}
                }
        }
        .onReceive(store.$history.map {
            UsageSnapshot(count: $0.savedCount, bytes: $0.savedBytes, hasLatest: !$0.latest.isEmpty)
        }.removeDuplicates()) { snapshot in
            savedCount = snapshot.count
            savedBytes = Int64(snapshot.bytes)
            hasInMemoryLatest = snapshot.hasLatest
        }
    }
}

private struct RuntimeLogStorageUsage: View {
    let logger: DiagnosticLogger
    let limitMB: Int
    let onClear: () -> Void
    @State private var savedCount = 0
    @State private var bytes: Int64 = 0
    @State private var hasLiveEntries = false

    private struct HistorySnapshot: Equatable {
        let count: Int
        let bytes: Int64
    }

    var body: some View {
        Group {
            StorageUsageRows(savedCount: savedCount, savedBytes: bytes, limitMB: limitMB)
            Button("清空运行日志", role: .destructive, action: onClear)
                .disabled(bytes == 0 && !hasLiveEntries)
        }
        .onReceive(logger.$history.map {
            HistorySnapshot(count: $0.totalCount, bytes: $0.totalBytes)
        }.removeDuplicates()) { snapshot in
            savedCount = snapshot.count
            bytes = snapshot.bytes
        }
        .onReceive(logger.$entries.map { !$0.isEmpty }.removeDuplicates()) { hasLiveEntries = $0 }
    }
}

private struct RawCaptureStorageUsage: View {
    let store: RawTrafficStore
    let limitMB: Int
    let onClear: () -> Void
    @State private var savedCount = 0
    @State private var totalBytes: Int64 = 0

    var body: some View {
        Group {
            StorageUsageRows(savedCount: savedCount, savedBytes: totalBytes, limitMB: limitMB)
            Button("清空请求和响应数据", role: .destructive, action: onClear)
                .disabled(savedCount == 0 && totalBytes == 0)
        }
        .onReceive(store.$summaries.map(\.count).removeDuplicates()) { savedCount = $0 }
        .onReceive(store.$totalBytes.removeDuplicates()) { totalBytes = $0 }
    }
}

private struct APIKeyEditorView: View {
    @Environment(\.dismiss) private var dismiss
    @State private var draft: String
    @State private var showsInvalidKey = false
    @State private var showsEmptyKeyRequired = false
    let allowEmpty: Bool
    let onSave: (String) -> Void

    init(key: String, allowEmpty: Bool = true, onSave: @escaping (String) -> Void) {
        _draft = State(initialValue: key)
        self.allowEmpty = allowEmpty
        self.onSave = onSave
    }

    var body: some View {
        TextEditor(text: $draft)
            .font(.system(.body, design: .monospaced))
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .padding()
            .navigationTitle("编辑 API Key")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar(.hidden, for: .tabBar)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("保存", action: save)
                        .fontWeight(.semibold)
                }
                ToolbarItem(placement: .bottomBar) {
                    Button("生成随机 Key", systemImage: "wand.and.stars") {
                        draft = LocalAPIKey.generate()
                    }
                }
            }
            .alert("API Key 只能使用英文字母、数字和英文符号", isPresented: $showsInvalidKey) {
                Button("好", role: .cancel) {}
            }
            .alert("开启局域网访问时 API Key 不能为空", isPresented: $showsEmptyKeyRequired) {
                Button("好", role: .cancel) {}
            }
    }

    private func save() {
        let key = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        if key.isEmpty && !allowEmpty {
            showsEmptyKeyRequired = true
            return
        }
        guard LocalAPIKey.isValid(key) else {
            showsInvalidKey = true
            return
        }
        onSave(key)
        dismiss()
    }
}
