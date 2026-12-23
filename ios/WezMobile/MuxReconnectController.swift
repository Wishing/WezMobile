import Foundation

/// Exponential backoff state machine for automatic SSHMUX reconnection.
/// Mirrors Android's `MuxReconnectController.kt`.
final class MuxReconnectController {
    static let backoffDelaysSec: [TimeInterval] = [1.0, 2.0, 4.0, 8.0, 15.0, 30.0]

    static func delayForAttempt(_ attempt: Int) -> TimeInterval {
        let clamped = min(max(attempt, 0), backoffDelaysSec.count - 1)
        return backoffDelaysSec[clamped]
    }

    private(set) var attempt: Int = 0
    private(set) var isScheduled: Bool = false
    private(set) var isStarting: Bool = false

    var isActive: Bool {
        isScheduled || isStarting
    }

    private var pendingWorkItem: DispatchWorkItem?
    private let queue: DispatchQueue

    init(queue: DispatchQueue = .main) {
        self.queue = queue
    }

    @discardableResult
    func schedule(onTrigger: @escaping () -> Void) -> TimeInterval? {
        if isScheduled { return nil }
        let delay = Self.delayForAttempt(attempt)
        attempt += 1
        isScheduled = true
        cancelPendingWorkItem()

        let workItem = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.isScheduled = false
            self.pendingWorkItem = nil
            onTrigger()
        }
        pendingWorkItem = workItem
        queue.asyncAfter(deadline: .now() + delay, execute: workItem)
        return delay
    }

    func markStarting() {
        isStarting = true
        isScheduled = false
        cancelPendingWorkItem()
    }

    func markStartFinished() {
        isStarting = false
    }

    func cancelPending() {
        cancelPendingWorkItem()
        isScheduled = false
    }

    func reset() {
        cancelPendingWorkItem()
        isScheduled = false
        isStarting = false
        attempt = 0
    }

    private func cancelPendingWorkItem() {
        pendingWorkItem?.cancel()
        pendingWorkItem = nil
    }
}
