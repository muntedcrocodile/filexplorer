#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Isolated H1 HOST builder: signed snapshot/deb/source/license closure BEFORE compile."""
import email, gzip, hashlib, json, os, re, shutil, subprocess, sys, tarfile
from pathlib import Path
sys.dont_write_bytecode=True
HERE=Path(__file__).resolve().parent
BASE='sha256:58d908d9de906eac6025c2d1eaa96334969163dadf4e3f92570ff124d3645e64'
ZTAR='36fa734374b44783582cec09bcd67822e2f992c779ec1624ab5596df078d2f81'
NTAR='355b4cbbed880b0381a04c46617b7656e362585d52e9cf84a67e2009b749ff11'
TOP={'gcc-12':'12.2.0-14','libc6-dev':'2.36-9+deb12u9','make':'4.3-4.1','patch':'2.7.6-7'}
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def run(args,**kw):return subprocess.run([str(a) for a in args],check=True,**kw)
def output(args):return subprocess.check_output(args,text=True)
def paras(text):return [email.message_from_string(p) for p in re.split(r'\n\s*\n',text) if p.strip()]
def dump(p,value):Path(p).write_text(json.dumps(value,indent=2,sort_keys=True)+'\n')
def audit():
 out=Path('/runtime');out.mkdir();notice=out/'notices';notice.mkdir();prov=out/'provenance';prov.mkdir()
 status={p['Package']:p for p in paras(Path('/var/lib/dpkg/status').read_text()) if p.get('Status')=='install ok installed'}
 for name,version in TOP.items():assert status[name]['Version']==version,(name,'version drift')
 assert status['libc6']['Version']=='2.36-9+deb12u9'
 # Installed selected tool/runtime dependency closure, including configure's shell tools.
 todo=list(TOP)+['python3','mawk','bash','coreutils','sed','grep','diffutils','findutils','tar','gzip','binutils']
 chosen=set();provided={}
 for name,p in status.items():
  for item in (p.get('Provides') or '').split(','):
   virtual=item.strip().split(' ')[0].split(':')[0]
   if virtual:provided.setdefault(virtual,[]).append(name)
 while todo:
  name=todo.pop()
  if name in chosen:continue
  p=status[name];chosen.add(name)
  for group in ','.join([p.get('Depends',''),p.get('Pre-Depends','')]).split(','):
   if not group.strip():continue
   match=None
   for alternative in group.split('|'):
    m=re.fullmatch(r'\s*([\w.+-]+)(?::[\w-]+)?(?:\s*\((<<|<=|=|>=|>>)\s*([^)]*)\))?\s*',alternative)
    assert m,('Unsupported dependency grammar',alternative)
    candidates=[m[1]] if m[1] in status else provided.get(m[1],[])
    for candidate in candidates:
     if m[2] and subprocess.run(['dpkg','--compare-versions',status[candidate]['Version'],m[2],m[3]],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode:continue
     match=candidate;break
    if match:break
   assert match,('Unresolved selected dependency',group)
   todo.append(match)
 rows=[];sources={};debs=Path('/build-debs');debs.mkdir()
 # Every selected .deb is retrieved through the signed Snapshot APT index and verified.
 run(['apt-get','-o','Acquire::Retries=0','-o','Acquire::http::Timeout=30','download']+[n+'='+status[n]['Version'] for n in sorted(chosen)],cwd=debs)
 for name in sorted(chosen):
  p=status[name];version=p['Version'];items=paras(output(['apt-cache','show',name+'='+version]))
  binary=next(q for q in items if q['Version']==version and q['Architecture'] in ('amd64','all'))
  assert binary['SHA256'] and binary['Filename']
  candidates=[f for f in debs.glob('*.deb') if sha(f)==binary['SHA256']];assert len(candidates)==1,(name,'deb hash')
  source=p.get('Source',name);m=re.fullmatch(r'([^ ]+)(?: \(([^)]+)\))?',source);assert m
  src,ver=m[1],m[2] or version
  if (src,ver) not in sources:
   records=paras(output(['apt-cache','showsrc','--only-source',src]))
   entry=next(q for q in records if q['Version']==ver)
   files=[]
   for line in entry.get('Checksums-Sha256','').splitlines():
    if not line.strip():continue
    digest,size,filename=line.split();assert re.fullmatch('[0-9a-f]{64}',digest)
    files.append(dict(file=filename,sha256=digest,size=int(size),directory=entry['Directory']))
   assert files,('Missing source checksum closure',src,ver)
   sources[(src,ver)]=dict(name=src,version=ver,files=files)
  copyright=Path('/usr/share/doc')/name/'copyright';assert copyright.is_file(),(name,'copyright missing')
  dest=notice/(name+'.copyright');shutil.copyfile(copyright,dest)
  rows.append(dict(package=name,version=version,architecture=binary['Architecture'],deb_filename=binary['Filename'],deb_sha256=binary['SHA256'],deb_bytes=int(binary['Size']),source=src,source_version=ver,license_file=dest.name,license_sha256=sha(dest)))
 shutil.copytree('/usr/share/common-licenses',notice/'common-licenses',symlinks=False)
 shutil.copytree('/usr/share/doc/gcc-12-base',notice/'gcc-12-base',symlinks=False)
 release={str(p):sha(p) for p in Path('/var/lib/apt/lists').iterdir() if p.is_file() and (p.name.endswith('InRelease') or p.name.endswith('Release') or p.name.endswith('Release.gpg'))}
 assert release,'Signed snapshot evidence missing'
 dump(prov/'toolchain-closure.json',dict(base=BASE,snapshot='20250224T000000Z',packages=rows,sources=list(sources.values()),signed_release_files=release,source_archives_downloaded=False,note='Source identities/checksums resolved from signed Sources before compilation; no source-offer/whole-image clearance inferred.'))
 (prov/'all-installed-packages.txt').write_text(output(['dpkg-query','-W']))
 print('AUDITED_BEFORE_COMPILE',len(rows),'binary/deb/license packages',len(sources),'source packages',flush=True)
def unpack(src,dest):
 dest.mkdir()
 with tarfile.open(src) as tf:
  # Exact SHA-pinned release, validated member spelling; Python3.11 has no filter=data.
  for m in tf.getmembers():
   parts=Path(m.name).parts[1:]
   if not parts:continue
   assert not Path(m.name).is_absolute() and '..' not in parts
   if m.issym() or m.islnk():assert not Path(m.linkname).is_absolute() and '..' not in Path(m.linkname).parts
   m.name=str(Path(*parts));tf.extract(m,dest)
def compile_runtime():
 root=Path('/inputs');out=Path('/runtime');assert (out/'provenance/toolchain-closure.json').is_file()
 os.environ.update(CC='gcc-12',AR='ar',RANLIB='ranlib',LC_ALL='C',SOURCE_DATE_EPOCH='1740355200')
 work=Path('/buildwork');work.mkdir();zs=work/'zsh';ns=work/'ncurses';tb=work/'tic-build';nb=work/'tinfo-build';prefix=work/'prefix';tools=work/'tools'
 ztar=root/'zsh-5.9.2.tar.xz';ntar=root/'ncurses-6.6.tar.gz';assert sha(ztar)==ZTAR and sha(ntar)==NTAR
 unpack(ztar,zs);unpack(ntar,ns);tb.mkdir();nb.mkdir()
 authored=root/'filexplorer-xterm-256color.terminfo';assert sha(authored)=='f8fcf41e57f88fd09e115aafdb97d704b60019e64a6c84e0e1b87a2f279da911'
 shutil.copyfile(authored,ns/'misc/terminfo.src')
 for name in ['native','native2','native4','native5','native6','native7']:run(['python3',root/'patches'/name/'apply_patch.py',zs])
 def configure(build,prefix,extra):
  run([ns/'configure','--srcdir='+str(ns),'--prefix='+str(prefix),'--without-shared','--without-debug','--without-tests','--without-ada','--without-cxx','--without-cxx-binding','--without-manpages','--without-gpm','--without-sysmouse','--with-termlib','--disable-db-install','--disable-home-terminfo','--with-terminfo-dirs=/nonexistent/filexplorer-authored','--with-default-terminfo-dir=/nonexistent/filexplorer-authored','CFLAGS=-O2 -fPIC -MMD']+extra,cwd=build)
 configure(tb,tools,[]);run(['make','-j4'],cwd=tb);run(['make','install.progs','install.libs','install.includes'],cwd=tb)
 ti=out/'terminfo';ti.mkdir();run([tools/'bin/tic','-x','-o',ti,authored])
 selected=json.loads((root/'selection.json').read_text());assert sha(ti/'x/xterm-256color')==selected['compiled_sha256']
 configure(nb,prefix,['--without-progs','--disable-database','--with-termpath=/nonexistent/filexplorer-authored','--with-fallbacks=xterm-256color','--with-tic-path='+str(tools/'bin/tic'),'--with-infocmp-path='+str(tools/'bin/infocmp')])
 run(['make','-j4'],cwd=nb);run(['make','install.libs','install.includes'],cwd=nb)
 fallback=(nb/'ncurses/fallback.c').read_text();assert 'static const TERMTYPE2 fallbacks[1]' in fallback and 'filexplorer-candidate' not in fallback
 run([zs/'configure','--disable-dynamic','--disable-dynamic-nss','--disable-gdbm','--disable-pcre','--enable-etcdir=/nonexistent/filexplorer-authored','--enable-fndir=/nonexistent/filexplorer-authored/functions','CPPFLAGS=-I'+str(prefix/'include')+' -I'+str(prefix/'include/ncursesw'),'LIBS='+str(prefix/'lib/libtinfow.a'),'CFLAGS=-O2 -MMD'],cwd=zs)
 run(['python3',root/'select_modules.py',zs/'config.modules']);run(['make','-j4'],cwd=zs)
 bindir=out/'bin';bindir.mkdir();shutil.copyfile(zs/'Src/zsh',bindir/'zsh');os.chmod(bindir/'zsh',0o755)
 run(['gcc-12','-std=c11','-O2','-Wall','-Wextra','-Werror','-fPIE','-pie','-Wl,-z,relro,-z,now',root/'helper.c','-o',bindir/'helper'])
 for source,target in [('fixture-overlay-sshd.conf','sshd.conf'),('run-fixture.sh','run-fixture.sh')]:shutil.copyfile(root/source,out/target)
 source_dir=out/'selected-source';source_dir.mkdir();shutil.copyfile(root/'helper.c',source_dir/'helper.c');shutil.copyfile(root/'build_fixture.py',source_dir/'build_fixture.py')
 inputs={str(p.relative_to(zs)):sha(p) for p in (zs/'Src').rglob('*.c') if p.with_suffix('.o').is_file()};assert len(inputs)==56
 modules=[l.split()[0][5:] for l in (zs/'config.modules').read_text().splitlines() if 'link=static' in l];assert len(modules)==7
 for tree,label in [(zs,'zsh'),(ns,'ncurses'),(nb,'ncurses-generated')]:
  for p in tree.rglob('*'):
   if p.is_file() and ((p.suffix in ('.h','.pro','.mdh','.sh')) or p.name in ('configure','config.modules','config.h','Caps','COPYING','LICENCE') or (label=='zsh' and str(p.relative_to(zs)) in inputs) or (label!='zsh' and p.suffix=='.c' and (p.with_suffix('.o').is_file() or p.name=='fallback.c'))):
    dest=source_dir/label/p.relative_to(tree);dest.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(p,dest)
 members=output(['ar','t',str(prefix/'lib/libtinfow.a')]).splitlines()
 for member in members:
  candidates=list(nb.rglob(Path(member).stem+'.c')) or list((ns/'ncurses').rglob(Path(member).stem+'.c'))
  assert len(candidates)==1,(member,candidates)
  p=candidates[0];base=nb if p.is_relative_to(nb) else ns;label='ncurses-generated' if base==nb else 'ncurses'
  dest=source_dir/label/p.relative_to(base);dest.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(p,dest)
 shutil.copytree(root/'patches',source_dir/'patches');shutil.copyfile(authored,source_dir/authored.name)
 for p in [zs/'LICENCE',ns/'COPYING',root/'Apache-2.0.txt']:shutil.copyfile(p,out/'notices'/('zsh-LICENCE' if p.name=='LICENCE' else 'ncurses-COPYING' if p.name=='COPYING' else p.name))
 for p in sorted(bindir.iterdir()):
  needed=output(['readelf','-d',str(p)]);symbols=output(['readelf','--version-info',str(p)])
  (out/'provenance'/(p.name+'.dynamic.txt')).write_text(needed);(out/'provenance'/(p.name+'.versions.txt')).write_text(symbols)
  versions=re.findall(r'GLIBC_(\d+)\.(\d+)',symbols);assert all((int(a),int(b))<=(2,36) for a,b in versions)
  assert all(x in ('libc.so.6','libm.so.6','libdl.so.2') for x in re.findall(r'Shared library: \[([^]]+)\]',needed))
 dump(out/'provenance/runtime.json',dict(base=BASE,zsh_sha256=sha(bindir/'zsh'),helper_sha256=sha(bindir/'helper'),zsh_archive_sha256=ZTAR,ncurses_archive_sha256=NTAR,inputs=inputs,modules=modules,functions=[],fallback_sha256=sha(nb/'ncurses/fallback.c'),terminfo=selected,native7_unchanged=inputs['Src/fx_control.c']=='921fd5865181d3221c10fc900164e7d3594006187cf8fb03fa6ac4da0dace124',selected_sources={str(p.relative_to(source_dir)):sha(p) for p in source_dir.rglob('*') if p.is_file()},host_proof_only=True,production_mapping=False))
 print('H1 source-built runtime complete; no mapped authority.',flush=True)
def verified_local_base(repo):
 folder=repo/'terminal/build/ssh-helper-h1/base-export';folder.mkdir(parents=True,exist_ok=True);saved=folder/'base.tar';layout=folder/'oci';layout.mkdir(exist_ok=True)
 inspect=json.loads(output(['docker','image','inspect',BASE]))[0]
 assert inspect['Id']==BASE
 if not saved.exists():run(['docker','image','save','-o',saved,BASE])
 with tarfile.open(saved) as archive:
  names=set(archive.getnames())
  def blob(descriptor):
   digest=descriptor['digest'];assert re.fullmatch('sha256:[0-9a-f]{64}',digest)
   data=archive.extractfile('blobs/sha256/'+digest[7:]).read();assert len(data)==descriptor['size'] and hashlib.sha256(data).hexdigest()==digest[7:]
   return data
  top=json.loads(archive.extractfile('index.json').read());root=next(d for d in top['manifests'] if d['digest']==BASE)
  index=json.loads(blob(root));chosen=[d for d in index['manifests'] if d.get('platform')=={'architecture':'amd64','os':'linux'}];assert len(chosen)==1
  descriptor=chosen[0];manifest=json.loads(blob(descriptor));config=json.loads(blob(manifest['config']));assert config['architecture']=='amd64' and config['os']=='linux'
  layers=[]
  for i,layer in enumerate(manifest['layers']):
   data=blob(layer);assert layer['mediaType']=='application/vnd.oci.image.layer.v1.tar+gzip'
   diff='sha256:'+hashlib.sha256(gzip.decompress(data)).hexdigest();assert diff==config['rootfs']['diff_ids'][i]
   layers.append(dict(digest=layer['digest'],diff_id=diff,size=layer['size']))
  assert inspect['RootFS']['Layers']==config['rootfs']['diff_ids']
  for member in archive.getmembers():
   if member.name.startswith('blobs/') and member.isfile():
    assert re.fullmatch('blobs/sha256/[0-9a-f]{64}',member.name)
    data=archive.extractfile(member).read();assert hashlib.sha256(data).hexdigest()==member.name.split('/')[-1]
    target=layout/member.name;target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(data)
  (layout/'oci-layout').write_text('{"imageLayoutVersion":"1.0.0"}')
  dump(layout/'index.json',dict(schemaVersion=2,mediaType='application/vnd.oci.image.index.v1+json',manifests=[descriptor]))
  evidence=dict(original_index=BASE,manifest=descriptor['digest'],config=manifest['config']['digest'],layers=layers,archive_sha256=sha(saved),no_registry_fallback=True)
  dump(folder/'verified.json',evidence)
  return str(layout)+'@'+descriptor['digest'],evidence
def host():
 repo=HERE.parents[2];context=repo/'terminal/build/ssh-helper-h1/context';context.mkdir(parents=True,exist_ok=True);ins=context/'inputs';ins.mkdir(exist_ok=True)
 actual=output(['docker','image','inspect','local/filexplorer-protocols:v1-1000-1000','--format','{{.Id}}']).strip();assert actual==BASE
 base_context,base_evidence=verified_local_base(repo)
 for name in ['build_fixture.py','helper.c','fixture-overlay-sshd.conf','run-fixture.sh']:shutil.copyfile(HERE/name,ins/name)
 for name,digest in [('zsh-5.9.2.tar.xz',ZTAR),('ncurses-6.6.tar.gz',NTAR)]:
  source=repo/'shell-runtime/build/generated-shell/downloads'/name;assert sha(source)==digest;shutil.copyfile(source,ins/name)
 for source,target in [(repo/'shell-runtime/terminfo/filexplorer-xterm-256color.terminfo','filexplorer-xterm-256color.terminfo'),(repo/'shell-runtime/terminfo/selection.json','selection.json'),(repo/'terminal/tools/packaged-shell/select_modules.py','select_modules.py'),(repo/'shell-candidate/tools/Apache-2.0.txt','Apache-2.0.txt')]:shutil.copyfile(source,ins/target)
 for version in ['native','native2','native4','native5','native6','native7']:
  dest=ins/'patches'/version;dest.mkdir(parents=True,exist_ok=True)
  for p in (repo/'terminal/tools/zsh-proof'/version).iterdir():
   if p.suffix in ('.patch','.json') or p.name=='apply_patch.py':shutil.copyfile(p,dest/p.name)
 shutil.copyfile(HERE/'fixture.Dockerfile',context/'Dockerfile')
 recipe=hashlib.sha256(''.join(sha(p) for p in sorted(context.rglob('*')) if p.is_file()).encode()).hexdigest();image='local/filexplorer-h1:'+recipe[:16]
 run(['timeout','600','docker','build','--build-context','fxbase=oci-layout://'+base_context,'--network=default','--pull=false','-t',image,context])
 assert output(['docker','image','inspect','local/filexplorer-protocols:v1-1000-1000','--format','{{.Id}}']).strip()==BASE
 dump(context.parent/'image.json',dict(image=image,id=output(['docker','image','inspect',image,'--format','{{.Id}}']).strip(),recipe=recipe,base=BASE,verified_base=base_evidence))
 print('FILEXPLORER_H1_IMAGE='+image)
if __name__=='__main__':
 if sys.argv[1:]==['--audit']:audit()
 elif sys.argv[1:]==['--compile']:compile_runtime()
 else:host()
