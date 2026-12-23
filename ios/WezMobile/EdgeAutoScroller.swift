import CoreGraphics
import Foundation

final class EdgeAutoScroller {
    static let triggerZonePt: CGFloat = 96
    static let fastZonePt: CGFloat = 40
    static let initialDelay: TimeInterval = 0.080
    static let slowInterval: TimeInterval = 0.130
    static let fastInterval: TimeInterval = 0.055

    var onScroll: ((Int32) -> Void)?

    private var timer: Timer?
    private var currentDirection: Int32 = 0
    private var isFast = false
    private var hasStartedTicking = false

    deinit {
        stop()
    }

    func update(y: CGFloat, height: CGFloat) {
        guard height > 0 else {
            stop()
            return
        }

        let direction: Int32
        let fast: Bool
        if y < Self.triggerZonePt {
            direction = -1
            fast = y < Self.fastZonePt
        } else if y > height - Self.triggerZonePt {
            direction = 1
            fast = y > height - Self.fastZonePt
        } else {
            stop()
            return
        }

        let directionChanged = direction != currentDirection
        let speedChanged = fast != isFast
        currentDirection = direction
        isFast = fast

        if timer != nil && !directionChanged && !speedChanged {
            return
        }

        if timer == nil {
            hasStartedTicking = false
            scheduleTimer(after: Self.initialDelay)
        } else if directionChanged || speedChanged {
            let interval = isFast ? Self.fastInterval : Self.slowInterval
            scheduleTimer(after: hasStartedTicking ? interval : Self.initialDelay)
        }
    }

    func stop() {
        timer?.invalidate()
        timer = nil
        currentDirection = 0
        isFast = false
        hasStartedTicking = false
    }

    private func scheduleTimer(after delay: TimeInterval) {
        timer?.invalidate()
        timer = Timer.scheduledTimer(withTimeInterval: delay, repeats: false) { [weak self] _ in
            guard let self else { return }
            guard self.currentDirection != 0 else {
                self.stop()
                return
            }
            self.hasStartedTicking = true
            self.onScroll?(self.currentDirection)
            let nextInterval = self.isFast ? Self.fastInterval : Self.slowInterval
            self.scheduleTimer(after: nextInterval)
        }
    }
}
