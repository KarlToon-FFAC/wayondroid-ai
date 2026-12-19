"""Offline tests. Set NETSTATS_ORIGINAL and NETSTATS_CLASSPATH for the ROM case."""
import io
import os
from pathlib import Path
import struct
import unittest
from unittest.mock import patch
import zipfile

import networkstats_compat as compat


class NetworkStatsTests(unittest.TestCase):
    def test_only_known_files_can_be_updated_or_restored(self):
        original, updated = b"original", b"guarded"
        with patch.multiple(compat, ORIGINAL=compat.digest(original), PATCHED=compat.digest(updated)), \
                patch.object(compat, "adjust", return_value=updated) as adjust:
            for current in (original, updated):
                self.assertEqual(compat.plan_update(current, original), updated)
                self.assertEqual(compat.plan_update(current, original, True), original)
            adjust.assert_called_once_with(original)
            for restore in (True, False):
                with self.assertRaisesRegex(ValueError, "backup"):
                    compat.plan_update(updated, b"wrong", restore)
                with self.assertRaisesRegex(ValueError, "Unsupported"):
                    compat.plan_update(b"unknown", original, restore)

    def check_jar(self, original, updated, dex):
        with zipfile.ZipFile(io.BytesIO(original)) as old, zipfile.ZipFile(io.BytesIO(updated)) as new:
            self.assertEqual(old.namelist(), new.namelist())
            self.assertIsNone(new.testzip())
            for item in new.infolist():
                self.assertEqual(item.compress_type, zipfile.ZIP_STORED)
                length, extra = struct.unpack_from("<HH", updated, item.header_offset + 26)
                self.assertEqual((item.header_offset + 30 + length + extra) % 4, 0)
                self.assertEqual(new.read(item), dex if item.filename == "classes.dex"
                                 else old.read(item.filename))

    def test_alignment_and_resources(self):
        jar = io.BytesIO()
        with zipfile.ZipFile(jar, "w", zipfile.ZIP_DEFLATED) as out:
            out.writestr("classes.dex", b"old")
            for i in range(1, 9):
                out.writestr("r" * i, b"resource")
        data = jar.getvalue()
        self.check_jar(data, compat.repack(data, b"new dex"), b"new dex")

    @unittest.skipUnless(os.environ.get("NETSTATS_ORIGINAL"), "set NETSTATS_ORIGINAL for ROM test")
    def test_android_13_rom(self):
        original = Path(os.environ["NETSTATS_ORIGINAL"]).read_bytes()
        updated = compat.plan_update(original, original)
        self.assertEqual(compat.digest(updated), compat.PATCHED)
        with zipfile.ZipFile(io.BytesIO(updated)) as jar:
            dex = jar.read("classes.dex")
        self.assertTrue(dex.startswith(b"dex\n039\0"))
        self.check_jar(original, updated, dex)
        self.assertEqual(compat.plan_update(updated, original, True), original)


if __name__ == "__main__":
    unittest.main()
