#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Fresh original zsh/ncurses, source-built authored fallback,7 modules. HOST only."""
import hashlib,json,os,shutil,subprocess,sys
from pathlib import Path
sys.dont_write_bytecode=True
import authored_terminfo as a
R=a.R

def main():
 archive=R/'shell-runtime/build/generated-shell/downloads/ncurses-6.6.tar.gz'
 tools=a.host_tools(archive);selection=a.verify_lock(tools)
 ztar=R/'shell-runtime/build/generated-shell/downloads/zsh-5.9.2.tar.xz'
 assert a.sha(ztar)=='36fa734374b44783582cec09bcd67822e2f992c779ec1624ab5596df078d2f81'
 recipe=hashlib.sha256((a.sha(Path(__file__))+a.sha(R/'shell-runtime/tools/authored_terminfo.py')+json.dumps(selection,sort_keys=True)).encode()).hexdigest()
 out=R/'shell-runtime/build/interop-host'/recipe[:16];marker=out/'inventory.json'
 if marker.exists():
  inv=json.loads(marker.read_text());assert a.sha(out/'zsh/Src/zsh')==inv['host_binary_sha256'];print(out);return
 out.mkdir(parents=True,exist_ok=False);zs=out/'zsh';ns=out/'ncurses';nb=out/'ncurses-build';prefix=out/'prefix';nb.mkdir()
 a.unpack(ztar,zs);a.unpack(archive,ns);shutil.copyfile(a.verify_source(),ns/'misc/terminfo.src')
 def run(args,cwd):
  with (out/'build.log').open('a') as f:
   f.write(repr([str(x) for x in args])+'\n');f.flush();subprocess.run([str(x) for x in args],cwd=cwd,stdout=f,stderr=subprocess.STDOUT,check=True)
 for version in ['native','native2','native4','native5','native6','native7']:run(['python3',R/f'terminal/tools/zsh-proof/{version}/apply_patch.py',zs],R)
 run([ns/'configure',f'--srcdir={ns}',f'--prefix={prefix}','--with-termlib','--without-shared','--without-debug','--without-progs','--without-tests','--without-ada','--without-cxx','--without-cxx-binding','--without-manpages','--disable-db-install','--disable-database','--disable-home-terminfo','--with-terminfo-dirs=/nonexistent/filexplorer-authored','--with-default-terminfo-dir=/nonexistent/filexplorer-authored','--with-termpath=/nonexistent/filexplorer-authored','--with-fallbacks=xterm-256color',f'--with-tic-path={tools}/prefix/bin/tic',f'--with-infocmp-path={tools}/prefix/bin/infocmp','CFLAGS=-O2 -fPIC -MMD'],nb)
 run(['make','-j4'],nb);run(['make','install.libs','install.includes'],nb);a.verify_fallback(nb/'ncurses/fallback.c')
 lib=prefix/'lib/libtinfow.a'
 run([zs/'configure','--disable-dynamic','--disable-dynamic-nss','--disable-gdbm','--disable-pcre','--enable-etcdir=/nonexistent/filexplorer-authored','--enable-fndir=/nonexistent/filexplorer-authored/functions',f'CPPFLAGS=-I{prefix}/include -I{prefix}/include/ncursesw',f'LIBS={lib}','CFLAGS=-O2 -MMD'],zs)
 run(['python3',R/'terminal/tools/packaged-shell/select_modules.py',zs/'config.modules'],R);run(['make','-j4'],zs)
 inputs={str(p.relative_to(zs)):a.sha(p) for p in (zs/'Src').rglob('*.c') if p.with_suffix('.o').is_file()};assert len(inputs)==56
 modules=[l.split()[0][5:] for l in (zs/'config.modules').read_text().splitlines() if 'link=static' in l];assert len(modules)==7
 members=subprocess.check_output(['ar','t',str(lib)],text=True).splitlines()
 inv=dict(recipe=recipe,host_binary_sha256=a.sha(zs/'Src/zsh'),inputs=inputs,modules=modules,functions=[],ncurses_archive_sha256=a.sha(lib),ncurses_members=members,fallback_sha256=a.sha(nb/'ncurses/fallback.c'),selection=selection,tools_inventory=json.loads((tools/'complete.json').read_text()),host_tools=str(tools),android_execution=False)
 marker.write_text(json.dumps(inv,indent=2)+'\n');print(out);print('HOST binary',inv['host_binary_sha256'])
if __name__=='__main__':main()
