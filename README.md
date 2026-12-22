<div align="center">

# WezMobile

**Mobile AI Coding, Uncompromised.**

Native WezTerm SSHMUX client built for running **Claude Code**, **Antigravity CLI (`agy`)**, **Codex**, and **OpenCode** remotely on Windows — zero ConPTY glitches, zero dropped sessions.

<p>
  <strong>English</strong> | <a href="README.zh-CN.md">简体中文</a>
</p>

<p>
  <a href="https://github.com/Wishing/WezMobile/releases"><img alt="GitHub Release" src="https://img.shields.io/github/v/release/Wishing/WezMobile?style=flat-square&color=39c5cf" /></a>
  <img alt="Platform" src="https://img.shields.io/badge/platform-Android%20arm64--v8a%20%7C%20iOS%20(planned)-3fb950?style=flat-square" />
  <img alt="Renderer" src="https://img.shields.io/badge/renderer-Rust%20%2B%20wgpu%20(Vulkan%20%2F%20Metal)-orange?style=flat-square" />
  <img alt="Protocol" src="https://img.shields.io/badge/SSHMUX-Codec%2042--45-6c5ce7?style=flat-square" />
  <a href="LICENSE"><img alt="License: GPL-3.0" src="https://img.shields.io/badge/license-GPL--3.0-blue?style=flat-square" /></a>
</p>

</div>

---

## Why WezMobile?

Modern AI coding agents are full-screen TUIs with TrueColor themes, streaming diffs, Nerd Fonts, alt-screen layouts, mouse scrolling, and long multi-step runs. On **Windows**, traditional mobile remote workflows break down fast:

- **Raw SSH (`cmd` / `pwsh`)**: Drops your session the moment your phone locks or switches networks; Windows ConPTY routinely corrupts redraws, resizes, and key sequences.
- **`tmux` / `zellij` / `rmux` on Windows**: Either lack native Windows support or rely on extra MSYS2 / WSL / ConPTY translation layers that mangle Unicode widths, colors, and mouse input.
- **WezMobile + `wezterm-mux-server`**: Transmits structured terminal state over WezTerm's binary mux protocol (Codec) and renders every cell locally on the GPU (`wgpu`). Clean, persistent, and crisp — even for the heaviest AI Agent TUIs.

| Capability | Raw SSH (`cmd` / `pwsh`) | `tmux` / `zellij` on Windows | Termux + Raw SSH | **WezMobile (`SSHMUX`)** |
| :--- | :---: | :---: | :---: | :---: |
| Session persistence (lock / Wi-Fi↔5G) | ❌ | ⚠️ WSL / MSYS2 only | ❌ | ✅ Native `wezterm-mux-server` |
| Modern TUI fidelity (Claude Code, `agy`) | ❌ ConPTY glitches | ⚠️ Double-translation issues | ❌ ConPTY glitches | ✅ Native GPU client rendering |
| Bypass Windows Console / ConPTY | ❌ | ❌ | ❌ | ✅ Binary mux protocol (Codec) |
| Full-screen TUI scroll & history | ⚠️ Limited | ⚠️ Config-heavy | ⚠️ Basic | ✅ Smart 1-finger / 2-finger + fling |
| Multi-line AI prompts (`Shift+Enter`) | ❌ | ❌ | ⚠️ Manual setup | ✅ Native CSI-u (`\x1b[13;2u`) |
| Portrait phone ergonomics | ❌ Desktop-first | ❌ | ⚠️ General purpose | ✅ Purpose-built Tactical Obsidian UI |

```mermaid
flowchart LR
    Phone["Mobile Device · WezMobile\n(Termux-grade IME + Rust / wgpu)"] <-->|"SSH Tunnel +\nBinary Mux Protocol\n(Codec 42–45)"| Host["Windows / Linux / macOS Host\nwezterm-mux-server\n(Claude Code · agy · Codex · pwsh)"]
```

---

## What Makes It Feel Native

### 1. Native GPU Rendering & Broad Protocol Compatibility
- Hardware-accelerated **`wgpu`** rendering (Vulkan on Android; Metal-ready for the upcoming iOS app).
- Built-in **MesloLGS Nerd Font Mono** and **Noto Sans Math** fallback for crisp icons, box drawing, and CJK alignment.
- Full **SSHMUX Codec `42–45`** negotiation for seamless compatibility across older and latest WezTerm servers.

