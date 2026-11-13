#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exact standalone host service selection; owned AF_UNIX/PTY only, no network."""
import argparse,hashlib,json,re,shutil,subprocess,sys
from pathlib import Path
sys.dont_write_bytecode=True
HERE=Path(__file__).resolve().parent;ROOT=HERE.parents[2]
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def run(args):
 try:return subprocess.check_output([str(x) for x in args],text=True,stderr=subprocess.STDOUT)
 except subprocess.CalledProcessError as error:sys.stderr.write(error.output);raise
def main():
 p=argparse.ArgumentParser();p.add_argument('--shell',type=Path,required=True);p.add_argument('--out',type=Path,default=ROOT/'terminal/build/custodian-s5-retirement');p.add_argument('--case');a=p.parse_args();a.out.mkdir(parents=True,exist_ok=True)
 cc=Path(shutil.which('cc')).resolve();flags=['-std=c11','-O2','-Wall','-Wextra','-Werror','-fPIE','-pie','-Wl,-z,relro,-z,now']
 common=['wire.c','source.c','journal.c','writer.c','output.c','retirement.c','custodian.c']
 recipes={'custodian':common,'custodian-peer-fault':common+['peer_fault.c'],'custodian-attach-fault':common+['attach_fault.c'],'custodian-retire-queue-fault':common+['retirement_fault.c'],'bridge':['wire.c','bridge.c'],'wire-test':['wire.c','wire_test.c'],'output-test':['wire.c','output.c','output_test.c'],'writer-test':['wire.c','retirement.c','journal.c','writer.c','writer_test.c']}
 records={}
 for binary,inputs in recipes.items():
  wraps=['-Wl,--wrap=close'] if binary=='custodian-peer-fault' else ['-Wl,--wrap=send'] if binary in ('custodian-attach-fault','custodian-retire-queue-fault') else []
  args=[cc,*flags,*wraps,*[HERE/x for x in inputs],'-o',a.out/binary];run(args)
  dynamic=run(['readelf','-d','--version-info',a.out/binary]);needed=re.findall(r'Shared library: \[(.*?)\]',dynamic);assert set(needed)=={'libc.so.6'}
  records[binary]={'sha256':sha(a.out/binary),'command':[str(x) for x in args],'needed':needed,'glibc_versions':sorted(set(re.findall(r'GLIBC_\d+\.\d+',dynamic))),'host_only':True}
 checks=[run([a.out/name]).strip() for name in ('wire-test','writer-test','output-test')]
 result=a.out/('actor-'+a.case+'.json' if a.case else 'actor-result.json')
 args=[sys.executable,'-B',HERE/'protocol_oracle.py','--binaries',a.out,'--shell',a.shell,'--result',result]
 if a.case:args+=['--case',a.case]
 checks.append(run(args).strip())
 inventory={'compiler':{'path':str(cc),'sha256':sha(cc),'version':run([cc,'--version'])},'sources':{str(x.relative_to(ROOT)):sha(x) for x in sorted(HERE.rglob('*')) if x.is_file()},'binaries':records,'checks':checks,'host_result':json.loads(result.read_text()),'target_abi_or_shipment_clearance':False,'network_or_device':False}
 (a.out/('actor-'+a.case+'-inventory.json' if a.case else 'actor-inventory.json')).write_text(json.dumps(inventory,indent=2)+'\n');print('\n'.join(checks));print('Actual actor+writer joint metadata retirement host selection only; no production mapping/admission')
if __name__=='__main__':main()
