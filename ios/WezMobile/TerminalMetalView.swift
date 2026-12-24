import QuartzCore
import SwiftUI
import UIKit

private final class TerminalTextPosition: UITextPosition {
    let offset: Int
    init(_ offset: Int) {
        self.offset = offset
        super.init()
    }
}

private final class TerminalTextRange: UITextRange {
    let startOffset: Int
    let endOffset: Int

    init(start: Int, end: Int) {
        self.startOffset = min(start, end)
        self.endOffset = max(start, end)
        super.init()
    }

    override var start: UITextPosition {
        TerminalTextPosition(startOffset)
    }

    override var end: UITextPosition {
        TerminalTextPosition(endOffset)
    }

    override var isEmpty: Bool {
        startOffset == endOffset
    }
}

final class TerminalMetalView: UIView, UITextInput, UIGestureRecognizerDelegate {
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
    var onMarkedTextChanged: ((String) -> Void)?

    // MARK: - UITextInput Composition State
    private var markedTextBuffer: String = ""
    private var markedSelectedRange: NSRange = NSRange(location: 0, length: 0)
    weak var inputDelegate: UITextInputDelegate?
    var markedTextStyle: [NSAttributedString.Key: Any]?
    private(set) lazy var tokenizer: UITextInputTokenizer = UITextInputStringTokenizer(textInput: self)

    // UITextInputTraits
    var autocapitalizationType: UITextAutocapitalizationType = .none
    var autocorrectionType: UITextAutocorrectionType = .no
    var spellCheckingType: UITextSpellCheckingType = .no
    var smartQuotesType: UITextSmartQuotesType = .no
    var smartDashesType: UITextSmartDashesType = .no
    var smartInsertDeleteType: UITextSmartInsertDeleteType = .no
    var keyboardAppearance: UIKeyboardAppearance = .dark

