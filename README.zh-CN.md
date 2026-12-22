<div align="center">

# WezMobile

**AI 时代的移动终端，不妥协。**

专为在手机上远程运行 Windows 版 **Claude Code**、**Antigravity CLI（`agy`）**、**Codex**、**OpenCode** 打造的原生 WezTerm SSHMUX 客户端 —— 告别 ConPTY 花屏，告别锁屏断连。

<p>
  <a href="README.md">English</a> | <strong>简体中文</strong>
</p>

<p>
  <a href="https://github.com/Wishing/WezMobile/releases"><img alt="GitHub Release" src="https://img.shields.io/github/v/release/Wishing/WezMobile?style=flat-square&color=39c5cf" /></a>
  <img alt="Platform" src="https://img.shields.io/badge/platform-Android%20arm64--v8a%20%7C%20iOS%20(%E8%A7%84%E5%88%92%E4%B8%AD)-3fb950?style=flat-square" />
  <img alt="Renderer" src="https://img.shields.io/badge/renderer-Rust%20%2B%20wgpu%20(Vulkan%20%2F%20Metal)-orange?style=flat-square" />
  <img alt="Protocol" src="https://img.shields.io/badge/SSHMUX-Codec%2042--45-6c5ce7?style=flat-square" />
  <a href="LICENSE"><img alt="License: GPL-3.0" src="https://img.shields.io/badge/license-GPL--3.0-blue?style=flat-square" /></a>
</p>

</div>

---

## 为什么是 WezMobile？

现代 AI 编程 Agent 已全面演进为重度全屏 TUI：TrueColor 主题、流式 Diff、Nerd Fonts 图标、备用屏幕、滚轮交互以及长达数十分钟的多步骤任务。但在 **Windows** 上，传统手机远程方案很快就会崩溃：

- **裸 SSH（`cmd` / `pwsh`）**：手机息屏或切网立刻丢会话；Windows ConPTY 经常导致重绘花屏、尺寸错乱、按键丢失。
- **Windows 下的 `tmux` / `zellij` / `rmux`**：要么缺少原生支持，要么叠在 MSYS2 / WSL / ConPTY 多层转译之上，Unicode 宽度、颜色与鼠标滚轮残缺不全。
- **WezMobile + `wezterm-mux-server`**：通过 WezTerm 二进制多路复用协议（Codec）直接同步结构化终端状态，在手机端由原生 GPU（`wgpu`）独立渲染 —— 干净、持久、锐利，从根本上解决现代 AI Agent TUI 的移动端体验。

| 能力维度 | 裸 SSH（`cmd` / `pwsh`） | Windows 下的 `tmux` / `zellij` | Termux + 裸 SSH | **WezMobile（`SSHMUX`）** |
| :--- | :---: | :---: | :---: | :---: |
| 会话持久化（锁屏 / Wi-Fi↔5G） | ❌ | ⚠️ 仅限 WSL / MSYS2 | ❌ | ✅ 原生 `wezterm-mux-server` |
| 现代 TUI 完整度（Claude Code / `agy`） | ❌ ConPTY 易花屏 | ⚠️ 多层转译易错位 | ❌ 受限于 ConPTY | ✅ 客户端原生 GPU 渲染 |
| 摆脱 Windows Console / ConPTY | ❌ | ❌ | ❌ | ✅ 二进制 Mux 协议（Codec） |
| 全屏 TUI 滚轮与历史回滚 | ⚠️ 受限 | ⚠️ 配置繁琐 | ⚠️ 基础 | ✅ 单指智能 / 双指强制 + 惯性滚动 |
| 多行 AI 提示词（`Shift+Enter`） | ❌ | ❌ | ⚠️ 需手动调教 | ✅ 原生 CSI-u（`\x1b[13;2u`） |
| 手机竖屏单手体验 | ❌ 桌面优先 | ❌ | ⚠️ 通用定位 | ✅ 专为移动端打磨的黑曜石 UI |

```mermaid
flowchart LR
    Phone["移动端 · WezMobile\n(Termux 风格输入 + Rust / wgpu)"] <-->|"SSH 隧道 +\n二进制 Mux 协议\n(Codec 42–45)"| Host["Windows / Linux / macOS 主机\nwezterm-mux-server\n(Claude Code · agy · Codex · pwsh)"]
```

---

## 核心亮点

### 1. 原生 GPU 渲染与全协议兼容
- **`wgpu` 硬件加速渲染**（Android 使用 Vulkan；已为即将到来的 iOS 版做好 Metal 共享内核准备）。
- 内置 **MesloLGS Nerd Font Mono** 与 **Noto Sans Math** 回退字体，图标、制表符与中文对齐锐利准确。
- 兼容 **SSHMUX Codec `42–45`**，新旧版本 WezTerm 服务端无缝连接。

