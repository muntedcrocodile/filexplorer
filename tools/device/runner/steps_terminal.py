# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "terminal": the shells on the phone and over SSH. What they print is drawn, not text, so commands write files."""
import re

from checks import Unclear, in_sh, quote
from gestures import Hand
from phone import SHOWN_WORK, WORK
from settings import turned
from steps_connections import connection, ensure, server_folder
from steps_release import terminal_line
from steps_thumbnails import process
from steps_transfers import put
from world import StepFailed

CTRL, C = 113, 31          # Android's key codes
COLOURS = "; ".join(f"printf '\\033[{31 + i}m{word}\\033[0m '" for i, word in enumerate(("red", "green", "yellow", "blue", "purple", "cyan")))
HOSTILE = (r"printf '\033[999999999;1H\033]0;x'", "head -c 2000 /dev/urandom", "head -c 2000 /dev/urandom")
WORDS = in_sh("clear; for i in 1 2 3 4 5 6 7 8 9; do echo first$i second$i third$i; done")


class Shell:
    """The terminal of the active tab. What [ask] runs gets the variables and the folder of this very shell. Its commands write their results into [out], which [read] gets and [drop] removes."""

    def __init__(self, run, out, read, drop):
        self.run, self.out, self.read, self.drop = run, out, read, drop

    def open(self):
        self.run.app.page("Terminal")
        self.run.device.pause(5)
        self.run.app.allow_notifications()

    def ask(self, command, seconds=10):
        """What [command] prints."""
        d = self.run.device
        self.drop()
        terminal_line(self.run, in_sh(f"({command}) > {self.out} 2>&1; echo end >> {self.out}"), wait=1)
        end = d.clock() + seconds
        while not (text := self.read()).endswith("end\n"):
            if d.clock() > end:
                raise StepFailed(f"the terminal does not run {command!r}")
            d.pause(0.5)
        self.drop()
        return text[:-4].strip()

    def size(self):
        found = re.fullmatch(r"(\d+) (\d+)", told := self.ask("stty size < /dev/tty"))
        if not found:
            raise Unclear(f"the shell does not tell its size: {told[:100]}")
        return int(found[1]), int(found[2])


def on_phone(run):
    path = f"{WORK}/terminal-out.txt"
    return Shell(run, path, lambda: run.phone.shell(f"cat {quote(path)} 2>/dev/null", check=False), lambda: run.phone.remove(path))


def on_server(run):
    server = run.servers["sftp"]
    path = f"{server.folder}/auto-terminal.txt"
    return Shell(run, path, lambda: run.checker.ssh(f"cat {quote(path)} 2>/dev/null", check=False), lambda: run.checker.ssh(f"rm -f {quote(path)}"))


def output(run, shell, where, folder):
    """Look, colours, long output, and turning the phone with the shell going on."""
    with run.step(f"D5-{where}-output", f"The shell {where}: names, colours and long output (the picture is for a person)"):
        if (names := shell.ask(f"ls {folder}").split()) != ["a.txt", "sub"]:
            raise StepFailed(f"ls prints {names}")
        terminal_line(run, f"clear; seq 1 3000; ls --color=always {folder}; {COLOURS}; echo")
        run.picture(f"terminal-{where}", f"The terminal {where} after long output",
                    look="Terminal: the numbers end at 3000, below them a.txt and sub, sub in another colour, then six words, each in the "
                         "colour that it names, then the prompt on the last line. Nothing overlaps or is cut off")
        if shell.ask("seq 1 3000 | wc -l") != "3000":
            raise StepFailed("the shell does not go on after long output")
    with run.step(f"D5-{where}-turn", f"The shell {where} goes on when the phone is turned, and knows its new size") as notes:
        with turned(run, wide=False):
            terminal_line(run, "export MARK=still-here", wait=1)
            upright = shell.size()
        with turned(run, wide=True):
            across, mark = shell.size(), shell.ask("echo $MARK")
            run.picture(f"terminal-{where}-wide", f"The terminal {where} with the phone on its side",
                        look="Terminal with the phone on its side: the lines use the full width, and the prompt is on the last line")
        back = shell.size()
        notes.append(f"rows and columns: {upright}, turned {across}, back {back}")
        if mark != "still-here":
            raise StepFailed("another shell runs after the phone was turned")
        if across[1] <= upright[1] or across[0] >= upright[0] or back != upright:
            raise StepFailed("the shell was not told its new size")


