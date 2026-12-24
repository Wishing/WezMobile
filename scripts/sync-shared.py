#!/usr/bin/env python3
"""Generate and validate all cross-platform shared resources from shared/.

Sources:
  shared/i18n/strings.json   -> Android strings.xml + iOS Localizable.strings
  shared/theme/tokens.json   -> Android colors.xml + GeneratedThemeTokens.kt + iOS GeneratedThemeTokens.swift
  shared/app.json            -> GeneratedSharedConfig.kt + GeneratedSharedConfig.swift + ios/project.yml
  shared/assets/app-icon.png -> iOS AppIcon-1024.png + Android wezterm_icon.png
  shared/licenses/*.txt      -> Android assets/licenses/*.txt

Usage:
  python3 scripts/sync-shared.py          # Generate/sync all native resources
  python3 scripts/sync-shared.py --check  # Verify parity, placeholders, drift, and iOS key usage
"""

import argparse
import hashlib
import json
import pathlib
import re
import shutil
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent

# --- Source paths ---
I18N_JSON = ROOT / "shared" / "i18n" / "strings.json"
THEME_JSON = ROOT / "shared" / "theme" / "tokens.json"
APP_JSON = ROOT / "shared" / "app.json"
ICON_SRC = ROOT / "shared" / "assets" / "app-icon.png"
LICENSES_SRC_DIR = ROOT / "shared" / "licenses"

# --- Generated / target paths ---
ANDROID_STRINGS_EN = ROOT / "android" / "app" / "src" / "main" / "res" / "values" / "strings.xml"
ANDROID_STRINGS_ZH = ROOT / "android" / "app" / "src" / "main" / "res" / "values-zh-rCN" / "strings.xml"
IOS_STRINGS_EN = ROOT / "ios" / "WezMobile" / "en.lproj" / "Localizable.strings"
IOS_STRINGS_ZH = ROOT / "ios" / "WezMobile" / "zh-Hans.lproj" / "Localizable.strings"
IOS_SWIFT_DIR = ROOT / "ios" / "WezMobile"

ANDROID_COLORS_XML = ROOT / "android" / "app" / "src" / "main" / "res" / "values" / "colors.xml"
ANDROID_THEME_KT = ROOT / "android" / "app" / "src" / "main" / "java" / "com" / "wishing" / "wezmobile" / "GeneratedThemeTokens.kt"
IOS_THEME_SWIFT = ROOT / "ios" / "WezMobile" / "GeneratedThemeTokens.swift"

ANDROID_CONFIG_KT = ROOT / "android" / "app" / "src" / "main" / "java" / "com" / "wishing" / "wezmobile" / "GeneratedSharedConfig.kt"
IOS_CONFIG_SWIFT = ROOT / "ios" / "WezMobile" / "GeneratedSharedConfig.swift"
IOS_PROJECT_YML = ROOT / "ios" / "project.yml"

ANDROID_ICON_DST = ROOT / "android" / "app" / "src" / "main" / "res" / "drawable-nodpi" / "wezterm_icon.png"
IOS_ICON_DST = ROOT / "ios" / "WezMobile" / "Assets.xcassets" / "AppIcon.appiconset" / "AppIcon-1024.png"
ANDROID_LICENSES_DIR = ROOT / "android" / "app" / "src" / "main" / "assets" / "licenses"

PLACEHOLDER_RE = re.compile(r"\{([sd])(\d+)\}")


