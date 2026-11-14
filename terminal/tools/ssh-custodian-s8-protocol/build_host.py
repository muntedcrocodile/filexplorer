#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""New host-only selection; immutable source/native7 inputs, no target shipment."""
import argparse,hashlib,json,re,shutil,subprocess,sys
from pathlib import Path
sys.dont_write_bytecode=True
HERE=Path(__file__).resolve().parent;ROOT=HERE.parents[2];BASE=HERE.parent/'ssh-custodian-s5-retirement'
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def run(args):
 try:return subprocess.check_output([str(x) for x in args],text=True,stderr=subprocess.STDOUT,timeout=90)
 except subprocess.CalledProcessError as e:sys.stderr.write(e.output);raise

def main():
 p=argparse.ArgumentParser();p.add_argument('--shell',required=True,type=Path);p.add_argument('--out',type=Path,default=ROOT/'terminal/build/custodian-s8-protocol');p.add_argument('--case');p.add_argument('--wire-only',action='store_true');a=p.parse_args();a.shell=a.shell.resolve();a.out=a.out.resolve();a.out.mkdir(parents=True,exist_ok=True)
 assert sha(a.shell)=='7d434d8b84082edbb06945551445cb322d879ba1e159945051e4793e2d5540c6'
 cc=Path(shutil.which('cc')).resolve();flags=['-std=c11','-O2','-Wall','-Wextra','-Werror','-fPIE','-pie','-Wl,-z,relro,-z,now']
 common=[HERE/'wire.c',*[BASE/x for x in ('source.c','journal.c','writer.c','output.c','retirement.c')],HERE/'custodian.c']
 recipes={'custodian':common,'bridge':[HERE/'wire.c',HERE/'bridge.c'],'selection-wire-test':[HERE/'wire.c',HERE/'wire_test.c']};records={}
 for name,inputs in recipes.items():
  command=[cc,*flags,*(['-Wl,--wrap=send'] if name=='custodian-send-fault' else []),*inputs,'-o',a.out/name];run(command)
  elf=run(['readelf','-d','--version-info',a.out/name]);needed=re.findall(r'Shared library: \[(.*?)\]',elf);assert set(needed)=={'libc.so.6'}
  records[name]={'sha256':sha(a.out/name),'command':[str(x) for x in command],'needed':needed,'glibc_versions':sorted(set(re.findall(r'GLIBC_\d+\.\d+',elf)))}
 primitive_checks=[run([a.out/name]).strip() for name in ('selection-wire-test',)]
 for check in primitive_checks:print(check)
 result=a.out/('result-'+a.case+'.json' if a.case else 'result.json')
 if not a.wire_only:
  cmd=[sys.executable,'-B',HERE/'protocol_oracle.py','--binaries',a.out,'--shell',a.shell,'--result',result]
  if a.case:cmd+=['--case',a.case]
  print(run(cmd),end='')
 inputs=set([*HERE.glob('*'),*[HERE.parent/'ssh-custodian-s7-snapshot'/x for x in ('snapshot.inc','control.inc','attach.inc','protocol_oracle.py')],*[BASE/x for x in ('source.c','source.h','journal.c','journal.h','writer.c','writer.h','output.c','output.h','retirement.c','retirement.h','query.inc','output.inc','retire.inc','protocol_oracle.py','bridge.c')]])
 inventory={'compiler':{'path':str(cc),'sha256':sha(cc),'version':run([cc,'--version'])},'sources':{str(x.relative_to(ROOT)):sha(x) for x in sorted(inputs) if x.is_file()},'binaries':records,'host_shell_sha256':sha(a.shell),'host_result':None if a.wire_only else json.loads(result.read_text()),'primitive_checks':primitive_checks,'native7_changes':False,'productionSelection':False,'networkDeviceOrDeployment':False}
 (a.out/('inventory-wire-only.json' if a.wire_only else 'inventory-'+a.case+'.json' if a.case else 'inventory.json')).write_text(json.dumps(inventory,indent=2)+'\n')
if __name__=='__main__':main()