def following(run, shell, folder, step="D5-cd", what="The file list follows cd in the terminal, and the terminal follows the list"):
    app, d = run.app, run.device
    with run.step(step, what):
        terminal_line(run, "cd sub")
        app.page("Explore")
        app.at(f"{folder}/sub", 10)
        app.climb(folder)
        app.page("Terminal")
        d.pause(3)
        told = shell.ask("pwd -P")
        if told.rpartition("/")[2] != folder.rpartition("/")[2]:
            raise StepFailed(f"the list went up, and the shell is in {told}")


def selected_text(run):
    """The hold depends on the place of the words, so it is only for the picture, and no command follows it."""
    d, hand = run.device, Hand(run)
    with run.step("Q6-select", "Selected text while the phone is turned (two pictures for a person)"):
        with turned(run, wide=False):
            terminal_line(run, WORDS)
            d.hide_keyboard()
            hand.hold(d.pixels(40), d.pixels(150))
            d.pause(1)
            run.picture("terminal-selected", "Selected text in the terminal", look="Terminal: which word is selected? Compare it with terminal-selected-wide")
        with turned(run, wide=True):
            run.picture("terminal-selected-wide", "The same after turning the phone",
                        look="Terminal: the same word as in terminal-selected is selected, or nothing. Never another text")


def hostile(run, shell, where):
    d, hand = run.device, Hand(run)
    with run.step(f"Q6-{where}", f"Hostile output does not end the app or its shell {where}"):
        pid = process(run)
        for command in HOSTILE:
            terminal_line(run, command)
            hand.keys(CTRL, C)          # the answers to random questions land in the line
            d.pause(1)
        terminal_line(run, "reset")
        hand.keys(CTRL, C)
        if process(run) != pid:
            raise StepFailed("the app ended and started again")
        if (told := shell.ask("echo alive")) != "alive":
            raise StepFailed(f"the shell answers {told[:100]!r}")
        if process(run) != pid:
            raise StepFailed("the app ended and started again")


def ending(run, shell, where, code, says, again):
    d = run.device
    with run.step(f"D5-{where}-exit", f"exit ends the shell {where}; the page says so, and \"{again}\" starts a new one"):
        terminal_line(run, f"export MARK=old; exit {code}")
        d.wait(says, 15)
        d.tap(again)
        d.gone(says, 30)
        d.pause(5)
        if told := shell.ask("echo $MARK"):
            raise StepFailed(f"the new shell is still the old one: {told[:100]}")
        terminal_line(run, "exit")
        run.app.page("Explore")


def terminal(run):
    app, d, sftp = run.app, run.device, run.servers["sftp"]
    files, folder, far = {"a.txt": b"a\n", "sub": None, "sub/b.txt": b"b\n"}, f"{SHOWN_WORK}/term", f"{sftp.folder}/auto/term"
    phone, server = on_phone(run), on_server(run)
    with run.step("D5-start", "Files for the terminal, on the phone and on the server"):
        ensure(run, "sftp")
        run.phone.make_folder(WORK)
        app.tab(2)
        server_folder(run, "sftp")
        run.watch("sftp")
        put(run, "term", files)
        run.checker.ssh(f"mkdir -p {quote(far)}/sub && echo a > {quote(far)}/a.txt && echo b > {quote(far)}/sub/b.txt")
        run.world.expected["sftp"] = run.server_tree("sftp")

    def local():
        app.tab(1)
        app.go_phone(folder)
        phone.open()
        output(run, phone, "phone", folder)
        following(run, phone, folder)
        hostile(run, phone, "phone")
        ending(run, phone, "phone", 7, "Shell exited with status 7", "Restart")

    def remote():
        app.tab(2)
        app.open_connection(connection("sftp"), sftp)
        server.open()
        output(run, server, "server", far)
        hostile(run, server, "server")
        ending(run, server, "server", 7, "Remote shell exited with status 7", "Reconnect")

    def select():
        app.tab(1)
        phone.open()
        if d.look().has("Restart"):
            d.tap("Restart")
            d.pause(5)
        selected_text(run)
        app.page("Explore")
    run.part(local, "D5-phone-*", "D5-cd", "Q6-phone")
    run.part(remote, "D5-server-*", "Q6-server")
    run.part(select, "Q6-select")
    with run.step("D5-files", "No file changed, and no process of a shell is left") as notes:
        run.world.check("the terminal")
        app.restart()
        notes.append(run.helper("app-processes.sh", "after-terminal", "app-only").splitlines()[-1])
