"""Guard missing kernel accounting maps on one Android 13 guest build."""
import io
import os
from pathlib import Path
import struct
import subprocess
import tempfile
import zipfile

from guest_compat import digest, update_guest_file

TARGET = "rootfs/system/apex/com.android.tethering/javalib/service-connectivity.jar"
ORIGINAL = "4cdd8de6c8508672ee6c3940e08ee136706b657956ba40a47f8c141b8214f09f"
PATCHED = "9024a59caec02effc64d49dcddff6f1dea3e586acbc3aaa6bea86294aacceaef"


def repack(original, dex):
    output = io.BytesIO()
    with zipfile.ZipFile(io.BytesIO(original)) as source, zipfile.ZipFile(output, "w") as dest:
        for item in source.infolist():
            entry = zipfile.ZipInfo(item.filename, item.date_time)
            entry.create_system = 3
            # Store entries uncompressed with deterministic four-byte alignment.
            pad = -(output.tell() + 30 + len(item.filename.encode("ascii"))) % 4
            if pad:
                entry.extra = struct.pack("<HH", 0xffff, pad) + bytes(pad)
            dest.writestr(entry, dex if item.filename == "classes.dex" else source.read(item))
    return output.getvalue()


def adjust(original):
    if digest(original) != ORIGINAL:
        raise ValueError("Unsupported service-connectivity.jar")
    classpath = os.environ.get("NETSTATS_CLASSPATH")
    if not classpath:
        raise RuntimeError("Set NETSTATS_CLASSPATH to dexlib2 2.5.2 and Guava 32.0.1-jre")
    with tempfile.TemporaryDirectory() as tmp:
        source = Path(tmp) / "original.jar"
        output = Path(tmp) / "classes.dex"
        source.write_bytes(original)
        subprocess.run(["java", "-cp", classpath, Path(__file__).with_name("NetworkStatsCompat.java"),
                        source, output], check=True)
        result = repack(original, output.read_bytes())
    if digest(result) != PATCHED:
        raise ValueError("Unexpected adjusted service-connectivity.jar")
    return result


def plan_update(current, backup, restore=False):
    if digest(backup) != ORIGINAL:
        raise ValueError("Missing or invalid original backup")
    if digest(current) not in (ORIGINAL, PATCHED):
        raise ValueError("Unsupported service-connectivity.jar")
    if restore:
        return backup
    return current if digest(current) == PATCHED else adjust(backup)


if __name__ == "__main__":
    update_guest_file(TARGET, "service-connectivity.original.jar", ORIGINAL, PATCHED, plan_update)
