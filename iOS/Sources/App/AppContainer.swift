import Combine
import Foundation
import UIKit

@MainActor
final class AppContainer: ObservableObject {
    @Published var config: ProxyConfig {
        didSet {
            store.saveConfig(config)
            pool.updateConfig(config)
            upstream.updateConfig(config)
            server.updateConfig(config, restartIfRunning: true)
            updateLogStoragePolicies(config)
            keepAlive.sync(mode: config.keepAliveMode, enabled: config.keepAliveEnabled && (server.isRunning || server.isStarting))
        }
    }

    let store = SessionStore.shared
    let quotaStore = ModelQuotaStore()
    let updateChecker = AppUpdateChecker()
    let logger = DiagnosticLogger.shared
    let rawCaptures = RawTrafficStore.shared
    let invocations: InvocationStore
    let pool: WebViewSignerPool
    let upstream: MakerSuiteClient
    let server: LocalHTTPServer
    let keepAlive: BackgroundKeepAlive

    enum LocationKeepAliveAction {
        case selectMode
        case enable
        case reauthorize
    }

    enum LocationAlert {
        case disclosure(LocationKeepAliveAction)
        case privacyHelp
        case permission(servicesDisabled: Bool)

        var title: String {
            switch self {
            case .disclosure, .privacyHelp: return "定位隐私说明"
            case .permission: return "需要定位权限"
            }
        }
    }

    @Published var locationAlert: LocationAlert?
    @Published private var locationAuthorizationAction: LocationKeepAliveAction?
    private var locationAuthorizationTask: Task<Void, Never>?
    private var cancellables = Set<AnyCancellable>()

    init() {
        let initialConfig = SessionStore.shared.loadOrCreateConfig()
        let backgroundKeepAlive = BackgroundKeepAlive()

        self.config = initialConfig
        let signerPool = WebViewSignerPool(config: initialConfig)
        let upstreamClient = MakerSuiteClient(pool: signerPool, config: initialConfig)
        let recordDirectory = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
            .appendingPathComponent("GGGateway", isDirectory: true)
            .appendingPathComponent("Invocations", isDirectory: true)
        let invocations = InvocationStore(
            directory: recordDirectory,
            retain: initialConfig.retainInvocationHistory,
            maxStorageMB: initialConfig.invocationMaxStorageMB,
            retentionDays: initialConfig.invocationRetentionDays
        )
        let httpServer = LocalHTTPServer(config: initialConfig, pool: signerPool, upstream: upstreamClient, invocations: invocations)

        self.invocations = invocations
        self.pool = signerPool
        self.upstream = upstreamClient
        self.server = httpServer
        self.keepAlive = backgroundKeepAlive

        updateLogStoragePolicies(initialConfig)
        if let legacyFailureFile = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first?
            .appendingPathComponent("GGGateway/last_auth_failure_diag.json") {
            try? FileManager.default.removeItem(at: legacyFailureFile)
        }

        backgroundKeepAlive.location.onAuthorizationResolved = { [weak self] granted in
            self?.finishLocationAuthorization(granted: granted)
        }

        Publishers.CombineLatest(httpServer.$isStarting, httpServer.$isRunning)
            .map { starting, running in starting || running }
            .removeDuplicates()
            .sink { [weak self] serviceActive in
                guard let self else { return }
                self.keepAlive.sync(mode: self.config.keepAliveMode, enabled: serviceActive && self.config.keepAliveEnabled)
            }
            .store(in: &cancellables)
        httpServer.$isRunning.removeDuplicates().dropFirst().sink { [weak self] _ in
            self?.objectWillChange.send()
        }.store(in: &cancellables)
        NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in self?.pool.recoverAccountStorageIfNeeded() }
            .store(in: &cancellables)

