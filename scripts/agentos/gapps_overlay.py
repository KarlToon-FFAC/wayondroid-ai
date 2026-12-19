"""Build a minimal, additive system overlay from a verified Android 13 ARM64 archive."""
from pathlib import Path
import argparse
import hashlib
import calendar

import tarfile
import zipfile

FILES = """
product/etc/init/gapps.rc
product/app/SpeechServicesByGoogle/SpeechServicesByGoogle.apk
product/priv-app/GmsCore/GmsCore.apk
product/priv-app/Phonesky/Phonesky.apk
product/priv-app/GooglePartnerSetup/GooglePartnerSetup.apk
system_ext/priv-app/GoogleServicesFramework/GoogleServicesFramework.apk
product/etc/default-permissions/default-permissions-google.xml
product/etc/default-permissions/default-permissions-mtg.xml
product/etc/permissions/privapp-permissions-google-product.xml
system_ext/etc/permissions/privapp-permissions-google-system-ext.xml
product/etc/sysconfig/google-hiddenapi-package-allowlist.xml
product/etc/sysconfig/google.xml
""".split()


def build(source, output, digest):
    with source.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != digest.lower():
            raise ValueError("Wrong package digest")
    with zipfile.ZipFile(source) as archive, tarfile.open(output, "x") as out:
        for name in FILES:
            info = archive.getinfo("system/" + name)
            item = tarfile.TarInfo(name)
            item.size = info.file_size
            item.mode = 0o644
            item.mtime = calendar.timegm(info.date_time)
            with archive.open(info) as src:
                out.addfile(item, src)
            print(name, item.size)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--sha256", required=True)
    args = parser.parse_args()
    build(args.source, args.output, args.sha256)
