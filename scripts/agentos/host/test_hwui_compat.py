"""Offline tests. Set HWUI_ORIGINAL to also exercise the exact ARM64 library."""
import os
from pathlib import Path
import struct
import unittest
from unittest.mock import patch

import hwui_compat as hwui


class UpdateTests(unittest.TestCase):
    def setUp(self):
        # An eight-byte fixture exercises all checks without shipping the ROM.
        self.original = b"abcdefgh"
        self.patched = b"abcd1234"
        self.legacy = (b"4567efgh", b"abcd4567")
        fixture = patch.multiple(
            hwui,
            ORIGINAL=hwui.digest(self.original),
            PATCHED=hwui.digest(self.patched),
            LEGACY={hwui.digest(image) for image in self.legacy},
            EDITS=((4, b"efgh".hex(), b"1234".hex()),),
        )
        fixture.start()
        self.addCleanup(fixture.stop)

    def test_install_upgrade_reapply_and_restore(self):
        for current in (self.original, *self.legacy, self.patched):
            with self.subTest(current=current):
                self.assertEqual(hwui.plan_update(current, self.original), self.patched)
                self.assertEqual(hwui.plan_update(current, self.original, True), self.original)

    def test_reject_unknown_image_or_unverified_backup(self):
        for restore in (False, True):
            with self.assertRaisesRegex(ValueError, "Unsupported"):
                hwui.plan_update(b"unknown", self.original, restore)
            for current in (self.original, *self.legacy, self.patched):
                for backup in (b"", b"abcdefg!", self.patched):
                    with self.subTest(current=current, backup=backup, restore=restore):
                        with self.assertRaisesRegex(ValueError, "backup"):
                            hwui.plan_update(current, backup, restore)

    def test_reject_unexpected_instructions_or_output(self):
        with patch.object(hwui, "EDITS", ((0, "00000000", "01020304"),)):
            with self.assertRaisesRegex(ValueError, "instructions"):
                hwui.adjust(self.original)
        with patch.object(hwui, "PATCHED", "invalid"):
            with self.assertRaisesRegex(ValueError, "adjusted library"):
                hwui.adjust(self.original)


