#!/usr/bin/env python3
"""
Sync SoundTracker's large local binary assets (AI ONNX models, SF2 soundfonts,
and prebuilt libonnxruntime.so) from the latest GitHub Release APK or a local APK.

All 6 binary files stored inside the published Release APK are byte-for-byte
identical to the local workspace build inputs. Gradle automatically invokes this
script via `syncBinaryAssets` whenever any required asset is missing after a
fresh `git clone`.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from typing import Dict, List, Optional, Tuple

DEFAULT_REPO = "cli117/SoundTracker"

# Mapping of (path inside APK zip) -> (relative path inside repository root)
REQUIRED_ASSETS: List[Tuple[str, str]] = [
    (
        "assets/models/htdemucs_ft_vocals_fp16weights.onnx",
        "app/src/main/assets/models/htdemucs_ft_vocals_fp16weights.onnx",
    ),
    (
        "assets/models/inst_hq5_fp16weights.onnx",
        "app/src/main/assets/models/inst_hq5_fp16weights.onnx",
    ),
    (
        "assets/soundfonts/grand_piano.sf2",
        "app/src/main/assets/soundfonts/grand_piano.sf2",
    ),
    (
        "assets/soundfonts/studio_instruments.sf2",
        "app/src/main/assets/soundfonts/studio_instruments.sf2",
    ),
    (
        "lib/arm64-v8a/libonnxruntime.so",
        "app/src/main/jniLibs/arm64-v8a/libonnxruntime.so",
    ),
    (
        "lib/armeabi-v7a/libonnxruntime.so",
        "app/src/main/jniLibs/armeabi-v7a/libonnxruntime.so",
    ),
]


def repo_root() -> Path:
    return Path(__file__).resolve().parent.parent


def find_missing_assets(root: Path, force: bool = False) -> List[Tuple[str, str]]:
    if force:
        return list(REQUIRED_ASSETS)
    missing: List[Tuple[str, str]] = []
    for apk_entry, rel_path in REQUIRED_ASSETS:
        dst = root / rel_path
        if not dst.is_file() or dst.stat().st_size <= 0:
            missing.append((apk_entry, rel_path))
    return missing


def fetch_text(url: str, timeout: int = 20) -> str:
    curl_bin = shutil.which("curl")
    if curl_bin:
        res = subprocess.run(
            [curl_bin, "-fsSL", "--connect-timeout", "15", "--max-time", str(timeout), url],
            capture_output=True,
            text=True,
        )
        if res.returncode == 0 and res.stdout:
            return res.stdout
    req = urllib.request.Request(url, headers={"User-Agent": "SoundTracker-AssetSync/1.0"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read().decode("utf-8")


def resolve_release_apk(repo: str, tag: Optional[str]) -> Tuple[str, Optional[str], str]:
    """Return (download_url, expected_sha256_or_none, release_label)."""
    if tag:
        manifest_url = f"https://github.com/{repo}/releases/download/{tag}/update-manifest.json"
        api_url = f"https://api.github.com/repos/{repo}/releases/tags/{tag}"
    else:
        manifest_url = f"https://github.com/{repo}/releases/latest/download/update-manifest.json"
        api_url = f"https://api.github.com/repos/{repo}/releases/latest"

    # 1. Prefer update-manifest.json (direct release download, avoids GitHub API rate limits)
    try:
        manifest = json.loads(fetch_text(manifest_url, timeout=25))
        apk = manifest.get("apk") or {}
        apk_url = apk.get("url")
        if apk_url:
            label = manifest.get("tagName") or tag or "latest"
            return apk_url, apk.get("sha256"), label
    except Exception as exc:
        print(f"[sync_binary_assets] update-manifest.json lookup skipped ({exc}), trying GitHub API...")

    # 2. Fallback to GitHub Releases API
    try:
        release = json.loads(fetch_text(api_url, timeout=25))
        label = release.get("tag_name") or tag or "latest"
        for asset in release.get("assets", []):
            name = asset.get("name", "")
            dl_url = asset.get("browser_download_url", "")
            if name.endswith(".apk") and dl_url:
                return dl_url, None, label
    except Exception as exc:
        raise RuntimeError(
            f"Could not resolve release APK from GitHub ({repo}, tag={tag or 'latest'}): {exc}"
        ) from exc

    raise RuntimeError(f"No .apk asset found in GitHub release ({repo}, tag={tag or 'latest'}).")


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def download_file(url: str, dest: Path) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    curl_bin = shutil.which("curl")
    if curl_bin:
        cmd = [
            curl_bin,
            "-fL",
            "--retry",
            "3",
            "--retry-delay",
            "2",
            "--connect-timeout",
            "20",
            "-o",
            str(dest),
            url,
        ]
        if sys.stderr.isatty():
            cmd.insert(1, "--progress-bar")
        else:
            cmd.insert(1, "-sS")
        res = subprocess.run(cmd)
        if res.returncode == 0 and dest.is_file() and dest.stat().st_size > 0:
            return
        raise RuntimeError(f"curl failed with exit code {res.returncode} while downloading {url}")

    req = urllib.request.Request(url, headers={"User-Agent": "SoundTracker-AssetSync/1.0"})
    with urllib.request.urlopen(req, timeout=60) as resp, dest.open("wb") as out:
        shutil.copyfileobj(resp, out, length=1024 * 1024)


def extract_assets_from_apk(
    apk_path: Path,
    root: Path,
    targets: List[Tuple[str, str]],
) -> Dict[str, int]:
    extracted: Dict[str, int] = {}
    with zipfile.ZipFile(apk_path, "r") as zf:
        available = set(zf.namelist())
        missing_in_apk = [apk_entry for apk_entry, _ in targets if apk_entry not in available]
        if missing_in_apk:
            raise RuntimeError(
                "Source APK is missing expected binary assets:\n  - "
                + "\n  - ".join(missing_in_apk)
                + "\nEnsure you are syncing from a Release APK that includes all current assets (v1.2.3+)."
            )

        for apk_entry, rel_path in targets:
            dst = root / rel_path
            dst.parent.mkdir(parents=True, exist_ok=True)
            tmp_fd, tmp_name = tempfile.mkstemp(
                prefix=f".{dst.name}.", suffix=".tmp", dir=str(dst.parent)
            )
            tmp_path = Path(tmp_name)
            try:
                with os.fdopen(tmp_fd, "wb") as out_f, zf.open(apk_entry, "r") as in_f:
                    shutil.copyfileobj(in_f, out_f, length=1024 * 1024)
                os.replace(tmp_path, dst)
                size = dst.stat().st_size
                extracted[rel_path] = size
                print(f"[sync_binary_assets] Restored {rel_path} ({size / (1024 * 1024):.2f} MiB)")
            except BaseException:
                if tmp_path.exists():
                    tmp_path.unlink(missing_ok=True)
                raise
    return extracted


def main() -> int:
    parser = argparse.ArgumentParser(description="Sync SoundTracker local binary build assets.")
    parser.add_argument("--root", type=Path, default=repo_root(), help="Repository root directory")
    parser.add_argument("--repo", default=DEFAULT_REPO, help="GitHub repo (owner/name)")
    parser.add_argument("--tag", default=None, help="Specific release tag (default: latest)")
    parser.add_argument("--url", default=None, help="Direct APK download URL override")
    parser.add_argument("--apk", type=Path, default=None, help="Extract from a local APK file")
    parser.add_argument("--force", action="store_true", help="Re-extract all 6 binary assets")
    parser.add_argument("--check", action="store_true", help="Only check whether all 6 assets exist")
    parser.add_argument("--keep-apk", action="store_true", help="Keep downloaded temporary APK")
    args = parser.parse_args()

    root = args.root.resolve()
    missing = find_missing_assets(root, force=args.force)

    if args.check:
        if not missing:
            print(f"[sync_binary_assets] OK: all {len(REQUIRED_ASSETS)} binary assets present.")
            return 0
        print("[sync_binary_assets] Missing binary assets:")
        for _, rel_path in missing:
            print(f"  - {rel_path}")
        return 1

    if not missing:
        print(f"[sync_binary_assets] All {len(REQUIRED_ASSETS)} binary assets already present.")
        return 0

    print(
        f"[sync_binary_assets] {len(missing)}/{len(REQUIRED_ASSETS)} binary asset(s) missing; "
        "restoring automatically..."
    )

    if args.apk is not None:
        apk_path = args.apk.resolve()
        if not apk_path.is_file():
            print(f"[sync_binary_assets] Error: APK not found at {apk_path}", file=sys.stderr)
            return 2
        print(f"[sync_binary_assets] Extracting from local APK: {apk_path}")
        extract_assets_from_apk(apk_path, root, missing)
        return 0

    if args.url:
        apk_url, expected_sha, label = args.url, None, "custom-url"
    else:
        apk_url, expected_sha, label = resolve_release_apk(args.repo, args.tag)

    tmp_dir = root / "build" / "tmp_asset_sync"
    tmp_dir.mkdir(parents=True, exist_ok=True)
    tmp_apk = tmp_dir / f"SoundTracker-{label}.apk"

    try:
        print(f"[sync_binary_assets] Downloading Release APK ({label}): {apk_url}")
        download_file(apk_url, tmp_apk)
        if expected_sha:
            actual_sha = sha256_file(tmp_apk)
            if actual_sha.lower() != expected_sha.lower():
                raise RuntimeError(
                    f"SHA-256 mismatch for downloaded APK: expected {expected_sha}, got {actual_sha}"
                )
            print(f"[sync_binary_assets] Verified APK SHA-256 ({actual_sha[:16]}...)")
        extract_assets_from_apk(tmp_apk, root, missing)
    finally:
        if not args.keep_apk and tmp_apk.exists():
            tmp_apk.unlink(missing_ok=True)
            try:
                tmp_dir.rmdir()
            except OSError:
                pass

    print("[sync_binary_assets] Done.")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as exc:
        print(f"[sync_binary_assets] Error: {exc}", file=sys.stderr)
        sys.exit(1)