### 2. 为 AI Agent 打造的 2×8 双刻扩展键栏
- 点击终端任意位置即可唤起系统输入法（`TYPE_NULL`，中文、语音、滑动输入顺滑跟手）。
- 纯黑无边框双页可滑动 **Extra Keys** 工具栏：
  - **第 1 页**：`ESC SHIF ALT — HOME ↑ END PGUP` / `TAB CTRL DEL / ← ↓ → PGDN`，`SHIF`/`CTRL`/`ALT` 支持单击一次生效与长按锁定，方向键 / `DEL` / `PGUP` / `PGDN` 支持 80ms 连发，上滑符号采用硬件风右上角小角标提示（`ESC→~`、`TAB→:`、`—→|`、`HOME→\`、`/→?`、`END→粘贴`）。
  - **完整 Shift 组合键编码**：原生 CSI-u `Shift+Enter`（`\x1b[13;2u`）完美支持 Claude Code / Antigravity CLI 多行换行输入，`Shift+Tab`（`\x1b[Z`）一键切换模式，同时支持 `Shift+方向键`。
  - **第 2 页**（左滑切换）：纯黑单行独立输入框，回车直接发送（留空发送 `\r`）。

### 3. 桌面级触控滚动手感
- **单指智能滚动**：自动识别远端 TUI（`agy`、`vim`、`lazygit`、`htop`）转发滚轮事件，普通终端无缝回退为滚动本地历史记录 —— 零滚动条干扰。
- **双指强制翻历史**：在全屏 TUI 中随时双指滑动回看终端输出历史。
- **原生 `OverScroller` 惯性减速**：逐帧物理惯性曲线，轻触即停，跟手度随终端缩放动态匹配。
- **首次连接手势引导**：60fps 原生 Canvas 动画卡片直观演示，设置页随时可重看。

### 4. Profile-first 多主机与 SSH 私钥中心
- **极简单行 `44dp` 战术顶栏**：左侧 `● ◀ 1/2 ▶ + ×`，右侧 `⚙` 与 `分离` / `+`，把每一寸屏幕留给终端。
- **顶部多主机配置栏**：双行富信息快速切换（`名字` + `[MUX]/[SSH]` 标签 + `user@host:port`），支持行内 `+` 新建、二次确认删除、原地改名不产生重复条目，点击连接自动保存。
- **交互式路径 `?` 说明**：点击「远程 WezTerm 路径」旁的 `?` 徽标即可查看 `PATH`、Windows 反斜杠/空格路径与 Linux/macOS 示例，默认及留空均兜底为 `wezterm`。
- **独立 SSH 私钥管理**：设置页内支持完整的增 / 删 / 改（改名或替换私钥内容时自动同步所有主机配置引用，删除时自动清理失效引用）。

### 5. 为长时间 AI 任务保活
- **轻量静音前台保活**：活跃 SSH / SSHMUX 会话期间自动启用前台保活服务（适配 Android 14/15 `specialUse`），切后台或锁屏不再轻易断连。
- **连接时屏幕常亮**：自动开启 `FLAG_KEEP_SCREEN_ON`，盯 Agent 跑测试或流式输出不用频繁点亮屏幕。

### 6. 开箱即用
- **Tactical Obsidian 全暗色体系**：`#0B0E14` / `#11161F` / `#151B26` 分层、1dp `#232B38` 细线描边、终端青 `#39C5CF` 强调色；浅色系统主题下状态栏时间/信号依然保持清晰白字。
- **中英双语自适应**：界面与弹窗文案 100% 对齐，支持应用内随时切换。
- **应用内自升级**：每日静默检查 GitHub Releases、实时进度条、**SHA-256** 完整性校验，以及限高独立滚动的更新日志弹窗。

---

## 快速上手（2 分钟连上 Windows）

1. **安装 APK**：从 [GitHub Releases](https://github.com/Wishing/WezMobile/releases) 下载 `WezMobile-v0.4.1-android-arm64.apk`（支持 `arm64-v8a`；iOS 版本即将推出）。
2. **准备远端主机**：确保 Windows / Linux / macOS 主机已启用 OpenSSH Server（`sshd`）并安装了 WezTerm（`wezterm-mux-server`）。
3. **导入 SSH 私钥**：在连接弹窗或「设置 → SSH 私钥」中导入或粘贴私钥。
4. **远程 WezTerm 路径**（*不要双写 `\\`，也不要自己加引号*）：

| 远端系统 / 场景 | 推荐填法 | 说明 |
| :--- | :--- | :--- |
| **已加入系统 `PATH`**（最推荐） | `wezterm` | Windows / Linux / macOS 通用（如 Scoop `shims` 已在 `sshd` 的 `PATH` 中）。 |
| **Windows 路径（无空格）** | `C:\Users\Admin\scoop\apps\wezterm\current\wezterm.exe` | 直接写**单个** `\`，不要加引号。 |
| **Windows 路径（含空格）** | `C:\Program Files\WezTerm\wezterm.exe` | 客户端自动加双引号；若 `sshd` 默认 Shell 为 `pwsh`，建议加入 `PATH` 或填 `C:\Progra~1\WezTerm\wezterm.exe`。 |
| **Linux / macOS 路径** | `/usr/bin/wezterm` 或 `/home/<user>/.local/bin/wezterm` | 未加入 `PATH` 时请写完整路径，不要用 `~`。 |

---

## 发布记录与路线图

### 当前版本：`v0.4.1`
- **Tactical Obsidian 全暗色交互体系**：单行 `44dp` 紧凑战术顶栏、统一黑曜石 1dp 描边弹窗、克制的 `↓ 底部` 悬浮胶囊与浅色系统状态栏白字适配。
- **为 AI Agent TUI 定制的 2×8 双刻扩展键栏**：新增 `SHIF`（原生 CSI-u `Shift+Enter` 多行输入与 `Shift+Tab` 切模式）与 `DEL`，上滑符号自带硬件风右上角小角标（`~`、`:`、`|`、`?`、`\`）。
- **桌面级智能滚动与惯性手感**：单指自动区分远端 TUI 滚轮与本地历史、双指强制翻历史、`OverScroller` 惯性减速物理与首次连接动画引导。
- **多主机与 SSH 私钥全流程管理**：支持顶部快速切换/增删多主机配置、交互式远程 WezTerm 路径 `?` 指南，以及设置页独立 SSH 私钥增删改（改名自动同步主机引用）。
- **移动长任务保活与自升级**：活跃会话自动开启静音前台保活与屏幕常亮，支持 GitHub Releases 应用内 SHA-256 校验一键升级；底层共享 Rust 引擎已就绪，iOS 版（Swift + Metal）即将推出。

### 接下来规划
- **iOS 客户端**：基于同一套共享 Rust 核心（`wezmobile-*`）打造的原生 Swift / SwiftUI + Metal 版本。
- **双指捏合缩放字号**：直接在终端视口内实时缩放字体大小。
- **扩展键轻触震动与切网快速重连**：提升盲操手感，进一步缩短 Wi-Fi ↔ 5G 切换恢复时间。

---

## 从源码构建与 CI

每次推送 `v*` 标签都会通过 [`.github/workflows/release.yml`](.github/workflows/release.yml) 自动执行单元测试、正式签名编译 Release APK 并发布至 GitHub Releases。

### Linux / macOS
需要 Android SDK（`37.0`）、NDK `27.3.13750724`、JDK 21、Rust stable、`aarch64-linux-android` 与 `cargo-ndk`：

```bash
cd android && ./gradlew :app:testDebugUnitTest :app:assembleRelease
```

---

## 致谢

感谢以下开源项目为 WezMobile 提供的技术基石与设计灵感：

- **[wezterm/wezterm](https://github.com/wezterm/wezterm)** —— 提供了优秀的终端模型、字体整形、渲染栈与二进制 Mux 协议。
- **[wyyyz1937365497/WezTerm_Android](https://github.com/wyyyz1937365497/WezTerm_Android)** —— 为 Android 原生 Rust/`wgpu` 渲染管线与 SSHMUX 客户端架构打下了早期基础与灵感来源。
- **[termux/termux-app](https://github.com/termux/termux-app)** —— 移动端终端输入法与 Extra Keys 交互设计的灵感来源。

---

## 开源协议、品牌声明与官方渠道

- **源码开源协议**：本项目源码基于 **[GNU General Public License v3.0（GPL-3.0）](LICENSE)** 开源。
- **品牌与上架声明**：**WezMobile** 名称、应用图标/Logo 以及包名标识（`com.wishing.wezmobile`）保留全部权利（All Rights Reserved），不包含在 GPL-3.0 授权范围内；未经书面授权，禁止使用源码编译并以同名、同图标或同包名上架任何应用市场，详见 [`TRADEMARK.md`](TRADEMARK.md)。
- **官方发布渠道**：官方签名版本目前仅通过 [GitHub Releases](https://github.com/Wishing/WezMobile/releases) 发布（未来若上架 Google Play / App Store 等官方商店，将在本仓库 README 中统一公示）；其余渠道出现的同名安装包均非官方发布。
- **第三方组件**：
  - WezTerm 相关组件遵循 MIT 协议。
  - 内置字体（MesloLGS Nerd Font Mono 与 Noto Sans Math）继续遵循各自原始许可（SIL OFL 1.1 / Apache-2.0），详见 [`android/app/src/main/assets/licenses/`](android/app/src/main/assets/licenses/)。
