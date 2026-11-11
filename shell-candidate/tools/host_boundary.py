#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Build/run SAME authored-data selection on Linux. Never executes ARM64."""
import os,shutil,subprocess,sys
sys.dont_write_bytecode=True
from pathlib import Path
import build as candidate
R=candidate.ROOT;M=candidate.MOD;H=M/'build/host-authored'
def run(args,cwd,env=None):
 with (H/'build.log').open('a') as f:subprocess.run([str(x) for x in args],cwd=cwd,env=env,stdout=f,stderr=subprocess.STDOUT,check=True)
def main():
 if H.exists():shutil.rmtree(H)
 H.mkdir(parents=True);zs=H/'zsh';nb=H/'ncurses-build';nb.mkdir();prefix=H/'prefix';ns=candidate.WORK/'ncurses'
 candidate.unpack(candidate.CACHE/'zsh-5.9.2.tar.xz',zs)
 for name in ['native','native2','native4','native5','native6']:run(['python3',R/f'terminal/tools/zsh-proof/{name}/apply_patch.py',zs],R)
 run([ns/'configure',f'--srcdir={ns}',f'--prefix={prefix}','--with-termlib','--without-shared','--without-debug','--without-progs','--without-tests','--without-ada','--without-cxx','--without-cxx-binding','--without-manpages','--disable-db-install','--disable-database','--disable-home-terminfo','--with-terminfo-dirs=/nonexistent/filexplorer-candidate','--with-default-terminfo-dir=/nonexistent/filexplorer-candidate','--with-fallbacks=filexplorer-candidate','CFLAGS=-O2 -fPIC'],nb)
 run(['make','-j4'],nb);run(['make','install.libs','install.includes'],nb)
 run([zs/'configure','--disable-dynamic','--disable-gdbm','--disable-pcre',f'CPPFLAGS=-I{prefix}/include -I{prefix}/include/ncursesw',f'LIBS={prefix}/lib/libtinfow.a'],zs)
 run(['python3',R/'terminal/tools/zsh-proof/select_modules.py',zs/'config.modules'],R);run(['make','-j4'],zs)
 shutil.copyfile(zs/'Src/zsh',H/'libfilexplorer_zsh_candidate.so');(H/'libfilexplorer_zsh_candidate.so').chmod(0o555)
 jdk=Path(os.environ.get('JAVA_HOME','/opt/toolchains/filexplorer-20261108/java-17-openjdk-amd64'))
 run(['gcc','-shared','-fPIC','-DCANDIDATE_HOST_TEST','-Wall','-Wextra','-Werror',f'-I{jdk}/include',f'-I{jdk}/include/linux',M/'src/main/cpp/candidate_probe.c','-pthread','-o',H/'libcandidate_probe.so'],R)
 run([jdk/'bin/javac','-d',H,*sorted((M/'src/main/java/dev/muntedcrocodile/filexplorer/candidate').glob('*.java')),M/'tools/HostBoundaryTest.java',M/'tools/ActorBoundsTest.java'],R)
 (H/'home').mkdir()
 run([jdk/'bin/java','-ea',f'-Djava.library.path={H}','-cp',H,'dev.muntedcrocodile.filexplorer.candidate.HostBoundaryTest',H,H/'home'],R)
 run([jdk/'bin/java','-ea',f'-Djava.library.path={H}','-cp',H,'dev.muntedcrocodile.filexplorer.candidate.ActorBoundsTest',H,H/'libfilexplorer_zsh_candidate.so'],R)
 print('PASS source-rebuilt Linux authored-only terminfo/native6/JNI real PTY boundary; NOT Android execution')
if __name__=='__main__':main()
