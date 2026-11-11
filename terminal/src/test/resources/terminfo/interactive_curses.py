# SPDX-License-Identifier: Apache-2.0
# Host actual PTY/ncurses workload, not shipped or executed on Android.
import curses,hashlib,json,os,select,sys,time,traceback
from pathlib import Path
root=Path(sys.argv[1]);mode=sys.argv[2]
if mode=='system':
 os.environ.pop('TERMINFO',None)
 os.environ['TERMINFO_DIRS']='/lib/terminfo:/usr/share/terminfo'
info={'mode':mode,'term':os.environ['TERM'],'terminfo':os.environ.get('TERMINFO'),'cwd_before':os.getcwd()}
os.write(1,b'MAIN_RESTORED\r\n')
def run(screen):
 curses.raw();curses.noecho();screen.keypad(True);screen.timeout(8000)
 assert curses.has_colors();curses.start_color();assert curses.COLORS==256
 if mode=='authored':
  entry=Path(os.environ['TERMINFO'])/'x/xterm-256color'
  assert hashlib.sha256(entry.read_bytes()).hexdigest()=='8958dfd2e04f5f819ff72977469f5149a642e4b40c9037267bc6d92525ae1084'
  assert '🙂' in str(entry)
  assert curses.tigetstr('setaf')==b'\x1b[38;5;%p1%dm' # distinguish actual loaded table from system fallback
  info['loaded_authored_capability_verified']=True
 else:
  assert curses.tigetstr('setaf')!=b'\x1b[38;5;%p1%dm'
  info['loaded_system_capability_distinct']=True
 curses.init_pair(1,196,21)
 screen.clear();screen.addstr(2,3,'REAL_TUI',curses.color_pair(1)|curses.A_UNDERLINE)
 screen.addch(4,3,curses.ACS_HLINE);screen.move(6,8);screen.refresh()
 (root/(mode+'.ready')).write_text('ready')
 keys=[screen.get_wch() for _ in range(9)]
 expected=[curses.KEY_UP,curses.KEY_HOME,curses.KEY_END,curses.KEY_PPAGE,curses.KEY_NPAGE,curses.KEY_DC,curses.KEY_F1,'🙂','é']
 assert keys==expected,(keys,expected)
 info['keys']=keys;(root/(mode+'.keys')).write_text('keys')
 resize=screen.get_wch();assert resize==curses.KEY_RESIZE,resize
 info['size']=list(screen.getmaxyx());assert info['size']==[30,100],info
 # Direct actual CPR: the retained engine registers its reply on the original PTY.
 os.write(1,b'\x1b[5;6H\x1b[6n');reply=b'';end=time.monotonic()+8
 while not reply.endswith(b'R') and time.monotonic()<end:
  if select.select([0],[],[],.1)[0]:reply+=os.read(0,64)
 assert reply==b'\x1b[5;6R',reply
 info['cpr_hex']=reply.hex();info['cwd_after']=os.getcwd();assert info['cwd_before']==info['cwd_after']
try:
 curses.wrapper(run)
except BaseException:
 (root/(mode+'.failure')).write_text(traceback.format_exc())
 raise
(root/(mode+'.json')).write_text(json.dumps(info,ensure_ascii=False))
os.write(1,b'\r\nTUI_DONE_'+mode.encode()+b'\r\n')
