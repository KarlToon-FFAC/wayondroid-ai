"""On-device migration between two explicitly named debug builds. Old instance stays intact."""
import argparse, re, shlex, struct, subprocess, sqlite3, tempfile, hashlib, base64
from pathlib import Path
import sys
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import deploy
PKG = deploy.PKG = "com.hexadecinull.vineos.debug"
Guest = deploy.Guest

DEST = "com.hexadecinull.vineos.voice"
STAGE = "voice-transfer"
parser=argparse.ArgumentParser()
parser.add_argument('--adb', default='adb')
parser.add_argument('-t',type=int,required=True)
parser.add_argument('--resume',help='stopped instance UUID if an interrupted transfer is being resumed')
parser.add_argument('--finalize',action='store_true')
args=parser.parse_args()
adb=[args.adb,'-t',str(args.t)]
def shell(cmd,timeout=180):
    return subprocess.check_output(adb+['shell','-T',cmd],timeout=timeout).decode().strip()
def app(pkg,cmd):
    return shell('run-as '+pkg+' sh -c '+shlex.quote(cmd))
def read(pkg,cmd):
    return subprocess.check_output(adb+['exec-out','run-as '+pkg+' sh -c '+shlex.quote(cmd)],timeout=150)
def write(path,data):
    # ADB shell input on Windows is not binary safe. Use ASCII encoded chunks
    # through the app's stdin, never a shared storage directory.
    command='run-as '+DEST+' sh -c '+shlex.quote('umask 077; base64 -d > '+path)
    subprocess.run(adb+['shell','-T',command],input=base64.b64encode(data),check=True,timeout=180)
    if app(DEST,'sha256sum '+path).split()[0]!=hashlib.sha256(data).hexdigest():
        raise RuntimeError('private metadata verification failed')
if app(DEST,'pwd') != '/data/user/0/'+DEST:
    raise RuntimeError('wrong destination')
app(DEST,'test ! -e files/instances && test ! -e databases/vineos.db')
if args.resume:
    iid=args.resume
    if not re.fullmatch('[a-f0-9-]{36}',iid): raise ValueError(iid)
    if shell('pidof '+PKG+' || true'): raise RuntimeError('source app active')
else:
    g=Guest(args.adb,args.t)
    iid=g.instance
    if g.run('/system/bin/head','-1','/data/data/ai.agentos.console/files/response').startswith(('RUNNING','STOPPING')):
        raise RuntimeError('active task')
    print(g.shell(g.helper+' stop '+iid+' 9000'),flush=True)
    if 'state=stopped' not in g.shell(g.helper+' status '+iid):
        raise RuntimeError('instance still active')
    shell('am force-stop '+PKG)
shell('am force-stop '+DEST)
base='files/instances/'+iid
root=base+'/rootless'
if not args.finalize:
    app(DEST,'mkdir -m 700 '+STAGE)
    sources=['files/datastore','files/roms',base+'/manifest.json',base+'/system.img',base+'/vendor.img',
             root+'/rootfs',root+'/rootfs.stamp',root+'/data',root+'/tawcroot/link']
    print('Transferring files on device',flush=True)
    excludes=['data/ssh/empty','data/system/unsolzygotesocket','data/system/ndebugsocket',
              'rootfs/dev/socket/*','rootfs/dev/input/wl_keyboard_events','rootfs/dev/input/wl_touch_events']
    tar='tar -cf - '+' '.join('--exclude '+shlex.quote(root+'/'+n) for n in excludes)+' '+' '.join(sources)
    shell("set -o pipefail; run-as "+PKG+" sh -c "+shlex.quote(tar)+" | run-as "+DEST+" sh -c "+shlex.quote("cd "+STAGE+" && tar -xpf -"),timeout=900)
    print('Transfer complete',flush=True)
def dest(cmd):
    return app(DEST,'cd '+STAGE+' && '+cmd)
