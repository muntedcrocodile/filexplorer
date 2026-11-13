#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Narrow source-built S5 journal checkpoint. No socket/shell/network/target execution."""
import argparse,hashlib,json,re,shutil,subprocess,sys
from pathlib import Path
sys.dont_write_bytecode=True
HERE=Path(__file__).resolve().parent;ROOT=HERE.parents[2];BASE=HERE.parent/'ssh-custodian-s4-output'
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def run(args):
 try:return subprocess.check_output([str(x) for x in args],text=True,stderr=subprocess.STDOUT,timeout=30)
 except subprocess.CalledProcessError as error:sys.stderr.write(error.output);raise
def main():
 p=argparse.ArgumentParser();p.add_argument('--out',type=Path,default=ROOT/'terminal/build/custodian-s5-retirement');a=p.parse_args();a.out.mkdir(parents=True,exist_ok=True)
 cc=Path(shutil.which('cc')).resolve();flags=['-std=c11','-O2','-Wall','-Wextra','-Werror','-fPIE','-pie','-Wl,-z,relro,-z,now']
 recipes={'retirement-test':['retirement.c','retirement_test.c'],'journal-test':['retirement.c','journal.c','journal_test.c'],'journal-fault-test':['retirement.c','journal.c','journal_fault_test.c'],'journal-retirement-test':['retirement.c','journal.c','journal_retirement_test.c'],'journal-retirement-fault-test':['retirement.c','journal.c','journal_retirement_fault_test.c']}
 records={};checks=[]
 for binary,inputs in recipes.items():
  wraps=['-Wl,--wrap=close'] if binary=='journal-fault-test' else ['-Wl,--wrap=close,--wrap=unlinkat,--wrap=fsync'] if binary=='journal-retirement-fault-test' else []
  args=[cc,*flags,*wraps,BASE/'wire.c',*[HERE/x for x in inputs],'-o',a.out/binary];run(args)
  dynamic=run(['readelf','-d','--version-info',a.out/binary]);needed=re.findall(r'Shared library: \[(.*?)\]',dynamic);assert set(needed)=={'libc.so.6'}
  records[binary]={'sha256':sha(a.out/binary),'command':[str(x) for x in args],'needed':needed,'glibc_versions':sorted(set(re.findall(r'GLIBC_\d+\.\d+',dynamic))),'host_only':True}
  checks.append(run([a.out/binary]).strip())
 inventory={'compiler':{'path':str(cc),'sha256':sha(cc),'version':run([cc,'--version'])},'sources':{str(x.relative_to(ROOT)):sha(x) for x in [*sorted(HERE.glob('*')),BASE/'wire.c',BASE/'wire.h'] if x.is_file()},'binaries':records,'checks':checks,'actorReferenceFenceImplemented':False,'productionSelection':False,'networkDeviceOrShellExecution':False}
 (a.out/'journal-inventory.json').write_text(json.dumps(inventory,indent=2)+'\n');print('\n'.join(checks));print('Journal checkpoint only; source-actor reference fencing/metadata writer integration still required')
if __name__=='__main__':main()