    private var surfaceAttached = false
    private var lastSurfaceSize: CGSize = .zero
    private let scrollAccumulator = TerminalScrollAccumulator()
    private let scrollMomentum = TerminalScrollMomentum()
    private var viewportOffset: Int32 = 0
    private var oneFingerForceHistory = false
    private var suppressNextTap = false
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

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        super.touchesBegan(touches, with: event)
        if scrollMomentum.isActive {
            suppressNextTap = true
            stopMomentum()
        } else {
            suppressNextTap = false
        }
    }

    private func stopMomentum() {
        scrollMomentum.stop()
        scrollAccumulator.reset()
    }

    @discardableResult
    private func applyScrollRows(_ deltaRows: Int32) -> Bool {
        let before = viewportOffset
        let after = RustBridge.scrollByRows(deltaRows)
        viewportOffset = after
        onHistoryOffsetChanged?(after)
        return after != before
    }

    @objc private func handleOneFingerPan(_ gesture: UIPanGestureRecognizer) {
        let scale = max(pixelScale, 1.0)
        guard surfaceAttached && isSelectionActiveProvider?() != true else {
            if gesture.state == .ended || gesture.state == .cancelled || gesture.state == .failed {
                stopMomentum()
            }
            return
        }
        switch gesture.state {
        case .began:
            stopMomentum()
            suppressNextTap = false
            oneFingerForceHistory = (viewportOffset > 0)
        case .changed:
            let translation = gesture.translation(in: self)
            gesture.setTranslation(.zero, in: self)
            let deltaYPx = Float(-translation.y * scale)
            if oneFingerForceHistory || viewportOffset > 0 {
                let rows = scrollAccumulator.consume(distanceY: deltaYPx, destination: .history)
                if rows != 0 {
                    _ = applyScrollRows(Int32(rows))
                }
            } else {
                let rows = scrollAccumulator.consume(distanceY: deltaYPx, destination: .remote)
                if rows != 0 {
                    let loc = gesture.location(in: self)
                    let handled = RustBridge.remoteMouseWheel(
                        x: Float(loc.x * scale),
                        y: Float(loc.y * scale),
                        delta: Int32(rows)
                    )
                    if !handled {
                        _ = applyScrollRows(Int32(-rows))
                    }
                }
            }
        case .ended:
            let velocity = gesture.velocity(in: self)
            let loc = gesture.location(in: self)
            scrollAccumulator.reset()
            scrollMomentum.start(
                velocityPxPerSec: Float(-velocity.y * scale),
                forceHistory: oneFingerForceHistory || viewportOffset > 0,
                anchorX: Float(loc.x * scale),
                anchorY: Float(loc.y * scale)
            )
        case .cancelled, .failed:
            stopMomentum()
        default:
            break
        }
    }

    @objc private func handleTwoFingerPan(_ gesture: UIPanGestureRecognizer) {
        let scale = max(pixelScale, 1.0)
        guard surfaceAttached && isSelectionActiveProvider?() != true else {
            if gesture.state == .ended || gesture.state == .cancelled || gesture.state == .failed {
                stopMomentum()
            }
            return
        }
        switch gesture.state {
        case .began:
            stopMomentum()
            suppressNextTap = false
        case .changed:
            let translation = gesture.translation(in: self)
            gesture.setTranslation(.zero, in: self)
            let deltaYPx = Float(-translation.y * scale)
            let rows = scrollAccumulator.consume(distanceY: deltaYPx, destination: .history)
            if rows != 0 {
                _ = applyScrollRows(Int32(rows))
            }
        case .ended:
            let velocity = gesture.velocity(in: self)
            scrollAccumulator.reset()
            scrollMomentum.start(
                velocityPxPerSec: Float(-velocity.y * scale),
                forceHistory: true,
                anchorX: 0,
                anchorY: 0
            )
        case .cancelled, .failed:
            stopMomentum()
        default:
            break
        }
    }

    func stepMomentum(dt: Double) {
        guard scrollMomentum.isActive else { return }
        if !surfaceAttached || isSelectionActiveProvider?() == true {
            stopMomentum()
            return
        }
        let distanceY = scrollMomentum.step(dt: dt)
        guard distanceY != 0 else { return }
        if scrollMomentum.forceHistory || viewportOffset > 0 {
            let rows = scrollAccumulator.consume(distanceY: distanceY, destination: .history)
            if rows != 0 && !applyScrollRows(Int32(rows)) {
                stopMomentum()
            }
        } else {
            let rows = scrollAccumulator.consume(distanceY: distanceY, destination: .remote)
            if rows != 0 && !RustBridge.remoteMouseWheel(x: scrollMomentum.anchorX, y: scrollMomentum.anchorY, delta: Int32(rows)) {
                if !applyScrollRows(Int32(-rows)) {
                    stopMomentum()
                }
            }
        }
    }

    func scrollToBottom() {
        stopMomentum()
        let offset = RustBridge.scrollToBottom()
        viewportOffset = offset
        onHistoryOffsetChanged?(offset)
    }

    @objc private func handlePinch(_ gesture: UIPinchGestureRecognizer) {
        switch gesture.state {
        case .began:
            stopMomentum()
            pinchStartPercent = currentZoomPercent
        case .changed:
            let next = TerminalZoom.scalePercent(startPercent: pinchStartPercent, cumulativeScaleFactor: gesture.scale)
            if next != currentZoomPercent {
                currentZoomPercent = next
                let cell = TerminalZoom.cellSizePx(densityDpi: densityDpi, percent: next)
                scrollAccumulator.updateStepPixels(Float(cell.height))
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
        if suppressNextTap {
            suppressNextTap = false
            return
        }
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

    // MARK: - UIKeyInput / UITextInput

    var hasText: Bool {
        true
    }

    private func updateMarkedTextDisplay(_ text: String) {
        onMarkedTextChanged?(text)
    }

    func clearMarkedText() {
        guard !markedTextBuffer.isEmpty else { return }
        inputDelegate?.textWillChange(self)
        markedTextBuffer = ""
        markedSelectedRange = NSRange(location: 0, length: 0)
        inputDelegate?.textDidChange(self)
        updateMarkedTextDisplay("")
    }

    private func commitTextToTerminal(_ text: String) {
        guard !text.isEmpty else { return }
        let meta = modifierProvider?() ?? 0
        if text == "\n" || text == "\r" {
            RustBridge.keyEvent(keyCode: TerminalKeyCodes.KEYCODE_ENTER, unicodeCodePoint: 0, metaState: meta, isDown: true)
            RustBridge.keyEvent(keyCode: TerminalKeyCodes.KEYCODE_ENTER, unicodeCodePoint: 0, metaState: meta, isDown: false)
            return
        }
        if text == "\t" {
            RustBridge.keyEvent(keyCode: TerminalKeyCodes.KEYCODE_TAB, unicodeCodePoint: 0, metaState: meta, isDown: true)
            RustBridge.keyEvent(keyCode: TerminalKeyCodes.KEYCODE_TAB, unicodeCodePoint: 0, metaState: meta, isDown: false)
            return
        }
        let hasNonAscii = text.unicodeScalars.contains { $0.value > 0x7F }
        if meta == 0 && (hasNonAscii || text.unicodeScalars.count > 1) {
            _ = RustBridge.sshWriteText(text)
            return
        }
        for scalar in text.unicodeScalars {
            let codePoint = Int32(scalar.value)
            RustBridge.keyEvent(keyCode: 0, unicodeCodePoint: codePoint, metaState: meta, isDown: true)
            RustBridge.keyEvent(keyCode: 0, unicodeCodePoint: codePoint, metaState: meta, isDown: false)
        }
    }

    func insertText(_ text: String) {
        if !markedTextBuffer.isEmpty {
            markedTextBuffer = ""
            markedSelectedRange = NSRange(location: 0, length: 0)
            updateMarkedTextDisplay("")
        }
        commitTextToTerminal(text)
    }

    func deleteBackward() {
        if !markedTextBuffer.isEmpty {
            markedTextBuffer.removeLast()
            let len = markedTextBuffer.utf16.count
            markedSelectedRange = NSRange(location: len, length: 0)
            updateMarkedTextDisplay(markedTextBuffer)
            return
        }
        let meta = modifierProvider?() ?? 0
        RustBridge.keyEvent(keyCode: TerminalKeyCodes.KEYCODE_DEL, unicodeCodePoint: 0, metaState: meta, isDown: true)
        RustBridge.keyEvent(keyCode: TerminalKeyCodes.KEYCODE_DEL, unicodeCodePoint: 0, metaState: meta, isDown: false)
    }

    // MARK: - UITextInput Protocol

    var beginningOfDocument: UITextPosition {
        TerminalTextPosition(0)
    }

    var endOfDocument: UITextPosition {
        TerminalTextPosition(markedTextBuffer.utf16.count)
    }

    var selectedTextRange: UITextRange? {
        get {
            let len = markedTextBuffer.utf16.count
            let loc = min(max(markedSelectedRange.location, 0), len)
            let end = min(max(loc + markedSelectedRange.length, loc), len)
            return TerminalTextRange(start: loc, end: end)
        }
        set {
            guard let range = newValue as? TerminalTextRange else {
                markedSelectedRange = NSRange(location: markedTextBuffer.utf16.count, length: 0)
                return
            }
            let len = markedTextBuffer.utf16.count
            let start = min(max(range.startOffset, 0), len)
            let end = min(max(range.endOffset, start), len)
            markedSelectedRange = NSRange(location: start, length: end - start)
        }
    }

    var markedTextRange: UITextRange? {
        guard !markedTextBuffer.isEmpty else { return nil }
        return TerminalTextRange(start: 0, end: markedTextBuffer.utf16.count)
    }

    func setMarkedText(_ markedText: String?, selectedRange: NSRange) {
        let next = markedText ?? ""
        markedTextBuffer = next
        let len = next.utf16.count
        let loc = min(max(selectedRange.location, 0), len)
        let selLen = min(max(selectedRange.length, 0), len - loc)
        markedSelectedRange = NSRange(location: loc, length: selLen)
        updateMarkedTextDisplay(next)
    }

    func unmarkText() {
        guard !markedTextBuffer.isEmpty else { return }
        let committed = markedTextBuffer
        markedTextBuffer = ""
        markedSelectedRange = NSRange(location: 0, length: 0)
        updateMarkedTextDisplay("")
        commitTextToTerminal(committed)
    }

    func text(in range: UITextRange) -> String? {
        guard let r = range as? TerminalTextRange else { return nil }
        let ns = markedTextBuffer as NSString
        let len = ns.length
        let start = min(max(r.startOffset, 0), len)
        let end = min(max(r.endOffset, start), len)
        return ns.substring(with: NSRange(location: start, length: end - start))
    }

    func replace(_ range: UITextRange, withText text: String) {
        if markedTextBuffer.isEmpty {
            commitTextToTerminal(text)
            return
        }
        guard let r = range as? TerminalTextRange else { return }
        let ns = markedTextBuffer as NSString
        let len = ns.length
        let start = min(max(r.startOffset, 0), len)
        let end = min(max(r.endOffset, start), len)
        let updated = ns.replacingCharacters(in: NSRange(location: start, length: end - start), with: text)
        markedTextBuffer = updated
        let cursor = start + text.utf16.count
        markedSelectedRange = NSRange(location: min(cursor, updated.utf16.count), length: 0)
        updateMarkedTextDisplay(updated)
    }

    func textRange(from fromPosition: UITextPosition, to toPosition: UITextPosition) -> UITextRange? {
        guard let from = fromPosition as? TerminalTextPosition,
              let to = toPosition as? TerminalTextPosition else { return nil }
        return TerminalTextRange(start: from.offset, end: to.offset)
    }

    func position(from position: UITextPosition, offset: Int) -> UITextPosition? {
        guard let pos = position as? TerminalTextPosition else { return nil }
        let len = markedTextBuffer.utf16.count
        let next = pos.offset + offset
        guard next >= 0 && next <= len else { return nil }
        return TerminalTextPosition(next)
    }

    func position(from position: UITextPosition, in direction: UITextLayoutDirection, offset: Int) -> UITextPosition? {
        switch direction {
        case .left, .up:
            return self.position(from: position, offset: -offset)
        case .right, .down:
            return self.position(from: position, offset: offset)
        @unknown default:
            return self.position(from: position, offset: offset)
        }
    }

    func compare(_ position: UITextPosition, to other: UITextPosition) -> ComparisonResult {
        guard let a = position as? TerminalTextPosition,
              let b = other as? TerminalTextPosition else { return .orderedSame }
        if a.offset < b.offset { return .orderedAscending }
        if a.offset > b.offset { return .orderedDescending }
        return .orderedSame
    }

    func offset(from: UITextPosition, to toPosition: UITextPosition) -> Int {
        guard let a = from as? TerminalTextPosition,
              let b = toPosition as? TerminalTextPosition else { return 0 }
        return b.offset - a.offset
    }

    func position(within range: UITextRange, farthestIn direction: UITextLayoutDirection) -> UITextPosition? {
        guard let r = range as? TerminalTextRange else { return nil }
        switch direction {
        case .left, .up:
            return TerminalTextPosition(r.startOffset)
        case .right, .down:
            return TerminalTextPosition(r.endOffset)
        @unknown default:
            return TerminalTextPosition(r.endOffset)
        }
    }

    func characterRange(byExtending position: UITextPosition, in direction: UITextLayoutDirection) -> UITextRange? {
        guard let p = position as? TerminalTextPosition else { return nil }
        let len = markedTextBuffer.utf16.count
        switch direction {
        case .left, .up:
            return TerminalTextRange(start: 0, end: p.offset)
        case .right, .down:
            return TerminalTextRange(start: p.offset, end: len)
        @unknown default:
            return TerminalTextRange(start: p.offset, end: p.offset)
        }
    }

    func baseWritingDirection(for position: UITextPosition, in direction: UITextStorageDirection) -> NSWritingDirection {
        .leftToRight
    }

    func setBaseWritingDirection(_ writingDirection: NSWritingDirection, for range: UITextRange) {}

    func firstRect(for range: UITextRange) -> CGRect {
        caretRect(for: range.start)
    }

    func caretRect(for position: UITextPosition) -> CGRect {
        CGRect(x: 8, y: max(0, bounds.height - 28), width: 2, height: 20)
    }

    func selectionRects(for range: UITextRange) -> [UITextSelectionRect] {
        []
    }

    func closestPosition(to point: CGPoint) -> UITextPosition? {
        endOfDocument
    }

    func closestPosition(to point: CGPoint, within range: UITextRange) -> UITextPosition? {
        range.end
    }

    func characterRange(at point: CGPoint) -> UITextRange? {
        nil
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
    var onScrollToBottomReady: ((@escaping () -> Void) -> Void)?
    var onMarkedTextChanged: ((String) -> Void)?

    func makeCoordinator() -> Coordinator {
        Coordinator(parent: self)
    }

    func makeUIView(context: Context) -> UIView {
        let container = UIView(frame: .zero)
        container.backgroundColor = .black

        let metalView = TerminalMetalView(frame: .zero)
        metalView.translatesAutoresizingMaskIntoConstraints = false
        metalView.isTerminalReady = isTerminalReady
        metalView.onMarkedTextChanged = onMarkedTextChanged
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
        onScrollToBottomReady? { [weak metalView] in
            metalView?.scrollToBottom()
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
        context.coordinator.metalView?.onMarkedTextChanged = onMarkedTextChanged
        if !isTerminalReady {
            context.coordinator.metalView?.clearMarkedText()
            if context.coordinator.metalView?.isFirstResponder == true {
                context.coordinator.metalView?.resignFirstResponder()
            }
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
        private var lastTickTimestamp: CFTimeInterval?

        init(parent: TerminalSurfaceRepresentable) {
            self.parent = parent
        }

        deinit {
            stopDisplayLink()
        }

        func startDisplayLink() {
            guard displayLink == nil else { return }
            let link = CADisplayLink(target: self, selector: #selector(handleTick(_:)))
            link.preferredFrameRateRange = CAFrameRateRange(minimum: 60, maximum: 120, preferred: 120)
            link.add(to: .main, forMode: .common)
            displayLink = link
        }

        func stopDisplayLink() {
            displayLink?.invalidate()
            displayLink = nil
            lastTickTimestamp = nil
        }

        func setPaused(_ paused: Bool) {
            displayLink?.isPaused = paused
            if paused {
                lastTickTimestamp = nil
            }
        }

        @objc private func handleTick(_ link: CADisplayLink) {
            let dt = lastTickTimestamp.map { link.timestamp - $0 } ?? (link.targetTimestamp - link.timestamp)
            lastTickTimestamp = link.timestamp
            metalView?.stepMomentum(dt: dt)
            parent.onFrameTick?()
            RustBridge.surfaceRedrawNeeded()
        }
    }
}
