#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Record actual native7 compiled inputs; inspect ARM64 ELF without executing it."""
import argparse,hashlib,json,os,struct,subprocess
from pathlib import Path
R=Path(__file__).resolve().parents[4]
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def main():
    p=argparse.ArgumentParser();p.add_argument('--host',type=Path,required=True);p.add_argument('--android',type=Path,required=True);p.add_argument('--out',type=Path,required=True);a=p.parse_args();a.out.mkdir(parents=True,exist_ok=True)
    source=json.loads((R/'terminal/tools/zsh-proof/native7/source-lock.json').read_text());inputs=[]
    old=json.loads((R/'docs/research/zsh-native6-inputs.json').read_text())
    for item in old['inputs']:
        name=item['path'];inputs.append(dict(path=name,origin='FileXplorer Apache2 native7' if name=='Src/fx_control.c' else item['origin'],host_sha256=sha(a.host/name),android_sha256=sha(a.android/name)))
    assert len(inputs)==51
    for tree in (a.host,a.android):assert sha(tree/'Src/fx_control.c')==source['after']['Src/fx_control.c']
    sdk=Path(os.environ['ANDROID_HOME']);llvm=sdk/'ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64';binary=a.android/'Src/zsh';data=binary.read_bytes()
    assert data[:6]==b'\x7fELF\x02\x01' and struct.unpack_from('<H',data,18)[0]==183
    offset=struct.unpack_from('<Q',data,32)[0];size,count=struct.unpack_from('<HH',data,54);loads=[]
    for i in range(count):
        entry=struct.unpack_from('<IIQQQQQQ',data,offset+i*size)
        if entry[0]==1:
            assert entry[7]>=16384 and entry[2]%16384==entry[3]%16384;loads.append(dict(offset=entry[2],vaddr=entry[3],alignment=entry[7]))
    assert loads and b'5.9.2-native7' in data
    report=subprocess.check_output([str(llvm/'bin/llvm-readelf'),'-h','-l','-d',str(binary)],text=True);(a.out/'arm64-elf.txt').write_text(report)
    roots=json.loads((R/'docs/research/zsh-native-terminfo-inputs.json').read_text())['entry_closure']
    assert b'filexplorer-candidate|' in data and all(not any(n.encode()+s in data for s in (b'\0',b'|')) for n in roots)
    inventory=json.loads((R/'shell-candidate/build/candidate/assets/shell-candidate/inventory.json').read_text())
    hostlib=R/'shell-candidate/build/host-authored/prefix/lib/libtinfow.a';armlib=R/'shell-candidate/build/candidate/work/prefix/lib/libtinfow.a'
    assert sha(armlib)==inventory['ncurses_archive_sha256']
    assert sha(hostlib)==sha(R/'shell-candidate/build/proof-snapshots/d01f723/host-authored/prefix/lib/libtinfow.a')
    result=dict(source=source,inputs=inputs,host_binary_sha256=sha(a.host/'Src/zsh'),android_binary_sha256=sha(binary),android_load_segments=loads,modules=inventory['modules'],upstream_functions=[],ncurses_source_archive_sha256=inventory['ncurses_source_archive_sha256'],host_ncurses_archive_sha256=sha(hostlib),android_ncurses_archive_sha256=sha(armlib),terminfo_entries=['filexplorer-candidate'],terminfo_sha256=inventory['terminfo_sha256'],historical65='EXCLUDED_NOT_CLEARED; root strings absent from actual ARM64 ELF',api=35,ndk='29.0.14206865',clang=subprocess.check_output([str(llvm/'bin/clang'),'--version'],text=True),android_execution='NONE; compile + ELF inspection only',apk='native7 not packaged; prior native6 APK/source/notices snapshots unchanged',proof_files={str(x.relative_to(R)):sha(x) for x in sorted((R/'terminal/tools/zsh-proof/native7').glob('*')) if x.is_file()})
    (a.out/'inputs.json').write_text(json.dumps(result,indent=2)+'\n');print(json.dumps({k:result[k] for k in ('host_binary_sha256','android_binary_sha256','android_load_segments','android_execution')},indent=2))
if __name__=='__main__':main()
