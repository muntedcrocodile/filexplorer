#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""TEST ONLY native2 event consumer. Intentionally has no successful handoff API."""
from dataclasses import dataclass, field
import os


class Rejected(RuntimeError):
    pass


@dataclass(frozen=True)
class Address:
    logical: str | None
    physical: str | None
    quality: str
    epoch: int
    sequence: int


@dataclass
class Stream:
    shell: object  # native2 client's recvmsg checks kernel PID/UID + framing
    allowed: object
    version: str = '5.9.2-native2'
    ready: bool = False
    lost: bool = False
    closed: bool = False
    session: str | None = None
    sequence: int = 0
    epoch: int = 0
    cursor: int = 0
    next_id: int = 0
    observation: Address | None = None
    startup_observation: Address | None = None
    outcomes: dict = field(default_factory=dict)
    history: dict = field(default_factory=dict)
    snapshots: set = field(default_factory=set)
    reports: dict = field(default_factory=dict)

    def require_live(self):
        if not self.ready or self.lost or self.closed or not self.shell.connected:
            raise Rejected('no supported READY/live authenticated channel')

    def allocate(self):
        self.require_live()
        self.next_id += 1
        if self.next_id > 999999999:
            raise Rejected('request ID exhaustion')
        return self.next_id

    def lose(self):
        self.lost = True
        for ident, outcome in self.outcomes.items():
            if outcome in ('SENT', 'QUEUED'):
                self.outcomes[ident] = 'UNKNOWN_CONNECTION_LOST'

    @staticmethod
    def address(event):
        reason, quality, logical, physical = event['body'].split(',')
        if reason not in ('sample', 'query', 'shell_cd', 'control_cd'):
            raise Rejected('unknown cwd cause')
        if quality not in ('KNOWN', 'PHYSICAL_ONLY', 'TOO_LONG', 'UNREPRESENTABLE', 'UNKNOWN'):
            raise Rejected('unknown address quality')
        def decode(value):
            if not value:
                return None
            raw = bytes.fromhex(value)
            if len(raw) > 2048 or b'\0' in raw:
                raise Rejected('invalid address encoding')
            result = raw.decode('utf-8')
            if not result.startswith('/'):
                raise Rejected('relative address')
            return result
        logical, physical = decode(logical), decode(physical)
        if quality == 'KNOWN' and (not logical or not physical):
            raise Rejected('incomplete known mapping')
        if quality == 'PHYSICAL_ONLY' and (logical or not physical):
            raise Rejected('invalid physical-only mapping')
        if quality not in ('KNOWN', 'PHYSICAL_ONLY') and (logical or physical):
            raise Rejected('unknown mapping contains stale address')
        return Address(logical, physical, quality, event['epoch'], event['seq'])

    def ingest(self, event):
        # Only the trusted in-process adapter supplies events; not a security
        # boundary against this process changing its own Python objects.
        if self.lost or self.closed:
            raise Rejected('event after retired channel')
        sid, seq, epoch = event['session'], event['seq'], event['epoch']
        if len(sid) != 16 or any(c not in '0123456789abcdef' for c in sid):
            raise Rejected('invalid session')
        if self.session is not None and sid != self.session:
            raise Rejected('different session')
        if seq != self.sequence + 1 or not 1 <= seq <= 999999999:
            raise Rejected('gap/reordered/duplicate native sequence')
        if not self.epoch <= epoch <= 999999999 or not epoch:
            raise Rejected('decreasing/invalid epoch')
        kind, ident = event['kind'], event['id']
        if not 0 <= ident <= 999999999:
            raise Rejected('invalid report ID')
        if not self.ready and kind not in ('READY', 'CWD'):
            raise Rejected('protocol result before supported READY')
        if kind == 'READY':
            if self.ready or ident != 0 or event['body'] != self.version:
                raise Rejected('unsupported/repeated READY')
        elif kind in ('CWD', 'CWD_QUERY'):
            observation = self.address(event)
            if kind == 'CWD_QUERY':
                if ident not in self.snapshots:
                    raise Rejected('uncorrelated snapshot')
                self.snapshots.remove(ident)
        elif kind not in {
            'STATE', 'APPLIED', 'FAILED', 'QUEUED', 'CANCELLED', 'SUPERSEDED',
            'BOUNDARY', 'VALID', 'STALE_EPOCH', 'CWD_UNKNOWN', 'RESULT',
            'OUTCOME_UNKNOWN', 'NOT_PENDING', 'INVALID', 'STALE', 'STALE_SESSION',
            'UNTRUSTED', 'UNKNOWN', 'TEST_LOAD',
        }:
            raise Rejected('unsupported native report')
        self.session, self.sequence, self.epoch = sid, seq, epoch
        self.reports[(kind, ident)] = event
        if kind == 'READY':
            self.ready = True
            self.observation = self.startup_observation
        elif kind in ('CWD', 'CWD_QUERY'):
            if self.ready:
                self.observation = observation
            else:
                self.startup_observation = observation  # quarantined until READY
        elif kind in ('APPLIED', 'FAILED', 'CANCELLED', 'SUPERSEDED'):
            if ident in self.outcomes:
                self.outcomes[ident] = kind
        elif kind == 'QUEUED' and ident in self.outcomes:
            self.outcomes[ident] = 'QUEUED'
        elif kind in ('INVALID', 'STALE', 'STALE_SESSION') and self.outcomes.get(ident) in ('SENT', 'QUEUED'):
            self.outcomes[ident] = 'REJECTED_' + kind
        elif kind == 'RESULT':
            # Historical local fact; never replaces the current cwd observation.
            stage = event['body'].split(',')[0]
            self.history[ident] = event['body']
            result = next((x for x in ('APPLIED', 'FAILED', 'CANCELLED', 'SUPERSEDED')
                           if stage.startswith(x + '_')), None)
            if result and ident in self.outcomes:
                self.outcomes[ident] = result + '_RECONCILED'


