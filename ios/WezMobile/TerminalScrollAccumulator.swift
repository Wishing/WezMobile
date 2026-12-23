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
