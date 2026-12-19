"""Reversible HWUI cache and texture lifetime fixes for one Android 13 ARM64 guest build."""
from guest_compat import digest, update_guest_file

ORIGINAL = "ed557e6d247c7b5e496fc3d5339696d60697d16cf655581550e83ebb70e8670a"
LEGACY = {
    "bf3d915be486d06334afd410ff2d20bc8d53dbcf9cd860adbad64b0c2b174970",  # pipeline-only
    "8b180757bd97f695a855fbe0c3f88b4c4d7539c06ec5b862580e581db620bddb",  # tail eviction
    "2f720ba2bf5fe17a8e115948aa39a282b10475f1bcd8d85be52992f50c1672c1",  # cache only
}
PATCHED = "ab4ab13ed31874e0db8f1884fb165b47088bb7414f34d62b028342e39dbd38fe"

# File offsets for ORIGINAL only. BlobCache fields: mTotalSize +24, random
# state +32, vector begin/end +40/+48. Mirror the clear() fix from
# frameworks/native 4fcb1c332773ff5e650965868cdfa6afee09dc6d (b/239862516).
EDITS = (
    # ShaderCache::initShaderDiskCache inlines two invalidation paths.
    # Share the load of x22 at 273348 and the original destructor at 273624.
    # str xzr,[x22,#24] / b 273624. Valid identities still jump to 273634.
    (0x27334C, "d7e242a91f0317eb", "df0e00f9b5000014"),
    (0x273620, "760a40f9", "4affff17"),  # b 273348

    # BlobCache::clean. Share the half-capacity test at 69cf00 between
    # entry and subsequent iterations. Only the latter store the new end.
    # Reuse the freed instructions to check entry count before division.
    # The original random draw, indexing and erase code stay intact.
    (0x69CEE0,
     "080c40f9090040f91f0549eb09120054f30300aa1480009106000014680e40f9761a00f9",
     "f30300aa1480009106000014"  # mov x19,x0 / add x20,x0,#32 / b 69cf00
     "08fd4593a80100b5"          # asr x8,x8,#5 / cbnz x8,69cf24
     "7f0e00f98d000014"          # str xzr,[x19,#24] / b 69d12c (return)
     "761a00f9680e40f9"),        # str x22,[x19,#48] / ldr x8,[x19,#24]
    (0x69CF20, "08fd4593", "f3ffff17"),  # b 69ceec

    # BlobCache::unflatten clears before parsing and on truncated entries.
    # Reset the count on entry. Use x19 for the vector instead of saving
    # its address in x21. Both error paths can call the same vector clear
    # at 69db24, then reset the count and resume original error handling.
    (0x69D814, "f50300aa", "1f0c00f9"),  # str xzr,[x0,#24]
    (0x69D82C, "b9eac2a9", "79ea42a9"),  # ldp x25,x26,[x19,#40]
    (0x69DA4C, "88010054", "28010054"),  # b.hi 69da70
    (0x69DA70, "e00315aa", "60a20091"),  # add x0,x19,#40
    (0x69DA78, "0500001475da42a9", "7f0e00f904000014"),  # str xzr,[x19,#24] / b 69da8c

    # AutoBackendTextureRelease::makeImage. As in AOSP android-15.0.0_r3
    # libs/hwui/AutoBackendTextureRelease.cpp, acquire Skia's ref BEFORE
    # borrowing a texture. MakeFromTexture can call releaseProc immediately
    # on failure (66b728), consuming the ImageSlot's only ref otherwise.
    # Reuse the post-success ref block, preserving the call's x0..x8 and
    # x30. All new branches are direct, leaving the original frame intact.
    (0x294C60, "e7590f94", "24000094"),  # bl 294cf0
    (0x294CEC, "686a40f9880000b468ca40b90805001168ca00b9",
     "05000014"          # b 294d00 after assigning the returned image
     "69ca40b929050011"  # ldr w9,[x19,#200] / add w9,w9,#1
     "69ca00b9c0590f14"),  # str w9,[x19,#200] / b 66b3fc (MakeFromTexture)
)


def adjust(data):
    if digest(data) != ORIGINAL:
        raise ValueError("Unsupported libhwui.so build")
    result = bytearray(data)
    for start, old, new in EDITS:
        before, after = bytes.fromhex(old), bytes.fromhex(new)
        end = start + len(before)
        if len(before) != len(after) or result[start:end] != before:
            raise ValueError(f"Unexpected libhwui.so instructions at {start:#x}")
        result[start:end] = after
    if digest(result) != PATCHED:
        raise ValueError("Unexpected adjusted library")
    return bytes(result)


def plan_update(current, backup, restore=False):
    """Always rebuild from the pinned original, including legacy upgrades."""
    version = digest(current)
    if version not in LEGACY and version not in (ORIGINAL, PATCHED):
        raise ValueError("Unsupported libhwui.so build")
    if digest(backup) != ORIGINAL:
        raise ValueError("Missing or invalid original backup")
    return backup if restore else adjust(backup)


if __name__ == "__main__":
    update_guest_file("rootfs/system/lib64/libhwui.so", "libhwui.original",
                      ORIGINAL, PATCHED, plan_update)
