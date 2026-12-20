#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Pinned host tic and ORIGINAL data. Host tools are never packaged/executed on Android."""
import hashlib,json,os,re,shutil,struct,subprocess,tarfile,sys
sys.dont_write_bytecode=True
from pathlib import Path
R=Path(__file__).resolve().parents[2]
NAME='xterm-256color'
SOURCE=R/'shell-runtime/terminfo/filexplorer-xterm-256color.terminfo'
SOURCE_SHA='f8fcf41e57f88fd09e115aafdb97d704b60019e64a6c84e0e1b87a2f279da911'
NCURSES_SHA='355b4cbbed880b0381a04c46617b7656e362585d52e9cf84a67e2009b749ff11'
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def unpack(archive,dest):
 dest.mkdir()
 with tarfile.open(archive) as tf:
  for member in tf.getmembers():
   parts=Path(member.name).parts[1:]
   if parts:member.name=str(Path(*parts));tf.extract(member,dest,filter='data')
def verify_source():
 if sha(SOURCE)!=SOURCE_SHA:
  raise ValueError('Approved original source changed; review required')
 lines=[l for l in SOURCE.read_text().splitlines() if l and not l.startswith('#')]
 assert lines[0].split('|')[0]==NAME and not any('use=' in l for l in lines)
 assert len([l for l in lines if not l[0].isspace()])==1
 return SOURCE

def host_tools(archive, work):
 verify_source();assert sha(archive)==NCURSES_SHA
 compiler=subprocess.check_output(['gcc','--version'],text=True).splitlines()[0]
 recipe=hashlib.sha256((sha(Path(__file__))+NCURSES_SHA+SOURCE_SHA+compiler).encode()).hexdigest()
 out=work/'terminfo-tools';marker=out/'complete.json'
 out.mkdir(parents=True,exist_ok=False);src=out/'ncurses';build=out/'build';prefix=out/'prefix';unpack(archive,src);build.mkdir()
 # Replace upstream database before any generation. Tool build installs NO database.
 shutil.copyfile(SOURCE,src/'misc/terminfo.src')
 def run(args,cwd):
  env=dict(os.environ,CC='gcc',AR='ar',RANLIB='ranlib',LC_ALL='C')
  with (out/'build.log').open('a') as log:
   log.write(repr([str(x) for x in args])+'\n');log.flush()
   subprocess.run([str(x) for x in args],cwd=cwd,env=env,stdout=log,stderr=subprocess.STDOUT,check=True)
 run([src/'configure',f'--srcdir={src}',f'--prefix={prefix}','--without-shared','--without-debug','--without-tests','--without-ada','--without-cxx','--without-cxx-binding','--without-manpages','--without-gpm','--without-sysmouse','--with-termlib','--disable-db-install','--disable-home-terminfo','--with-terminfo-dirs=/nonexistent/filexplorer-authored','--with-default-terminfo-dir=/nonexistent/filexplorer-authored','CFLAGS=-O2 -fPIC'],build)
 run(['make','-j4'],build);run(['make','install.progs','install.libs','install.includes'],build)
 target=out/'compiled';target.mkdir();run([prefix/'bin/tic','-x','-o',target,SOURCE],out)
 files=[p for p in target.rglob('*') if p.is_file()];assert files==[target/'x'/NAME],files
 data=files[0].read_bytes();assert len(data)<8192 and struct.unpack_from('<H',data)[0]==0x021e,'Expected32-bit LE terminfo'
 digest=sha(files[0]);generation=SOURCE_SHA+'-'+digest+'-ti32v1'
 text=f'FXTERMINFO1\nterm={NAME}\nsource={SOURCE_SHA}\ncompiled={digest}\nsize={len(data)}\nformat=terminfo32-le-v1\nentry=x/{NAME}\ngeneration={generation}\n'
 (out/'manifest.txt').write_text(text)
 inv=dict(recipe=recipe,source_sha256=SOURCE_SHA,ncurses_archive_sha256=NCURSES_SHA,compiled_sha256=digest,compiled_bytes=len(data),manifest_sha256=sha(out/'manifest.txt'),generation=generation,format='terminfo32-le-v1',tic_version=subprocess.check_output([str(prefix/'bin/tic'),'-V'],text=True).strip(),tic_binary_sha256=sha(prefix/'bin/tic'),host_compiler=compiler,host_tools_not_shipped=True)
 marker.write_text(json.dumps(inv,indent=2)+'\n');return out

LOCK = SOURCE.with_name('selection.json')


def verify_lock(compiled, manifest):
    lock = json.loads(LOCK.read_text())
    digest = sha(compiled)
    expected = dict(term=NAME, entry='x/' + NAME, source_sha256=sha(verify_source()),
                    compiled_sha256=digest, manifest_sha256=sha(manifest),
                    compiled_bytes=compiled.stat().st_size, format='terminfo32-le-v1',
                    generation=SOURCE_SHA + '-' + digest + '-ti32v1', expected_fallback_count=1)
    if any(lock.get(key) != value for key, value in expected.items()):
        raise ValueError('Authored terminfo does not match selection.json')
    return lock


def verify_fallback(path):
    text = path.read_text()
    # Match the complete alias list to the sole approved entry. No external
    # research snapshot or historical list of disallowed names is needed.
    entry = next(line for line in SOURCE.read_text().splitlines() if line.startswith(NAME + '|'))
    aliases = re.findall(r'static char (\w+_alias_data)\[\] = "([^"]*)";', text)
    if (aliases != [('xterm_256color_alias_data', entry.rstrip(','))]
            or text.count('/* fallback entries for: ' + NAME + ' */') != 1
            or text.count('static const TERMTYPE2 fallbacks[1]') != 1):
        raise ValueError('Unexpected ncurses fallback')
