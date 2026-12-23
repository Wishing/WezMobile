<div align="center">

# WezMobile

**Your favorite WezTerm, everywhere you go.**

Native WezTerm client for Android & iOS — desktop-grade terminal feel in your pocket, with built-in proxy & multi-hop SSH jump and seamless AI agent session continuity.

<p>
  <strong>English</strong> | <a href="README.zh-CN.md">简体中文</a>
</p>

<p>
  <a href="https://github.com/Wishing/WezMobile/releases"><img alt="GitHub Release" src="https://img.shields.io/github/v/release/Wishing/WezMobile?style=flat-square&color=39c5cf" /></a>
  <img alt="Platform" src="https://img.shields.io/badge/platform-Android%20arm64--v8a%20%7C%20iOS%20arm64-3fb950?style=flat-square" />
  <img alt="Renderer" src="https://img.shields.io/badge/renderer-Rust%20%2B%20wgpu%20(Vulkan%20%2F%20Metal)-orange?style=flat-square" />
  <img alt="Protocol" src="https://img.shields.io/badge/SSHMUX-Codec%2042--45-6c5ce7?style=flat-square" />
  <a href="LICENSE"><img alt="License: GPL-3.0" src="https://img.shields.io/badge/license-GPL--3.0-blue?style=flat-square" /></a>
</p>

</div>

---

## Why WezMobile?

### 1. Irreplaceable Modern TUI & File Workflow — Especially on Windows
Even with vendor AI mobile apps (such as Antigravity Mobile), real engineering work still requires **directory-level file browsing (`yazi` with inline image previews), inspecting logs & diffs (`lazygit` / `bat`), and quick file editing (`neovim` / `hx`)**.

On **Windows**, traditional SSH clients (`Termius`, `Termux`, `Blink Shell`) are trapped behind `sshd` + ConPTY: inline image protocols break, redraws corrupt, sessions drop on lock/network switch, and native `tmux` / `mosh` do not exist. **WezMobile + `wezterm-mux-server`** speaks WezTerm's native binary SSHMUX protocol (Codec 42–45), rendering structured terminal state and inline graphics directly on your phone's GPU — sharing the exact same live tabs and panes with your desktop WezTerm.

### 2. Break the Mobile Single-VPN Wall & Keep AI Agents on a Clean Fixed IP
Mobile OSes only allow **one active VPN slot**: turning on ZeroTier, Tailscale, WireGuard, or a corporate VPN forces your everyday proxy VPN off — and vice versa.

WezMobile moves traversal **inside the app**: chain **SOCKS5 / HTTP CONNECT Proxy + up to 5-hop SSH Jump** to reach office intranets and home dev boxes without touching system VPNs. Because **Claude Code**, **Codex**, **OpenCode**, and **`agy`** continue running on your remote host, they always keep a stable, clean egress IP — avoiding mobile IP-hopping risk controls.

```mermaid
flowchart LR
    Phone["Android / iOS · WezMobile\n(Everyday network / VPN untouched)"] -->|"In-app SOCKS5 / HTTP\n+ up to 5-hop SSH Jump"| Host["Windows / Linux / macOS\nwezterm-mux-server\n(yazi · neovim · lazygit · AI Agents)"]
```

| Capability | Vendor AI Mobile Apps | Termius / Commercial SSH | Blink Shell (Mosh) | Termux + Raw SSH | **WezMobile (`SSHMUX`)** |
| :--- | :---: | :---: | :---: | :---: | :---: |
| File browsing / editing (`yazi`, `neovim`) | ❌ Chat-only UI | ⚠️ ConPTY issues on Win | ⚠️ No Win Mosh | ⚠️ ConPTY issues on Win | ✅ Native `wezterm-mux-server` |
| Inline graphics (Kitty / iTerm2 for `yazi`) | ❌ | ❌ | ❌ | ❌ | ✅ Native GPU `wgpu` rendering |
| Built-in SOCKS5/HTTP + 5-hop SSH Jump | ❌ Cloud relay | 💰 Paid subscription | ❌ UDP / no TCP proxy | ⚠️ Manual `ssh_config` | ✅ Free, graphical, auto-inherited |
| Live session parity with desktop WezTerm | ❌ | ❌ | ❌ | ❌ | ✅ Shared binary Mux (Codec 42–45) |
| AI TUI ergonomics (`Shift+Enter`, IME, copy) | ✅ Single vendor | ❌ Generic | ❌ Generic | ⚠️ Manual setup | ✅ CSI-u + zero-reflow IME + smart copy |
| Android & iOS + Open Source | ❌ Closed | ❌ Closed | ❌ iOS-only, paid | ❌ Android-only | ✅ Both platforms, GPL-3.0 |

