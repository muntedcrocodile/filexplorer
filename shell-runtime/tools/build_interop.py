#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Reusable production native7 source build; derived from preserved candidate recipe. No target executable is run. All artifacts ignored."""
import hashlib,json,os,re,shutil,subprocess,tarfile,urllib.request,sys
sys.dont_write_bytecode=True
import authored_terminfo as authored
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2];MOD=ROOT/'shell-candidate';OUT=ROOT/'shell-runtime/build/generated-interop-shell';WORK=OUT/'work';CACHE=OUT/'downloads'
SDK=Path(os.environ.get('ANDROID_HOME','/opt/toolchains/filexplorer-20261108/android-sdk'))
NDK=SDK/'ndk/29.0.14206865';LLVM=NDK/'toolchains/llvm/prebuilt/linux-x86_64'
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def run(args,cwd,env=None):
 log=OUT/'build.log'
 with log.open('a') as f:
  f.write('\n'+repr([str(x) for x in args])+'\n');f.flush()
  subprocess.run([str(x) for x in args],cwd=cwd,env=env,stdout=f,stderr=subprocess.STDOUT,check=True)
def fetch(name,url,digest):
 p=CACHE/name
 if not p.exists():
  preserved=ROOT/'shell-runtime/build/generated-shell/downloads'/name
  if not preserved.is_file():preserved=ROOT/'shell-candidate/build/candidate/downloads'/name
  if preserved.is_file() and sha(preserved)==digest:shutil.copyfile(preserved,p)
  else:urllib.request.urlretrieve(url,p)
 assert sha(p)==digest,('archive mismatch',name)
 return p
def unpack(archive,dest):
 dest.mkdir()
 with tarfile.open(archive) as tf:
  for member in tf.getmembers():
   parts=Path(member.name).parts[1:]
   if not parts:continue
   member.name=str(Path(*parts));tf.extract(member,dest,filter='data')
