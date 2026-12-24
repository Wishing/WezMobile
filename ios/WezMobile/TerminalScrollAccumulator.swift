import Foundation

enum TerminalScrollDestination {
    case remote
    case history
}

final class TerminalScrollAccumulator {
    private var stepPixels: Float
    private var remoteRemainder: Float = 0
    private var historyRemainder: Float = 0

    init(stepPixels: Float = 24.0) {
        self.stepPixels = max(1.0, stepPixels)
    }

    func updateStepPixels(_ pixels: Float) {
        stepPixels = max(1.0, pixels)
    }

    func reset() {
        remoteRemainder = 0
        historyRemainder = 0
    }

    func consume(distanceY: Float, destination: TerminalScrollDestination) -> Int {
        guard distanceY.isFinite else { return 0 }
        let signedDelta: Float
        switch destination {
        case .remote:
            signedDelta = distanceY
            remoteRemainder += signedDelta
            let steps = Int(remoteRemainder / stepPixels)
            if steps != 0 {
                remoteRemainder -= Float(steps) * stepPixels
            }
            return steps
        case .history:
            signedDelta = -distanceY
            historyRemainder += signedDelta
            let steps = Int(historyRemainder / stepPixels)
            if steps != 0 {
                historyRemainder -= Float(steps) * stepPixels
            }
            return steps
        }
    }
}

final class TerminalScrollMomentum {
    static let decelerationRatePerMs: Float = 0.998
    static let minStartVelocityPxPerSec: Float = 180.0
    static let stopVelocityPxPerSec: Float = 40.0
    static let maxStepDt: Double = 0.05

    private(set) var isActive: Bool = false
    private(set) var velocityPxPerSec: Float = 0
    private(set) var forceHistory: Bool = false
    private(set) var anchorX: Float = 0
    private(set) var anchorY: Float = 0

    func start(velocityPxPerSec: Float, forceHistory: Bool, anchorX: Float, anchorY: Float) {
        guard velocityPxPerSec.isFinite, abs(velocityPxPerSec) >= Self.minStartVelocityPxPerSec else {
            stop()
            return
        }
        self.velocityPxPerSec = velocityPxPerSec
        self.forceHistory = forceHistory
        self.anchorX = anchorX
        self.anchorY = anchorY
        self.isActive = true
    }

    func stop() {
        isActive = false
        velocityPxPerSec = 0
    }

    func step(dt: Double) -> Float {
        guard isActive, dt.isFinite, dt > 0 else { return 0 }
        let clampedDt = min(dt, Self.maxStepDt)
        let dtMs = Float(clampedDt * 1000.0)
        let decay = powf(Self.decelerationRatePerMs, dtMs)
        let lnRate = logf(Self.decelerationRatePerMs)
        let distanceY = velocityPxPerSec * ((decay - 1.0) / (lnRate * 1000.0))
        velocityPxPerSec *= decay
        if abs(velocityPxPerSec) < Self.stopVelocityPxPerSec {
            stop()
        }
        return distanceY
    }
}