### 2. 2×8 Dual-Legend Extra Keys Built for AI Agent TUIs
- Tap anywhere on the terminal to summon the system IME (`TYPE_NULL` with smooth CJK, voice, and swipe input).
- Pure-black, borderless 2-page swipeable **Extra Keys** toolbar:
  - **Page 0**: `ESC SHIF ALT — HOME ↑ END PGUP` / `TAB CTRL DEL / ← ↓ → PGDN` with one-shot & long-press lock on `SHIF`/`CTRL`/`ALT`, 80ms repeat on arrows/`DEL`/`PGUP`/`PGDN`, and hardware-style top-right corner hints for swipe-up symbols (`ESC→~`, `TAB→:`, `—→|`, `HOME→\`, `/→?`, `END→Paste`).
  - **Full Shift encoding**: Native CSI-u `Shift+Enter` (`\x1b[13;2u`) for multi-line prompts in Claude Code & Antigravity CLI, `Shift+Tab` (`\x1b[Z`) for mode switching, and `Shift+Arrows`.
  - **Page 1** (swipe left): Single-line quick input bar (Enter sends, `\r` when empty).

### 3. Desktop-Grade Touch Scrolling
- **Smart 1-finger scroll**: Automatically forwards mouse wheel events inside alt-screen / mouse-grabbing TUIs (`agy`, `vim`, `lazygit`, `htop`) and smoothly scrolls local terminal history everywhere else — no scrollbar clutter.
- **2-finger scroll**: Always forces terminal scrollback history inside full-screen TUIs.
- **Native `OverScroller` inertia**: Frame-by-frame deceleration physics, instant touch-to-stop braking, and zoom-aware sensitivity.
- **First-run gesture guide**: Crisp 60fps Canvas overlay on first connection (replayable anytime from Settings).

### 4. Profile-First Multi-Host & SSH Private Key Management
- **Single-row `44dp` tactical top bar**: `● ◀ 1/2 ▶ + ×` on the left, `⚙` and `Detach` / `+` on the right — zero wasted vertical space.
- **Top-level host switcher**: Switch between saved hosts with a rich 2-line dropdown (`Name` + `[MUX]/[SSH]` badge + `user@host:port`), add with `+`, delete with confirmation, rename cleanly without duplicates, and auto-save on Connect.
- **Interactive `?` path guide**: Clear Remote WezTerm path help covering `PATH`, Windows single-backslash / spaced paths, and Linux/macOS — defaults cleanly to `wezterm`.
- **Dedicated SSH Private Key manager**: Full Create / Edit (rename + replace content with automatic host-profile reference sync) / Delete CRUD right inside Settings.

### 5. Built for Long-Running Agent Tasks
- **Foreground keep-alive**: Lightweight silent foreground service (Android 14/15 `specialUse` compliant) keeps active SSH and SSHMUX connections alive when switching apps or locking the screen.
- **Automatic keep-screen-on**: Prevents accidental screen sleep while monitoring active terminal sessions.

### 6. Ready Out of the Box
- **Tactical Obsidian UI**: Always-dark design system (`#0B0E14` / `#11161F` / `#151B26`, 1dp `#232B38` borders, `#39C5CF` cyan accent), crisp white status bar icons in any OS theme, and portrait-locked stability.
- **Bilingual**: Full English & Simplified Chinese localization with in-app switching.
- **In-app self-updater**: Daily silent checks against GitHub Releases, live download progress, **SHA-256** verification, and a clean bounded changelog viewer.

---

## Quick Start (2 Minutes to Windows)

1. **Install the APK**: Download `WezMobile-v0.4.1-android-arm64.apk` from [GitHub Releases](https://github.com/Wishing/WezMobile/releases) (`arm64-v8a`; iOS coming soon).
2. **Prepare the host**: Ensure OpenSSH Server (`sshd`) and WezTerm (`wezterm-mux-server`) are installed on your Windows, Linux, or macOS machine.
3. **Add your SSH private key**: Open **Connect → Paste / Import key** (or **Settings → SSH Private Keys**).
4. **Remote WezTerm path** *(do not double-escape `\\` or wrap in quotes)*:

| Host / Scenario | Recommended Value | Notes |
| :--- | :--- | :--- |
| **`wezterm` in system `PATH`** *(Recommended)* | `wezterm` | Works across Windows / Linux / macOS (e.g. Scoop `shims` in `sshd`'s `PATH`). |
| **Windows path (no spaces)** | `C:\Users\Admin\scoop\apps\wezterm\current\wezterm.exe` | Use **single** `\`, no quotes. |
| **Windows path (with spaces)** | `C:\Program Files\WezTerm\wezterm.exe` | Auto-quoted by client. If `sshd` uses `pwsh`, prefer `PATH` or `C:\Progra~1\WezTerm\wezterm.exe`. |
| **Linux / macOS path** | `/usr/bin/wezterm` or `/home/<user>/.local/bin/wezterm` | Use the full path (do not use `~`). |

---

## Releases & Roadmap

### Current Release: `v0.4.1`
- **Tactical Obsidian UI & Chrome**: Single-row `44dp` tactical top bar, unified 1dp bordered Obsidian dialogs across host management, auth prompts, and private keys, calm `↓ Bottom` scrollback pill, and crisp white status bar icons in Light Mode.
- **2×8 Dual-Legend Extra Keys for AI Agents**: Dedicated `SHIF` (native CSI-u `Shift+Enter` multi-line prompts & `Shift+Tab` mode switching) and `DEL`, plus subtle hardware-style top-right corner hints (`~`, `:`, `|`, `?`, `\`).
- **Desktop-Grade Smart Scrolling**: Automatic 1-finger TUI wheel vs. local history switching, 2-finger forced history scroll, native `OverScroller` inertial fling physics, and a first-run 60fps Canvas gesture guide.
- **Profile-First Multi-Host & SSH Key Manager**: Rich 2-line host switcher with inline add/delete/rename, interactive Remote WezTerm path `?` guide, and full Settings SSH Private Key CRUD with automatic host-profile reference sync.
- **Keep-Alive, Self-Update & Cross-Platform Core**: Silent foreground keep-alive service + automatic screen-on during active sessions, SHA-256 verified in-app updates with a bounded changelog pane, and a shared Rust engine ready for the upcoming **iOS (Swift + Metal)** app.

### Upcoming
- **iOS Client**: Native Swift / SwiftUI + Metal shell powered by the same shared Rust core (`wezmobile-*`).
- **Pinch-to-Zoom**: Direct two-finger font scaling inside the terminal viewport.
- **Haptic Extra Keys & Fast Network-Switch Reconnect**: Tactile keypress feedback and instant Wi-Fi ↔ 5G session recovery.

---

## Build from Source & CI

Releases are automatically built, tested, signed, and published on `v*` tags via [`.github/workflows/release.yml`](.github/workflows/release.yml).

### Linux / macOS
Requires Android SDK (`37.0`), NDK `27.3.13750724`, JDK 21, Rust stable, `aarch64-linux-android`, and `cargo-ndk`:

```bash
cd android && ./gradlew :app:testDebugUnitTest :app:assembleRelease
```

---

## Acknowledgments

Special thanks to the open-source projects that provided the technical foundation and inspiration for WezMobile:

- **[wezterm/wezterm](https://github.com/wezterm/wezterm)** — for the terminal model, font shaping, rendering stack, and binary mux protocol.
- **[wyyyz1937365497/WezTerm_Android](https://github.com/wyyyz1937365497/WezTerm_Android)** — for laying the early groundwork and inspiration for the native Android Rust/`wgpu` rendering pipeline and SSHMUX client architecture.
- **[termux/termux-app](https://github.com/termux/termux-app)** — for inspiring the mobile terminal IME handling and Extra Keys experience.

---

## License, Trademark & Official Releases

- **Source Code License**: Licensed under the **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)**.
- **Trademark & App Store Policy**: The **WezMobile** name, app icons/logos, and identifier (`com.wishing.wezmobile`) are **All Rights Reserved** and are not licensed under GPL-3.0. Publishing third-party builds to any app store under the `WezMobile` name, icon, or identifier is prohibited — see [`TRADEMARK.md`](TRADEMARK.md).
- **Official Releases**: Official signed builds are distributed exclusively through [GitHub Releases](https://github.com/Wishing/WezMobile/releases) (any future official Google Play or App Store listings will be announced here).
- **Third-Party Components**:
  - WezTerm components remain under the MIT License.
  - Bundled fonts (MesloLGS Nerd Font Mono & Noto Sans Math) remain under their respective licenses in [`android/app/src/main/assets/licenses/`](android/app/src/main/assets/licenses/) (SIL OFL 1.1 / Apache-2.0).
