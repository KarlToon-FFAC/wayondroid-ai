"""Add the P0-A payload to an unsigned APK and verify the signed result."""

import argparse
import hashlib
import shutil
import struct
from pathlib import Path
from stat import S_IFREG
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


NATIVE_DIR = "lib/arm64-v8a/"
EXECUTABLES = ("libagentosd.so", "libagentosmcp.so", "libcodex.so")
LEGAL_FILES = ("codex-LICENSE.txt", "codex-NOTICE.txt")
ELF_HEADER = struct.Struct("<16sHHIQQQIHHHHHH")
PROGRAM_HEADER = struct.Struct("<II6Q")
PAGE_SIZE = 16 * 1024


def add_file(apk, source, destination, mode):
    # Fixed timestamps keep ZIP timestamps independent of the source checkout.
    entry = ZipInfo(destination)
    entry.create_system = 3  # Unix
    entry.external_attr = (S_IFREG | mode) << 16
    entry.compress_type = ZIP_DEFLATED
    entry.file_size = source.stat().st_size
    with source.open("rb") as original, apk.open(entry, "w") as target:
        shutil.copyfileobj(original, target)


def pack(apk, work):
    with ZipFile(apk, "a") as package:
        for source in sorted((work / "dex").glob("classes*.dex")):
            add_file(package, source, source.name, 0o644)
        for name in LEGAL_FILES:
            add_file(package, Path(__file__).with_name(name), "assets/licenses/" + name, 0o644)
        # PackageManager extracts these entries into nativeLibraryDir.
        for name in EXECUTABLES:
            add_file(package, work / name, NATIVE_DIR + name, 0o755)


def check_elf(binary, name, binary_size):
    (ident, kind, machine, _, entry, program_offset, _, _, _, program_size,
     program_count, _, _, _) = ELF_HEADER.unpack(binary.read(ELF_HEADER.size))
    if ident[:7] != b"\x7fELF\x02\x01\x01" or kind != 2 or machine != 183:
        raise ValueError(f"{name}: expected a little-endian AArch64 ELF64 ET_EXEC")
    if program_size != PROGRAM_HEADER.size or program_count == 0:
        raise ValueError(f"{name}: unexpected program header layout")
    if program_offset + program_count * program_size > binary_size:
        raise ValueError(f"{name}: invalid program header range")
    binary.seek(program_offset)
    alignments = []
    executable_entry = False
    for _ in range(program_count):
        kind, flags, offset, address, _, file_size, memory_size, alignment = (
            PROGRAM_HEADER.unpack(binary.read(program_size)))
        if kind in (2, 3):  # PT_DYNAMIC or PT_INTERP
            raise ValueError(f"{name}: expected a static executable")
        if kind != 1:  # PT_LOAD
            continue
        if alignment < PAGE_SIZE or (address - offset) % PAGE_SIZE:
            raise ValueError(f"{name}: PT_LOAD is not 16 KiB aligned")
        if flags & 3 == 3 or file_size > memory_size or offset + file_size > binary_size:
            raise ValueError(f"{name}: invalid or writable executable PT_LOAD segment")
        alignments.append(hex(alignment))
        executable_entry |= bool(flags & 1 and address <= entry < address + file_size)
    if not executable_entry:
        raise ValueError(f"{name}: entry point is outside executable PT_LOAD segments")
    return alignments


def sha256(stream):
    result = hashlib.sha256()
    for block in iter(lambda: stream.read(1024 * 1024), b""):
        result.update(block)
    return result.hexdigest()


def verify(apk, work):
    with ZipFile(apk) as package:
        expected_entries = sorted(NATIVE_DIR + name for name in EXECUTABLES)
        native_entries = sorted(name for name in package.namelist() if name.startswith("lib/"))
        if native_entries != expected_entries:
            raise ValueError(f"unexpected APK native entries: {native_entries}")
        legal_entries = ["assets/licenses/" + name for name in LEGAL_FILES]
        if not all(package.getinfo(name).file_size for name in ["classes.dex", *legal_entries]):
            raise ValueError("APK missing its DEX or bundled license")
        for name in EXECUTABLES:
            entry = package.getinfo(NATIVE_DIR + name)
            if entry.compress_type != ZIP_DEFLATED or entry.external_attr >> 16 & 0o777 != 0o755:
                raise ValueError(f"{name}: expected a compressed executable entry")
            with package.open(entry) as bundled, (work / name).open("rb") as original:
                alignments = check_elf(bundled, name, entry.file_size)
                bundled.seek(0)
                digest = sha256(bundled)
                if digest != sha256(original):
                    raise ValueError(f"{name}: packaged content differs from the build input")
            print(f"{name}_sha256={digest}")
            print(f"{name}_elf=static AArch64 ELF64 ET_EXEC; PT_LOAD alignments={','.join(alignments)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation", choices=("pack", "verify"))
    parser.add_argument("apk", type=Path)
    parser.add_argument("work", type=Path)
    args = parser.parse_args()
    operation = pack if args.operation == "pack" else verify
    try:
        operation(args.apk, args.work)
    except (KeyError, OSError, ValueError, struct.error) as error:
        parser.exit(1, f"APK {args.operation} failed: {error}\n")


if __name__ == "__main__":
    main()