---

## Core Capabilities

### 1. Cross-Network Traversal & Resilience
- **Reusable SOCKS5 / HTTP CONNECT proxies** (with optional auth and remote DNS) working across both WezTerm SSHMUX and plain SSH.
- **Up to 5-hop SSH Jump (bastion chains)** by referencing existing host profiles, with automatic cycle detection, outermost-hop proxy inheritance, and per-hop host verification / auth labels.
- **Network-switch resilience**: On Wi-Fi ↔ 5G ↔ VPN transitions, WezMobile probes the live connection with `muxPing()` before reconnecting — preserving healthy sessions and recovering dropped ones with exponential backoff (`1/2/4/8/15/30s`).

### 2. Native GPU Rendering & Full Modern TUI Fidelity
- Shared **Rust + `wgpu`** rendering engine (**Vulkan** on Android, **Metal** on iOS).
- Full **Kitty & iTerm2 inline graphics** support so tools like **`yazi`** preview images crisply over SSHMUX — even on Windows hosts.
- Built-in **MesloLGS Nerd Font Mono** and **Noto Sans Math** fallback for icons, box drawing, and CJK alignment.
- Broad **SSHMUX Codec `42–45`** compatibility across older and latest WezTerm servers.

### 3. Mobile-First Terminal Feel
- **2×8 Termux-style Extra Keys** (Page 0): `ESC SHIF ALT — HOME ↑ END PGUP` / `TAB CTRL DEL / ← ↓ → PGDN`, one-shot & long-press lock on `SHIF`/`CTRL`/`ALT`, 80ms repeat, light haptics, and swipe-up corner legends (`~`, `:`, `|`, `\`, `?`, `Paste`).
- **Full Shift encoding**: Native CSI-u `Shift+Enter` (`\x1b[13;2u`), `Shift+Tab` (`\x1b[Z`), and `Shift+Arrows`.
- **Page 1 IME Composer** with per-tab draft persistence for smooth CJK, voice, and swipe typing.
- **Zero-reflow GPU IME offset**: Soft keyboard slides the cursor into view without triggering Windows ConPTY reflow storms.
- **AI input-box smart selection**: Obsidian Cyan teardrop handles (44pt hit zone, handle flipping, fixed-cadence edge auto-scroll), smart soft-wrap copy, link detection, and viewport text export.
- **Smart 1-finger / 2-finger scroll**: Forwards wheel events inside TUIs (`yazi`, `lazygit`, `vim`, `agy`) and forces scrollback history with two fingers, plus pinch zoom (`50%–200%`) that only syncs remote PTY size on release.

### 4. Dual-Platform Parity, Key Management & Self-Updater
- **Tactical Obsidian UI** (`#0B0E14` / `#11161F` / `#39C5CF`) with live **EN / zh-CN** switching on both Android and iOS.
- **Dedicated SSH private key manager**: Import, paste, edit, delete, and `known_hosts` management (`0600` permissions; iOS excludes keys from iCloud backup).
- **Multi-version in-app updater**: 24h throttled checks against GitHub Releases, up to 6-release bilingual changelog aggregation, **SHA-256** verification, and one-tap install (Android installer / iOS SideStore, AltStore, TrollStore, or ShareSheet).

---

## Quick Start

### Android
Download `WezMobile-vX.Y.Z-android-arm64.apk` from [GitHub Releases](https://github.com/Wishing/WezMobile/releases) (`arm64-v8a`).

### iOS (Free / No App Store Required)
- **SideStore / AltStore** *(recommended)*: Add source URL `https://github.com/Wishing/WezMobile/releases/latest/download/altstore-source.json`.
- **TrollStore**: Install `WezMobile-vX.Y.Z-ios-arm64-unsigned.ipa` directly from [GitHub Releases](https://github.com/Wishing/WezMobile/releases).
- **Xcode**: Clone this repo, generate `ios/WezMobile.xcodeproj` with `xcodegen`, select your free Apple ID team, and run on your iPhone.

### Remote Host Setup
Ensure OpenSSH Server (`sshd`) and WezTerm (`wezterm-mux-server`) are installed on your Windows, Linux, or macOS machine, then configure the **Remote WezTerm path** *(do not double-escape `\\` or add quotes)*:

| Host / Scenario | Recommended Value | Notes |
| :--- | :--- | :--- |
| **`wezterm` in system `PATH`** *(Recommended)* | `wezterm` | Works across Windows / Linux / macOS. |
| **Windows path (no spaces)** | `C:\Users\Admin\scoop\apps\wezterm\current\wezterm.exe` | Use **single** `\`, no quotes. |
| **Windows path (with spaces)** | `C:\Program Files\WezTerm\wezterm.exe` | Auto-quoted by client. If `sshd` uses `pwsh`, prefer `PATH` or `C:\Progra~1\WezTerm\wezterm.exe`. |
| **Linux / macOS path** | `/usr/bin/wezterm` or `/home/<user>/.local/bin/wezterm` | Use the full path (do not use `~`). |

---

## Releases

### Current Release: `v0.4.11`
- **Full Native iOS Release (1:1 Android Parity)**: Native Rust + Metal (`wgpu`) WezTerm SSHMUX & Plain SSH client for iOS (`arm64`), featuring 2×8 Termux extra keys, Page 1 IME Composer with per-tab drafts, zero-reflow soft keyboard viewport inset, smart 1/2-finger scroll & pinch zoom, Obsidian Cyan teardrop selection handles, reusable SOCKS5/HTTP proxy presets & 5-hop SSH Jump, SSH private key & `known_hosts` manager, `NWPathMonitor` + `muxPing()` network resilience, and live EN/zh-CN localization.
- **Free iOS Sideloading & In-App Self-Updater**: Automated unsigned `.ipa`, `.sha256`, and `altstore-source.json` release assets for SideStore, AltStore, and TrollStore, plus a multi-version GitHub Release updater with SHA-256 verification and one-tap sideload hand-off.
- **Refreshed Bilingual Documentation**: Updated product overview, Windows modern TUI (`yazi`, `neovim`, `lazygit`) & single-VPN traversal guide, and Android/iOS Quick Start instructions.

---

## Build from Source & CI

Releases are built and published on `v*` tags via [`.github/workflows/release.yml`](.github/workflows/release.yml) (Android) and [`.github/workflows/ios-ci.yml`](.github/workflows/ios-ci.yml) (iOS).

- **Android**: Requires Android SDK (`37.0`), NDK `27.3.13750724`, JDK 21, Rust stable, `aarch64-linux-android`, and `cargo-ndk`:
  ```bash
  cd android && ./gradlew :app:testDebugUnitTest :app:assembleRelease
  ```
- **iOS**: Requires macOS with Xcode 16+, XcodeGen, Rust stable, and `aarch64-apple-ios`:
  ```bash
  bash ios/Scripts/run-swift-logic-tests.sh
  bash ios/Scripts/build-rust-ios.sh
  xcodegen generate --spec ios/project.yml --project ios
  bash ios/Scripts/package-unsigned-ipa.sh
  ```

---

## Acknowledgments

- **[wezterm/wezterm](https://github.com/wezterm/wezterm)** — terminal model, font shaping, rendering stack, and binary mux protocol.
- **[wyyyz1937365497/WezTerm_Android](https://github.com/wyyyz1937365497/WezTerm_Android)** — early groundwork and inspiration for native Android Rust/`wgpu` rendering and SSHMUX architecture.
- **[termux/termux-app](https://github.com/termux/termux-app)** — inspiration for mobile terminal IME handling and Extra Keys.

---

## License, Trademark & Official Releases

- **Source Code License**: **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)**.
- **Trademark & App Store Policy**: The **WezMobile** name, app icons/logos, and identifier (`com.wishing.wezmobile`) are **All Rights Reserved** — see [`TRADEMARK.md`](TRADEMARK.md).
- **Official Releases**: Distributed exclusively through [GitHub Releases](https://github.com/Wishing/WezMobile/releases).
- **Third-Party Components**: WezTerm components remain under the MIT License; bundled fonts remain under their respective licenses in [`android/app/src/main/assets/licenses/`](android/app/src/main/assets/licenses/) (SIL OFL 1.1 / Apache-2.0).
