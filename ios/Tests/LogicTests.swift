import Foundation

private var passed = 0
private var failed = 0

private func expect(_ condition: @autoclosure () -> Bool, _ message: String, line: Int = #line) {
    if condition() {
        passed += 1
    } else {
        failed += 1
        print("FAIL [line \(line)]: \(message)")
    }
}

private func runTerminalZoomTests() {
    expect(TerminalZoom.clamp(10) == 50, "zoom clamp min")
    expect(TerminalZoom.clamp(100) == 100, "zoom clamp default")
    expect(TerminalZoom.clamp(300) == 200, "zoom clamp max")
    expect(TerminalZoom.scalePercent(startPercent: 100, cumulativeScaleFactor: 1.03) == 105, "zoom snap 5%")
    expect(TerminalZoom.scalePercent(startPercent: 100, cumulativeScaleFactor: 0.0) == 100, "zoom invalid scale")
    let cell = TerminalZoom.cellSizePx(densityDpi: 320, percent: 100)
    expect(cell.width == 22 && cell.height == 42, "cell size at 320dpi")
    let grid = TerminalZoom.gridDimensions(widthPx: 1080, heightPx: 2000, cellWidth: 22, cellHeight: 42)
    expect(grid.cols == 49 && grid.rows == 47, "grid dimensions")
}

private func runScrollAccumulatorTests() {
    let acc = TerminalScrollAccumulator(stepPixels: 20)
    expect(acc.consume(distanceY: 15, destination: .remote) == 0, "remote sub-step")
    expect(acc.consume(distanceY: 10, destination: .remote) == 1, "remote accumulates to 1")
    expect(acc.consume(distanceY: -20, destination: .history) == 1, "history sign convention")
    acc.reset()
    expect(acc.consume(distanceY: 19, destination: .remote) == 0, "reset clears remainder")
}

private func runScrollMomentumTests() {
    let momentum = TerminalScrollMomentum()
    momentum.start(velocityPxPerSec: 100, forceHistory: true, anchorX: 0, anchorY: 0)
    expect(!momentum.isActive, "ignores sub-threshold velocity")

    momentum.start(velocityPxPerSec: -2000, forceHistory: true, anchorX: 10, anchorY: 20)
    expect(momentum.isActive, "activates above threshold")
    let d1 = momentum.step(dt: 1.0 / 60.0)
    let v1 = abs(momentum.velocityPxPerSec)
    let d2 = momentum.step(dt: 1.0 / 60.0)
    let v2 = abs(momentum.velocityPxPerSec)
    expect(d1 < 0 && d2 < 0, "preserves negative velocity sign")
    expect(abs(d2) < abs(d1) && v2 < v1, "decelerates monotonically")

    var ticks = 0
    while momentum.isActive && ticks < 500 {
        _ = momentum.step(dt: 1.0 / 60.0)
        ticks += 1
    }
    expect(!momentum.isActive && ticks > 0 && ticks < 500, "stops cleanly after deceleration")

    momentum.start(velocityPxPerSec: 1500, forceHistory: false, anchorX: 0, anchorY: 0)
    expect(momentum.isActive, "re-activates for stop test")
    momentum.stop()
    expect(!momentum.isActive && momentum.velocityPxPerSec == 0, "stop halts immediately")
}

private func runTransportResolverTests() {
    let p1 = ProxyProfile(id: "px1", name: "Local", kind: .socks5, host: "127.0.0.1", port: 1080)
    let hop1 = ConnectionProfile(id: "h1", name: "Bastion1", host: "b1.example", user: "u", port: 22, proxyId: "px1")
    let hop2 = ConnectionProfile(id: "h2", name: "Bastion2", host: "b2.example", user: "u", port: 22)
    let target = ConnectionProfile(id: "t", name: "Target", host: "t.example", user: "u", port: 22, jumpProfileIds: ["h1", "h2"])
    let profiles = [hop1, hop2, target]

    // Direct target (no proxy, no jumps)
    let direct = ConnectionProfile(id: "d", name: "Direct", host: "d.example", user: "u", port: 22)
    if case .ok(let json, let proxy, let hops) = TransportResolver.resolve(target: direct, profiles: [direct], proxies: [], resolveIdentityPath: { _ in "" }) {
        expect(json.isEmpty && proxy == nil && hops.isEmpty, "direct transport is empty")
    } else {
        expect(false, "direct transport should succeed")
    }

    // Inherit proxy from outermost hop
    if case .ok(let json, let proxy, let hops) = TransportResolver.resolve(target: target, profiles: profiles, proxies: [p1], resolveIdentityPath: { _ in "" }) {
        expect(proxy?.id == "px1", "outermost proxy inherited")
        expect(hops.count == 2, "2 hops resolved")
        expect(json.contains("\"socks5\"") && json.contains("\"jump_hosts\""), "JSON schema valid")
    } else {
        expect(false, "multi-hop resolve should succeed")
    }

    // Cycle detection
    let c1 = ConnectionProfile(id: "c1", name: "C1", host: "c1", user: "u", port: 22, jumpProfileIds: ["c2"])
    let c2 = ConnectionProfile(id: "c2", name: "C2", host: "c2", user: "u", port: 22, jumpProfileIds: ["c1"])
    if case .error(.cycleDetected) = TransportResolver.resolve(target: c1, profiles: [c1, c2], proxies: [], resolveIdentityPath: { _ in "" }) {
        expect(true, "cycle detected")
    } else {
        expect(false, "cycle must fail")
    }

    expect(!TransportResolver.canAddAsJump(targetId: "c1", candidateJumpId: "c1", currentJumpIds: [], profiles: [c1, c2]), "self-jump forbidden")
}

