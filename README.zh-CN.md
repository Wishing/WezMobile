<div align="center">

# WezMobile

**随时随地，带着你最爱的 WezTerm。**

Android 和 iOS 的原生 WezTerm 客户端，用手机也能找回终端手感，支持代理和多跳组合，无缝衔接 AI 代理会话。

<p>
  <a href="README.md">English</a> | <strong>简体中文</strong>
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

## 为什么是 WezMobile？

### 1. Windows 下无可替代的现代 TUI 与文件工作流
哪怕已有 Antigravity Mobile 这类官方 AI 客户端，一旦需要**目录级浏览文件（`yazi` 内联图片预览）、查看日志与 Diff（`lazygit` / `bat`）、快速编辑代码或配置（`neovim` / `hx`）**，没有真正的现代终端根本做不到。

而在 **Windows** 上，传统 SSH 客户端（`Termius`、`Termux`、`Blink Shell`）绕不开 `sshd` + ConPTY：内联图片协议失效、重绘花屏错位、锁屏断连丢会话，且没有原生的 `tmux` / `mosh`。**WezMobile + `wezterm-mux-server`** 直接走 WezTerm 二进制 SSHMUX 协议（Codec 42–45），在手机 GPU 上原生渲染结构化终端状态与内联图片，与桌面端 WezTerm 共享同一个活会话。

### 2. 打破手机单 VPN 限制，AI Agent 始终跑在稳定出口 IP
手机系统同一时间只能启用**一个 VPN 槽位**：开了 ZeroTier、Tailscale、WireGuard 或公司内网 VPN，日常外网代理就被迫断开；切回代理 VPN，家里或公司开发机又连不上了。

WezMobile 把跨网穿透放进应用内部：串联 **SOCKS5 / HTTP CONNECT 代理 + 最多 5 跳 SSH Jump**，完全不干扰手机系统网络。同时 **Claude Code**、**Codex**、**OpenCode**、**`agy`** 始终运行在远端主机的固定干净出口 IP 上，手机切 5G / Wi-Fi 也不会触发 AI 账号风控。

```mermaid
flowchart LR
    Phone["Android / iOS · WezMobile\n(不占用手机系统 VPN 槽位)"] -->|"应用内 SOCKS5 / HTTP\n+ 最多 5 跳 SSH Jump"| Host["Windows / Linux / macOS\nwezterm-mux-server\n(yazi · neovim · lazygit · AI Agent)"]
```

| 能力维度 | 官方 AI 移动客户端 | Termius / 商业 SSH | Blink Shell（Mosh） | Termux + 裸 SSH | **WezMobile（`SSHMUX`）** |
| :--- | :---: | :---: | :---: | :---: | :---: |
| 文件浏览与快速编辑（`yazi` / `neovim`） | ❌ 纯对话界面 | ⚠️ Win 受限 ConPTY | ⚠️ 无 Win 原生 Mosh | ⚠️ Win 受限 ConPTY | ✅ 原生 `wezterm-mux-server` |
| 内联图片预览（`yazi` Kitty / iTerm2） | ❌ | ❌ | ❌ | ❌ | ✅ 客户端 GPU `wgpu` 渲染 |
| 内置代理 + 5 跳 SSH Jump 穿透 | ❌ 依赖云中转 | 💰 需付费订阅 | ❌ UDP 过不了代理 | ⚠️ 手写 `ssh_config` | ✅ 免费图形化 + 自动继承代理 |
| 与桌面端 WezTerm 共享活会话 | ❌ | ❌ | ❌ | ❌ | ✅ 二进制 Mux（Codec 42–45） |
| AI TUI 手感（`Shift+Enter`/输入法/复制） | ✅ 仅限自家 | ❌ 通用终端 | ❌ 通用终端 | ⚠️ 需自行调教 | ✅ CSI-u + 零重排 IME + 智能复制 |
| Android & iOS 双端 + 开源 | ❌ 闭源 | ❌ 闭源 | ❌ 仅 iOS 付费 | ❌ 仅 Android | ✅ 双端同核，GPL-3.0 开源 |

---

## 核心能力

