#!/usr/bin/env python3
"""Generate AGD1 incremental delta patches against recent GitHub Releases for CI."""

from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import Any, Dict, List, Optional

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import agentos_delta as delta  # noqa: E402


def parse_build_info_version_code(build_info_path: Path) -> Optional[int]:
    if not build_info_path.is_file():
        return None
    try:
        for line in build_info_path.read_text(encoding="utf-8", errors="replace").splitlines():
            line = line.strip()
            if not line or "=" not in line:
                continue
            k, v = line.split("=", 1)
            if k.strip().lower() in ("agentos_version_code", "version_code"):
                try:
                    return int(v.strip())
                except ValueError:
                    pass
    except Exception:
        return None
    return None


def list_recent_p0_releases(repo: str, limit: int = 25) -> List[Dict[str, Any]]:
    cmd = [
        "gh", "release", "list",
        "--repo", repo,
        "--limit", str(limit),
        "--json", "tagName,isDraft,publishedAt",
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        print(f"::warning::Failed to list releases for {repo}: {proc.stderr.strip()}", file=sys.stderr)
        return []
    try:
        items = json.loads(proc.stdout)
    except Exception as exc:
        print(f"::warning::Failed to parse gh release list JSON: {exc}", file=sys.stderr)
        return []
    return [
        item for item in items
        if not item.get("isDraft") and str(item.get("tagName", "")).startswith("p0-")
    ]


def download_release_baseline(repo: str, tag: str, dest_dir: Path) -> bool:
    dest_dir.mkdir(parents=True, exist_ok=True)
    cmd = [
        "gh", "release", "download", tag,
        "--repo", repo,
        "-p", "AgentOS.apk",
        "-p", "BUILD_INFO.txt",
        "-D", str(dest_dir),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        cmd_apk = [
            "gh", "release", "download", tag,
            "--repo", repo,
            "-p", "AgentOS.apk",
            "-D", str(dest_dir),
        ]
        proc2 = subprocess.run(cmd_apk, capture_output=True, text=True, check=False)
        if proc2.returncode != 0:
            print(f"::warning::Skipping baseline {tag}: {proc2.stderr.strip()}", file=sys.stderr)
            return False
    return (dest_dir / "AgentOS.apk").is_file()


def format_size(num_bytes: int) -> str:
    if num_bytes < 1024:
        return f"{num_bytes} B"
    kb = num_bytes / 1024.0
    if kb < 1024.0:
        return f"{kb:.1f} KB"
    return f"{kb / 1024.0:.2f} MB"


def build_summary_markdown(to_size: int, patches: List[Dict[str, Any]]) -> str:
    if not patches:
        return ""
    lines = [
        f"- **Guest AgentOS Incremental Deltas (`AGD1`)**: `{len(patches)}` patch(es) generated vs full `AgentOS.apk` (`{format_size(to_size)}`)",
    ]
    for p in patches:
        saved_pct = (1.0 - (p["patchSize"] / to_size)) * 100.0 if to_size > 0 else 0.0
        vc_label = f"vc {p['fromVersionCode']}" if p.get("fromVersionCode") else p["fromTag"]
        lines.append(
            f"  - From `{p['fromTag']}` ({vc_label}, `{p['fromSha256'][:12]}`): "
            f"`{p['patchName']}` — **{format_size(p['patchSize'])}** (saves **{saved_pct:.1f}%**)"
        )
    return "\n".join(lines) + "\n"


def generate_deltas(
    new_apk: Path,
    out_dir: Path,
    repo: str,
    version_code: int,
    version_name: str,
    max_baselines: int = 5,
    max_ratio: float = 0.50,
    apksigner: Optional[str] = None,
) -> Dict[str, Any]:
    out_dir.mkdir(parents=True, exist_ok=True)
    to_sha = delta.sha256_file(new_apk).hex()
    to_size = new_apk.stat().st_size

    patches: List[Dict[str, Any]] = []
    seen_from_shas = {to_sha}

    releases = list_recent_p0_releases(repo) if repo else []
    apksigner_checked = False

    with tempfile.TemporaryDirectory(prefix="agentos-delta-ci-") as tmp_root:
        tmp_path = Path(tmp_root)
        for rel in releases:
            if len(patches) >= max_baselines:
                break
            tag = str(rel.get("tagName", "")).strip()
            if not tag:
                continue
            rel_dir = tmp_path / tag.replace("/", "_")
            if not download_release_baseline(repo, tag, rel_dir):
                shutil.rmtree(rel_dir, ignore_errors=True)
                continue

            base_apk = rel_dir / "AgentOS.apk"
            try:
                from_sha = delta.sha256_file(base_apk).hex()
                from_size = base_apk.stat().st_size
                if from_sha in seen_from_shas:
                    print(f"Skipping baseline {tag}: duplicate or identical SHA-256 ({from_sha[:12]})")
                    continue
                seen_from_shas.add(from_sha)

                patch_name = f"agentos-delta-{from_sha[:12]}-to-{to_sha[:12]}.agdelta"
                patch_path = out_dir / patch_name
                info = delta.create_patch(base_apk, new_apk, patch_path)
                patch_size = int(info["patch_size"])

                if to_size > 0 and patch_size >= int(to_size * max_ratio):
                    print(
                        f"Discarding patch {patch_name}: {patch_size} bytes >= "
                        f"{int(max_ratio * 100)}% of full APK ({to_size} bytes)"
                    )
                    patch_path.unlink(missing_ok=True)
                    continue

                rebuilt = rel_dir / "rebuilt.apk"
                applied = delta.apply_patch(base_apk, patch_path, rebuilt)
                if applied["to_sha256"] != to_sha or int(applied["to_size"]) != to_size:
                    raise ValueError("Rebuilt APK SHA-256/size mismatch after apply_patch")

                if apksigner and not apksigner_checked:
                    sig_proc = subprocess.run(
                        [apksigner, "verify", str(rebuilt)],
                        capture_output=True,
                        text=True,
                        check=False,
                    )
                    if sig_proc.returncode != 0:
                        raise ValueError(f"apksigner verify failed on rebuilt APK: {sig_proc.stderr}")
                    apksigner_checked = True

                from_vc = parse_build_info_version_code(rel_dir / "BUILD_INFO.txt")
                patches.append(
                    {
                        "fromSha256": from_sha,
                        "fromSize": from_size,
                        "fromVersionCode": from_vc,
                        "fromTag": tag,
                        "patchName": patch_name,
                        "patchSize": patch_size,
                        "patchSha256": str(info["patch_sha256"]),
                    }
                )
                saved_pct = (1.0 - patch_size / to_size) * 100.0 if to_size else 0.0
                print(
                    f"Generated & verified {patch_name}: {format_size(patch_size)} "
                    f"(saves {saved_pct:.1f}% vs {format_size(to_size)})"
                )
            except Exception as exc:
                print(f"::warning::Delta generation failed for baseline {tag}: {exc}", file=sys.stderr)
            finally:
                shutil.rmtree(rel_dir, ignore_errors=True)

    manifest: Dict[str, Any] = {
        "format": "AGD1",
        "toSha256": to_sha,
        "toSize": to_size,
        "toVersionCode": version_code,
        "toVersionName": version_name,
        "fullApkName": new_apk.name,
        "fullApkSize": to_size,
        "patches": patches,
    }
    (out_dir / "AGENTOS_DELTA.json").write_text(
        json.dumps(manifest, indent=2, sort_keys=False) + "\n",
        encoding="utf-8",
    )
    summary = build_summary_markdown(to_size, patches)
    (out_dir / "AGENTOS_DELTA_SUMMARY.md").write_text(summary, encoding="utf-8")
    return manifest


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Generate CI delta patches for AgentOS.apk")
    parser.add_argument("--new-apk", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--repo", type=str, default=os.environ.get("GITHUB_REPOSITORY", ""))
    parser.add_argument("--version-code", type=int, required=True)
    parser.add_argument("--version-name", type=str, required=True)
    parser.add_argument("--max-baselines", type=int, default=5)
    parser.add_argument("--max-ratio", type=float, default=0.50)
    parser.add_argument("--apksigner", type=str, default=None)
    args = parser.parse_args(argv)

    generate_deltas(
        new_apk=args.new_apk,
        out_dir=args.out_dir,
        repo=args.repo,
        version_code=args.version_code,
        version_name=args.version_name,
        max_baselines=args.max_baselines,
        max_ratio=args.max_ratio,
        apksigner=args.apksigner,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
