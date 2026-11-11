#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Real host external ncurses counterexamples. No system data copied or shipped."""
import argparse,hashlib,json,os,shutil,subprocess,tempfile
from pathlib import Path
R=Path(__file__).resolve().parents[3]
def main():
 p=argparse.ArgumentParser();p.add_argument('--tools',type=Path,required=True);a=p.parse_args()
 code="import curses,json;curses.setupterm('xterm-256color');print(json.dumps({'loaded_authored':curses.tigetstr('setaf')==b'\\x1b[38;5;%p1%dm'}))"
 results=[]
 with tempfile.TemporaryDirectory(prefix='fx-ti-path-') as temp:
  for spelling,expected in [('家🙂',True),('line\nbreak',False),('tab\tbreak',False),('colon:break',False)]:
   root=Path(temp)/spelling;shutil.copytree(a.tools/'compiled',root)
   env=dict(os.environ,TERMINFO=str(root),TERMINFO_DIRS='/lib/terminfo:/usr/share/terminfo')
   result=json.loads(subprocess.check_output(['/usr/bin/python3','-c',code],env=env,text=True));assert result['loaded_authored']==expected
   results.append(dict(root_component=spelling,exact_compiled_file_exists=True,**result))
 source=a.tools/'ncurses/ncurses/tinfo/db_iterator.c'
 out=dict(host_ncurses=subprocess.check_output(['infocmp','-V'],text=True).strip(),primary_source='ncurses6.6 ncurses/tinfo/db_iterator.c:96-114 trim_formatting and350-397 path splitting/formatting',primary_source_sha256=hashlib.sha256(source.read_bytes()).hexdigest(),cases=results,production_policy='Refuse private TERMINFO root containing colon/LF/TAB before admission; user cwd/home unaffected',system_database_copied=False,android_execution=False)
 (R/'terminal/terminfo-evidence/path-parsing.json').write_text(json.dumps(out,indent=2)+'\n');print('PASS actual Unicode authored lookup; LF/TAB/colon system-fallback counterexamples preserved and explicitly refused by deployer')
if __name__=='__main__':main()
