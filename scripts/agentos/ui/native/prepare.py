"""Collect the pinned ARM64 recognizer and Mandarin model for private APK builds."""
from pathlib import Path
from urllib.request import urlopen
from zipfile import ZipFile
import hashlib
import argparse
import shutil

def verified(path, url, sha256):
    if not path.exists():
        with urlopen(url, timeout=120) as response, path.open("xb") as out:
            shutil.copyfileobj(response, out)
    with path.open("rb") as f:
        if hashlib.file_digest(f, "sha256").hexdigest() != sha256:
            raise RuntimeError("Unexpected digest for " + str(path))

parser = argparse.ArgumentParser()
parser.add_argument("workdir", type=Path)
args=parser.parse_args()
work=args.workdir.resolve()
lib=work/"package"/"lib"/"arm64-v8a"
assets=work/"package"/"assets"
for d in (lib,assets): d.mkdir(exist_ok=True,parents=True)
verified(work/"vosk.aar","https://repo.maven.apache.org/maven2/com/alphacephei/vosk-android/0.3.47/vosk-android-0.3.47.aar","e3b82bb877753569f5e5f007807e4bc6165c34ba04e772d1df93552af0d27ffa")
verified(work/"cn.zip","https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip","3af8b0e7e0f835ae9d414ce5df580237a3cfb08d586c9fbbb0f7ff29ad5b14ba")
with ZipFile(work/"vosk.aar") as archive:
    (lib/"libvosk.so").write_bytes(archive.read("jni/arm64-v8a/libvosk.so"))
shutil.copyfile(work/"cn.zip",assets/"voice-model.zip")
print(work/"package")
