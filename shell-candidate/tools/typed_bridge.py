#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Separate revision JNI/Java build. Reuses explicit verified host shell; never ARM64 exec."""
import argparse,hashlib,json,os,subprocess
from pathlib import Path
R=Path(__file__).resolve().parents[2];M=R/'shell-candidate'
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def main():
 p=argparse.ArgumentParser();p.add_argument('--shell-dir',type=Path,required=True);p.add_argument('--out',type=Path,required=True);a=p.parse_args()
 out=a.out.resolve();out.mkdir(parents=True,exist_ok=True);shell=a.shell_dir.resolve();jdk=Path(os.environ['JAVA_HOME'])
 sources=sorted((M/'src/main/java/dev/muntedcrocodile/filexplorer/candidate').glob('*.java'))
 tests=[M/'tools'/n for n in ['HostBoundaryTest.java','ActorBoundsTest.java','TypedBridgeTest.java']]
 commands=[['gcc','-shared','-fPIC','-DCANDIDATE_HOST_TEST','-Wall','-Wextra','-Werror',f'-I{jdk}/include',f'-I{jdk}/include/linux',M/'src/main/cpp/candidate_probe.c','-pthread','-o',out/'libcandidate_probe.so'],
           [jdk/'bin/javac','-d',out,*sources,*tests]]
 with (out/'results.txt').open('w') as log:
  for cmd in commands:subprocess.run([str(x) for x in cmd],cwd=R,stdout=log,stderr=subprocess.STDOUT,check=True)
  (out/'home').mkdir(exist_ok=True)
  for test,args in [('HostBoundaryTest',[shell,out/'home']),('ActorBoundsTest',[out,shell/'libfilexplorer_zsh_candidate.so']),('TypedBridgeTest',[shell,out])]:
   subprocess.run([str(jdk/'bin/java'),'-ea',f'-Djava.library.path={out}','-cp',str(out),'dev.muntedcrocodile.filexplorer.candidate.'+test,*map(str,args)],cwd=R,stdout=log,stderr=subprocess.STDOUT,check=True)
 inventory={'host_execution_only':True,'host_shell_sha256':sha(shell/'libfilexplorer_zsh_candidate.so'),'host_jni_sha256':sha(out/'libcandidate_probe.so'),'inputs':{str(x.relative_to(R)):sha(x) for x in [*sources,*tests,M/'src/main/cpp/candidate_probe.c',Path(__file__)]},'results_sha256':sha(out/'results.txt')}
 (out/'inventory.json').write_text(json.dumps(inventory,indent=2)+'\n');print((out/'results.txt').read_text());print('Inventory:',out/'inventory.json')
if __name__=='__main__':main()
