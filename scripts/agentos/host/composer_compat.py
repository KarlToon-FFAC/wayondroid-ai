"""Match the HIDL threadpool used by the Android 13 Waydroid composer service.
Apply only to a stopped, unpacked guest with the exact known ARM64 HAL.
"""
import argparse
import hashlib
import re
import subprocess
import tempfile
from pathlib import Path

ORIGINAL = "c5847fd6b1228afb803f36a0818d037ce65369e6b95e96d85666b67f2158463f"
OFFSET = 0x3eee0
PKG = "com.hexadecinull.vineos.voice"

def adjust(original):
    if hashlib.sha256(original).hexdigest() != ORIGINAL:
        raise ValueError("Unsupported composer build")
    # hwc_binder asks for one worker after the service already started four.
    # Keep configureRpcThreadpool(4, true) consistent in both callers.
    if original[OFFSET:OFFSET+8] != bytes.fromhex("2000805221008052"):
        raise ValueError("Unexpected HIDL configuration")
    return original[:OFFSET]+bytes.fromhex("80008052")+original[OFFSET+4:]

def main():
    p=argparse.ArgumentParser()
    p.add_argument("--adb",default="adb")
    p.add_argument("-t",type=int,required=True)
    p.add_argument("instance")
    p.add_argument("--restore",action="store_true")
    args=p.parse_args()
    if not re.fullmatch("[a-f0-9-]{36}",args.instance): raise ValueError("Invalid instance")
    adb=[args.adb,"-t",str(args.t)]
    if subprocess.run(adb+["shell","pidof",PKG],capture_output=True,check=False).stdout.strip():
        raise RuntimeError("Close the host first")
    base="files/instances/"+args.instance+"/rootless/"
    dst=base+"rootfs/vendor/lib64/hw/hwcomposer.waydroid.so"
    backup=base+"hwcomposer.original"
    def read(name):return subprocess.check_output(adb+["exec-out","run-as",PKG,"cat",name])
    current=read(dst)
    if args.restore:
        data=read(backup)
        if current!=adjust(data):raise ValueError("Current library does not match backup")
    else:
        data=adjust(current)
        subprocess.run(adb+["shell","run-as",PKG,"cp",dst,backup],check=True)
        if read(backup)!=current: raise ValueError("Backup verification failed")
    with tempfile.TemporaryDirectory() as tmp:
        local=Path(tmp)/"hwcomposer.so"
        local.write_bytes(data)
        remote="/data/local/tmp/agentos-hwc-"+args.instance
        try:
            subprocess.run(adb+["push",str(local),remote],check=True)
            subprocess.run(adb+["shell","run-as",PKG,"cp",remote,dst+".new"],check=True)
            if read(dst+".new")!=data: raise ValueError("Transfer verification failed")
            subprocess.run(adb+["shell","run-as",PKG,"chmod","644",dst+".new"],check=True)
            subprocess.run(adb+["shell","run-as",PKG,"mv",dst+".new",dst],check=True)
        finally:
            subprocess.run(adb+["shell","rm","-f",remote],check=True)

if __name__=="__main__":main()