def main():
 OUT.mkdir(parents=True,exist_ok=True);CACHE.mkdir(exist_ok=True)
 ztar=fetch('zsh-5.9.2.tar.xz','https://www.zsh.org/pub/zsh-5.9.2.tar.xz','36fa734374b44783582cec09bcd67822e2f992c779ec1624ab5596df078d2f81')
 ntar=fetch('ncurses-6.6.tar.gz','https://invisible-island.net/archives/ncurses/ncurses-6.6.tar.gz','355b4cbbed880b0381a04c46617b7656e362585d52e9cf84a67e2009b749ff11')
 tools=authored.host_tools(ntar);selection=authored.verify_lock(tools)
 recipe=[authored.SOURCE, ROOT/'shell-runtime/terminfo/selection.json',ROOT/'shell-runtime/tools/authored_terminfo.py']+[p for p in (MOD/'src').rglob('*') if p.is_file()]+[p for p in (MOD/'tools').glob('*') if p.is_file()]+[MOD/'build.gradle.kts',ROOT/'terminal/tools/packaged-shell/select_modules.py',NDK/'source.properties',LLVM/'clang_source_info.md']
 for folder in (ROOT/'terminal/tools/zsh-proof').glob('native*'):
  if folder.is_dir():recipe += [p for p in folder.glob('*') if p.suffix=='.patch' or p.name in ('source-lock.json','apply_patch.py')]
 recipe += [Path(__file__), ROOT/'shell-runtime/build.gradle.kts', ROOT/'terminal/terminfo-evidence/capabilities.json']
 recipe += list((ROOT/'terminal').glob('*.md'))
 for tree in [ROOT/'terminal/src/main', ROOT/'core/src/main']:
  recipe += [p for p in tree.rglob('*') if p.is_file()]
 stamp=hashlib.sha256(''.join(sha(x) for x in sorted(recipe)).encode()).hexdigest()
 marker=OUT/'complete.json'
 if marker.exists() and json.loads(marker.read_text())['recipe']==stamp:
  inv=json.loads((OUT/'assets/filexplorer-shell/inventory.json').read_text())
  for name,digest in json.loads(marker.read_text())['assets'].items():assert sha(OUT/'assets'/name)==digest,('asset cache changed',name)
  assert sha(OUT/'jniLibs/arm64-v8a/libfilexplorer_zsh.so')==inv['binary_sha256'];print('Verified source-built candidate cache');return
 if WORK.exists():shutil.rmtree(WORK)
 WORK.mkdir();(OUT/'build.log').write_text('')
 zs=WORK/'zsh';ns=WORK/'ncurses';nb=WORK/'ncurses-build';prefix=WORK/'prefix';unpack(ztar,zs);unpack(ntar,ns);nb.mkdir()
 # Data selection is deliberately different from native6 research binary.
 # Replace upstream data BEFORE generation; no original65 compiled/installed.
 shutil.copyfile(authored.verify_source(),ns/'misc/terminfo.src')
 for version in ['native','native2','native4','native5','native6','native7']:
  run(['python3',ROOT/f'terminal/tools/zsh-proof/{version}/apply_patch.py',zs],ROOT)
 env=dict(os.environ,CC=str(LLVM/'bin/aarch64-linux-android35-clang'),AR=str(LLVM/'bin/llvm-ar'),RANLIB=str(LLVM/'bin/llvm-ranlib'))
 run([ns/'configure',f'--srcdir={ns}',f'--prefix={prefix}','--host=aarch64-linux-android','--build=x86_64-pc-linux-gnu','--with-termlib','--without-shared','--without-debug','--without-progs','--without-tests','--without-ada','--without-cxx','--without-cxx-binding','--without-manpages','--disable-db-install','--disable-database','--disable-home-terminfo','--with-terminfo-dirs=/nonexistent/filexplorer-candidate','--with-default-terminfo-dir=/nonexistent/filexplorer-candidate','--with-termpath=/nonexistent/filexplorer-candidate','--with-fallbacks=xterm-256color',f'--with-tic-path={tools}/prefix/bin/tic',f'--with-infocmp-path={tools}/prefix/bin/infocmp','CFLAGS=-O2 -fPIC -MMD'],nb,env)
 run(['make','-j4'],nb,env);run(['make','install.libs','install.includes'],nb,env)
 flags=f'-pie -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 -Wl,-Map,{OUT}/zsh-link.map'
 run([zs/'configure','--host=aarch64-linux-android','--build=x86_64-pc-linux-gnu','--disable-dynamic','--disable-dynamic-nss','--disable-gdbm','--disable-pcre','--enable-etcdir=/nonexistent/filexplorer-candidate','--enable-fndir=/nonexistent/filexplorer-candidate/functions',f'CPPFLAGS=-I{prefix}/include -I{prefix}/include/ncursesw',f'LIBS={prefix}/lib/libtinfow.a','CFLAGS=-O2 -fPIE -MMD',f'LDFLAGS={flags}'],zs,env)
 run(['python3',ROOT/'terminal/tools/packaged-shell/select_modules.py',zs/'config.modules'],ROOT)
 run(['make','-j4'],zs,env)
 lib=prefix/'lib/libtinfow.a';fallback=nb/'ncurses/fallback.c'
 authored.verify_fallback(fallback)
 assert '#define NCURSES_USE_DATABASE 0' in (nb/'include/term.h').read_text()
 # Binary data guard: original root/closure terminal names must not be strings.
 original=json.loads((ROOT/'docs/research/zsh-native-terminfo-inputs.json').read_text())
 strings=subprocess.check_output([str(LLVM/'bin/llvm-strings'),str(zs/'Src/zsh')],text=True).splitlines()
 assert not ((set(original['entry_closure'])-{authored.NAME}) & set(strings))
 assert authored.sha(authored.SOURCE)==selection['source_sha256'] and authored.sha(tools/'compiled/x'/authored.NAME)==selection['compiled_sha256']
 target=OUT/'jniLibs/arm64-v8a';target.mkdir(parents=True,exist_ok=True);shutil.copyfile(zs/'Src/zsh',target/'libfilexplorer_zsh.so')
 assets=OUT/'assets/filexplorer-shell'
 if assets.exists():shutil.rmtree(assets)
 assets.mkdir(parents=True);notices=assets/'notices';notices.mkdir()
 shutil.copytree(tools/'compiled',assets/'terminfo')
 shutil.copyfile(tools/'manifest.txt',assets/'terminfo/manifest.txt')
 shutil.copyfile(ROOT/'shell-runtime/terminfo/selection.json',assets/'terminfo/selection.json')
 shutil.copyfile(ROOT/'terminal/terminfo-evidence/capabilities.json',notices/'authored-capability-matrix.json')
 for name,path in [('zsh-LICENCE.txt',zs/'LICENCE'),('ncurses-COPYING.txt',ns/'COPYING'),('Apache-2.0.txt',MOD/'tools/Apache-2.0.txt'),('authored.terminfo',authored.SOURCE),('NDK-NOTICE.txt',NDK/'NOTICE'),('NDK-toolchain-NOTICE.txt',NDK/'NOTICE.toolchain'),('LLVM-NOTICE.txt',LLVM/'NOTICE'),('sysroot-NOTICE.txt',LLVM/'sysroot/NOTICE'),('clang_source_info.md',LLVM/'clang_source_info.md'),('toolchain-manifest.xml',LLVM/'manifest_13989888.xml')]:shutil.copyfile(path,notices/name)
 # Full selected C + generated C + all relevant headers/scripts, retaining
 # embedded full per-file license texts (including exceptions deep in files).
 sources={}
 base=json.loads((ROOT/'docs/research/zsh-native6-inputs.json').read_text())
 for item in base['inputs']:sources['zsh/'+item['path']]=zs/item['path']
 for name in ['compctl.c','complete.c','compcore.c','compmatch.c','compresult.c','compctl.mdd','complete.mdd']:
  sources['zsh/Src/Zle/'+name]=zs/'Src/Zle'/name
 members=subprocess.check_output([str(LLVM/'bin/llvm-ar'),'t',str(lib)],text=True).splitlines()
 for member in members:
  candidates=list(nb.rglob(Path(member).stem+'.c')) or list((ns/'ncurses').rglob(Path(member).stem+'.c'))
  assert len(candidates)==1,(member,candidates)
  p=candidates[0];sources['ncurses-generated/'+str(p.relative_to(nb)) if p.is_relative_to(nb) else 'ncurses/'+str(p.relative_to(ns))]=p
 for tree,label in [(zs,'zsh'),(ns,'ncurses'),(nb,'ncurses-generated')]:
  for p in tree.rglob('*'):
   if p.is_file() and (p.suffix in ('.h','.pro','.mdh','.sh') or p.name in ('configure','config.modules','config.h','ncurses_cfg.h','Caps','COPYING','LICENCE')):sources[label+'/'+str(p.relative_to(tree))]=p
 sources['ncurses/misc/terminfo.src']=ns/'misc/terminfo.src'
 sources['recipe/authored_terminfo.py']=ROOT/'shell-runtime/tools/authored_terminfo.py'
 sources['recipe/terminfo-selection.json']=ROOT/'shell-runtime/terminfo/selection.json'
 sources['recipe/authored-capability-matrix.json']=ROOT/'terminal/terminfo-evidence/capabilities.json'
 for version in ['native','native2','native4','native5','native6','native7']:
  for p in (ROOT/f'terminal/tools/zsh-proof/{version}').glob('*'):
   if p.suffix in ('.patch','.json') or p.name=='apply_patch.py':sources['recipe/'+version+'/'+p.name]=p
 for p in (MOD/'tools').glob('*'):
  if p.is_file():sources['recipe/candidate/'+p.name]=p
 sources['recipe/candidate/build.gradle.kts']=MOD/'build.gradle.kts'
 sources['recipe/select_modules.py']=ROOT/'terminal/tools/packaged-shell/select_modules.py'
 sources['recipe/zsh-native6-inputs.json']=ROOT/'docs/research/zsh-native6-inputs.json'
 for p in (MOD/'src').rglob('*'):
  if p.is_file():sources['candidate/'+str(p.relative_to(MOD))]=p
 for tree in [ROOT/'terminal/src/main', ROOT/'core/src/main', ROOT/'shell-runtime']:
  for p in tree.rglob('*'):
   if p.is_file() and 'build' not in p.relative_to(tree).parts and p.suffix in ('.kt','.java','.c','.h','.py','.kts','.xml'):
    sources['production/'+str(p.relative_to(ROOT))]=p
 for p in (ROOT/'terminal').glob('*.md'):sources['production/terminal/'+p.name]=p
 with tarfile.open(assets/'selected-source.tar','w') as tf:
  for name,p in sorted(sources.items()):tf.add(p,arcname=name,recursive=False)
 manifest={name:sha(p) for name,p in sorted(sources.items())}
 comments=[]
 for name,p in sorted(sources.items()):
  if p.suffix in ('.c','.h','.pro','.mdh'):
   comments.append('\n===== '+name+' =====\n'+'\n'.join(re.findall(r'/\*.*?\*/',p.read_text(errors='replace'),flags=re.S)))
 (notices/'SELECTED-SOURCE-NOTICES.txt').write_text(''.join(comments))
 (assets/'selected-source-manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
 dossier=dict(original_source_sha256=original['source_sha256'],original_entries=original['entry_closure'],selection='ALL65_ORIGINAL_DATA_EXCLUDED_NOT_CLEARED',same_name_exception=dict(name=authored.NAME,source_sha256=selection['source_sha256'],compiled_sha256=selection['compiled_sha256'],fallback_count=1),replacement='original Apache2 authored supported VT entry, no use= inheritance',database_reads=False)
 (assets/'terminfo-exclusion.json').write_text(json.dumps(dossier,indent=2)+'\n')
 (assets/'SOURCE-AND-OBLIGATIONS.txt').write_text('''SOURCE-BUILT PACKAGED ZSH NATIVE7. User-selected under ADR0007; Android runtime acceptance remains required.
Selected zsh main/zle/zleparameter/parameter/system/complete/compctl; no optional Functions or completion database.
Basic builtin/PATH/filename completion is compiled; no compinit/command-specific function suite is shipped.
Full selected source and embedded per-file licenses are in selected-source.tar.
Zsh permissive licence and individual Spencer/ISC/BSD notices remain applicable.
Ncurses MIT-style copying/non-endorsement notices apply to code/generators.
New FileXplorer patch/bridge/Java/terminfo are Apache-2.0, modified versions marked by patch chain.
Original65 historical terminfo entries are NOT cleared and NOT included as data.
Linked shell has no database read; exactly one ORIGINAL authored fallback named xterm-256color.
External applications receive verified searchable compiled data via TERMINFO; tested VT subset is not full xterm or SSH parity.
NDK/LLVM/sysroot full notice bundles are conservatively included, some cover unused components.
Compiler runtime Apache2 WITH LLVM-exception and applicable per-file notices apply.
No optional GPL shell functions selected. GPL is permitted if later selected, with actual corresponding-source/relink obligations.
Host Python/make/GCC/tic/infocmp/system libraries are build tools, not redistributed Android runtime.
Do not copy host LGPL glibc/libtinfo binaries into this APK.
No written-source-offer substitute: selected source accompanies this APK, plus verified upstream fetch/build recipe.
Original archives (not repackaged here): https://www.zsh.org/pub/zsh-5.9.2.tar.xz
https://invisible-island.net/archives/ncurses/ncurses-6.6.tar.gz
NDK r29 source/notice provenance: bundled clang_source_info.md and toolchain manifest.
Runtime bionic libc/libm/libdl are supplied by Android, not copied from the device.
Actual linked CRT/compiler members are recorded in bundled linker map; NDK full source tree is not bundled.
Before distribution review compiler source mapping/notice scope and complete Android runtime/adoption validation.
''')
 shutil.copyfile(OUT/'zsh-link.map',assets/'zsh-link.map')
 sdk_objects={}
 for name in ['crtbegin_dynamic.o','crtend_android.o','crtbegin_so.o','crtend_so.o','crt_pad_segment.o']:
  p=LLVM/'sysroot/usr/lib/aarch64-linux-android/35'/name
  sdk_objects[str(p.relative_to(NDK))]=sha(p)
 (assets/'sdk-static-objects.json').write_text(json.dumps(dict(objects=sdk_objects,source_provenance='Full bundled NDK/sysroot notices and clang_source_info/toolchain manifest; BSD CRT has no written-source-offer requirement. LLVM runtime licence/exception applies to any actually linked builtin members, see linker map.',builtin_archive_members_present='libclang_rt.builtins' in (OUT/'zsh-link.map').read_text()),indent=2)+'\n')
 compiled={str(p.relative_to(zs)):sha(p) for p in (zs/'Src').rglob('*.c') if p.with_suffix('.o').is_file()}
 assert len(compiled)==56
 inv=dict(compiled_zsh_inputs=compiled,recipe=stamp,binary_sha256=sha(target/'libfilexplorer_zsh.so'),ncurses_archive_sha256=sha(lib),fallback_sha256=sha(fallback),terminfo_sha256=sha(authored.SOURCE),terminfo_compiled_sha256=selection['compiled_sha256'],terminfo_manifest_sha256=selection['manifest_sha256'],terminfo_generation=selection['generation'],source_archive_sha256=sha(assets/'selected-source.tar'),zsh_archive_sha256=sha(ztar),ncurses_source_archive_sha256=sha(ntar),modules=base['modules']+['zsh/complete','zsh/compctl'],upstream_functions=[],selected_c_count=56+len(members),terminfo_entries=[authored.NAME],excluded_original_entries=len(original['entry_closure']),use_database=False,ndk='29.0.14206865',api=35,clang=subprocess.check_output([str(LLVM/'bin/clang'),'--version'],text=True),host_tic=json.loads((tools/'complete.json').read_text()))
 (assets/'inventory.json').write_text(json.dumps(inv,indent=2)+'\n');marker.write_text(json.dumps(dict(recipe=stamp,assets={str(p.relative_to(OUT/'assets')):sha(p) for p in (OUT/'assets').rglob('*') if p.is_file()})))
 print('Built source-verified native7 interoperability runtime:',inv['binary_sha256'])
if __name__=='__main__':main()
