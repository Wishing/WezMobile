import Foundation
import Network

struct NetworkSignature: Equatable {
    let isConnected: Bool
    let isWifi: Bool
    let isCellular: Bool
    let isWiredEthernet: Bool
    let isExpensive: Bool
    let isConstrained: Bool
    let interfaceNames: [String]

    init(
        isConnected: Bool,
        isWifi: Bool = false,
        isCellular: Bool = false,
        isWiredEthernet: Bool = false,
        isExpensive: Bool = false,
        isConstrained: Bool = false,
        interfaceNames: [String] = []
    ) {
        self.isConnected = isConnected
        self.isWifi = isWifi
        self.isCellular = isCellular
        self.isWiredEthernet = isWiredEthernet
        self.isExpensive = isExpensive
        self.isConstrained = isConstrained
        self.interfaceNames = interfaceNames
    }

    init(path: NWPath) {
        self.isConnected = (path.status == .satisfied)
        self.isWifi = path.usesInterfaceType(.wifi)
        self.isCellular = path.usesInterfaceType(.cellular)
        self.isWiredEthernet = path.usesInterfaceType(.wiredEthernet)
        self.isExpensive = path.isExpensive
        self.isConstrained = path.isConstrained
        self.interfaceNames = path.availableInterfaces.map(\.name).sorted()
    }
}

/// Suppresses the initial callback and only emits settled connected topology transitions.
final class NetworkTransitionTracker {
    private var lastSignature: NetworkSignature?

    func observe(_ signature: NetworkSignature) -> Bool {
        guard let previous = lastSignature else {
            lastSignature = signature
            return false
        }
        guard signature != previous else {
            return false
        }
        lastSignature = signature
        return signature.isConnected
    }

    func reset() {
        lastSignature = nil
    }
}

final class NetworkChangeMonitor {
    private let monitor = NWPathMonitor()
    private let monitorQueue = DispatchQueue(label: "com.wishing.wezmobile.network-monitor", qos: .utility)
    private let tracker = NetworkTransitionTracker()
    private var pendingDebounce: DispatchWorkItem?
    private let debounceInterval: TimeInterval
    private let onTransition: () -> Void
    private var isStarted = false

    init(debounceInterval: TimeInterval = 0.6, onTransition: @escaping () -> Void) {
        self.debounceInterval = debounceInterval
        self.onTransition = onTransition
    }

    func start() {
        guard !isStarted else { return }
        isStarted = true
        monitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let signature = NetworkSignature(path: path)
            DispatchQueue.main.async {
                guard self.tracker.observe(signature) else { return }
                self.pendingDebounce?.cancel()
                let work = DispatchWorkItem { [weak self] in
                    self?.onTransition()
                }
                self.pendingDebounce = work
                DispatchQueue.main.asyncAfter(deadline: .now() + self.debounceInterval, execute: work)
            }
        }
        monitor.start(queue: monitorQueue)
    }

    func stop() {
        guard isStarted else { return }
        isStarted = false
        pendingDebounce?.cancel()
        pendingDebounce = nil
        monitor.cancel()
        tracker.reset()
    }

    deinit {
        stop()
    }
}
