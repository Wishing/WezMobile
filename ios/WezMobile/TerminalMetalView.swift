import QuartzCore
import SwiftUI
import UIKit

final class TerminalMetalView: UIView, UIKeyInput, UIGestureRecognizerDelegate {
    override class var layerClass: AnyClass {
        CAMetalLayer.self
    }

    var metalLayer: CAMetalLayer {
        // swiftlint:disable:next force_cast
        layer as! CAMetalLayer
    }

    var modifierProvider: (() -> Int32)?
    var onSelectionStart: ((TerminalSelectionController.MenuMode, CGRect?) -> Void)?
    var onSelectionUpdate: (() -> Void)?
    var onSelectionClear: (() -> Void)?
    var onZoomChanged: ((Int) -> Void)?
    var onHistoryOffsetChanged: ((Int32) -> Void)?
    var isSelectionActiveProvider: (() -> Bool)?
    var isTerminalReady: Bool = false

    private var surfaceAttached = false
    private var lastSurfaceSize: CGSize = .zero
    private let scrollAccumulator = TerminalScrollAccumulator()
    private var pinchStartPercent: Int = TerminalZoom.defaultPercent
    private var currentZoomPercent: Int = TerminalZoom.load()
    private var activeLongPressMode: TerminalSelectionController.MenuMode = .normal

