#!/usr/bin/env python3
"""Audit trusted pinned source inputs and reviewed patch, optionally Git blobs. No mutation."""
import argparse, difflib, hashlib, pathlib, subprocess, zipfile
parser=argparse.ArgumentParser()
parser.add_argument('source_jar',type=pathlib.Path)
parser.add_argument('--git-ref')
args=parser.parse_args()
root=pathlib.Path(__file__).resolve().parents[1]
repo=root.parent
assert hashlib.sha256(args.source_jar.read_bytes()).hexdigest()=='6de9de4559f12bba6d41789c72f6a2a424514f2d2a3f7f49e2a3c52414db9632'
def read(relative):
 if args.git_ref:return subprocess.check_output(['git','show',args.git_ref+':archive-codecs/'+relative],cwd=repo)
 return (root/relative).read_bytes()
expected={line.split('  ',1)[1]:line.split('  ',1)[0] for line in read('UPSTREAM.sha256').decode().splitlines()}
changed=[];patch=[]
with zipfile.ZipFile(args.source_jar) as source:
 names=sorted(n for n in source.namelist() if not n.endswith('/'))
 assert set(names)==set(expected)
 for name in names:
  original=source.read(name);assert hashlib.sha256(original).hexdigest()==expected[name]
  current=read('upstream/'+name)
  if current!=original:
   changed.append(name)
   patch.extend(difflib.unified_diff(original.decode().splitlines(True),current.decode().splitlines(True),fromfile='a/upstream/'+name,tofile='b/upstream/'+name))
assert changed==sorted('org/apache/commons/compress/archivers/sevenz/'+n+'.java' for n in ['SevenZFile','Coders','AbstractCoder','AES256SHA256Decoder'])
assert ''.join(patch).encode()==read('patches/strict-budget.patch')
for line in read('PATCHES.sha256').decode().splitlines():
 digest,name=line.split('  ',1);assert hashlib.sha256(read(name)).hexdigest()==digest
for line in read('FORK-SOURCES.sha256').decode().splitlines():
 digest,name=line.split('  ',1);assert hashlib.sha256(read(name)).hexdigest()==digest
print('Verified413 source entries:409 exact originals,4 exact reviewed textual changes; compiled-source hashes match '+(args.git_ref or 'working tree'))
