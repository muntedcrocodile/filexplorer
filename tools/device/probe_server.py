# SPDX-License-Identifier: AGPL-3.0-or-later
"""Ask the server behind 127.0.0.1:PORT for a real protocol answer.

Usage: probe_server.py ssh|smb|https PORT
Prints what came back. Exits 0 when the right kind of server answered, otherwise 1.
Silence is a failure: a forwarder with a dead target, or a paused one, is silent too.
It signs in nowhere and checks no key or certificate.
"""
import socket
import ssl
import struct
import sys

TIMEOUT = 8  # longer than the 5 seconds the forwarder waits for its target


def read_exactly(sock, count):
    data = b""
    while len(data) < count:
        part = sock.recv(count - len(data))
        if not part:
            raise ConnectionError("closed without an answer")
        data += part
    return data


def ssh(sock):
    """An SSH server speaks first."""
    return read_exactly(sock, 4) == b"SSH-"


def https(sock):
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    with context.wrap_socket(sock) as tls:
        return tls.version() is not None


def smb(sock):
    """Send an SMB2 NEGOTIATE for SMB 3.0 and 3.0.2, and expect a successful reply to it."""
    dialects = (0x0300, 0x0302)
    header = struct.pack("<4sHHIHHIIQIIQ16s", b"\xfeSMB", 64, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, b"")
    body = struct.pack("<HHHHI16sQ", 36, len(dialects), 1, 0, 0, b"probe_server.py!", 0)
    message = header + body + struct.pack(f"<{len(dialects)}H", *dialects)
    sock.sendall(struct.pack(">I", len(message)) + message)
    reply = read_exactly(sock, 4 + 64)[4:]
    magic, _, _, status, command, _, flags = struct.unpack("<4sHHIHHI", reply[:20])
    return magic == b"\xfeSMB" and status == 0 and command == 0 and flags & 1 == 1


def main(kind, port):
    try:
        with socket.create_connection(("127.0.0.1", int(port)), TIMEOUT) as sock:
            answered = {"ssh": ssh, "smb": smb, "https": https}[kind](sock)
    except TimeoutError:
        answered, why = False, f"no answer in {TIMEOUT} seconds"
    except ssl.SSLEOFError:
        answered, why = False, "closed without an answer"
    except OSError as error:
        answered, why = False, str(error)
    else:
        why = "answered" if answered else "a different kind of server answered"
    print(why)
    return 0 if answered else 1


if __name__ == "__main__":
    sys.exit(main(*sys.argv[1:]))