    private lazy var oneFingerPan = UIPanGestureRecognizer(target: self, action: #selector(handleOneFingerPan(_:)))
    private lazy var twoFingerPan = UIPanGestureRecognizer(target: self, action: #selector(handleTwoFingerPan(_:)))
    private lazy var pinchGesture = UIPinchGestureRecognizer(target: self, action: #selector(handlePinch(_:)))
    private lazy var longPressGesture = UILongPressGestureRecognizer(target: self, action: #selector(handleLongPress(_:)))
    private lazy var singleTapGesture = UITapGestureRecognizer(target: self, action: #selector(handleSingleTap(_:)))

    override init(frame: CGRect) {
        super.init(frame: frame)
        commonInit()
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
        commonInit()
    }

    deinit {
        if surfaceAttached {
            RustBridge.surfaceDestroyed()
        }
    }

    private func commonInit() {
        isMultipleTouchEnabled = true
        backgroundColor = .black
        isOpaque = true

        metalLayer.pixelFormat = .bgra8Unorm
        metalLayer.framebufferOnly = false
        metalLayer.contentsScale = UIScreen.main.scale

        oneFingerPan.minimumNumberOfTouches = 1
        oneFingerPan.maximumNumberOfTouches = 1
        oneFingerPan.delegate = self

        twoFingerPan.minimumNumberOfTouches = 2
        twoFingerPan.maximumNumberOfTouches = 2
        twoFingerPan.delegate = self

        pinchGesture.delegate = self

        longPressGesture.minimumPressDuration = 0.45
        longPressGesture.delegate = self

        singleTapGesture.numberOfTapsRequired = 1
        singleTapGesture.delegate = self

        addGestureRecognizer(oneFingerPan)
        addGestureRecognizer(twoFingerPan)
        addGestureRecognizer(pinchGesture)
        addGestureRecognizer(longPressGesture)
        addGestureRecognizer(singleTapGesture)
    }

    override var canBecomeFirstResponder: Bool {
        isTerminalReady
    }

    private var pixelScale: CGFloat {
        window?.screen.scale ?? traitCollection.displayScale
    }

    private var densityDpi: Int32 {
        Int32((pixelScale * 160.0).rounded())
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        attachOrResizeSurface()
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window != nil {
            attachOrResizeSurface()
        } else if surfaceAttached {
            RustBridge.surfaceDestroyed()
            surfaceAttached = false
            lastSurfaceSize = .zero
        }
    }

    private func attachOrResizeSurface() {
        guard window != nil else { return }
        let scale = max(pixelScale, 1.0)
        metalLayer.contentsScale = scale

        let widthPx = Int32((bounds.width * scale).rounded())
        let heightPx = Int32((bounds.height * scale).rounded())
        guard widthPx > 0, heightPx > 0 else { return }

        let sizePx = CGSize(width: CGFloat(widthPx), height: CGFloat(heightPx))
        let cell = TerminalZoom.cellSizePx(densityDpi: densityDpi, percent: currentZoomPercent)
        scrollAccumulator.updateStepPixels(Float(cell.height))

        if !surfaceAttached {
            let ptr = Unmanaged.passUnretained(self).toOpaque()
            if RustBridge.surfaceCreated(uiView: ptr, width: widthPx, height: heightPx, densityDpi: densityDpi) {
                surfaceAttached = true
                lastSurfaceSize = sizePx
            }
        } else if sizePx != lastSurfaceSize {
            if RustBridge.surfaceChanged(width: widthPx, height: heightPx) {
                lastSurfaceSize = sizePx
            }
        }
    }

    // MARK: - Gestures

    @objc private func handleOneFingerPan(_ gesture: UIPanGestureRecognizer) {
        let scale = max(pixelScale, 1.0)
        switch gesture.state {
        case .began:
            scrollAccumulator.reset()
        case .changed:
            let translation = gesture.translation(in: self)
            gesture.setTranslation(.zero, in: self)
            let deltaYPx = Float(-translation.y * scale)
            let rows = scrollAccumulator.consume(distanceY: deltaYPx, destination: .remote)
            if rows != 0 {
                let loc = gesture.location(in: self)
                let handled = RustBridge.remoteMouseWheel(
                    x: Float(loc.x * scale),
                    y: Float(loc.y * scale),
                    delta: Int32(rows)
                )
                if !handled {
                    let offset = RustBridge.scrollByRows(Int32(-rows))
                    onHistoryOffsetChanged?(offset)
                }
            }
        case .ended, .cancelled, .failed:
            scrollAccumulator.reset()
        default:
            break
        }
    }

    @objc private func handleTwoFingerPan(_ gesture: UIPanGestureRecognizer) {
        let scale = max(pixelScale, 1.0)
        switch gesture.state {
        case .began:
            scrollAccumulator.reset()
        case .changed:
            let translation = gesture.translation(in: self)
            gesture.setTranslation(.zero, in: self)
            let deltaYPx = Float(-translation.y * scale)
            let rows = scrollAccumulator.consume(distanceY: deltaYPx, destination: .history)
            if rows != 0 {
                let offset = RustBridge.scrollByRows(Int32(rows))
                onHistoryOffsetChanged?(offset)
            }
        case .ended, .cancelled, .failed:
            scrollAccumulator.reset()
        default:
            break
        }
    }

    func scrollToBottom() {
        let offset = RustBridge.scrollToBottom()
        onHistoryOffsetChanged?(offset)
    }

    @objc private func handlePinch(_ gesture: UIPinchGestureRecognizer) {
        switch gesture.state {
        case .began:
            pinchStartPercent = currentZoomPercent
        case .changed:
            let next = TerminalZoom.scalePercent(startPercent: pinchStartPercent, cumulativeScaleFactor: gesture.scale)
            if next != currentZoomPercent {
                currentZoomPercent = next
                _ = RustBridge.setTerminalZoom(Int32(next))
                onZoomChanged?(next)
            }
        case .ended:
            TerminalZoom.save(currentZoomPercent)
            _ = RustBridge.syncRemotePtySize()
        case .cancelled, .failed:
            break
        default:
            break
        }
    }

    @objc private func handleLongPress(_ gesture: UILongPressGestureRecognizer) {
        let scale = max(pixelScale, 1.0)
        let loc = gesture.location(in: self)
        let pxX = Float(loc.x * scale)
        let pxY = Float(loc.y * scale)
        let anchorRect = CGRect(x: loc.x - 1, y: loc.y - 12, width: 2, height: 24)

        switch gesture.state {
        case .began:
            let ctx = RustBridge.selectionInputContext(x: pxX, y: pxY)
            switch ctx {
            case 1:
                activeLongPressMode = .pasteOnly
                onSelectionStart?(.pasteOnly, anchorRect)
            case 2:
                activeLongPressMode = .inputBox
                if RustBridge.selectionStartInputBox(x: pxX, y: pxY) {
                    onSelectionStart?(.inputBox, anchorRect)
                }
            default:
                activeLongPressMode = .normal
                if RustBridge.selectionStart(x: pxX, y: pxY) {
                    onSelectionStart?(.normal, anchorRect)
                }
            }
        case .changed:
            if activeLongPressMode != .pasteOnly {
                if RustBridge.selectionUpdate(x: pxX, y: pxY) {
                    onSelectionUpdate?()
                }
            }
        case .ended, .cancelled, .failed:
            if activeLongPressMode != .pasteOnly {
                onSelectionUpdate?()
            }
        default:
            break
        }
    }

    @objc private func handleSingleTap(_ gesture: UITapGestureRecognizer) {
        if isSelectionActiveProvider?() == true {
            onSelectionClear?()
        } else if isTerminalReady {
            becomeFirstResponder()
        }
    }

    func gestureRecognizer(
        _ gestureRecognizer: UIGestureRecognizer,
        shouldRecognizeSimultaneouslyWith otherGestureRecognizer: UIGestureRecognizer
    ) -> Bool {
        false
    }

    // MARK: - UIKeyInput

    var hasText: Bool {
        true
    }

    func insertText(_ text: String) {
        let meta = modifierProvider?() ?? 0
        if text == "\n" {
            RustBridge.keyEvent(keyCode: TerminalKeyCodes.KEYCODE_ENTER, unicodeCodePoint: 0, metaState: meta, isDown: true)
            RustBridge.keyEvent(keyCode: TerminalKeyCodes.KEYCODE_ENTER, unicodeCodePoint: 0, metaState: meta, isDown: false)
            return
        }
        if text == "\t" {
            RustBridge.keyEvent(keyCode: TerminalKeyCodes.KEYCODE_TAB, unicodeCodePoint: 0, metaState: meta, isDown: true)
            RustBridge.keyEvent(keyCode: TerminalKeyCodes.KEYCODE_TAB, unicodeCodePoint: 0, metaState: meta, isDown: false)
            return
        }
        for scalar in text.unicodeScalars {
            let codePoint = Int32(scalar.value)
            RustBridge.keyEvent(keyCode: 0, unicodeCodePoint: codePoint, metaState: meta, isDown: true)
            RustBridge.keyEvent(keyCode: 0, unicodeCodePoint: codePoint, metaState: meta, isDown: false)
        }
    }

    func deleteBackward() {
        let meta = modifierProvider?() ?? 0
        RustBridge.keyEvent(keyCode: TerminalKeyCodes.KEYCODE_DEL, unicodeCodePoint: 0, metaState: meta, isDown: true)
        RustBridge.keyEvent(keyCode: TerminalKeyCodes.KEYCODE_DEL, unicodeCodePoint: 0, metaState: meta, isDown: false)
    }

    // MARK: - Hardware Keyboard

    override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        var handled = false
        let stickyMeta = modifierProvider?() ?? 0

        for press in presses {
            guard let key = press.key else { continue }
            if let mapped = TerminalKeyCodes.map(usage: key.keyCode, modifiers: key.modifierFlags) {
                let meta = mapped.metaState | stickyMeta
                RustBridge.keyEvent(keyCode: mapped.keyCode, unicodeCodePoint: 0, metaState: meta, isDown: true)
                RustBridge.keyEvent(keyCode: mapped.keyCode, unicodeCodePoint: 0, metaState: meta, isDown: false)
                handled = true
            }
        }

        if !handled {
            super.pressesBegan(presses, with: event)
        }
    }
}

final class KeyboardInsetObserver {
    private var observers: [NSObjectProtocol] = []
    private weak var hostView: UIView?
    var onVisibilityChanged: ((Bool) -> Void)?

    init(hostView: UIView, onVisibilityChanged: ((Bool) -> Void)? = nil) {
        self.hostView = hostView
        self.onVisibilityChanged = onVisibilityChanged
        let center = NotificationCenter.default
        let changeObs = center.addObserver(
            forName: UIResponder.keyboardWillChangeFrameNotification,
            object: nil,
            queue: .main
        ) { [weak self] notification in
            self?.handleKeyboardFrame(notification)
        }
        let hideObs = center.addObserver(
            forName: UIResponder.keyboardWillHideNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            RustBridge.setImeOverlayInset(0)
            self?.onVisibilityChanged?(false)
        }
        observers = [changeObs, hideObs]
    }

    deinit {
        let center = NotificationCenter.default
        for observer in observers {
            center.removeObserver(observer)
        }
    }

    private func handleKeyboardFrame(_ notification: Notification) {
        guard let hostView,
              let endFrameValue = notification.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? NSValue else {
            return
        }
        let endFrameScreen = endFrameValue.cgRectValue
        let endFrameInView = hostView.convert(endFrameScreen, from: nil)
        let rawOverlapPt = max(0, hostView.bounds.maxY - endFrameInView.minY)
        let scale = max(hostView.window?.screen.scale ?? hostView.traitCollection.displayScale, 1.0)
        if rawOverlapPt > 1.0 {
            let insetPx = Int32(((rawOverlapPt + SharedThemeTokens.extraKeysHeightDp) * scale).rounded())
            RustBridge.setImeOverlayInset(insetPx)
            onVisibilityChanged?(true)
        } else {
            RustBridge.setImeOverlayInset(0)
            onVisibilityChanged?(false)
        }
    }
}

struct TerminalSurfaceRepresentable: UIViewRepresentable {
    @ObservedObject var selectionController: TerminalSelectionController
    var isTerminalReady: Bool = false
    var isPumpPaused: Bool = false
    var modifierProvider: (() -> Int32)?
    var onFrameTick: (() -> Void)?
    var onZoomChanged: ((Int) -> Void)?
    var onHistoryOffsetChanged: ((Int32) -> Void)?
    var onKeyboardVisibilityChanged: ((Bool) -> Void)?
    var onShowKeyboardReady: ((@escaping () -> Void) -> Void)?

    func makeCoordinator() -> Coordinator {
        Coordinator(parent: self)
    }

    func makeUIView(context: Context) -> UIView {
        let container = UIView(frame: .zero)
        container.backgroundColor = .black

        let metalView = TerminalMetalView(frame: .zero)
        metalView.translatesAutoresizingMaskIntoConstraints = false
        metalView.isTerminalReady = isTerminalReady
        metalView.modifierProvider = modifierProvider
        metalView.isSelectionActiveProvider = { [weak controller = selectionController] in
            guard let controller else { return false }
            return controller.isSelectionActive || controller.isPasteOnlyActive
        }
        metalView.onSelectionStart = { [weak controller = selectionController] mode, anchor in
            Task { @MainActor in
                controller?.showSelection(mode: mode, anchorRect: anchor)
            }
        }
        metalView.onSelectionUpdate = { [weak controller = selectionController] in
            Task { @MainActor in
                controller?.refreshBounds()
            }
        }
        metalView.onSelectionClear = { [weak controller = selectionController] in
            Task { @MainActor in
                controller?.clear()
            }
        }
        metalView.onZoomChanged = onZoomChanged
        metalView.onHistoryOffsetChanged = onHistoryOffsetChanged

        let overlay = SelectionOverlayView(frame: .zero)
        overlay.translatesAutoresizingMaskIntoConstraints = false
        overlay.onOutsideTap = { [weak controller = selectionController] in
            Task { @MainActor in
                controller?.clear()
            }
        }
        overlay.onSelectionChanged = { [weak controller = selectionController] in
            Task { @MainActor in
                controller?.refreshBounds()
            }
        }

        container.addSubview(metalView)
        container.addSubview(overlay)

        NSLayoutConstraint.activate([
            metalView.leadingAnchor.constraint(equalTo: container.leadingAnchor, constant: SharedThemeTokens.terminalHorizontalPaddingDp),
            metalView.trailingAnchor.constraint(equalTo: container.trailingAnchor, constant: -SharedThemeTokens.terminalHorizontalPaddingDp),
            metalView.topAnchor.constraint(equalTo: container.topAnchor),
            metalView.bottomAnchor.constraint(equalTo: container.bottomAnchor),

            overlay.leadingAnchor.constraint(equalTo: container.leadingAnchor, constant: SharedThemeTokens.terminalHorizontalPaddingDp),
            overlay.trailingAnchor.constraint(equalTo: container.trailingAnchor, constant: -SharedThemeTokens.terminalHorizontalPaddingDp),
            overlay.topAnchor.constraint(equalTo: container.topAnchor),
            overlay.bottomAnchor.constraint(equalTo: container.bottomAnchor),
        ])

        selectionController.onSelectionOverlayRefresh = { [weak overlay] in
            overlay?.refresh()
        }

        context.coordinator.metalView = metalView
        onShowKeyboardReady? { [weak metalView] in
            metalView?.becomeFirstResponder()
        }
        context.coordinator.overlayView = overlay
        context.coordinator.keyboardObserver = KeyboardInsetObserver(
            hostView: container,
            onVisibilityChanged: onKeyboardVisibilityChanged
        )
        context.coordinator.startDisplayLink()

        return container
    }

    func updateUIView(_ uiView: UIView, context: Context) {
        context.coordinator.parent = self
        context.coordinator.setPaused(isPumpPaused)
        context.coordinator.metalView?.isTerminalReady = isTerminalReady
        if !isTerminalReady, context.coordinator.metalView?.isFirstResponder == true {
            context.coordinator.metalView?.resignFirstResponder()
        }
        context.coordinator.metalView?.modifierProvider = modifierProvider
        context.coordinator.metalView?.onZoomChanged = onZoomChanged
        context.coordinator.metalView?.onHistoryOffsetChanged = onHistoryOffsetChanged
        context.coordinator.overlayView?.isHidden = !selectionController.isSelectionActive
        context.coordinator.overlayView?.refresh()
    }

    static func dismantleUIView(_ uiView: UIView, coordinator: Coordinator) {
        coordinator.stopDisplayLink()
        coordinator.keyboardObserver = nil
    }

    final class Coordinator: NSObject {
        var parent: TerminalSurfaceRepresentable
        weak var metalView: TerminalMetalView?
        weak var overlayView: SelectionOverlayView?
        var keyboardObserver: KeyboardInsetObserver?
        private var displayLink: CADisplayLink?

        init(parent: TerminalSurfaceRepresentable) {
            self.parent = parent
        }

        deinit {
            stopDisplayLink()
        }

        func startDisplayLink() {
            guard displayLink == nil else { return }
            let link = CADisplayLink(target: self, selector: #selector(handleTick))
            link.add(to: .main, forMode: .common)
            displayLink = link
        }

        func stopDisplayLink() {
            displayLink?.invalidate()
            displayLink = nil
        }

        func setPaused(_ paused: Bool) {
            displayLink?.isPaused = paused
        }

        @objc private func handleTick() {
            parent.onFrameTick?()
            RustBridge.surfaceRedrawNeeded()
        }
    }
}
