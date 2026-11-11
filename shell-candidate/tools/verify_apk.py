#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Inspect real APK/ELF/assets; runs host inspection tools only, never Android code."""
import hashlib,io,json,os,struct,subprocess,tarfile,zipfile
from pathlib import Path
R=Path(__file__).resolve().parents[2];M=R/'shell-candidate';O=M/'build/candidate';E=M/'build/evidence';E.mkdir(parents=True,exist_ok=True)
SDK=Path(os.environ.get('ANDROID_HOME','/opt/toolchains/filexplorer-20261108/android-sdk'))
NDK=SDK/'ndk/29.0.14206865';LLVM=NDK/'toolchains/llvm/prebuilt/linux-x86_64'
def digest(b):return hashlib.sha256(b).hexdigest()
def elf(data,name):
 assert data[:6]==b'\x7fELF\x02\x01' and struct.unpack_from('<H',data,18)[0]==183 and struct.unpack_from('<H',data,16)[0]==3
 off=struct.unpack_from('<Q',data,32)[0];size,count=struct.unpack_from('<HH',data,54);loads=[]
 for i in range(count):
  p=struct.unpack_from('<IIQQQQQQ',data,off+i*size)
  if p[0]==1:
   assert p[7]>=16384 and p[2]%16384==p[3]%16384
   loads.append(dict(offset=p[2],vaddr=p[3],alignment=p[7]))
 assert loads
 file=E/Path(name).name;file.write_bytes(data)
 report=subprocess.check_output([str(LLVM/'bin/llvm-readelf'),'-h','-l','-d',str(file)],text=True)
 (E/(Path(name).name+'.elf.txt')).write_text(report)
 return dict(sha256=digest(data),load_segments=loads,elf_report=str(file)+'.elf.txt',needed=[x for x in report.splitlines() if 'NEEDED' in x])
def main():
 apk=M/'build/outputs/apk/debug/shell-candidate-debug.apk';test=M/'build/outputs/apk/androidTest/debug/shell-candidate-debug-androidTest.apk'
 results=dict(apk_sha256=digest(apk.read_bytes()),apk_path=str(apk),instrumentation_apk_sha256=digest(test.read_bytes()),target_execution='NONE; APK and instrumentation compile only',native={},assets={})
 with zipfile.ZipFile(apk) as z:
  names=z.namelist();assert not any(n.startswith('kotlin/') for n in names)
  assert not any('terminfo/' in n or 'termcap/' in n for n in names)
  for name in ['lib/arm64-v8a/libfilexplorer_zsh_candidate.so','lib/arm64-v8a/libcandidate_probe.so']:
   data=z.read(name);info=z.getinfo(name);assert info.compress_type==zipfile.ZIP_DEFLATED
   entry=elf(data,name);entry['zip_compression']='DEFLATED; installer extraction, not mmap-from-APK';entry['zip_header_offset']=info.header_offset;results['native'][name]=entry
  main_binary=z.read('lib/arm64-v8a/libfilexplorer_zsh_candidate.so')
  inv=json.loads(z.read('assets/shell-candidate/inventory.json'));assert digest(main_binary)==inv['binary_sha256']
  assert inv['terminfo_entries']==['filexplorer-candidate'] and inv['use_database']==False and inv['excluded_original_entries']==65
  original=json.loads((R/'docs/research/zsh-native-terminfo-inputs.json').read_text())
  assert all(not any(x.encode()+suffix in main_binary for suffix in (b'\0',b'|')) for x in original['entry_closure'])
  lib=(O/'work/prefix/lib/libtinfow.a').read_bytes();assert digest(lib)==inv['ncurses_archive_sha256']
  assert all(not any(x.encode()+suffix in lib for suffix in (b'\0',b'|')) for x in original['entry_closure'])
  fallback=subprocess.check_output([str(LLVM/'bin/llvm-ar'),'p',str(O/'work/prefix/lib/libtinfow.a'),'fallback.o'])
  assert b'filexplorer-candidate|' in fallback and all(not any(x.encode()+suffix in fallback for suffix in (b'\0',b'|')) for x in original['entry_closure'])
  required=['Apache-2.0.txt','candidate.terminfo','zsh-LICENCE.txt','ncurses-COPYING.txt','NDK-NOTICE.txt','NDK-toolchain-NOTICE.txt','LLVM-NOTICE.txt','sysroot-NOTICE.txt','SELECTED-SOURCE-NOTICES.txt','clang_source_info.md','toolchain-manifest.xml']
  for n in required:assert z.getinfo('assets/shell-candidate/notices/'+n).file_size>0
  term=z.read('assets/shell-candidate/notices/candidate.terminfo');assert digest(term)==inv['terminfo_sha256'] and b'use=' not in b'\n'.join(x for x in term.splitlines() if not x.startswith(b'#'))
  archive=z.read('assets/shell-candidate/selected-source.tar');assert digest(archive)==inv['source_archive_sha256']
  source_manifest=json.loads(z.read('assets/shell-candidate/selected-source-manifest.json'))
  with tarfile.open(fileobj=io.BytesIO(archive)) as tf:
   for name,sha in source_manifest.items():assert digest(tf.extractfile(name).read())==sha,name
   assert tf.extractfile('ncurses/misc/terminfo.src').read()==term
   fallback_source=tf.extractfile('ncurses-generated/ncurses/fallback.c').read();assert digest(fallback_source)==inv['fallback_sha256']
   assert b'fallbacks[1]' in fallback_source and b'fallback entries for: filexplorer-candidate' in fallback_source
  for name in names:
   if name.startswith('assets/shell-candidate/'):
    results['assets'][name]=dict(bytes=z.getinfo(name).file_size,sha256=digest(z.read(name)))
  assert b'Lkotlin/' not in z.read('classes.dex')
  results['source_files_verified']=len(source_manifest);results['data_selection']='one authored entry; all historical65 excluded, NOT cleared'
 align=subprocess.check_output([str(SDK/'build-tools/36.0.0/zipalign'),'-P','16','-c','-v','4',str(apk)],text=True)
 (E/'zipalign.txt').write_text(align);assert 'Verification successful' in align
 signatures=subprocess.check_output([str(SDK/'build-tools/36.0.0/apksigner'),'verify','--verbose',str(apk)],text=True);(E/'signature.txt').write_text(signatures)
 results['zip_evidence']='zipalign -P16 -c -v4 PASS; native libraries compressed+extractNativeLibs=true, 16KiB ELF LOAD required after installer extraction. No direct ZIP mmap claim.'
 results['signature']='debug APK signature verified; not release signing'
 (E/'apk-evidence.json').write_text(json.dumps(results,indent=2)+'\n')
 print(json.dumps({k:results[k] for k in ['apk_sha256','instrumentation_apk_sha256','source_files_verified','data_selection','zip_evidence']},indent=2))
if __name__=='__main__':main()
