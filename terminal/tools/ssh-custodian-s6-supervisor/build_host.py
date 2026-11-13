#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Source-built supervisor + exact verified unchanged S5 binaries, local owned processes only."""
import argparse,hashlib,json,re,shutil,subprocess,sys
from pathlib import Path
sys.dont_write_bytecode=True
HERE=Path(__file__).resolve().parent;ROOT=HERE.parents[2]
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def run(args):
 try:return subprocess.check_output([str(x) for x in args],text=True,stderr=subprocess.STDOUT)
 except subprocess.CalledProcessError as error:sys.stderr.write(error.output);raise
def main():
 p=argparse.ArgumentParser();p.add_argument('--shell',type=Path,required=True);p.add_argument('--s5-binaries',type=Path,required=True);p.add_argument('--out',type=Path,default=ROOT/'terminal/build/custodian-s6-supervisor');p.add_argument('--case');a=p.parse_args();a.out.mkdir(parents=True,exist_ok=True)
 baseline=json.loads((ROOT/'docs/research/ssh-custodian-s5-actor.json').read_text())
 for name,digest in baseline['sourceInputs'].items():assert sha(ROOT/name)==digest,name
 selected={}
 for name in ('custodian','bridge'):
  original=a.s5_binaries/name;expected=baseline['actorBinaries'][name]['sha256'];assert sha(original)==expected
  shutil.copyfile(original,a.out/name);(a.out/name).chmod(0o755);assert sha(a.out/name)==expected;selected[name]=expected
 cc=Path(shutil.which('cc')).resolve();args=[cc,'-std=c11','-O2','-Wall','-Wextra','-Werror','-fPIE','-pie','-Wl,-z,relro,-z,now',HERE/'supervisor.c','-o',a.out/'supervisor'];run(args)
 fault_args=[cc,'-std=c11','-O2','-Wall','-Wextra','-Werror','-fPIE','-pie','-Wl,-z,relro,-z,now','-Wl,--wrap=close',HERE/'supervisor.c',HERE/'close_fault.c','-o',a.out/'supervisor-close-fault'];run(fault_args)
 dynamic=run(['readelf','-d','--version-info',a.out/'supervisor']);needed=re.findall(r'Shared library: \[(.*?)\]',dynamic);assert set(needed)=={'libc.so.6'}
 result=a.out/('result-'+a.case+'.json' if a.case else 'host-result.json');args_test=[sys.executable,'-B',HERE/'protocol_oracle.py','--binaries',a.out,'--shell',a.shell,'--result',result]
 if a.case:args_test+=['--case',a.case]
 report=run(args_test)
 inventory={'compiler':{'path':str(cc),'sha256':sha(cc),'version':run([cc,'--version'])},'sources':{str(x.relative_to(ROOT)):sha(x) for x in sorted(HERE.glob('*')) if x.is_file()},'supervisor':{'sha256':sha(a.out/'supervisor'),'command':[str(x) for x in args],'needed':needed,'glibc_versions':sorted(set(re.findall(r'GLIBC_\d+\.\d+',dynamic)))},'testOnlyCloseFaultBinary':{'sha256':sha(a.out/'supervisor-close-fault'),'command':[str(x) for x in fault_args]},'unchangedS5Binaries':selected,'originalS5Proof':'docs/research/ssh-custodian-s5-actor.json','result':json.loads(result.read_text()),'noTargetDeploymentOrMappedAuthority':True}
 (a.out/('inventory-'+a.case+'.json' if a.case else 'inventory.json')).write_text(json.dumps(inventory,indent=2)+'\n');print(report.strip())
if __name__=='__main__':main()
