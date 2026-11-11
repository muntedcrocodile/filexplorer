#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Inspect actual terminal test APK and source bundle; never execute target code."""
import argparse,hashlib,io,json,os,struct,subprocess,tarfile,zipfile,sys
sys.dont_write_bytecode=True
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parent/'terminfo'))
from verify_variant import validate_data
R=Path(__file__).resolve().parents[2];OUT=R/'terminal/build/production-evidence'
def sha(data):return hashlib.sha256(data).hexdigest()
def main():
 global OUT
 parser=argparse.ArgumentParser(description=__doc__)
 parser.add_argument('--apk',type=Path,default=R/'terminal/build/outputs/apk/androidTest/debug/terminal-debug-androidTest.apk')
 parser.add_argument('--output',type=Path,default=OUT)
 args=parser.parse_args();OUT=args.output
 OUT.mkdir(parents=True,exist_ok=True)
 sdk=Path(os.environ['ANDROID_HOME']);llvm=sdk/'ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64'
 apk=args.apk
 result=dict(test_apk_sha256=sha(apk.read_bytes()),android_execution='NONE; compilation/inspection only',native={},assets={})
 with zipfile.ZipFile(apk) as z:
  for name in ['lib/arm64-v8a/libfilexplorer_zsh.so','lib/arm64-v8a/libfilexplorer_pty.so']:
   data=z.read(name);assert data[:6]==b'\x7fELF\x02\x01' and struct.unpack_from('<H',data,18)[0]==183
   offset=struct.unpack_from('<Q',data,32)[0];size,count=struct.unpack_from('<HH',data,54);loads=[]
   for i in range(count):
    entry=struct.unpack_from('<IIQQQQQQ',data,offset+i*size)
    if entry[0]==1:
     assert entry[7]>=16384 and entry[2]%16384==entry[3]%16384;loads.append(dict(offset=entry[2],vaddr=entry[3],alignment=entry[7]))
   assert loads and z.getinfo(name).compress_type==zipfile.ZIP_DEFLATED
   file=OUT/Path(name).name;file.write_bytes(data)
   elf=subprocess.check_output([str(llvm/'bin/llvm-readelf'),'-h','-l','-d',str(file)],text=True);(OUT/(file.name+'.elf.txt')).write_text(elf)
   result['native'][name]=dict(sha256=sha(data),loads=loads,compression='DEFLATED; installer extraction required')
  prefix='assets/filexplorer-shell/'
  inventory=json.loads(z.read(prefix+'inventory.json'));assert inventory['binary_sha256']==result['native']['lib/arm64-v8a/libfilexplorer_zsh.so']['sha256']
  validate_data(inventory,z.read('lib/arm64-v8a/libfilexplorer_zsh.so'),lambda name:z.read(prefix+name))
  archive=z.read(prefix+'selected-source.tar');assert sha(archive)==inventory['source_archive_sha256']
  manifest=json.loads(z.read(prefix+'selected-source-manifest.json'))
  with tarfile.open(fileobj=io.BytesIO(archive)) as tf:
   for name,digest in manifest.items():assert sha(tf.extractfile(name).read())==digest,name
   for tree in ['terminal/src/main','core/src/main']:
    for file in (R/tree).rglob('*'):
     if file.is_file() and file.suffix in ('.kt','.java','.c','.h','.xml'):
      key='production/'+str(file.relative_to(R));assert manifest[key]==sha(file.read_bytes()),key
   assert tf.extractfile('ncurses/misc/terminfo.src').read()==z.read(prefix+'notices/authored.terminfo')
   fallback=tf.extractfile('ncurses-generated/ncurses/fallback.c').read()
   assert b'/* fallback entries for: xterm-256color */' in fallback and b'static const TERMTYPE2 fallbacks[1]' in fallback
  binary=z.read('lib/arm64-v8a/libfilexplorer_zsh.so');original=json.loads((R/'docs/research/zsh-native-terminfo-inputs.json').read_text())
  assert all(not any(name.encode()+suffix in binary for suffix in (b'\0',b'|')) for name in original['entry_closure'] if name!='xterm-256color')
  for name in ['Apache-2.0.txt','zsh-LICENCE.txt','ncurses-COPYING.txt','SELECTED-SOURCE-NOTICES.txt','NDK-NOTICE.txt','NDK-toolchain-NOTICE.txt','LLVM-NOTICE.txt','sysroot-NOTICE.txt','clang_source_info.md']:
   assert z.getinfo(prefix+'notices/'+name).file_size>0
  for file in (R/'terminal/src/main/assets/terminal-notices').iterdir():assert z.read('assets/terminal-notices/'+file.name)==file.read_bytes()
  for name in z.namelist():
   if name.startswith(prefix):result['assets'][name]=dict(bytes=z.getinfo(name).file_size,sha256=sha(z.read(name)))
  result['selected_source_files']=len(manifest);result['modules']=inventory['modules'];result['data']='one reviewed original xterm-256color entry; ALL65 original data excluded NOT cleared'
 align=subprocess.check_output([str(sdk/'build-tools/36.0.0/zipalign'),'-P','16','-c','-v','4',str(apk)],text=True);assert 'Verification successful' in align;(OUT/'zipalign.txt').write_text(align)
 signature=subprocess.check_output([str(sdk/'build-tools/36.0.0/apksigner'),'verify','--verbose',str(apk)],text=True);(OUT/'signature.txt').write_text(signature)
 (OUT/'artifacts.json').write_text(json.dumps(result,indent=2)+'\n')
 print(json.dumps({k:result[k] for k in ('test_apk_sha256','native','selected_source_files','modules','data','android_execution')},indent=2))
if __name__=='__main__':main()