class Inputs:
    """All fixture tty writes use fixed context owners, including queued/reply bytes.

    Contents are synthetic TEST DATA ONLY. This is not a product input logger.
    """
    def __init__(self, key, shell):
        self.key, self.shell = key, shell
        self.raw = shell.send
        self.generation = 0
        self.records = []
        self.queue = []
        shell.send = self.write

    def enqueue(self, data, origin='user'):
        if origin not in ('user', 'paste', 'terminal_response', 'key', 'ime'):
            raise Rejected('unclassified tty write')
        data = data.encode() if isinstance(data, str) else bytes(data)
        self.generation += 1
        item = dict(owner=self.key, generation=self.generation, origin=origin,
                    data=data, status='QUEUED')
        self.records.append(item)
        self.queue.append(item)
        return item

    def flush(self):
        while self.queue:
            item = self.queue[0]
            assert item['owner'] == self.key  # never reroute an old queued write
            if item['status'] == 'WRITE_OUTCOME_UNKNOWN':
                raise Rejected('partially written tty intent cannot be replayed')
            try:
                self.raw(item['data'])
            except OSError:
                item['status'] = 'WRITE_OUTCOME_UNKNOWN'
                self.queue.pop(0)  # retire unknown intent; keep later user input live
                raise  # never replay a possibly partially written byte sequence
            item['status'] = 'WRITTEN'
            self.queue.pop(0)

    def write(self, data, origin='user'):
        self.enqueue(data, origin)
        self.flush()


@dataclass
class Pending:
    target: str
    target_address: Address
    source_address: Address
    state: str = 'PROBED'
    valid: dict | None = None
    input_generation: int = -1


