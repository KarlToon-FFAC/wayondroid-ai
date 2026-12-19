#!/usr/bin/env python3
"""AGD1 binary delta patch generator, applier, and verifier for AgentOS.apk.

Patch format (AGD1, big-endian):
  Header (88 bytes):
    - magic:       4 bytes  b"AGD1"
    - version:     uint32   1
    - from_size:   uint64   exact byte length of baseline file
    - to_size:     uint64   exact byte length of target file
    - from_sha256: 32 bytes raw SHA-256 of baseline file
    - to_sha256:   32 bytes raw SHA-256 of target file
  Payload (GZIP stream to EOF):
    Sequence of instructions:
      - OP_END    (0x00)
      - OP_COPY   (0x01) + src_offset (uint64) + length (uint64)
      - OP_INSERT (0x02) + length (uint32) + literal bytes
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import os
import struct
import sys
import zipfile
from pathlib import Path
from typing import Dict, List, Optional, Tuple

MAGIC = b"AGD1"
VERSION = 1
HEADER_STRUCT = struct.Struct(">4sIQQ32s32s")
HEADER_SIZE = HEADER_STRUCT.size  # 88 bytes

OP_END = 0
OP_COPY = 1
OP_INSERT = 2

COPY_STRUCT = struct.Struct(">BQQ")
INSERT_HEADER_STRUCT = struct.Struct(">BI")

IO_CHUNK_SIZE = 64 * 1024
MAX_INSERT_CHUNK = 4 * 1024 * 1024  # split very large inserts into 4 MiB ops


def sha256_file(path: Path) -> bytes:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(IO_CHUNK_SIZE)
            if not chunk:
                break
            h.update(chunk)
    return h.digest()


def _build_zip_hint_map(
    src_path: Path, tgt_path: Path
) -> List[Tuple[int, int, int]]:
    """Return sorted list of (tgt_start, tgt_end, src_hint_offset) for matching ZIP entries."""
    hints: List[Tuple[int, int, int]] = []
    try:
        with zipfile.ZipFile(src_path, "r") as zsrc, zipfile.ZipFile(tgt_path, "r") as ztgt:
            by_crc_size: Dict[Tuple[int, int], int] = {}
            by_name_crc: Dict[Tuple[str, int, int], int] = {}
            for info in zsrc.infolist():
                if info.compress_size < 1024:
                    continue
                by_name_crc[(info.filename, info.CRC, info.compress_size)] = info.header_offset
                by_crc_size.setdefault((info.CRC, info.compress_size), info.header_offset)
            for info in ztgt.infolist():
                if info.compress_size < 1024:
                    continue
                src_off = by_name_crc.get((info.filename, info.CRC, info.compress_size))
                if src_off is None:
                    src_off = by_crc_size.get((info.CRC, info.compress_size))
                if src_off is not None:
                    tgt_start = info.header_offset
                    tgt_end = tgt_start + 30 + len(info.filename.encode("utf-8")) + info.compress_size
                    hints.append((tgt_start, tgt_end, src_off))
    except Exception:
        return []
    hints.sort(key=lambda x: x[0])
    return hints


def _extend_forward(src: bytes, tgt: bytes, s_pos: int, t_pos: int) -> int:
    """Return number of matching bytes starting at (s_pos, t_pos)."""
    max_len = min(len(src) - s_pos, len(tgt) - t_pos)
    matched = 0
    step = 65536
    while matched + step <= max_len:
        if src[s_pos + matched : s_pos + matched + step] == tgt[t_pos + matched : t_pos + matched + step]:
            matched += step
        else:
            break
    # Binary-narrow down to 64 bytes, then byte-scan
    rem = min(step, max_len - matched)
    lo, hi = 0, rem
    while hi - lo > 64:
        mid = (lo + hi) // 2
        if src[s_pos + matched : s_pos + matched + mid] == tgt[t_pos + matched : t_pos + matched + mid]:
            lo = mid
        else:
            hi = mid
    matched += lo
    while matched < max_len and src[s_pos + matched] == tgt[t_pos + matched]:
        matched += 1
    return matched


def _extend_backward(src: bytes, tgt: bytes, s_pos: int, t_pos: int, min_t_pos: int) -> int:
    """Return number of matching bytes immediately before (s_pos, t_pos), not going below min_t_pos."""
    max_back = min(s_pos, t_pos - min_t_pos)
    back = 0
    step = 4096
    while back + step <= max_back:
        if src[s_pos - back - step : s_pos - back] == tgt[t_pos - back - step : t_pos - back]:
            back += step
        else:
            break
    while back < max_back and src[s_pos - back - 1] == tgt[t_pos - back - 1]:
        back += 1
    return back


def _emit_insert(stream: io.BufferedIOBase, data: memoryview) -> None:
    total = len(data)
    offset = 0
    while offset < total:
        chunk_len = min(MAX_INSERT_CHUNK, total - offset)
        stream.write(INSERT_HEADER_STRUCT.pack(OP_INSERT, chunk_len))
        stream.write(data[offset : offset + chunk_len])
        offset += chunk_len


def create_patch(src_path: Path, tgt_path: Path, patch_path: Path) -> Dict[str, int | str]:
    src_bytes = src_path.read_bytes()
    tgt_bytes = tgt_path.read_bytes()
    src_len = len(src_bytes)
    tgt_len = len(tgt_bytes)
    from_sha = hashlib.sha256(src_bytes).digest()
    to_sha = hashlib.sha256(tgt_bytes).digest()

    zip_hints = _build_zip_hint_map(src_path, tgt_path)
    hint_idx = 0

    anchor_len = 64 if src_len >= 65536 else 16
    min_match = max(anchor_len, 32 if src_len >= 65536 else 16)
    base_step = 4096 if tgt_len >= 256 * 1024 else 64

    # Build sparse block index of source for O(1) fallback lookup on large files
    block_size = 4096
    src_block_index: Dict[bytes, int] = {}
    if src_len >= block_size * 4:
        for off in range(0, src_len - anchor_len + 1, block_size):
            key = src_bytes[off : off + anchor_len]
            if key not in src_block_index:
                src_block_index[key] = off

    ops_buf = io.BytesIO()
    tgt_mv = memoryview(tgt_bytes)

    pending_start = 0
    pos = 0
    last_delta: Optional[int] = 0
    copy_bytes = 0
    insert_bytes = 0
    copy_ops = 0
    insert_ops = 0
    consecutive_misses = 0

    while pos + anchor_len <= tgt_len and src_len >= anchor_len:
        # Advance hint pointer
        while hint_idx < len(zip_hints) and zip_hints[hint_idx][1] <= pos:
            hint_idx += 1

        needle = tgt_bytes[pos : pos + anchor_len]
        found_src = -1

        # 1. Check ZIP entry hint if pos falls inside a matched ZIP entry
        if hint_idx < len(zip_hints):
            h_start, h_end, h_src = zip_hints[hint_idx]
            if h_start <= pos < h_end:
                est = h_src + (pos - h_start)
                win_lo = max(0, est - 4096)
                win_hi = min(src_len, est + 4096 + anchor_len)
                found_src = src_bytes.find(needle, win_lo, win_hi)

        # 2. Check local window near previous match delta
        if found_src < 0 and last_delta is not None:
            est = pos + last_delta
            if 0 <= est < src_len:
                win_lo = max(0, est - 262144)
                win_hi = min(src_len, est + 262144 + anchor_len)
                found_src = src_bytes.find(needle, win_lo, win_hi)

        # 3. Check sparse block index
        if found_src < 0 and src_block_index:
            found_src = src_block_index.get(needle, -1)

        # 4. Full search fallback (throttled on long unmatched runs to stay fast)
        if found_src < 0 and (src_len <= 4 * 1024 * 1024 or consecutive_misses < 16 or (consecutive_misses % 8 == 0)):
            found_src = src_bytes.find(needle)

        if found_src >= 0:
            back = _extend_backward(src_bytes, tgt_bytes, found_src, pos, pending_start)
            fwd = _extend_forward(src_bytes, tgt_bytes, found_src, pos)
            match_src = found_src - back
            match_tgt = pos - back
            match_len = back + fwd

            if match_len >= min_match:
                if match_tgt > pending_start:
                    _emit_insert(ops_buf, tgt_mv[pending_start:match_tgt])
                    insert_bytes += match_tgt - pending_start
                    insert_ops += 1
                ops_buf.write(COPY_STRUCT.pack(OP_COPY, match_src, match_len))
                copy_bytes += match_len
                copy_ops += 1
                last_delta = match_src - match_tgt
                pos = match_tgt + match_len
                pending_start = pos
                consecutive_misses = 0
                continue

        consecutive_misses += 1
        # Jump directly to next ZIP hint start if we'd skip past it
        next_pos = pos + base_step
        if hint_idx < len(zip_hints) and pos < zip_hints[hint_idx][0] < next_pos:
            next_pos = zip_hints[hint_idx][0]
        pos = next_pos

    if pending_start < tgt_len:
        _emit_insert(ops_buf, tgt_mv[pending_start:tgt_len])
        insert_bytes += tgt_len - pending_start
        insert_ops += 1

    ops_buf.write(bytes([OP_END]))

    compressed_payload = gzip.compress(ops_buf.getvalue(), compresslevel=9, mtime=0)
    header = HEADER_STRUCT.pack(MAGIC, VERSION, src_len, tgt_len, from_sha, to_sha)

    patch_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = patch_path.with_suffix(patch_path.suffix + ".tmp")
    with tmp_path.open("wb") as out:
        out.write(header)
        out.write(compressed_payload)
    os.replace(tmp_path, patch_path)

    patch_size = patch_path.stat().st_size
    patch_sha = sha256_file(patch_path).hex()

    return {
        "from_size": src_len,
        "to_size": tgt_len,
        "from_sha256": from_sha.hex(),
        "to_sha256": to_sha.hex(),
        "patch_size": patch_size,
        "patch_sha256": patch_sha,
        "copy_bytes": copy_bytes,
        "insert_bytes": insert_bytes,
        "copy_ops": copy_ops,
        "insert_ops": insert_ops,
    }


def _read_exact(stream: io.BufferedIOBase, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = stream.read(n - len(buf))
        if not chunk:
            raise ValueError(f"Unexpected EOF in patch stream (wanted {n} bytes, got {len(buf)})")
        buf.extend(chunk)
    return bytes(buf)


def apply_patch(src_path: Path, patch_path: Path, out_path: Path) -> Dict[str, int | str]:
    with patch_path.open("rb") as pf:
        header_bytes = pf.read(HEADER_SIZE)
        if len(header_bytes) != HEADER_SIZE:
            raise ValueError("Patch file too short for AGD1 header")
        magic, version, from_size, to_size, from_sha, to_sha = HEADER_STRUCT.unpack(header_bytes)
        if magic != MAGIC:
            raise ValueError(f"Invalid patch magic: {magic!r}")
        if version != VERSION:
            raise ValueError(f"Unsupported patch version: {version}")

        actual_from_size = src_path.stat().st_size
        if actual_from_size != from_size:
            raise ValueError(f"Baseline size mismatch: expected {from_size}, got {actual_from_size}")
        actual_from_sha = sha256_file(src_path)
        if actual_from_sha != from_sha:
            raise ValueError(
                f"Baseline SHA-256 mismatch: expected {from_sha.hex()}, got {actual_from_sha.hex()}"
            )

        out_path.parent.mkdir(parents=True, exist_ok=True)
        tmp_out = out_path.with_suffix(out_path.suffix + ".tmp")
        out_hasher = hashlib.sha256()
        written = 0

        try:
            with src_path.open("rb") as sf, gzip.GzipFile(fileobj=pf, mode="rb") as gz, tmp_out.open("wb") as of:
                saw_end = False
                while True:
                    op_b = gz.read(1)
                    if not op_b:
                        raise ValueError("Unexpected EOF before OP_END")
                    op = op_b[0]
                    if op == OP_END:
                        saw_end = True
                        if gz.read(1):
                            raise ValueError("Unexpected trailing data after OP_END")
                        break
                    elif op == OP_COPY:
                        src_offset, length = struct.unpack(">QQ", _read_exact(gz, 16))
                        if length == 0 or src_offset + length > from_size:
                            raise ValueError(f"COPY out of bounds: offset={src_offset} len={length}")
                        if written + length > to_size:
                            raise ValueError(f"COPY exceeds target size: written={written} len={length} to={to_size}")
                        sf.seek(src_offset)
                        rem = length
                        while rem > 0:
                            chunk = sf.read(min(IO_CHUNK_SIZE, rem))
                            if not chunk:
                                raise ValueError("Unexpected EOF reading baseline file")
                            of.write(chunk)
                            out_hasher.update(chunk)
                            rem -= len(chunk)
                        written += length
                    elif op == OP_INSERT:
                        (length,) = struct.unpack(">I", _read_exact(gz, 4))
                        if length == 0 or written + length > to_size:
                            raise ValueError(f"INSERT invalid length: written={written} len={length} to={to_size}")
                        rem = length
                        while rem > 0:
                            chunk = _read_exact(gz, min(IO_CHUNK_SIZE, rem))
                            of.write(chunk)
                            out_hasher.update(chunk)
                            rem -= len(chunk)
                        written += length
                    else:
                        raise ValueError(f"Unknown opcode: 0x{op:02x}")

                if not saw_end:
                    raise ValueError("Missing OP_END")

            if written != to_size:
                raise ValueError(f"Output size mismatch: expected {to_size}, got {written}")
            actual_to_sha = out_hasher.digest()
            if actual_to_sha != to_sha:
                raise ValueError(
                    f"Output SHA-256 mismatch: expected {to_sha.hex()}, got {actual_to_sha.hex()}"
                )
            os.replace(tmp_out, out_path)
        except Exception:
            if tmp_out.exists():
                tmp_out.unlink()
            raise

    return {
        "from_size": from_size,
        "to_size": to_size,
        "from_sha256": from_sha.hex(),
        "to_sha256": to_sha.hex(),
    }


def verify_patch(src_path: Path, patch_path: Path, expected_tgt_path: Path) -> Dict[str, int | str]:
    tmp_out = patch_path.with_suffix(patch_path.suffix + ".verify.tmp")
    try:
        info = apply_patch(src_path, patch_path, tmp_out)
        expected_sha = sha256_file(expected_tgt_path).hex()
        expected_size = expected_tgt_path.stat().st_size
        if info["to_sha256"] != expected_sha or info["to_size"] != expected_size:
            raise ValueError(
                f"Reconstructed file does not match target: "
                f"expected ({expected_size}, {expected_sha}), got ({info['to_size']}, {info['to_sha256']})"
            )
        return info
    finally:
        if tmp_out.exists():
            tmp_out.unlink()


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="AGD1 binary delta patch tool for AgentOS.apk")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_diff = sub.add_parser("diff", help="Create an AGD1 delta patch")
    p_diff.add_argument("source", type=Path)
    p_diff.add_argument("target", type=Path)
    p_diff.add_argument("patch", type=Path)

    p_apply = sub.add_parser("apply", help="Apply an AGD1 delta patch")
    p_apply.add_argument("source", type=Path)
    p_apply.add_argument("patch", type=Path)
    p_apply.add_argument("output", type=Path)

    p_verify = sub.add_parser("verify", help="Apply patch and verify byte-exact equality with target")
    p_verify.add_argument("source", type=Path)
    p_verify.add_argument("patch", type=Path)
    p_verify.add_argument("target", type=Path)

    args = parser.parse_args(argv)
    if args.cmd == "diff":
        res = create_patch(args.source, args.target, args.patch)
        ratio = (res["patch_size"] / res["to_size"] * 100.0) if res["to_size"] else 0.0
        print(
            f"AGD1 diff OK: {res['from_size']} -> {res['to_size']} bytes, "
            f"patch={res['patch_size']} bytes ({ratio:.2f}%), "
            f"copy={res['copy_bytes']} ({res['copy_ops']} ops), "
            f"insert={res['insert_bytes']} ({res['insert_ops']} ops), "
            f"patch_sha256={res['patch_sha256']}"
        )
    elif args.cmd == "apply":
        res = apply_patch(args.source, args.patch, args.output)
        print(f"AGD1 apply OK: output={args.output} size={res['to_size']} sha256={res['to_sha256']}")
    elif args.cmd == "verify":
        res = verify_patch(args.source, args.patch, args.target)
        print(f"AGD1 verify OK: size={res['to_size']} sha256={res['to_sha256']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
