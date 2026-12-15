#!/usr/bin/env python3
"""Write the external, acyclic effect.identity v1 for parent root staging."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import struct
import subprocess
import tempfile

def identity(path, host_test=False):
    data=path.read_bytes()
    assert data[:4]==b'\x7fELF' and data[5:7]==b'\x01\x01'
    elf_class=data[4]
    machine=struct.unpack_from('<H',data,18)[0]
    assert host_test or (elf_class==1 and machine==40), 'production requires ARM32'
    if elf_class==1:
        off=struct.unpack_from('<I',data,28)[0]
        width,count=struct.unpack_from('<HH',data,42)
        assert width==32
    else:
        assert elf_class==2
        off=struct.unpack_from('<Q',data,32)[0]
        width,count=struct.unpack_from('<HH',data,54)
        assert width==56
    build_id=None
    for j in range(count):
        at=off+j*width
        if elf_class==1:
            kind,start,_,_,size=struct.unpack_from('<5I',data,at)
        else:
            kind,_,start,_,_,size=struct.unpack_from('<IIQQQQ',data,at)
        if kind!=4: continue
        end=start+size
        while start+12<=end:
            name,desc,typ=struct.unpack_from('<III',data,start)
            pos=start+12+((name+3)&~3)
            if typ==3 and data[start+12:start+12+name]==b'GNU\0':
                build_id=data[pos:pos+desc]
            start=pos+((desc+3)&~3)
    assert build_id is not None and len(build_id)==20, '20-byte GNU BuildID required'
    if not host_test:
        symbols=subprocess.check_output(['readelf','-W','--dyn-syms',str(path)],text=True)
        for symbol in ('AELI','openio_mic_effect_can_isolate_v1'):
            assert any(line.split()[-1:]==[symbol] and 'GLOBAL DEFAULT' in line and ' UND ' not in line
                       for line in symbols.splitlines()), f'missing defined export {symbol}'
    digest=hashlib.sha256(data).digest()
    wire=struct.pack('<8sIHHQ32s20sI',b'OIOEF1\0\0',1,elf_class,machine,len(data),digest,build_id,0)
    assert len(wire)==80
    return wire,{'size':len(data),'elf_class':elf_class,'machine':machine,
                 'sha256':digest.hex(),'build_id':build_id.hex(),'capability_abi':1}

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--effect',type=Path,required=True)
    p.add_argument('--output',type=Path,required=True)
    p.add_argument('--host-test',action='store_true')
    args=p.parse_args()
    wire,facts=identity(args.effect,args.host_test)
    fd,name=tempfile.mkstemp(prefix='.effect-identity-',dir=args.output.parent)
    try:
        with os.fdopen(fd,'wb') as f:
            f.write(wire);f.flush();os.fchmod(f.fileno(),0o644)
        os.replace(name,args.output)
    finally:
        if os.path.exists(name):os.unlink(name)
    print(json.dumps({'effect':str(args.effect),'output':str(args.output),**facts}))

if __name__=='__main__': main()