        logger.info("App", "GG Gateway 本地服务已初始化")
    }

    func setKeepAliveEnabledByUser(_ enabled: Bool) {
        if enabled && config.keepAliveMode == .location {
            guard !config.keepAliveEnabled else { return }
            beginLocationKeepAliveChange(.enable)
            return
        }

        cancelLocationKeepAliveChange()
        if config.keepAliveEnabled != enabled {
            config.keepAliveEnabled = enabled
        }
    }

    func setKeepAliveModeByUser(_ mode: KeepAliveMode) {
        guard mode != config.keepAliveMode else { return }
        if mode == .location {
            beginLocationKeepAliveChange(.selectMode)
            return
        }

        cancelLocationKeepAliveChange()
        config.keepAliveMode = mode
    }

    func acceptLocationDisclosure(_ action: LocationKeepAliveAction) {
        guard locationAuthorizationAction == nil else { return }

        config.hasAcceptedLocationKeepAliveDisclosure = true
        requestLocationAuthorization(for: action, afterDisclosure: true)
    }

    var canShowLocationPrivacyHelp: Bool { locationAlert == nil && locationAuthorizationAction == nil }

    func showLocationPrivacyHelp() {
        guard canShowLocationPrivacyHelp else { return }
        locationAlert = .privacyHelp
    }

    func requestLocationKeepAliveAuthorization() {
        beginLocationKeepAliveChange(.reauthorize)
    }

    private func beginLocationKeepAliveChange(_ action: LocationKeepAliveAction) {
        guard locationAlert == nil, locationAuthorizationAction == nil else { return }
        if config.hasAcceptedLocationKeepAliveDisclosure {
            requestLocationAuthorization(for: action)
        } else {
            locationAlert = .disclosure(action)
        }
    }

    private func requestLocationAuthorization(for action: LocationKeepAliveAction, afterDisclosure: Bool = false) {
        locationAuthorizationAction = action
        if afterDisclosure {
            // Leave time for the disclosure alert to dismiss before presenting a permission prompt.
            locationAuthorizationTask = Task { [weak self] in
                do { try await Task.sleep(for: .milliseconds(400)) }
                catch { return }
                guard let self, !Task.isCancelled else { return }
                locationAuthorizationTask = nil
                keepAlive.location.requestAuthorization()
            }
        } else {
            keepAlive.location.requestAuthorization()
        }
    }

    private func finishLocationAuthorization(granted: Bool) {
        let action = locationAuthorizationAction
        locationAuthorizationAction = nil
        guard let action else { return }
        if granted {
            switch action {
            case .selectMode: config.keepAliveMode = .location
            case .enable: config.keepAliveEnabled = true
            case .reauthorize:
                keepAlive.sync(mode: config.keepAliveMode, enabled: config.keepAliveEnabled && (server.isRunning || server.isStarting))
            }
        } else if keepAlive.location.needsSystemSettingsUpgrade {
            locationAlert = .permission(servicesDisabled: keepAlive.location.locationServicesDisabled)
        }
    }

    private func cancelLocationKeepAliveChange() {
        if locationAlert != nil {
            locationAlert = nil
        }
        locationAuthorizationTask?.cancel()
        locationAuthorizationTask = nil
        if locationAuthorizationAction != nil {
            locationAuthorizationAction = nil
            keepAlive.location.cancelAuthorizationRequest()
        }
    }

    func toggleService() {
        if server.isRunning || server.isStarting {
            server.stop()
            return
        }
        server.start()
    }

    func handleDidBecomeActive() {
        pool.recoverAccountStorageIfNeeded()
        pool.pruneExpiredCooldowns()
        logger.archive.pruneExpired()
        rawCaptures.pruneExpired()
        invocations.refresh()
        keepAlive.handleDidBecomeActive()
        Task { await updateChecker.check() }
    }

    func handleDidEnterBackground() {
        logger.archive.flush()
        invocations.refresh()
    }

    private func updateLogStoragePolicies(_ config: ProxyConfig) {
        invocations.updatePolicy(
            retain: config.retainInvocationHistory,
            maxStorageMB: config.invocationMaxStorageMB,
            retentionDays: config.invocationRetentionDays
        )
        logger.archive.updatePolicy(
            isEnabled: config.retainRuntimeLogs,
            maxStorageMB: config.runtimeLogMaxStorageMB,
            retentionDays: config.runtimeLogRetentionDays
        )
        rawCaptures.updatePolicy(
            maxStorageMB: config.rawCaptureMaxStorageMB,
            retentionHours: config.rawCaptureRetentionHours
        )
    }

    func refreshAccount(id accountID: UUID, reloadPage: Bool = true) async {
        guard server.isRunning, pool.regionPauseMessage == nil, pool.profile(for: accountID) != nil, !pool.isEditingCredentials(for: accountID) else { return }
        do {
            let signer = pool.signer(for: accountID)
            try await signer.bootstrapSigner(forceReset: reloadPage, reloadPage: reloadPage)
            await server.refreshModelCatalog(for: accountID)
        } catch {
            let name = pool.profile(for: accountID)?.label ?? "账号"
            logger.error("Session", "[\(name)] 刷新会话失败：\(error.localizedDescription)")
        }
    }

    func refreshAfterCredentialUpdate(id accountID: UUID) {
        guard pool.regionPauseMessage == nil, pool.profile(for: accountID) != nil else { return }
        if server.isRunning {
            Task { await refreshAccount(id: accountID, reloadPage: false) }
        } else {
            Task { _ = await upstream.fetchBenefitTier(for: accountID, allowWhenStopped: true) }
        }
    }
}
