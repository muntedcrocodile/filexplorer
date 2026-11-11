#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Compile production JNI for actual Linux-owner tests; never execute Android ELF."""
import argparse,hashlib,json,os,shutil,subprocess
from pathlib import Path
R=Path(__file__).resolve().parents[2];OUT=R/'terminal/build/production-host'
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def main():
 p=argparse.ArgumentParser();p.add_argument('--shell',type=Path,required=True);p.add_argument('--variant',choices=['native7','completion','interop'],default='native7');a=p.parse_args()
 global OUT
 if a.variant=='interop':
  OUT=R/'terminal/build/interop-host'
  inventory=a.shell.parent.parent.parent/'inventory.json'
 else:inventory=R/('docs/research/zsh-completion-evidence/host-inputs.json' if a.variant=='completion' else 'docs/research/zsh-native7-inputs.json')
 expected=json.loads(inventory.read_text())['host_binary_sha256']
 assert sha(a.shell)==expected,'Use exact inventoried source-built HOST variant'
 OUT.mkdir(parents=True,exist_ok=True);lib=OUT/'installed-lib';lib.mkdir(exist_ok=True)
 exe=lib/'libfilexplorer_zsh.so'
 if exe.exists():exe.chmod(0o755)
 shutil.copyfile(a.shell,exe);exe.chmod(0o555)
 if a.variant=='interop':
  inv=json.loads(inventory.read_text());tools=Path(inv['host_tools'])
  assets=OUT/'assets/filexplorer-shell/terminfo'
  if assets.exists():shutil.rmtree(assets)
  shutil.copytree(tools/'compiled',assets)
  shutil.copyfile(tools/'manifest.txt',assets/'manifest.txt')
 jdk=Path(os.environ['JAVA_HOME']);source=R/'terminal/src/main/cpp/native_shell.c'
 cmd=['gcc','-shared','-fPIC','-DCANDIDATE_HOST_TEST','-Wall','-Wextra','-Werror',f'-I{jdk}/include',f'-I{jdk}/include/linux',str(source),'-pthread','-o',str(OUT/'libfilexplorer_pty.so')]
 subprocess.run(cmd,check=True)
 (OUT/'inventory.json').write_text(json.dumps(dict(host_shell_sha256=sha(exe),jni_source_sha256=sha(source),jni_sha256=sha(OUT/'libfilexplorer_pty.so'),command=cmd,android_execution=False),indent=2)+'\n')
 print('Prepared actual production JNI/host shell fixture:',OUT)
if __name__=='__main__':main()
