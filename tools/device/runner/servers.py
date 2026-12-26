# SPDX-License-Identifier: AGPL-3.0-or-later
"""The test servers, read without the app: over ssh, through the OpenSSH server's read-only view of them all."""
import base64
import hashlib
import os
import re
import shutil
import subprocess
import time
from dataclasses import dataclass
from pathlib import Path

from checks import DIR, Unclear, parse_tree, quote, tree_command


@dataclass(frozen=True)
class Server:
    key: str              # folder below /check
    kind: str             # the app's name of the connection type
    port: int
    folder: str           # start folder of the connection
    display: str          # what the app shows before the path
    sign_in: str = "password"

    @property
    def address(self):
        return f"{self.display}{self.folder}"


def servers(ports):
    ssh, sftp, smb, webdav, sftpgo, rclone = (ports[name] for name in ("SSH", "SFTP", "SMB", "WEBDAV", "SFTPGO", "RCLONE"))
    return {
        "sftp": Server("ssh", "SFTP (SSH)", ssh, "/data/phone-test", f"sftp://fixture@127.0.0.1:{ssh}"),
        "sftp-only": Server("sftp-only", "SFTP (SSH)", sftp, "/data/phone-test", f"sftp://fixture@127.0.0.1:{sftp}"),
        "smb": Server("smb", "SMB (Windows file share)", smb, "/phone-test", f"smb://fixture@127.0.0.1:{smb}/files"),
        "webdav": Server("webdav", "WebDAV (HTTPS)", webdav, "/phone-test", f"https://127.0.0.1:{webdav}"),
        "sftpgo": Server("sftpgo", "SFTP (SSH)", sftpgo, "/phone-test", f"sftp://fixture@127.0.0.1:{sftpgo}", "key"),
        "rclone": Server("rclone", "SFTP (SSH)", rclone, "/phone-test", f"sftp://fixture@127.0.0.1:{rclone}", "key"),
    }


def own(path):
    """The place of a file on the SFTP server that the runner may write. Nothing outside its own folder."""
    if not path.startswith("auto/") or ".." in path.split("/"):
        raise Unclear(f"the runner never writes to {path}")
    return f"/data/phone-test/{path}"


MOMENT = 90                       # seconds in which a Replace must come to the phase that is waited for


