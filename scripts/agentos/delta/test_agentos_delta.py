#!/usr/bin/env python3
"""Unit tests for AGD1 delta patcher (scripts/agentos/delta/agentos_delta.py)."""

from __future__ import annotations

import os
import random
import tempfile
import unittest
import zipfile
from pathlib import Path

import agentos_delta as delta


class AgentOsDeltaTest(unittest.TestCase):
    def test_zip_apk_like_large_unchanged_payload(self) -> None:
        rng = random.Random(42)
        big_voice_model = rng.randbytes(2 * 1024 * 1024)  # 2 MiB incompressible payload
        big_so = rng.randbytes(512 * 1024)  # 512 KiB native lib

        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            old_apk = tmp_dir / "old.apk"
            new_apk = tmp_dir / "new.apk"
            patch_file = tmp_dir / "delta.agdelta"
            rebuilt = tmp_dir / "rebuilt.apk"

            with zipfile.ZipFile(old_apk, "w", compression=zipfile.ZIP_STORED) as z:
                z.writestr("AndroidManifest.xml", b"manifest-v1-" + b"A" * 1024)
                z.writestr("classes.dex", b"dex-v1-" + rng.randbytes(40 * 1024))
                z.writestr("assets/voice-model.zip", big_voice_model)
                z.writestr("lib/arm64-v8a/libvosk.so", big_so)

            with zipfile.ZipFile(new_apk, "w", compression=zipfile.ZIP_STORED) as z:
                # Shift offsets by changing manifest & classes.dex lengths
                z.writestr("AndroidManifest.xml", b"manifest-v2-longer-" + b"B" * 2345)
                z.writestr("classes.dex", b"dex-v2-" + rng.randbytes(45 * 1024))
                z.writestr("assets/voice-model.zip", big_voice_model)
                z.writestr("lib/arm64-v8a/libvosk.so", big_so)

            info = delta.create_patch(old_apk, new_apk, patch_file)
            # Patch should be tiny compared to ~2.5 MiB APK (well under 5%)
            self.assertLess(info["patch_size"], 120 * 1024)
            delta.apply_patch(old_apk, patch_file, rebuilt)
            self.assertEqual(rebuilt.read_bytes(), new_apk.read_bytes())
            delta.verify_patch(old_apk, patch_file, new_apk)

    def test_identical_files_single_copy(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            src = tmp_dir / "same1.bin"
            tgt = tmp_dir / "same2.bin"
            patch = tmp_dir / "same.agdelta"
            data = os.urandom(200 * 1024)
            src.write_bytes(data)
            tgt.write_bytes(data)

            info = delta.create_patch(src, tgt, patch)
            self.assertEqual(info["copy_ops"], 1)
            self.assertEqual(info["insert_ops"], 0)
            self.assertLess(info["patch_size"], 256)
            delta.verify_patch(src, patch, tgt)

    def test_wrong_baseline_raises(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            src = tmp_dir / "src.bin"
            wrong_src = tmp_dir / "wrong.bin"
            tgt = tmp_dir / "tgt.bin"
            patch = tmp_dir / "p.agdelta"
            out = tmp_dir / "out.bin"

            src.write_bytes(b"hello world " * 500)
            wrong_src.write_bytes(b"WRONG world " * 500)
            tgt.write_bytes(b"hello agent " * 500)

            delta.create_patch(src, tgt, patch)
            with self.assertRaises(ValueError):
                delta.apply_patch(wrong_src, patch, out)
            self.assertFalse(out.exists())

    def test_corrupted_patch_raises(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            src = tmp_dir / "src.bin"
            tgt = tmp_dir / "tgt.bin"
            patch = tmp_dir / "p.agdelta"
            out = tmp_dir / "out.bin"

            src.write_bytes(os.urandom(32 * 1024))
            tgt.write_bytes(os.urandom(32 * 1024))
            delta.create_patch(src, tgt, patch)

            raw = bytearray(patch.read_bytes())
            raw[-5] ^= 0xFF
            patch.write_bytes(bytes(raw))

            with self.assertRaises(Exception):
                delta.apply_patch(src, patch, out)
            self.assertFalse(out.exists())

    def test_small_files_and_empty_source(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            src = tmp_dir / "empty.bin"
            tgt = tmp_dir / "small.bin"
            patch = tmp_dir / "small.agdelta"
            src.write_bytes(b"")
            tgt.write_bytes(b"tiny payload")

            delta.create_patch(src, tgt, patch)
            delta.verify_patch(src, patch, tgt)


    def test_signing_key_switch_between_baseline_and_target(self) -> None:
        """A baseline signed with one key and a target signed with another key still
        restore byte-exactly (AGD1 is content based and never inspects certificates),
        while a baseline that does not match fromSha256 is rejected so the app falls
        back to the full download."""
        rng = random.Random(7)
        voice_model = rng.randbytes(1024 * 1024)
        code = b"dex-shared-" + rng.randbytes(30 * 1024)
        old_sig_block = b"APK Sig Block v2/v3 signer=OLD-KEY-DE4E" + rng.randbytes(4096)
        new_sig_block = b"APK Sig Block v2/v3 signer=NEW-KEY-58DA" + rng.randbytes(4096)

        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            old_apk = tmp_dir / "old-signed-legacy.apk"
            new_apk = tmp_dir / "new-signed-other.apk"
            patch_file = tmp_dir / "switch.agdelta"
            rebuilt = tmp_dir / "rebuilt.apk"

            with zipfile.ZipFile(old_apk, "w", compression=zipfile.ZIP_STORED) as z:
                z.writestr("classes.dex", code)
                z.writestr("assets/voice-model.zip", voice_model)
                z.writestr("META-INF/SIGBLOCK", old_sig_block)
            with zipfile.ZipFile(new_apk, "w", compression=zipfile.ZIP_STORED) as z:
                z.writestr("classes.dex", code)
                z.writestr("assets/voice-model.zip", voice_model)
                z.writestr("META-INF/SIGBLOCK", new_sig_block)

            info = delta.create_patch(old_apk, new_apk, patch_file)
            self.assertLess(info["patch_size"], 64 * 1024)
            applied = delta.apply_patch(old_apk, patch_file, rebuilt)
            self.assertEqual(rebuilt.read_bytes(), new_apk.read_bytes())
            self.assertEqual(applied["to_sha256"], delta.sha256_file(new_apk).hex())

            # Mismatched baseline (e.g. a different locally cached AgentOS.apk) must fail cleanly.
            wrong = tmp_dir / "wrong.apk"
            wrong.write_bytes(old_apk.read_bytes()[:-1] + b"!")
            out2 = tmp_dir / "out2.apk"
            with self.assertRaises(ValueError):
                delta.apply_patch(wrong, patch_file, out2)
            self.assertFalse(out2.exists())


if __name__ == "__main__":
    unittest.main()
