#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Fresh pinned release + native7 + completion, with authored-only source-built tinfo.
Never modifies historical proof trees or executes ARM64. Output root is exclusive.
"""
import hashlib,json,os,subprocess,sys,tarfile
from pathlib import Path
sys.dont_write_bytecode=True
R=Path(__file__).resolve().parents[3];OUT=R/'shell-runtime/build/completion-host'
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def run(args,cwd):
 with (OUT/'build.log').open('a') as f:subprocess.run([str(x) for x in args],cwd=cwd,stdout=f,stderr=subprocess.STDOUT,check=True)
def main():
 OUT.mkdir(parents=True,exist_ok=False)
 archive=R/'shell-runtime/build/generated-shell/downloads/zsh-5.9.2.tar.xz'
 assert sha(archive)=='36fa734374b44783582cec09bcd67822e2f992c779ec1624ab5596df078d2f81'
 zs=OUT/'zsh';zs.mkdir()
 with tarfile.open(archive) as tf:
  for member in tf.getmembers():
   parts=Path(member.name).parts[1:]
   if parts:member.name=str(Path(*parts));tf.extract(member,zs,filter='data')
 for version in ['native','native2','native4','native5','native6','native7']:
  run(['python3',R/f'terminal/tools/zsh-proof/{version}/apply_patch.py',zs],R)
 prefix=R/'shell-candidate/build/host-authored/prefix'
 lib=prefix/'lib/libtinfow.a'
 old=R/'shell-candidate/build/proof-snapshots/d01f723/host-authored/prefix/lib/libtinfow.a'
 assert sha(lib)==sha(old),'exact prior source-built authored tinfo required'
 run([zs/'configure','--disable-dynamic','--disable-dynamic-nss','--disable-gdbm','--disable-pcre','--enable-etcdir=/nonexistent/filexplorer-candidate','--enable-fndir=/nonexistent/filexplorer-candidate/functions',f'CPPFLAGS=-I{prefix}/include -I{prefix}/include/ncursesw',f'LIBS={lib}','CFLAGS=-O2 -MMD'],zs)
 run(['python3',R/'terminal/tools/packaged-shell/select_modules.py',zs/'config.modules'],R)
 run(['make','-j4'],zs)
 inputs={str(p.relative_to(zs)):sha(p) for p in (zs/'Src').rglob('*.c') if p.with_suffix('.o').is_file()}
 assert len(inputs)==56, len(inputs)
 (OUT/'inventory.json').write_text(json.dumps(dict(host_binary_sha256=sha(zs/'Src/zsh'),zsh_archive_sha256=sha(archive),ncurses_archive_sha256=sha(lib),inputs=inputs,modules=[l.split()[0][5:] for l in (zs/'config.modules').read_text().splitlines() if 'link=static' in l],functions=[],android_execution=False),indent=2)+'\n')
 print('Built separate completion HOST variant',sha(zs/'Src/zsh'))
if __name__=='__main__':main()