class Checker:
    def __init__(self, bundle, port, via=None):
        self.bundle, self.port, self.via = Path(bundle), port, via or port

    def line(self, command):
        options = ["IdentityAgent=none", "IdentitiesOnly=yes", "StrictHostKeyChecking=yes", "BatchMode=yes",
                   f"UserKnownHostsFile={self.bundle / 'known_hosts'}", "GlobalKnownHostsFile=/dev/null",
                   f"HostKeyAlias=[127.0.0.1]:{self.port}", "ConnectTimeout=20"]
        line = ["ssh", "-F", "/dev/null", "-p", str(self.via), "-i", str(self.bundle / "client_key")]
        for option in options:
            line += ["-o", option]
        return [*line, "fixture@127.0.0.1", command]

    def ssh(self, command, timeout=120, check=True, stdin=None, again=False):
        """Run a command on the SFTP server. With [again] it only reads, so it may be repeated when the network was away."""
        for attempt in range(3):
            try:
                done = subprocess.run(self.line(command), input=stdin or b"",
                                      capture_output=True, timeout=timeout)
            except subprocess.TimeoutExpired:
                raise Unclear(f"the server did not answer in {timeout} s") from None
            if done.returncode != 255 or attempt == 2 or not again:
                break
            time.sleep(15)        # the network between the machines was away
        if done.returncode == 255 or (check and done.returncode):
            raise Unclear(f"ssh ended with {done.returncode}: {done.stderr.decode('utf-8', 'replace').strip()[-300:]}")
        return done.stdout.decode("utf-8", "replace")

    def tree(self, server, path="", timeout=300):
        """What server [server] holds below its phone-test folder, or below [path] in it."""
        return parse_tree(self.ssh(tree_command(f"/check/{server.key}/phone-test/{path}".rstrip("/")), timeout, check=False, again=True))

    def exists(self, server, path):
        answer = self.ssh(f"if [ -e {quote(f'/check/{server.key}/phone-test/{path}')} ]; then echo yes; else echo no; fi", again=True).strip()
        if answer not in ("yes", "no"):
            raise Unclear("cannot tell whether a file exists on the server")
        return answer == "yes"

    def size(self, server, path):
        return int(self.ssh(f"stat -c %s {quote(f'/check/{server.key}/phone-test/{path}')}", again=True))

    def hash(self, server, path):
        return self.ssh(f"sha256sum {quote(f'/check/{server.key}/phone-test/{path}')}", 300, again=True).split()[0]

    def moment(self, server, path, phase, size):
        """The command that waits on the SFTP server until a Replace of big.bin, with [size] bytes, in [path] has come to [phase]. It only looks.
        "writing": the server has the first bytes; "whole": the new file is written; "aside": the older one has its other name; "installed": the new one is in its place."""
        whole = f'[ "$(stat -c %s "$each" 2>/dev/null || echo 0)" -ge {size} ]'
        # Apache writes an upload into a file of its own first, and gives it the asked name at the end.
        look = {"writing": 'for each in .fx-stage-* .davfs.tmp*; do [ -s "$each" ] && found; done',
                "whole": f"for each in .fx-stage-*; do {whole} && found; done",
                "aside": 'for each in .fx-backup-*; do [ -e "$each" ] && found; done',
                "installed": f'each=big.bin; {whole} && for each in .fx-backup-*; do [ -e "$each" ] && found; done'}[phase]
        return (f"cd {quote(f'/check/{server.key}/phone-test/{path}')} || exit 1; found() {{ echo seen; exit 0; }}; echo ready; "
                f"end=$(($(date +%s) + {MOMENT})); while [ $(date +%s) -lt $end ]; do {look}; done; echo over")

    def start(self, command):
        """Start a command that only looks, and go on. Its output is a pipe."""
        return subprocess.Popen(self.line(command), stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)

    # What the runner itself changes on the servers: only its own folder, phone-test/auto

    def make_big(self, path, megabytes):
        """A large file on the SFTP server."""
        self.ssh(f"mkdir -p {quote(own(path).rpartition('/')[0])} && head -c {megabytes * 1024 * 1024} /dev/urandom > {quote(own(path))}", timeout=900)

    def make_auto(self, name, server, password):
        """Make phone-test/auto on [server] without the app. Gives whether it is there."""
        if not self.exists(server, "auto"):
            self.change(name, server, password, "mkdir /data/phone-test/auto", lambda: [f'mkdir "{server.folder}/auto"\n'], "MKCOL", "mkdir phone-test/auto")
        return self.exists(server, "auto")

    def clean(self, name, server, password, folder="auto"):
        """Delete phone-test/auto, or the [folder] in it, on [server] without the app, which would need a minute for it. Gives whether it is gone now."""
        if not re.fullmatch(r"auto(/[A-Za-z0-9-]+)?", folder):
            raise Unclear(f"the runner never deletes {folder}")
        if self.exists(server, folder):
            self.change(name, server, password, f"rm -rf /data/phone-test/{folder}", lambda: self.removing(server, folder), "DELETE", f"deltree phone-test/{folder}", folder)
        return not self.exists(server, folder)

    def change(self, name, server, password, shell, sftp, web, smb, folder="auto"):
        """One change of [folder] with the program that fits [server]. Whoever calls this looks at the result, so a failure only means that nothing happened."""
        try:
            if name == "sftp":
                self.ssh(shell)
            elif server.kind.startswith("SFTP"):
                self.tool(self.sftp(server), "".join(sftp()))
            elif server.kind.startswith("WebDAV"):
                self.tool(["curl", "--silent", "--show-error", "--fail", "--cacert", str(self.bundle / "ca.crt"), "--config", "-", "--request", web,
                           f"{server.address}/{folder}/"], f'user = "fixture:{password}"\n')
            elif shutil.which("smbclient"):
                self.tool(["smbclient", "//127.0.0.1/files", "--port", str(server.port), "--user", "fixture", "--command", smb], "", {"PASSWD": password})
        except Unclear:
            pass

    def sftp(self, server):
        line = ["sftp", "-F", "/dev/null", "-q", "-b", "-", "-P", str(server.port), "-i", str(self.bundle / "client_key")]
        for option in ("IdentityAgent=none", "IdentitiesOnly=yes", "StrictHostKeyChecking=yes", f"UserKnownHostsFile={self.bundle / 'known_hosts'}",
                       "GlobalKnownHostsFile=/dev/null", f"HostKeyAlias=[127.0.0.1]:{server.port}", "ConnectTimeout=20"):
            line += ["-o", option]
        return [*line, "fixture@127.0.0.1"]

    def removing(self, server, folder="auto"):
        """sftp has no command for a whole folder: first every file, then the folders from the inside."""
        tree = self.tree(server, folder)
        base = f"{server.folder}/{folder}"
        shown = lambda path: '"' + re.sub(r'(["\\*?\[\]])', r"\\\1", f"{base}/{path}") + '"'
        for path, value in tree.items():
            if value != DIR:
                yield f"rm {shown(path)}\n"
        for path in sorted((path for path, value in tree.items() if value == DIR), key=lambda path: -path.count("/")):
            yield f"rmdir {shown(path)}\n"
        yield f'rmdir "{base}"\n'

    def tool(self, line, words, more=None):
        """One of the servers' own programs on this machine. A password never is in its command line."""
        try:
            done = subprocess.run(line, input=words.encode(), capture_output=True, timeout=300, env={**os.environ, **(more or {})})
        except (OSError, subprocess.TimeoutExpired) as problem:
            raise Unclear(f"{line[0]}: {type(problem).__name__}") from None
        if done.returncode:
            raise Unclear(f"{line[0]} ended with {done.returncode}: {done.stderr.decode('utf-8', 'replace').strip()[-300:]}")

    def fingerprints(self, port):
        """The SHA-256 fingerprints that known_hosts has for [port]."""
        found = set()
        for line in (self.bundle / "known_hosts").read_text().splitlines():
            parts = line.split()
            if len(parts) >= 3 and f"[127.0.0.1]:{port}" in parts[0].split(","):
                digest = hashlib.sha256(base64.b64decode(parts[2])).digest()
                found.add("SHA256:" + base64.b64encode(digest).decode().rstrip("="))
        if not found:
            raise Unclear(f"known_hosts has no key for port {port}")
        return found
