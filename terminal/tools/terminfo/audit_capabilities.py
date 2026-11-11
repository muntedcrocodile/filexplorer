#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Per-field original-data audit, primary source ranges and actual compiled-byte samples.
No upstream terminfo data copied. This host Python links system ncurses, intentionally
checking external consumers of the source-built tic data rather than only linked zsh.
"""
import argparse,curses,hashlib,json,os,re,sys
from pathlib import Path
sys.dont_write_bytecode=True
R=Path(__file__).resolve().parents[3]
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def main():
 p=argparse.ArgumentParser();p.add_argument('--tools',type=Path,required=True);a=p.parse_args()
 source=R/'shell-runtime/terminfo/filexplorer-xterm-256color.terminfo';lock=json.loads((source.parent/'selection.json').read_text())
 assert sha(source)==lock['source_sha256'];assert sha(a.tools/'compiled/x/xterm-256color')==lock['compiled_sha256']
 os.environ['TERMINFO']=str(a.tools.resolve()/'compiled');os.environ['TERMINFO_DIRS']='/nonexistent/filexplorer-audit';curses.setupterm('xterm-256color')
 body=''.join(l.strip() for l in source.read_text().splitlines() if l.strip() and not l.startswith('#'))
 fields=body.split(',')[1:];fields=[f.strip() for f in fields if f.strip()]
 vt='terminal/src/main/java/com/termux/terminal/TerminalEmulator.java';kh='terminal/src/main/java/com/termux/terminal/KeyHandler.java'
 groups=[
 ('defaults',['am','xenl','cols','lines','it'],[(vt,310,325),(vt,462,471),(vt,2290,2335)]),
 ('erase',['bce','clear','ed','el','el1','ech'],[(vt,1485,1525),(vt,1582,1585),(vt,2030,2040)]),
 ('basic',['bel','cr','ht','ind','ri'],[(vt,550,603),(vt,1345,1374),(vt,990,1004)]),
 ('cursor',['cup','home','hpa','vpa','cuu1','cud1','cub1','cuf1','cuu','cud','cub','cuf','cbt','csr','sc','rc','civis','cnorm'],[(vt,1120,1126),(vt,1330,1344),(vt,1456,1484),(vt,1586,1599),(vt,1618,1623),(vt,1666,1681)]),
 ('editing',['ich1','ich','dch1','dch','il1','il','dl1','dl','smir','rmir'],[(vt,1446,1455),(vt,1526,1559),(vt,2043,2058),(vt,2310,2335)]),
 ('attributes',['bold','dim','invis','rev','smul','rmul','smso','rmso','sitm','ritm','sgr0','sgr'],[(vt,1759,1918)]),
 ('indexed-colors',['colors','pairs','setaf','setab','op'],[(vt,1759,1918),('terminal/src/main/java/com/termux/terminal/TextStyle.java',41,90)]),
 ('graphics',['smacs','rmacs','acsc'],[(vt,625,630),(vt,2188,2290)]),
 ('screen-key-modes',['smcup','rmcup','smkx','rmkx'],[(vt,1096,1100),(vt,1155,1179),(vt,1384,1398)]),
 ('keys',['kcuu1','kcud1','kcub1','kcuf1','khome','kend','kpp','knp','kich1','kdch1','kbs','kcbt','kent']+['kf'+str(i) for i in range(1,13)],[(kh,156,300)]),
 ('cpr',['u6','u7'],[(vt,1648,1665)])]
 members={name:(group,refs) for group,names,refs in groups for name in names};rows=[];tsv=[]
 for field in fields:
  name=re.split('[=#]',field)[0];group,refs=members[name]
  item=dict(capability=name,original_field=field,group=group,primary_sources=[dict(path=path,sha256=sha(R/path),lines=[start,end]) for path,start,end in refs],test='AuthoredCapabilitiesTest.'+group.replace('-','_'))
  if '=' in field:
   raw=curses.tigetstr(name);assert raw is not None,name
   args=([2,3] if name in ('cup','csr') else [196] if name=='setaf' else [21] if name=='setab' else [1,1,1,0,1,1,1,0,1] if name=='sgr' else [2] if '%' in field and name!='u6' else [])
   emitted=curses.tparm(raw,*args) if args else raw
   item.update(kind='string',raw_hex=raw.hex(),parameters=args,sample_hex=emitted.hex());tsv.append(name+'\t'+emitted.hex())
  else:
   value=curses.tigetnum(name) if '#' in field else curses.tigetflag(name);assert value>=0,name
   item.update(kind='number' if '#' in field else 'boolean',value=value)
  rows.append(item)
 assert len(rows)==len(members),(len(rows),len(members),set(members)-{r['capability'] for r in rows})
 out=R/'terminal/terminfo-evidence';out.mkdir(exist_ok=True)
 (out/'capabilities.json').write_text(json.dumps(dict(source_sha256=sha(source),selection=lock,source_facts_commit='6e2689f55295fa444be8ac8592c527c2c5ef3253',capabilities=rows,limitations='Only listed capabilities; no full xterm/SSH claim. Numeric pairs is ncurses logical pair capacity, not distinct hardware colors. Builtin fallback and external data share this exact original source.'),indent=2)+'\n')
 (R/'terminal/src/test/resources/terminfo/capabilities.tsv').write_text('\n'.join(tsv)+'\n');print('PASS',len(rows),'capabilities, compiled-data external ncurses lookup and parameterization')
if __name__=='__main__':main()
