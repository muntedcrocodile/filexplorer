#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Source-built HOST-only checks. No package installs/network/target artifact execution."""
import argparse,hashlib,json,re,shutil,subprocess,sys
from pathlib import Path
sys.dont_write_bytecode=True
HERE=Path(__file__).resolve().parent;ROOT=HERE.parents[2]
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def run(args):
 try:return subprocess.check_output([str(x) for x in args],text=True,stderr=subprocess.STDOUT)
 except subprocess.CalledProcessError as error:
  sys.stderr.write(error.output);raise
def main():
 p=argparse.ArgumentParser();p.add_argument('--shell',type=Path,required=True);p.add_argument('--out',type=Path,default=ROOT/'terminal/build/custodian-s4-output');a=p.parse_args();a.out.mkdir(parents=True,exist_ok=True)
 cc=Path(shutil.which('cc')).resolve();flags=['-std=c11','-O2','-Wall','-Wextra','-Werror','-fPIE','-pie','-Wl,-z,relro,-z,now']
 recipes={'output-test':['wire.c','output.c','output_test.c'],'wire-test':['wire.c','wire_test.c'],'journal-test':['wire.c','journal.c','journal_test.c'],'journal-fault-test':['wire.c','journal.c','journal_fault_test.c'],'custodian-peer-fault':['wire.c','source.c','journal.c','writer.c','output.c','custodian.c','peer_fault.c'],'custodian-attach-fault':['wire.c','source.c','journal.c','writer.c','output.c','custodian.c','attach_fault.c'],'bridge':['wire.c','bridge.c'],'writer-test':['wire.c','journal.c','writer.c','writer_test.c'],'custodian':['wire.c','source.c','journal.c','writer.c','output.c','custodian.c']}
 records={}
 for binary,inputs in recipes.items():
  args=[cc,*flags,*(['-Wl,--wrap=close'] if binary in ('journal-fault-test','custodian-peer-fault') else []),*(['-Wl,--wrap=send'] if binary=='custodian-attach-fault' else []),*[HERE/x for x in inputs],'-o',a.out/binary];run(args)
  dynamic=run(['readelf','-d','--version-info',a.out/binary]);needed=re.findall(r'Shared library: \[(.*?)\]',dynamic);assert set(needed)=={'libc.so.6'}
  records[binary]={'sha256':sha(a.out/binary),'command':[str(x) for x in args],'needed':needed,'glibc_versions':sorted(set(re.findall(r'GLIBC_\d+\.\d+',dynamic))),'host_only':True}
 checks=[run([a.out/name]).strip() for name in ('wire-test','journal-test','journal-fault-test','writer-test','output-test')]
 result=a.out/'host-result.json';checks.append(run([sys.executable,'-B',HERE/'protocol_oracle.py','--binaries',a.out,'--shell',a.shell,'--result',result]).strip())
 inventory={'compiler':{'path':str(cc),'sha256':sha(cc),'version':run([cc,'--version'])},'sources':{str(x.relative_to(ROOT)):sha(x) for x in sorted(HERE.rglob('*')) if x.is_file()},'binaries':records,'checks':checks,'host_result':json.loads(result.read_text()),'target_abi_or_shipment_clearance':False,'network_or_device':False}
 (a.out/'inventory.json').write_text(json.dumps(inventory,indent=2)+'\n');print('\n'.join(checks));print('Host source inventory recorded; pinned server sysroot/build/admission remain required')
if __name__=='__main__':main()
