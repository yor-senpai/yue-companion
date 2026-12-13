#!/usr/bin/env python3
"""Python CI/Local Verification, Build, and GitHub Release Staging Script for Yue."""

from __future__ import annotations

import argparse
import hashlib
import os
import re
import shutil
import subprocess
import sys
import unittest
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def extract_version_name(build_gradle: Path) -> str:
    txt = build_gradle.read_text(encoding="utf-8")
    m = re.search(r'versionName\s*=\s*"([^"]+)"', txt)
    if not m:
        raise RuntimeError(f"Could not find versionName in {build_gradle}")
    return m.group(1)


def validate_android_resources(repo_root: Path) -> dict[str, int]:
    res_dir = repo_root / "app" / "src" / "main" / "res"
    xml_files = sorted(list(res_dir.rglob("*.xml")) + [repo_root / "app" / "src" / "main" / "AndroidManifest.xml"])
    for xml_path in xml_files:
        ET.parse(xml_path)

    assets_dir = repo_root / "app" / "src" / "main" / "assets"
    required_assets = [
        assets_dir / "web" / "index.html",
        assets_dir / "web" / "viewer.bundle.js",
        assets_dir / "web" / "orb.bundle.js",
        assets_dir / "web" / "sample_avatar.vrm",
    ]
    missing = [str(p.relative_to(repo_root)) for p in required_assets if not p.exists()]
    if missing:
        raise RuntimeError(f"Missing required assets: {missing}")

    return {"xml_files_parsed": len(xml_files), "required_assets_ok": len(required_assets)}


def run_python_tests(repo_root: Path) -> None:
    loader = unittest.TestLoader()
    suite = loader.discover(str(repo_root / "python" / "tests"))
    runner = unittest.TextTestRunner(verbosity=2)
    result = runner.run(suite)
    if not result.wasSuccessful():
        raise RuntimeError("Python unit tests failed")


def verify_apk_archive(apk_path: Path, expect_vosk_model: bool = True) -> dict[str, object]:
    if not apk_path.exists():
        raise RuntimeError(f"APK not found: {apk_path}")
    sha256 = hashlib.sha256(apk_path.read_bytes()).hexdigest()
    with zipfile.ZipFile(apk_path, "r") as zf:
        names = set(zf.namelist())
        has_manifest = "AndroidManifest.xml" in names
        has_dex = any(n.startswith("classes") and n.endswith(".dex") for n in names)
        has_vrm = "assets/web/sample_avatar.vrm" in names
        has_vosk = any(n.startswith("assets/vosk-model-yue/") for n in names)
        if not (has_manifest and has_dex and has_vrm):
            raise RuntimeError(
                f"APK missing core entries: manifest={has_manifest}, dex={has_dex}, vrm={has_vrm}"
            )
        if expect_vosk_model and not has_vosk:
            raise RuntimeError("Expected bundled Vosk wake-word model in assets/vosk-model-yue/")
    return {
        "apk_name": apk_path.name,
        "size_bytes": apk_path.stat().st_size,
        "sha256": sha256,
        "has_vosk_model": has_vosk,
        "entry_count": len(names),
    }


def write_github_env(env_map: dict[str, str]) -> None:
    gh_env = os.getenv("GITHUB_ENV")
    if not gh_env:
        return
    with open(gh_env, "a", encoding="utf-8") as fh:
        for k, v in env_map.items():
            fh.write(f"{k}={v}\n")


def run_cmd(cmd: list[str], cwd: Path) -> None:
    print(f"[python-ci] Running: {' '.join(cmd)}")
    subprocess.run(cmd, cwd=str(cwd), check=True)


def main() -> int:
    parser = argparse.ArgumentParser(description="Yue Python CI Checker, Builder & Release Packager")
    parser.add_argument("--check-only", action="store_true", help="Run XML, asset, and Python tests only")
    parser.add_argument("--build-and-stage", action="store_true", help="Run tests, compile release APK via Gradle, verify & stage APK")
    args = parser.parse_args()

    stats = validate_android_resources(ROOT)
    print(f"[python-ci] Android XML & assets verified: {stats}")
    run_python_tests(ROOT)
    print("[python-ci] Python unit tests passed cleanly.")

    if args.check_only and not args.build_and_stage:
        return 0

    gradle_cmd = "./gradlew" if (ROOT / "gradlew").exists() else "gradle"
    run_cmd([gradle_cmd, "testReleaseUnitTest"], ROOT)
    run_cmd([gradle_cmd, "assembleRelease"], ROOT)

    version_name = extract_version_name(ROOT / "app" / "build.gradle.kts")
    built_apk = ROOT / "app" / "build" / "outputs" / "apk" / "release" / "app-release.apk"
    staged_apk = ROOT / f"yue-{version_name}.apk"
    shutil.copy2(built_apk, staged_apk)

    expect_vosk = (ROOT / "app" / "src" / "main" / "assets" / "vosk-model-yue").exists()
    apk_info = verify_apk_archive(staged_apk, expect_vosk_model=expect_vosk)
    print(f"[python-ci] Verified APK: {apk_info}")

    write_github_env(
        {
            "APK_NAME": staged_apk.name,
            "RELEASE_TAG": f"v{version_name}",
            "APK_SHA256": str(apk_info["sha256"]),
        }
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