### 1. 跨网穿透与断网韧性
- **可复用 SOCKS5 / HTTP CONNECT 代理**：支持可选认证与远端 DNS 解析，SSHMUX 与普通 SSH 全面生效。
- **最多 5 跳 SSH Jump 跳板链**：直接引用已有主机配置串联跳板，内置环路检测、最外层代理自动继承、分跳指纹与认证提示。
- **切网探活不误断**：Wi-Fi ↔ 5G ↔ VPN 切换时先发 `muxPing()` 探活，真连接不断开；真断线后按 `1/2/4/8/15/30s` 指数退避自动重连并恢复原 Tab。

### 2. 原生 GPU 渲染与完整现代 TUI 体验
- 共享 **Rust + `wgpu`** 渲染核心（Android 使用 **Vulkan**，iOS 使用 **Metal**）。
- 原生支持 **Kitty 与 iTerm2 内联图片协议**，手机远程跑 **`yazi`** 看图依然锐利。
- 内置 **MesloLGS Nerd Font Mono** 与 **Noto Sans Math** 回退字体，图标、制表符与中文精确对齐。
- 兼容 **SSHMUX Codec `42–45`**，新旧版本 WezTerm 服务端无缝连接。

### 3. 为移动端打磨的终端手感
- **2×8 Termux 风格扩展键栏**（第 1 页）：`ESC SHIF ALT — HOME ↑ END PGUP` / `TAB CTRL DEL / ← ↓ → PGDN`，`SHIF`/`CTRL`/`ALT` 支持单击与长按锁定，80ms 连发、轻触震动与右上角上滑角标（`~`、`:`、`|`、`\`、`?`、`粘贴`）。
- **完整 Shift 组合键编码**：原生 CSI-u `Shift+Enter`（`\x1b[13;2u`）、`Shift+Tab`（`\x1b[Z`）与 `Shift+方向键`。
- **第 2 页独立 IME Composer**：按 Tab 独立保留草稿，中文拼音、语音、滑动输入顺滑跟手。
- **GPU 零重排输入法偏移**：弹出软键盘保持终端画布全屏高度，只上移光标视口，杜绝 Windows ConPTY 滚屏风暴。
- **AI 输入框智能识别与水滴手柄**：Obsidian Cyan 44pt 大热区手柄、交叉翻转、固定节奏边缘自动滚选、软换行智能复制、链接识别与视口文本导出。
- **单指智能 / 双指强制滚动**：自动识别 `yazi`、`lazygit`、`vim`、`agy` 转发滚轮事件，双指随时强制翻看历史；捏合缩放（`50%–200%`）松手后再同步远端 PTY。

### 4. 双端统一、密钥中心与自更新
- **Tactical Obsidian 全暗色界面**（`#0B0E14` / `#11161F` / `#39C5CF`），Android 与 iOS 100% 中英双语实时切换。
- **独立 SSH 私钥管理**：支持导入、粘贴、编辑、删除与 `known_hosts` 清理（`0600` 权限，iOS 排除 iCloud 备份）。
- **多版本应用内更新器**：24h 节流检查 GitHub Releases、聚合最多 6 个版本双语日志、**SHA-256** 校验，校验通过后支持系统安装（Android）或一键唤起 SideStore / AltStore / TrollStore / 分享 `.ipa`（iOS）。

---

## 快速上手

### Android
从 [GitHub Releases](https://github.com/Wishing/WezMobile/releases) 下载 `WezMobile-vX.Y.Z-android-arm64.apk`（`arm64-v8a`）。

### iOS（免 App Store，零成本）
- **SideStore / AltStore**（推荐）：添加源链接 `https://github.com/Wishing/WezMobile/releases/latest/download/altstore-source.json`。
- **TrollStore**：直接从 [GitHub Releases](https://github.com/Wishing/WezMobile/releases) 安装 `WezMobile-vX.Y.Z-ios-arm64-unsigned.ipa`。
- **Xcode 自编译**：克隆仓库后用 `xcodegen` 生成 `ios/WezMobile.xcodeproj`，选择你的免费 Apple ID 签名即可真机运行。

### 远端主机配置
确保远端 Windows / Linux / macOS 已启用 OpenSSH Server（`sshd`）并安装 WezTerm（`wezterm-mux-server`），然后填写 **远程 WezTerm 路径**（*不要双写 `\\`，也不要自己加引号*）：

| 远端系统 / 场景 | 推荐填法 | 说明 |
| :--- | :--- | :--- |
| **已加入系统 `PATH`**（最推荐） | `wezterm` | Windows / Linux / macOS 通用。 |
| **Windows 路径（无空格）** | `C:\Users\Admin\scoop\apps\wezterm\current\wezterm.exe` | 直接写**单个** `\`，不要加引号。 |
| **Windows 路径（含空格）** | `C:\Program Files\WezTerm\wezterm.exe` | 客户端自动加引号；若 `sshd` 默认 Shell 为 `pwsh`，建议加入 `PATH` 或填 `C:\Progra~1\WezTerm\wezterm.exe`。 |
| **Linux / macOS 路径** | `/usr/bin/wezterm` 或 `/home/<user>/.local/bin/wezterm` | 未加入 `PATH` 时写完整路径，不要用 `~`。 |

---

## 发布记录

### 当前版本：`v0.4.11`
- **完整原生 iOS 版发布（与 Android 1:1 交互对齐）**：基于共享 Rust + Metal（`wgpu`）引擎的原生 iOS（`arm64`）WezTerm SSHMUX / 普通 SSH 客户端，完整支持 2×8 Termux 扩展键栏、第 2 页独立 IME Composer 与分 Tab 草稿、GPU 零重排软键盘视口偏移、单/双指智能滚动与捏合缩放、Obsidian Cyan 水滴选择手柄、可复用 SOCKS5/HTTP 代理与 5 跳 SSH Jump、SSH 私钥与 `known_hosts` 管理、`NWPathMonitor` + `muxPing()` 切网探活重连及中英双语实时切换。
- **免费 iOS 侧载分发与应用内自更新**：CI 自动发布未签名 `.ipa`、`.sha256` 与 `altstore-source.json` 源清单（支持 SideStore / AltStore / TrollStore 免 App Store 安装与更新），并内置多版本 GitHub Release 更新检查、SHA-256 校验与一键唤起侧载器。
- **全新中英双语文档**：重塑产品定位与对比说明，补充 Windows 现代 TUI（`yazi`、`neovim`、`lazygit`）与单 VPN 跨网穿透指南及 Android / iOS 快速上手说明。

---

## 从源码构建与 CI

每次推送 `v*` 标签都会通过 [`.github/workflows/release.yml`](.github/workflows/release.yml)（Android）和 [`.github/workflows/ios-ci.yml`](.github/workflows/ios-ci.yml)（iOS）自动构建发布。

- **Android**：需 Android SDK（`37.0`）、NDK `27.3.13750724`、JDK 21、Rust stable、`aarch64-linux-android` 与 `cargo-ndk`：
  ```bash
  cd android && ./gradlew :app:testDebugUnitTest :app:assembleRelease
  ```
- **iOS**：需 macOS、Xcode 16+、XcodeGen、Rust stable 与 `aarch64-apple-ios`：
  ```bash
  bash ios/Scripts/run-swift-logic-tests.sh
  bash ios/Scripts/build-rust-ios.sh
  xcodegen generate --spec ios/project.yml --project ios
  bash ios/Scripts/package-unsigned-ipa.sh
  ```

---

## 致谢

- **[wezterm/wezterm](https://github.com/wezterm/wezterm)** —— 提供了优秀的终端模型、字体整形、渲染栈与二进制 Mux 协议。
- **[wyyyz1937365497/WezTerm_Android](https://github.com/wyyyz1937365497/WezTerm_Android)** —— 为 Android 原生 Rust/`wgpu` 渲染管线与 SSHMUX 客户端架构打下了早期基础与灵感来源。
- **[termux/termux-app](https://github.com/termux/termux-app)** —— 移动端终端输入法与 Extra Keys 交互设计的灵感来源。

---

## 开源协议、品牌声明与官方渠道

- **源码开源协议**：**[GNU General Public License v3.0（GPL-3.0）](LICENSE)**。
- **品牌与上架声明**：**WezMobile** 名称、应用图标/Logo 以及包名标识（`com.wishing.wezmobile`）保留全部权利（All Rights Reserved），详见 [`TRADEMARK.md`](TRADEMARK.md)。
- **官方发布渠道**：目前仅通过 [GitHub Releases](https://github.com/Wishing/WezMobile/releases) 发布。
- **第三方组件**：WezTerm 相关组件遵循 MIT 协议；内置字体继续遵循 [`android/app/src/main/assets/licenses/`](android/app/src/main/assets/licenses/) 中的各自许可（SIL OFL 1.1 / Apache-2.0）。
