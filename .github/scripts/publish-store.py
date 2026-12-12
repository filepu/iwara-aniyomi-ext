#!/usr/bin/env python3
"""Publish a legacy-style Aniyomi extension store from CI build artifacts.

Layout written into the `repo` branch:
    repo.json        store metadata read by the app
    index.min.json   legacy extension list (what Aniyomi parses)
    apk/<file>.apk   the extension APKs
    icon/<pkg>.png   icons, extracted with aapt when available

Usage: publish-store.py <repo-branch-working-dir>
"""

import glob
import json
import os
import re
import subprocess
import sys
from pathlib import Path
from zipfile import ZipFile

REPO = Path(sys.argv[1] if len(sys.argv) > 1 else ".")
ARTIFACTS = Path(os.environ.get("STORE_APK_ARTIFACTS") or (Path.home() / "apk-artifacts"))

OWNER = os.environ.get("STORE_REPO", "filepu/iwara-aniyomi-ext")
BRANCH = os.environ.get("STORE_BRANCH", "repo")
STORE_NAME = os.environ.get("STORE_NAME", "DSH Extensions")
STORE_SHORT_NAME = os.environ.get("STORE_SHORT_NAME", "DSH")

APK_DIR = REPO / "apk"
ICON_DIR = REPO / "icon"
APK_DIR.mkdir(parents=True, exist_ok=True)
ICON_DIR.mkdir(parents=True, exist_ok=True)

LANG_RE = re.compile(r"aniyomi-([^.]+)")
ICON_RE = re.compile(r"^application-icon-320:'([^']+)'", re.MULTILINE)


def android_sdk() -> Path | None:
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(key)
        if value and Path(value).is_dir():
            return Path(value)
    return None


def build_tool(name: str) -> Path | None:
    sdk = android_sdk()
    if sdk is None:
        return None
    found = sorted(glob.glob(str(sdk / "build-tools" / "*" / name)))
    return Path(found[-1]) if found else None


def signing_fingerprint(apks, apksigner) -> str:
    env = os.environ.get("STORE_SIGNING_FINGERPRINT")
    if env:
        return env
    if apksigner is None or not apks:
        return "NO_SIGNING_KEY"
    try:
        out = subprocess.check_output(
            [str(apksigner), "verify", "--print-certs", str(apks[0])],
            stderr=subprocess.STDOUT,
        ).decode()
    except subprocess.CalledProcessError as e:
        print(out := e.output.decode(), flush=True)
        return "NO_SIGNING_KEY"
    match = re.search(r"certificate SHA-256 digest:\s*([0-9a-fA-F:]+)", out)
    return match.group(1).replace(":", "").lower() if match else "NO_SIGNING_KEY"


def pick_apk(info_file: Path) -> Path | None:
    base = info_file.parent  # .../build
    candidates = sorted(base.glob("outputs/apk/**/*.apk"))
    return candidates[0] if candidates else None


def extract_icon(apk: Path, package_name: str, aapt) -> None:
    if aapt is None:
        return
    try:
        badging = subprocess.check_output(
            [str(aapt), "dump", "badging", str(apk)],
            stderr=subprocess.DEVNULL,
        ).decode(errors="replace")
    except subprocess.CalledProcessError:
        return
    match = ICON_RE.search(badging)
    if not match:
        return
    try:
        with ZipFile(apk) as z, z.open(match.group(1)) as src:
            (ICON_DIR / f"{package_name}.png").write_bytes(src.read())
    except Exception as e:  # icon is cosmetic, never fail the publish
        print(f"icon skipped for {package_name}: {e}", flush=True)


def legacy_lang(apk_name: str, sources) -> str:
    match = LANG_RE.search(apk_name)
    lang = match.group(1) if match else "all"
    if len(sources) == 1:
        source_language = sources[0].get("lang") or ""
        if (
            source_language != lang
            and source_language not in {"all", "other"}
            and lang not in {"all", "other"}
        ):
            lang = source_language
    return lang


def main() -> int:
    aapt = build_tool("aapt")
    apksigner = build_tool("apksigner")
    print(f"aapt={aapt} apksigner={apksigner}", flush=True)

    skip = {p for p in (os.environ.get("STORE_SKIP_PKGS") or "").split(",") if p.strip()}
    entries = []
    copied_apks = []
    for info_file in ARTIFACTS.glob("**/keiyoushi-source-info.json"):
        info = json.loads(info_file.read_text(encoding="utf-8"))
        if info.get("packageName") in skip:
            # Built but kept out of the store: the upstream copy of this package is signed
            # with a different key, so a store update could never install over it.
            print(f"skip {info['packageName']} (STORE_SKIP_PKGS)", flush=True)
            continue
        apk = pick_apk(info_file)
        if apk is None:
            print(f"no apk for {info_file}", flush=True)
            continue
        package_name = info["packageName"]
        apk_name = apk.name.replace("-release.apk", ".apk")
        (APK_DIR / apk_name).write_bytes(apk.read_bytes())
        copied_apks.append(APK_DIR / apk_name)
        sources = info.get("sources") or []
        extract_icon(apk, package_name, aapt)
        entries.append(
            {
                "name": f"Aniyomi: {info['name']}",
                "pkg": package_name,
                "apk": apk_name,
                "lang": legacy_lang(apk_name, sources),
                "code": int(info["versionCode"]),
                "version": info["versionName"],
                "nsfw": 1 if int(info.get("contentWarning") or 0) > 1 else 0,
                "sources": [
                    {
                        "name": source["name"],
                        "lang": source["lang"],
                        "id": str(source["id"]),
                        "baseUrl": source.get("baseUrl") or "",
                    }
                    for source in sources
                ],
            }
        )

    if not entries:
        print("refusing to publish an empty store", flush=True)
        return 1

    entries.sort(key=lambda e: e["pkg"])

    keep_apks = {e["apk"] for e in entries}
    keep_icons = {f"{e['pkg']}.png" for e in entries}
    for directory, keep in ((APK_DIR, keep_apks), (ICON_DIR, keep_icons)):
        for stale in directory.iterdir():
            if stale.name not in keep:
                print(f"removing {stale.relative_to(REPO)}", flush=True)
                stale.unlink()

    (REPO / "index.min.json").write_text(
        json.dumps(entries, ensure_ascii=False, separators=(",", ":")),
        encoding="utf-8",
    )
    (REPO / "index.json").write_text(
        json.dumps(entries, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    (REPO / "repo.json").write_text(
        json.dumps(
            {
                "meta": {
                    "name": STORE_NAME,
                    "shortName": STORE_SHORT_NAME,
                    "website": f"https://github.com/{OWNER}",
                    "signingKeyFingerprint": signing_fingerprint(copied_apks, apksigner),
                }
            },
            ensure_ascii=False,
            indent=2,
        ),
        encoding="utf-8",
    )

    for entry in entries:
        print(f"{entry['pkg']:<58} {entry['version']:<8} {entry['apk']}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