class Controller:
    def __init__(self, shells, allowed):
        self.streams = {key: Stream(shell, allowed[key]) for key, shell in shells.items()}
        self.inputs = {key: Inputs(key, shell) for key, shell in shells.items()}
        self.owner = None  # last selected terminal context, not a native handoff
        self.explorer = None  # last confirmed observed address, not everlasting cwd
        self.tab = None
        self.pending = None
        self.status = 'UNINITIALIZED'
        self.retained = set(shells)

    def drain(self, key):
        stream = self.streams[key]
        try:
            while stream.cursor < len(stream.shell.events):
                stream.ingest(stream.shell.events[stream.cursor])
                stream.cursor += 1
        except (Rejected, ValueError, UnicodeError):
            stream.lose()
            if self.pending:
                self.pending.state = 'UNKNOWN_CHANNEL_LOSS'
            raise
        if not stream.shell.connected:
            stream.lose()
        if stream.lost and self.pending:
            self.pending.state = 'UNKNOWN_CHANNEL_LOSS'
        return stream

    def command(self, key, kind, ident, body=''):
        stream = self.streams[key]
        stream.require_live()
        try:
            stream.shell.sock.send(f'{kind}|{ident}|{body}'.encode())
        except OSError:
            stream.lose()
            raise Rejected('request outcome unknown; no retry')

    def snapshot(self, key):
        stream = self.drain(key)
        ident = stream.allocate()
        stream.snapshots.add(ident)
        try:
            stream.shell.query('SNAPSHOT', ident)
        except ConnectionError:
            stream.lose()
            self.drain(key)
            raise Rejected('snapshot unavailable')
        return self.drain(key).observation

    def binding(self, key, address):
        if address is None or address.quality != 'KNOWN':
            raise Rejected('no complete logical/physical binding')
        if not self.streams[key].allowed(address):
            raise Rejected('mapping denied')
        return address

    def bootstrap(self, key):
        address = self.binding(key, self.snapshot(key))
        self.owner, self.tab, self.explorer = key, key, address
        self.status = 'LAST_OBSERVED_SOURCE'

    def stage(self, target, expected_logical):
        if self.pending or self.owner is None or target == self.owner:
            raise Rejected('invalid pending ownership')
        address = self.binding(target, self.snapshot(target))
        if address.logical != str(expected_logical):
            raise Rejected('target probe mismatch')
        source = self.binding(self.owner, self.snapshot(self.owner))
        if (source.logical, source.physical) != (self.explorer.logical, self.explorer.physical):
            raise Rejected('source unexpectedly changed')
        self.pending = Pending(target, address, source)
        self.status = 'PENDING_RETAINS_BOTH'

    def validate_source(self):
        pending = self.pending
        if not pending:
            raise Rejected('no pending transaction')
        key = self.owner
        stream = self.drain(key)
        ident = stream.allocate()
        self.command(key, 'BOUNDARY', ident)
        boundary = stream.shell.wait('BOUNDARY', ident)
        self.drain(key)
        if boundary[3] != self.explorer.physical:
            raise Rejected('boundary source mismatch')
        ident = stream.allocate()
        self.command(key, 'CHECK', ident, boundary[2])
        stream.shell.wait('VALID', ident)
        self.drain(key)
        pending.valid = stream.reports[('VALID', ident)]
        pending.input_generation = self.inputs[key].generation
        pending.state = 'VALID_OBSERVED_ONLY'
        return pending.valid

    def naive_local_cas_would_accept(self):
        """The intentionally UNSOUND candidate whose real counterexamples we retain."""
        p = self.pending
        if not p or not p.valid:
            return False
        source, target = self.streams[self.owner], self.streams[p.target]
        inputs = self.inputs[self.owner]
        return (not source.lost and not target.lost and not inputs.queue and
                inputs.generation == p.input_generation and
                source.epoch == p.valid['epoch'] and target.observation == p.target_address)

    def commit(self):
        if self.pending and self.pending.state != 'UNKNOWN_CHANNEL_LOSS':
            self.pending.state = 'BLOCKED_NATIVE_OWNERSHIP_OPERATION_MISSING'
        self.status = 'RETAINS_BOTH_NO_HANDOFF'
        raise Rejected('native2 VALID is not a linearized context ownership receipt')

    def nav(self, key, target):
        stream = self.drain(key)
        ident = stream.allocate()
        stream.outcomes[ident] = 'SENT'
        self.command(key, 'NAV', ident, os.fsencode(target).hex())
        return ident

    def result(self, key, ident):
        stream = self.drain(key)
        stream.require_live()
        stream.shell.query('RESULT', ident)
        self.drain(key)
        return stream.outcomes.get(ident)

    def cancel_stage(self):
        # Cancels only this local proposal. No native handoff was sent or undone.
        if self.pending and self.pending.state == 'UNKNOWN_CHANNEL_LOSS':
            raise Rejected('uncertain proposal retains both contexts')
        self.pending = None
        self.status = 'LAST_OBSERVED_SOURCE'

    def close_context(self, key, explicit=False):
        stream = self.drain(key)
        referenced = key == self.owner or (self.pending and key in (self.owner, self.pending.target))
        unknown = any(v in ('SENT', 'QUEUED', 'UNKNOWN_CONNECTION_LOST') for v in stream.outcomes.values())
        if not explicit or referenced or unknown or self.inputs[key].queue:
            raise Rejected('context still owned/referenced/uncertain; no automatic close')
        stream.shell.close()
        stream.closed = True
        self.retained.remove(key)
