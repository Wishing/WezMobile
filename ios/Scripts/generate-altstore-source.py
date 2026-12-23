#!/usr/bin/env python3
"""Generate an AltStore / SideStore v2 source JSON for a WezMobile iOS release."""

import argparse
import datetime
import json
import os
import pathlib
import re


def read_project_field(text: str, pattern: str, default: str) -> str:
    match = re.search(pattern, text)
    return match.group(1) if match else default


def extract_release_notes(readme_path: pathlib.Path, tag: str) -> str:
    if not readme_path.is_file():
        return f"WezMobile {tag}"
    lines = readme_path.read_text(encoding="utf-8").splitlines()
    capturing = False
    out = []
    for line in lines:
        if line.startswith("### ") and f"`{tag}`" in line:
            capturing = True
            continue
        if capturing and (line.startswith("### ") or line.startswith("## ") or line.strip() == "---"):
            break
        if capturing:
            out.append(line.rstrip())
    notes = "\n".join(out).strip()
    return notes if notes else f"WezMobile {tag}"


def main() -> None:
    parser = argparse.ArgumentParser(description="Generate altstore-source.json")
    parser.add_argument("--version-tag", required=True, help="Release tag, e.g. v0.4.10")
    parser.add_argument("--ipa-path", required=True, type=pathlib.Path)
    parser.add_argument("--project-yml", required=True, type=pathlib.Path)
    parser.add_argument("--readme", required=True, type=pathlib.Path)
    parser.add_argument("--output", required=True, type=pathlib.Path)
    parser.add_argument(
        "--repo",
        default=os.environ.get("GITHUB_REPOSITORY", "Wishing/WezMobile"),
        help="GitHub owner/repo slug",
    )
    args = parser.parse_args()

    tag = args.version_tag
    version = tag[1:] if tag.startswith("v") else tag
    project_text = args.project_yml.read_text(encoding="utf-8")
    build_version = read_project_field(
        project_text, r'CURRENT_PROJECT_VERSION:\s*"([^"]+)"', "1"
    )
    min_ios = read_project_field(
        project_text, r'iOS:\s*"([^"]+)"', "16.0"
    )

    ipa_size = args.ipa_path.stat().st_size
    ipa_name = args.ipa_path.name
    now_iso = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    notes = extract_release_notes(args.readme, tag)
    repo = args.repo.strip("/")

    source = {
        "name": "WezMobile",
        "identifier": "com.wishing.wezmobile.source",
        "subtitle": "Open-source WezTerm mobile client (SSH & SSHMUX)",
        "sourceURL": f"https://github.com/{repo}/releases/latest/download/altstore-source.json",
        "website": f"https://github.com/{repo}",
        "tintColor": "#39C5CF",
        "apps": [
            {
                "name": "WezMobile",
                "bundleIdentifier": "com.wishing.wezmobile",
                "developerName": "Wishing",
                "subtitle": "Mobile WezTerm SSH & SSHMUX terminal",
                "localizedDescription": (
                    "WezMobile is a mobile SSH and WezTerm SSHMUX terminal powered by "
                    "WezTerm's Rust core and Metal GPU rendering."
                ),
                "iconURL": f"https://raw.githubusercontent.com/{repo}/main/ios/WezMobile/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png",
                "tintColor": "#39C5CF",
                "category": "developer",
                "versions": [
                    {
                        "version": version,
                        "buildVersion": build_version,
                        "date": now_iso,
                        "localizedDescription": notes,
                        "downloadURL": f"https://github.com/{repo}/releases/download/{tag}/{ipa_name}",
                        "size": ipa_size,
                        "minOSVersion": min_ios,
                    }
                ],
                "appPermissions": {
                    "entitlements": [],
                    "privacy": {
                        "NSLocalNetworkUsageDescription": (
                            "WezMobile needs local network access to connect to SSH "
                            "and WezTerm multiplexer servers on your LAN."
                        )
                    },
                },
            }
        ],
    }

    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(source, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"Generated {args.output} ({version} build {build_version}, {ipa_size} bytes)")


if __name__ == "__main__":
    main()