class Arm64Tests(unittest.TestCase):
    def setUp(self):
        self.words = {}
        for address, old, new in hwui.EDITS:
            self.assertEqual(address % 4, 0)
            self.assertEqual(len(old), len(new))
            for (word,) in struct.iter_unpack("<I", bytes.fromhex(new)):
                self.assertNotIn(address, self.words)
                self.words[address] = word
                address += 4

    def assert_branch(self, address, target, opcode=0x14000000):
        # A64 B/BL have signed 26-bit displacements. CBNZ and B.HI use 19 bits.
        bits, shift = (26, 0) if opcode in (0x14000000, 0x94000000) else (19, 5)
        mask = (1 << bits) - 1
        word = self.words[address]
        self.assertEqual(word & ~(mask << shift), opcode)
        offset = (word >> shift) & mask
        if offset & (1 << (bits - 1)):
            offset -= 1 << bits
        self.assertEqual(address + 4 * offset, target)

    def test_clean_first_iteration_and_random_index_guard(self):
        self.assert_branch(0x69CEE8, 0x69CF00)
        self.assertEqual(self.words[0x69CEFC], 0xF9001A76)  # save end only after erase
        self.assertEqual(self.words[0x69CF00], 0xF9400E68)  # load mTotalSize
        self.assert_branch(0x69CF20, 0x69CEEC)
        self.assertEqual(self.words[0x69CEEC], 0x9345FD08)  # bytes / 32
        self.assert_branch(0x69CEF0, 0x69CF24, 0xB5000008)  # cbnz x8, udiv
        self.assertEqual(self.words[0x69CEF4], 0xF9000E7F)  # zero mTotalSize
        self.assert_branch(0x69CEF8, 0x69D12C)
        for pc in range(0x69CF04, 0x69CF30, 4):
            if pc != 0x69CF20:
                self.assertNotIn(pc, self.words)  # preserve threshold, RNG, modulo

    def test_invalid_identity_and_unflatten_clear_byte_count(self):
        self.assert_branch(0x273620, 0x273348)
        self.assertEqual(self.words[0x27334C], 0xF9000EDF)  # str xzr,[x22,#24]
        self.assert_branch(0x273350, 0x273624)
        self.assertEqual(self.words[0x69D814], 0xF9000C1F)  # str xzr,[x0,#24]
        self.assertEqual(self.words[0x69D82C], 0xA942EA79)  # vector via x19
        self.assert_branch(0x69DA4C, 0x69DA70, 0x54000008)
        self.assertEqual(self.words[0x69DA70], 0x9100A260)  # vector clear argument
        self.assertNotIn(0x69DA74, self.words)  # original call to clear
        self.assertEqual(self.words[0x69DA78], 0xF9000E7F)
        self.assert_branch(0x69DA7C, 0x69DA8C)

    def test_texture_ref_before_synchronous_or_deferred_release(self):
        # One BL sets LR to the original return site. The tail B must not
        # clobber it. x8 holds Skia's indirect result, so only use w9.
        self.assert_branch(0x294C60, 0x294CF0, 0x94000000)
        self.assertEqual(self.words[0x294CF0], 0xB940CA69)  # ldr w9,[x19,#200]
        self.assertEqual(self.words[0x294CF4], 0x11000529)  # add w9,w9,#1
        self.assertEqual(self.words[0x294CF8], 0xB900CA69)  # str w9,[x19,#200]
        self.assert_branch(0x294CFC, 0x66B3FC)
        self.assert_branch(0x294CEC, 0x294D00)  # no second ref on success
        for pc in range(0x294C64, 0x294CEC, 4):
            self.assertNotIn(pc, self.words)  # original image / colorspace cleanup

        # Model replacement as well as the first frame. On failure Skia
        # calls releaseProc before the previous image is even dropped.
        increment = (self.words[0x294CF4] >> 10) & 0xFFF
        for previous in (0, 1):
            for success in (False, True):
                with self.subTest(previous=previous, success=success):
                    refs = 1 + previous + increment
                    if not success:
                        refs -= 1
                    refs -= previous
                    self.assertEqual(refs, 1 + int(success))
                    if success:
                        refs -= 1
                    self.assertEqual(refs, 1)  # ImageSlot still owns its ref

    @unittest.skipUnless(os.environ.get("HWUI_ORIGINAL"), "set HWUI_ORIGINAL for ROM tests")
    def test_original_rom_and_all_previous_releases(self):
        original = Path(os.environ["HWUI_ORIGINAL"]).read_bytes()
        self.assertEqual(hwui.digest(original), hwui.ORIGINAL)
        patched = hwui.plan_update(original, original)
        self.assertEqual(len(patched), len(original))
        self.assertEqual(hwui.digest(patched), hwui.PATCHED)
        self.assertEqual(hwui.plan_update(patched, original), patched)
        self.assertEqual(hwui.plan_update(patched, original, True), original)
        cache_only = bytearray(patched)
        for address, before, _ in hwui.EDITS:
            if address in (0x294C60, 0x294CEC):
                data = bytes.fromhex(before)
                cache_only[address:address + len(data)] = data
        versions = {hwui.digest(cache_only)}
        self.assertEqual(hwui.plan_update(cache_only, original), patched)
        self.assertEqual(hwui.plan_update(cache_only, original, True), original)
        for offset, replacement in (
            (0x273CC8, "1f2003d5"),
            (0x69CF10, "69a242a91f0109eb680000547f0e00f983000014168100d1d90209cb39ff45d3"),
        ):
            old = bytearray(original)
            data = bytes.fromhex(replacement)
            old[offset:offset + len(data)] = data
            versions.add(hwui.digest(old))
            self.assertEqual(hwui.plan_update(old, original), patched)
            self.assertEqual(hwui.plan_update(old, original, True), original)
        self.assertEqual(versions, hwui.LEGACY)


if __name__ == "__main__":
    unittest.main()