dest('mkdir -p databases '+base+'/shared '+root+'/tawcroot '+root+'/data/ssh/empty '+root+'/rootfs/dev/socket && chmod 600 '+root+'/data/ssh/empty')
with tempfile.TemporaryDirectory() as tmp:
    db=Path(tmp)/'vineos.db'
    for suffix in ('','-wal'):
        if app(PKG,'if test -f databases/vineos.db'+suffix+'; then echo found; fi'):
            Path(str(db)+suffix).write_bytes(read(PKG,'cat databases/vineos.db'+suffix))
    con=sqlite3.connect(db)
    if con.execute('select id from vm_instances').fetchall()!=[(iid,)]: raise RuntimeError('Expected one source instance')
    con.execute("update vm_instances set storagePath=? where id=?",('/data/user/0/'+DEST+'/'+base,iid))
    con.commit()
    con.execute('pragma wal_checkpoint(truncate)').fetchall()
    if con.execute('pragma integrity_check').fetchone()!=('ok',): raise RuntimeError('bad database')
    con.close()
    write(STAGE+'/databases/vineos.db',db.read_bytes())
def inventory(pkg,prefix):
    records=read(pkg,'cd '+prefix+root+' && find data rootfs tawcroot/link \\( -type f -o -type d -o -type l \\) -printf "%i:%m:%s:%p\\0" 2>/dev/null')
    result={}
    for line in records.split(b'\0'):
        if not line: continue
        ino,mode,size,path=line.split(b':',3)
        result[path]=(int(ino),mode,int(size))
    return result
a=inventory(PKG,'')
b=inventory(DEST,STAGE+'/')
if b'rootfs/dev/socket/audioserver' in a.keys()-b.keys():
    dest('mkdir -p '+root+'/rootfs/dev/socket/audioserver')
    b=inventory(DEST,STAGE+'/')
if a.keys()-b.keys(): raise RuntimeError('missing paths: '+str(len(a.keys()-b.keys())))
print('Paths verified',len(a),flush=True)
buf=read(PKG,'cat '+root+'/tawcroot/owners')
magic,version,slots,used=struct.unpack_from('<IIII',buf)
if magic!=0x314e574f or version!=1 or slots!=1<<20 or len(buf)!=64+24*slots:
    raise RuntimeError('unknown ownership database')
mask=(1<<64)-1
original={(dev,ino):ids for dev,ino,ids in struct.iter_unpack('<QQQ',buf[64:]) if ino and dev!=mask}
srcdev=int(app(PKG,'stat -c %d '+root+'/data'))
dev=int(dest('stat -c %d '+root+'/data'))
new=bytearray(len(buf))
count=0
for path,(ino,mode,size) in a.items():
    ids=original.get((srcdev,ino))
    if ids is None: continue
    target=b[path][0]
    h=(target*0x9e3779b97f4a7c15 & mask) ^ ((dev+0x632be59bd9b4e019)&mask)
    h=((h^(h>>29))*0xbf58476d1ce4e5b9)&mask
    i=(h^(h>>32))&(slots-1)
    while True:
        off=64+24*i
        cur=struct.unpack_from('<QQQ',new,off)
        if not cur[1]:
            struct.pack_into('<QQQ',new,off,dev,target,ids)
            count+=1
            break
        if cur[:2]==(dev,target): break
        i=(i+1)&(slots-1)
if count < 100: raise RuntimeError('ownership mapping not credible')
struct.pack_into('<IIII',new,0,magic,version,slots,count)
print('Ownership entries',count,flush=True)
write(STAGE+'/'+root+'/tawcroot/owners',new)
for file in ['system.img','vendor.img','rootless/data/local/tmp/agentos/codex','rootless/data/local/tmp/agentos/codex-home/auth.json']:
    check='sha256sum '+base+'/'+file
    if app(PKG,check)!=dest(check): raise RuntimeError('image/data checksum mismatch')
print('Verified image and Codex hashes',flush=True)
app(DEST,'mkdir -p files databases && test ! -e files/instances && test ! -e databases/vineos.db && mv '+STAGE+'/files/instances files/ && mv '+STAGE+'/files/roms files/ && mv '+STAGE+'/files/datastore files/ && mv '+STAGE+'/databases/vineos.db databases/')
print('Migrated',iid)
