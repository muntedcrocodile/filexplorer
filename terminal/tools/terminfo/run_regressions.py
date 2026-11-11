#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Same verified native7 ELF; test-only TERM/data exec adapter. No bytes/acks translated.
Original harness files/results unchanged; exec preserves parent identity and inherited FDs.
"""
import argparse,hashlib,json,os,subprocess,sys
from pathlib import Path
sys.dont_write_bytecode=True
R=Path(__file__).resolve().parents[3]
def main():
 p=argparse.ArgumentParser();p.add_argument('--host',type=Path,required=True);p.add_argument('--suite',action='append');a=p.parse_args();host=a.host.resolve();inv=json.loads((host/'inventory.json').read_text());binary=host/'zsh/Src/zsh'
 assert hashlib.sha256(binary.read_bytes()).hexdigest()==inv['host_binary_sha256']
 tools=Path(inv['host_tools']);data=tools/'compiled/x/xterm-256color';assert hashlib.sha256(data.read_bytes()).hexdigest()==inv['selection']['compiled_sha256']
 out=host/'interop-regressions';out.mkdir(exist_ok=True);wrapper=out/'term-only-exec.py'
 wrapper.write_text('#!/usr/bin/python3\nimport os,sys\nos.environ["TERM"]="xterm-256color"\nos.environ["TERMINFO"]='+repr(str(tools/'compiled'))+'\nos.execve('+repr(str(binary))+',['+repr(str(binary))+']+sys.argv[1:],os.environ)\n');wrapper.chmod(0o700)
 suites=[('native7',['terminal/tools/zsh-proof/native7/probe.py']),('completion',['terminal/tools/packaged-shell/completion_probe.py'])]+[(v,['terminal/tools/zsh-proof/native7/regressions.py',v]) for v in ['native6','native5','native4','native2','native1']]
 for name,script in suites:
  if a.suite and name not in a.suite:continue
  (out/name).mkdir(exist_ok=True)
  with (out/(name+'.txt')).open('w') as log:
   subprocess.run([sys.executable,*script,'--zsh',str(wrapper)]+(['--scratch',str(out/name)] if name not in ('native1','native2') else []),cwd=R,stdout=log,stderr=subprocess.STDOUT,check=True)
  print(name,(out/(name+'.txt')).read_text().splitlines()[-1],flush=True)
if __name__=='__main__':main()