private func runAppUpdateParserTests() {
    expect(AppUpdateParser.isNewerVersion(remote: "v0.4.11", current: "0.4.10"), "newer patch")
    expect(!AppUpdateParser.isNewerVersion(remote: "0.4.10", current: "0.4.10"), "same version not newer")
    expect(!AppUpdateParser.isNewerVersion(remote: "0.4.9", current: "0.4.10"), "older version not newer")

    let validSha = String(repeating: "a", count: 64)
    expect(AppUpdateParser.parseExpectedSha256("\(validSha)  WezMobile.ipa\n") == validSha, "sha256 parsed")
    expect(AppUpdateParser.parseExpectedSha256("short") == nil, "invalid sha rejected")

    let r1 = AppUpdateParser.selectReleaseInfo(
        tagName: "v0.4.11",
        draft: false,
        prerelease: false,
        htmlUrl: "https://example/r1",
        notes: "## 更新内容\n- 中文\n\n---\n\n## What's New\n- English",
        assets: [
            (name: "WezMobile-v0.4.11-ios-arm64-unsigned.ipa", url: "https://example/app.ipa"),
            (name: "WezMobile-v0.4.11-ios-arm64-unsigned.ipa.sha256", url: "https://example/app.ipa.sha256"),
        ]
    )
    expect(r1 != nil, "release selected")
    if let r1 {
        expect(r1.sha256Url != nil, "matching sha256 asset selected")
        expect(AppUpdateParser.localizedNotes(raw: r1.notes, isChinese: true) == "- 中文", "zh notes extracted")
        expect(AppUpdateParser.localizedNotes(raw: r1.notes, isChinese: false) == "- English", "en notes extracted")
    }
}

private func runReconnectTests() {
    let rc = MuxReconnectController()
    expect(MuxReconnectController.delayForAttempt(0) == 1.0, "backoff 0")
    expect(MuxReconnectController.delayForAttempt(1) == 2.0, "backoff 1")
    expect(MuxReconnectController.delayForAttempt(2) == 4.0, "backoff 2")
    expect(MuxReconnectController.delayForAttempt(3) == 8.0, "backoff 3")
    expect(MuxReconnectController.delayForAttempt(4) == 15.0, "backoff 4")
    expect(MuxReconnectController.delayForAttempt(5) == 30.0, "backoff 5")
    expect(MuxReconnectController.delayForAttempt(99) == 30.0, "backoff capped at 30s")
    rc.reset()
    expect(rc.attempt == 0 && !rc.isActive, "reset clears state")
}

private func runNetworkTrackerTests() {
    let tracker = NetworkTransitionTracker()
    let wifi = NetworkSignature(isConnected: true, isWifi: true, interfaceNames: ["en0"])
    let cell = NetworkSignature(isConnected: true, isCellular: true, interfaceNames: ["pdp_ip0"])
    let none = NetworkSignature(isConnected: false)
    expect(!tracker.observe(wifi), "initial callback suppressed")
    expect(!tracker.observe(wifi), "duplicate signature suppressed")
    expect(!tracker.observe(none), "offline transition suppressed")
    expect(tracker.observe(cell), "connected topology change fires")
}

@main
enum LogicTestsMain {
    static func main() {
        runTerminalZoomTests()
        runScrollAccumulatorTests()
        runScrollMomentumTests()
        runTransportResolverTests()
        runAppUpdateParserTests()
        runReconnectTests()
        runNetworkTrackerTests()

        print("Swift logic tests: \(passed) passed, \(failed) failed")
        if failed > 0 { exit(1) }
    }
}
