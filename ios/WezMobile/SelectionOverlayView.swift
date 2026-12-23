import UIKit

final class SelectionOverlayView: UIView {
    static let handleRadius: CGFloat = 10
    static let hitRadius: CGFloat = 44
    static let fingerOffsetY: CGFloat = 16
    static let stemWidth: CGFloat = 2
    static let handleColor = UIColor(red: 0x39 / 255.0, green: 0xC5 / 255.0, blue: 0xCF / 255.0, alpha: 1.0)

    var onOutsideTap: (() -> Void)?
    var onSelectionChanged: (() -> Void)?
    var onDragStateChanged: ((Bool) -> Void)?

    private enum ActiveHandle {
        case start
        case end
    }

    private var activeHandle: ActiveHandle?
    private var lastTouchPoint: CGPoint?
    private var startPointPt: CGPoint?
    private var startHeightPt: CGFloat = 0
    private var endPointPt: CGPoint?
    private var endHeightPt: CGFloat = 0
    private let edgeScroller = EdgeAutoScroller()

    override init(frame: CGRect) {
        super.init(frame: frame)
        commonInit()
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
        commonInit()
    }

    private func commonInit() {
        isOpaque = false
        backgroundColor = .clear
        isUserInteractionEnabled = true

        edgeScroller.onScroll = { [weak self] deltaRows in
            guard let self else { return }
            let moved = RustBridge.scrollForSelection(deltaRows)
            if moved != 0 {
                if let handle = self.activeHandle, let point = self.lastTouchPoint {
                    self.sendHandleUpdate(handle: handle, point: point)
                }
                self.refresh()
                self.onSelectionChanged?()
            }
        }
    }

    private var pixelScale: CGFloat {
        window?.screen.scale ?? traitCollection.displayScale
    }

    func refresh() {
        guard let bounds = RustBridge.selectionBounds(), bounds.count >= 6 else {
            startPointPt = nil
            endPointPt = nil
            startHeightPt = 0
            endHeightPt = 0
            setNeedsDisplay()
            return
        }

        let scale = max(pixelScale, 1.0)
        startPointPt = CGPoint(x: CGFloat(bounds[0]) / scale, y: CGFloat(bounds[1]) / scale)
        startHeightPt = max(CGFloat(bounds[2] - bounds[1]) / scale, 0)
        endPointPt = CGPoint(x: CGFloat(bounds[3]) / scale, y: CGFloat(bounds[4]) / scale)
        endHeightPt = max(CGFloat(bounds[5] - bounds[4]) / scale, 0)
        setNeedsDisplay()
    }

    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }
        ctx.clear(rect)

        if let start = startPointPt {
            drawHandle(ctx: ctx, top: start, stemHeight: startHeightPt, isStart: true)
        }
        if let end = endPointPt {
            drawHandle(ctx: ctx, top: end, stemHeight: endHeightPt, isStart: false)
        }
    }

    private func drawHandle(ctx: CGContext, top: CGPoint, stemHeight: CGFloat, isStart: Bool) {
        let radius = Self.handleRadius
        let bottomY = top.y + max(stemHeight, 12)

        ctx.saveGState()
        ctx.setFillColor(Self.handleColor.cgColor)
        ctx.setStrokeColor(Self.handleColor.cgColor)
        ctx.setLineWidth(Self.stemWidth)

        // Vertical 2pt stem
        ctx.beginPath()
        ctx.move(to: CGPoint(x: top.x, y: top.y))
        ctx.addLine(to: CGPoint(x: top.x, y: bottomY))
        ctx.strokePath()

        // Teardrop handle attached to bottom of stem
        let centerY = bottomY + radius
        let centerX = isStart ? (top.x - radius * 0.4) : (top.x + radius * 0.4)
        let tip = CGPoint(x: top.x, y: bottomY)

        let path = UIBezierPath()
        path.move(to: tip)
        if isStart {
            path.addQuadCurve(
                to: CGPoint(x: centerX - radius, y: centerY),
                controlPoint: CGPoint(x: centerX - radius * 0.9, y: bottomY + radius * 0.15)
            )
            path.addArc(
                withCenter: CGPoint(x: centerX, y: centerY),
                radius: radius,
                startAngle: .pi,
                endAngle: 0,
                clockwise: false
            )
            path.addQuadCurve(
                to: tip,
                controlPoint: CGPoint(x: centerX + radius * 0.9, y: bottomY + radius * 0.25)
            )
        } else {
            path.addQuadCurve(
                to: CGPoint(x: centerX + radius, y: centerY),
                controlPoint: CGPoint(x: centerX + radius * 0.9, y: bottomY + radius * 0.15)
            )
            path.addArc(
                withCenter: CGPoint(x: centerX, y: centerY),
                radius: radius,
                startAngle: 0,
                endAngle: .pi,
                clockwise: true
            )
            path.addQuadCurve(
                to: tip,
                controlPoint: CGPoint(x: centerX - radius * 0.9, y: bottomY + radius * 0.25)
            )
        }
        path.close()
        ctx.addPath(path.cgPath)
        ctx.fillPath()
        ctx.restoreGState()
    }

    private func handleHitCenter(top: CGPoint, stemHeight: CGFloat, isStart: Bool) -> CGPoint {
        let radius = Self.handleRadius
        let bottomY = top.y + max(stemHeight, 12)
        let centerX = isStart ? (top.x - radius * 0.4) : (top.x + radius * 0.4)
        return CGPoint(x: centerX, y: bottomY + radius)
    }

    private func hitTestHandle(at point: CGPoint) -> ActiveHandle? {
        var best: ActiveHandle?
        var bestDistance = Self.hitRadius

        if let start = startPointPt {
            let center = handleHitCenter(top: start, stemHeight: startHeightPt, isStart: true)
            let d = hypot(point.x - center.x, point.y - center.y)
            if d <= bestDistance {
                bestDistance = d
                best = .start
            }
        }

        if let end = endPointPt {
            let center = handleHitCenter(top: end, stemHeight: endHeightPt, isStart: false)
            let d = hypot(point.x - center.x, point.y - center.y)
            if d <= bestDistance {
                bestDistance = d
                best = .end
            }
        }

        return best
    }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard let point = touches.first?.location(in: self) else { return }

        if let handle = hitTestHandle(at: point) {
            activeHandle = handle
            lastTouchPoint = point
            onDragStateChanged?(true)
            sendHandleUpdate(handle: handle, point: point)
            return
        }

        activeHandle = nil
        lastTouchPoint = nil
        onOutsideTap?()
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard let handle = activeHandle, let point = touches.first?.location(in: self) else { return }
        lastTouchPoint = point
        edgeScroller.update(y: point.y, height: bounds.height)
        sendHandleUpdate(handle: handle, point: point)
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        finishDrag()
    }

    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {
        finishDrag()
    }

    private func finishDrag() {
        edgeScroller.stop()
        if activeHandle != nil {
            activeHandle = nil
            lastTouchPoint = nil
            onDragStateChanged?(false)
            refresh()
            onSelectionChanged?()
        }
    }

    private func sendHandleUpdate(handle: ActiveHandle, point: CGPoint) {
        let scale = max(pixelScale, 1.0)
        let targetY = max(0, point.y - Self.fingerOffsetY)
        let pxX = Float(point.x * scale)
        let pxY = Float(targetY * scale)
        let result = RustBridge.selectionUpdateHandle(isStart: handle == .start, x: pxX, y: pxY)
        if result == 2 {
            activeHandle = (handle == .start) ? .end : .start
        }
        refresh()
        onSelectionChanged?()
    }
}