def sha256_file(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def camel_to_upper_snake(name: str) -> str:
    return re.sub(r"([a-z0-9])([A-Z])", r"\1_\2", name).upper()


# =============================================================================
# 1. i18n
# =============================================================================

def extract_placeholders(text: str) -> list[str]:
    return sorted(set(PLACEHOLDER_RE.findall(text)))


def validate_i18n(data: dict) -> list[str]:
    errors: list[str] = []
    for key, entry in data.items():
        if not isinstance(entry, dict):
            errors.append(f"{key}: entry must be an object")
            continue
        platform = entry.get("platform")
        if platform is not None and platform not in ("android", "ios"):
            errors.append(f"{key}: invalid platform '{platform}' (expected 'android' or 'ios')")
        translatable = entry.get("translatable", True)
        en = entry.get("en")
        if not isinstance(en, str):
            errors.append(f"{key}: missing 'en' string")
            continue
        if translatable:
            zh = entry.get("zh-CN")
            if not isinstance(zh, str) or zh == "":
                errors.append(f"{key}: missing non-empty 'zh-CN' string")
                continue
            if extract_placeholders(en) != extract_placeholders(zh):
                errors.append(
                    f"{key}: placeholder mismatch EN={extract_placeholders(en)} vs zh-CN={extract_placeholders(zh)}"
                )
    return errors


def to_android_xml_value(text: str) -> str:
    has_placeholder = bool(PLACEHOLDER_RE.search(text))
    s = text.replace("\\", "\\\\")
    s = s.replace("\n", "\\n").replace("\t", "\\t")
    s = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    s = s.replace("'", "\\'").replace('"', '\\"')
    if has_placeholder:
        s = s.replace("%", "%%")
    s = PLACEHOLDER_RE.sub(lambda m: f"%{m.group(2)}${m.group(1)}", s)
    return s


def to_ios_strings_value(text: str) -> str:
    has_placeholder = bool(PLACEHOLDER_RE.search(text))
    s = text.replace("\\", "\\\\")
    s = s.replace("\n", "\\n").replace("\t", "\\t")
    s = s.replace('"', '\\"')
    if has_placeholder:
        s = s.replace("%", "%%")
    s = PLACEHOLDER_RE.sub(lambda m: f"%{m.group(2)}${'@' if m.group(1) == 's' else 'd'}", s)
    return s


def render_android_strings_xml(data: dict, lang: str) -> str:
    lines = [
        '<?xml version="1.0" encoding="utf-8"?>',
        "<!-- DO NOT EDIT: generated from shared/i18n/strings.json by scripts/sync-shared.py -->",
        "<resources>",
    ]
    for key, entry in data.items():
        if entry.get("platform") == "ios":
            continue
        translatable = entry.get("translatable", True)
        if lang == "zh-CN" and not translatable:
            continue
        raw = entry["en"] if lang == "en" else entry["zh-CN"]
        val = to_android_xml_value(raw)
        attr = ' translatable="false"' if (lang == "en" and not translatable) else ""
        lines.append(f'    <string name="{key}"{attr}>{val}</string>')
    lines.append("</resources>")
    lines.append("")
    return "\n".join(lines)


def render_ios_strings(data: dict, lang: str) -> str:
    lines = [
        "/* DO NOT EDIT: generated from shared/i18n/strings.json by scripts/sync-shared.py */",
        "",
    ]
    for key, entry in data.items():
        if entry.get("platform") == "android":
            continue
        translatable = entry.get("translatable", True)
        raw = entry["en"] if (lang == "en" or not translatable) else entry["zh-CN"]
        val = to_ios_strings_value(raw)
        lines.append(f'"{key}" = "{val}";')
    lines.append("")
    return "\n".join(lines)


def expected_placeholder_count(text: str) -> int:
    # Count both {s1}/{d1} and raw printf-style %2$.1f placeholders (ignoring %%).
    normalized = text.replace("%%", "")
    indices = {int(n) for _, n in PLACEHOLDER_RE.findall(normalized)}
    for m in re.finditer(r"%(\d+)\$[.0-9]*[@sdf]", normalized):
        indices.add(int(m.group(1)))
    return len(indices)


def count_call_args_after_key(text: str, start_idx: int) -> int:
    depth = 0
    in_str = False
    escaped = False
    args = 0
    has_non_ws = False
    i = start_idx
    while i < len(text):
        ch = text[i]
        if in_str:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_str = False
            has_non_ws = True
        else:
            if ch == '"':
                in_str = True
                has_non_ws = True
            elif ch in "([{":
                depth += 1
                has_non_ws = True
            elif ch in ")]}":
                if depth == 0:
                    if has_non_ws:
                        args += 1
                    return args
                depth -= 1
            elif ch == "," and depth == 0:
                args += 1
                has_non_ws = False
            elif not ch.isspace():
                has_non_ws = True
        i += 1
    return args


def check_ios_key_usage(data: dict) -> list[str]:
    ios_keys = {k for k, v in data.items() if v.get("platform") != "android"}
    missing: list[str] = []
    for swift_file in sorted(IOS_SWIFT_DIR.rglob("*.swift")):
        text = swift_file.read_text(encoding="utf-8")
        for m in re.finditer(r'L10n\.(?:tr|trSync)\(\s*"([^"]+)"', text):
            key = m.group(1)
            if key not in ios_keys:
                missing.append(f"{swift_file.relative_to(ROOT)}: unknown or android-only key '{key}'")
                continue
            expected = expected_placeholder_count(data[key]["en"])
            after_key = text[m.end():].lstrip()
            if after_key.startswith(","):
                actual = count_call_args_after_key(after_key, 1)
            else:
                actual = 0
            if actual != expected:
                missing.append(
                    f"{swift_file.relative_to(ROOT)}: key '{key}' expects {expected} format arg(s), got {actual}"
                )
    return missing


# =============================================================================
# 2. Theme Tokens
# =============================================================================

def parse_argb(hex_str: str) -> tuple[str, str]:
    s = hex_str.lstrip("#").upper()
    if len(s) != 8 or not re.fullmatch(r"[0-9A-F]{8}", s):
        raise ValueError(f"Expected #AARRGGBB hex color, got '{hex_str}'")
    return s[:2], s[2:]


def render_android_colors_xml(theme: dict) -> str:
    lines = [
        '<?xml version="1.0" encoding="utf-8"?>',
        "<!-- DO NOT EDIT: generated from shared/theme/tokens.json by scripts/sync-shared.py -->",
        "<resources>",
    ]
    for _, spec in theme["colors"].items():
        xml_name = spec.get("androidXml")
        if xml_name:
            lines.append(f'    <color name="{xml_name}">{spec["hex"]}</color>')
    legacy = theme.get("legacyAndroidXmlAliases", {})
    if legacy:
        lines.append("")
        lines.append("    <!-- Legacy aliases kept for compatibility -->")
        for name, hex_val in legacy.items():
            lines.append(f'    <color name="{name}">{hex_val}</color>')
    lines.append("</resources>")
    lines.append("")
    return "\n".join(lines)


def render_android_theme_kt(theme: dict) -> str:
    lines = [
        "// DO NOT EDIT: generated from shared/theme/tokens.json by scripts/sync-shared.py",
        "package com.wishing.wezmobile",
        "",
        "internal object SharedThemeTokens {",
    ]
    for name, spec in theme["colors"].items():
        aa, rrggbb = parse_argb(spec["hex"])
        const_name = camel_to_upper_snake(name)
        val = int(aa + rrggbb, 16)
        if val > 0x7FFFFFFF:
            lines.append(f"    const val {const_name} = 0x{aa}{rrggbb}.toInt()")
        else:
            lines.append(f"    const val {const_name} = 0x{aa}{rrggbb}")
    lines.append("")
    dims = theme["dimensions"]
    for name, value in dims.items():
        const_name = camel_to_upper_snake(name)
        lines.append(f"    const val {const_name} = {float(value):.1f}f")
    layout = theme.get("layout", {})
    if layout:
        lines.append("")
        for name, value in layout.items():
            const_name = camel_to_upper_snake(name)
            lines.append(f"    const val {const_name} = {int(value)}")
    lines.append("}")
    lines.append("")
    return "\n".join(lines)


def render_ios_theme_swift(theme: dict) -> str:
    lines = [
        "// DO NOT EDIT: generated from shared/theme/tokens.json by scripts/sync-shared.py",
        "import SwiftUI",
        "import UIKit",
        "",
        "enum SharedThemeTokens {",
        "    // MARK: - SwiftUI Colors",
    ]
    for name, spec in theme["colors"].items():
        aa, rrggbb = parse_argb(spec["hex"])
        if aa == "FF":
            lines.append(f"    static let {name} = Color(hex: 0x{rrggbb})")
        else:
            lines.append(f"    static let {name} = Color(hex: 0x{rrggbb}, alpha: Double(0x{aa}) / 255.0)")
    lines.append("")
    lines.append("    // MARK: - UIColors")
    for name, spec in theme["colors"].items():
        ui_name = "ui" + name[0].upper() + name[1:]
        aa, rrggbb = parse_argb(spec["hex"])
        if aa == "FF":
            lines.append(f"    static let {ui_name} = UIColor(hex: 0x{rrggbb})")
        else:
            lines.append(f"    static let {ui_name} = UIColor(hex: 0x{rrggbb}, alpha: CGFloat(0x{aa}) / 255.0)")
    lines.append("")
    lines.append("    // MARK: - Dimensions")
    for name, value in theme["dimensions"].items():
        lines.append(f"    static let {name}: CGFloat = {float(value):.1f}")
    layout = theme.get("layout", {})
    if layout:
        lines.append("")
        lines.append("    // MARK: - Layout")
        for name, value in layout.items():
            lines.append(f"    static let {name}: Int = {int(value)}")
    lines.extend([
        "}",
        "",
        "private extension Color {",
        "    init(hex: UInt32, alpha: Double = 1.0) {",
        "        let r = Double((hex >> 16) & 0xFF) / 255.0",
        "        let g = Double((hex >> 8) & 0xFF) / 255.0",
        "        let b = Double(hex & 0xFF) / 255.0",
        "        self.init(.sRGB, red: r, green: g, blue: b, opacity: alpha)",
        "    }",
        "}",
        "",
        "private extension UIColor {",
        "    convenience init(hex: UInt32, alpha: CGFloat = 1.0) {",
        "        let r = CGFloat((hex >> 16) & 0xFF) / 255.0",
        "        let g = CGFloat((hex >> 8) & 0xFF) / 255.0",
        "        let b = CGFloat(hex & 0xFF) / 255.0",
        "        self.init(red: r, green: g, blue: b, alpha: alpha)",
        "    }",
        "}",
        "",
    ])
    return "\n".join(lines)


# =============================================================================
# 3. App Config & Zoom Constants
# =============================================================================

def render_android_config_kt(app: dict) -> str:
    repo = app["githubRepo"]
    per_page = int(app["releasesPerPage"])
    zoom = app["terminalZoom"]
    return "\n".join([
        "// DO NOT EDIT: generated from shared/app.json by scripts/sync-shared.py",
        "package com.wishing.wezmobile",
        "",
        "internal object SharedAppConfig {",
        f'    const val APP_NAME = "{app["name"]}"',
        f'    const val DEVELOPER = "{app["developer"]}"',
        f'    const val BUNDLE_ID = "{app["bundleId"]}"',
        f'    const val VERSION_NAME = "{app["version"]}"',
        f'    const val VERSION_CODE = {int(app["build"])}',
        f'    const val GITHUB_REPO = "{repo}"',
        f'    const val GITHUB_REPO_URL = "https://github.com/{repo}"',
        f'    const val RELEASES_PER_PAGE = {per_page}',
        f'    const val RELEASES_LIST_API = "https://api.github.com/repos/{repo}/releases?per_page={per_page}"',
        f'    const val RELEASES_PAGE_URL = "https://github.com/{repo}/releases"',
        f'    const val LATEST_RELEASE_API = "https://api.github.com/repos/{repo}/releases/latest"',
        f'    const val USER_AGENT = "{app["name"]}"',
        "",
        f'    const val ZOOM_MIN_PERCENT = {int(zoom["minPercent"])}',
        f'    const val ZOOM_MAX_PERCENT = {int(zoom["maxPercent"])}',
        f'    const val ZOOM_STEP_PERCENT = {int(zoom["stepPercent"])}',
        f'    const val ZOOM_DEFAULT_PERCENT = {int(zoom["defaultPercent"])}',
        f'    const val ZOOM_BASE_CELL_WIDTH = {float(zoom["baseCellWidth"]):.1f}f',
        f'    const val ZOOM_BASE_CELL_HEIGHT = {float(zoom["baseCellHeight"]):.1f}f',
        f'    const val ZOOM_MIN_DENSITY_DPI = {int(zoom["minDensityDpi"])}',
        f'    const val ZOOM_BASE_DENSITY_DPI = {float(zoom["baseDensityDpi"]):.1f}f',
        "}",
        "",
    ])


def render_ios_config_swift(app: dict) -> str:
    repo = app["githubRepo"]
    per_page = int(app["releasesPerPage"])
    zoom = app["terminalZoom"]
    return "\n".join([
        "// DO NOT EDIT: generated from shared/app.json by scripts/sync-shared.py",
        "import Foundation",
        "",
        "enum SharedAppConfig {",
        f'    static let appName = "{app["name"]}"',
        f'    static let developer = "{app["developer"]}"',
        f'    static let bundleId = "{app["bundleId"]}"',
        f'    static let versionName = "{app["version"]}"',
        f'    static let versionCode = {int(app["build"])}',
        f'    static let githubRepo = "{repo}"',
        f'    static let githubRepoURL = "https://github.com/{repo}"',
        f'    static let releasesPerPage = {per_page}',
        f'    static let releasesListAPI = "https://api.github.com/repos/{repo}/releases?per_page={per_page}"',
        f'    static let releasesPageURL = "https://github.com/{repo}/releases"',
        f'    static let latestReleaseAPI = "https://api.github.com/repos/{repo}/releases/latest"',
        f'    static let altStoreSourceURL = "https://github.com/{repo}/releases/latest/download/altstore-source.json"',
        f'    static let userAgent = "{app["name"]}"',
        "",
        f'    static let zoomMinPercent = {int(zoom["minPercent"])}',
        f'    static let zoomMaxPercent = {int(zoom["maxPercent"])}',
        f'    static let zoomStepPercent = {int(zoom["stepPercent"])}',
        f'    static let zoomDefaultPercent = {int(zoom["defaultPercent"])}',
        f'    static let zoomBaseCellWidth: Float = {float(zoom["baseCellWidth"]):.1f}',
        f'    static let zoomBaseCellHeight: Float = {float(zoom["baseCellHeight"]):.1f}',
        f'    static let zoomMinDensityDpi: Float = {float(zoom["minDensityDpi"]):.1f}',
        f'    static let zoomBaseDensityDpi: Float = {float(zoom["baseDensityDpi"]):.1f}',
        "}",
        "",
    ])


def sync_ios_project_yml(content: str, app: dict) -> str:
    replacements = [
        (r'(PRODUCT_BUNDLE_IDENTIFIER:\s*)[^\s]+', rf'\g<1>{app["bundleId"]}'),
        (r'(MARKETING_VERSION:\s*)"[^"]*"', rf'\g<1>"{app["version"]}"'),
        (r'(CURRENT_PROJECT_VERSION:\s*)"[^"]*"', rf'\g<1>"{int(app["build"])}"'),
    ]
    updated = content
    for pattern, repl in replacements:
        updated, count = re.subn(pattern, repl, updated, count=1)
        if count != 1:
            raise ValueError(f"Could not find expected field matching {pattern} in ios/project.yml")
    return updated


def main() -> int:
    parser = argparse.ArgumentParser(description="Sync shared resources into Android and iOS targets")
    parser.add_argument("--check", action="store_true", help="Check parity without writing files")
    args = parser.parse_args()

    i18n_data = json.loads(I18N_JSON.read_text(encoding="utf-8"))
    theme_data = json.loads(THEME_JSON.read_text(encoding="utf-8"))
    app_data = json.loads(APP_JSON.read_text(encoding="utf-8"))

    errors = validate_i18n(i18n_data)
    if errors:
        print("i18n validation errors:", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    text_outputs: dict[pathlib.Path, str] = {
        ANDROID_STRINGS_EN: render_android_strings_xml(i18n_data, "en"),
        ANDROID_STRINGS_ZH: render_android_strings_xml(i18n_data, "zh-CN"),
        IOS_STRINGS_EN: render_ios_strings(i18n_data, "en"),
        IOS_STRINGS_ZH: render_ios_strings(i18n_data, "zh-CN"),
        ANDROID_COLORS_XML: render_android_colors_xml(theme_data),
        ANDROID_THEME_KT: render_android_theme_kt(theme_data),
        IOS_THEME_SWIFT: render_ios_theme_swift(theme_data),
        ANDROID_CONFIG_KT: render_android_config_kt(app_data),
        IOS_CONFIG_SWIFT: render_ios_config_swift(app_data),
        IOS_PROJECT_YML: sync_ios_project_yml(IOS_PROJECT_YML.read_text(encoding="utf-8"), app_data),
    }

    binary_copies: list[tuple[pathlib.Path, pathlib.Path]] = [
        (ICON_SRC, ANDROID_ICON_DST),
        (ICON_SRC, IOS_ICON_DST),
    ]
    for lic in sorted(LICENSES_SRC_DIR.glob("*.txt")):
        binary_copies.append((lic, ANDROID_LICENSES_DIR / lic.name))

    if args.check:
        drift: list[str] = []
        for path, expected in text_outputs.items():
            if not path.is_file() or path.read_text(encoding="utf-8") != expected:
                drift.append(str(path.relative_to(ROOT)))
        for src, dst in binary_copies:
            if not dst.is_file() or sha256_file(src) != sha256_file(dst):
                drift.append(str(dst.relative_to(ROOT)))
        usage_errors = check_ios_key_usage(i18n_data)
        if drift:
            print("Generated/synced shared resources are out of sync with shared/:", file=sys.stderr)
            for p in drift:
                print(f"  - {p}", file=sys.stderr)
        if usage_errors:
            print("iOS Swift L10n.tr() key errors:", file=sys.stderr)
            for err in usage_errors:
                print(f"  - {err}", file=sys.stderr)
        if drift or usage_errors:
            return 1
        shared = sum(1 for v in i18n_data.values() if "platform" not in v)
        a_only = sum(1 for v in i18n_data.values() if v.get("platform") == "android")
        i_only = sum(1 for v in i18n_data.values() if v.get("platform") == "ios")
        print(
            f"shared check OK: i18n={len(i18n_data)} (shared={shared}, android={a_only}, ios={i_only}), "
            f"theme={len(theme_data['colors'])} colors, "
            f"app={app_data['version']} ({app_data['build']}), "
            f"binaries={len(binary_copies)}"
        )
        return 0

    for path, content in text_outputs.items():
        if path == IOS_PROJECT_YML and path.is_file() and path.read_text(encoding="utf-8") == content:
            continue
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")
        print(f"Generated {path.relative_to(ROOT)}")

    for src, dst in binary_copies:
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dst)
        print(f"Copied {dst.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
