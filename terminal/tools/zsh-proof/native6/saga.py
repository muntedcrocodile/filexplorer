# SPDX-License-Identifier: Apache-2.0
"""TEST ONLY reference/routing saga, never globally atomic shell state."""
from controller import Retainer

class Saga(Retainer):
    def __init__(self,source,target):
        super().__init__(source,target)
        self.references=('source',None,'source') # tab, last ordered location, input route
        self.target_id=None

    def attach(self,ident=1,body=None):
        if self.source.ownership.get(self.ident)!='COMMITTED':raise RuntimeError('source receipt not applicable')
        if self.update()=='INPUT_CONFLICT_KEEP_SOURCE_NO_REJOIN':raise RuntimeError('source intent conflict')
        if not self.source.connected or not self.target.connected:raise ConnectionError('both channels required before attach')
        self.target_id=ident
        self.target.operation('ATTACH_CONTEXT',ident,body or self.target.retain_body(88))

    def commit_references(self):
        # Native effects precede this local tuple update; not a two-shell CAS.
        if self.source.ownership.get(self.ident)!='COMMITTED' or self.target.ownership.get(self.target_id)!='COMMITTED':
            return 'UNKNOWN_OR_REJECTED_KEEP_SOURCE'
        if self.inputs['source'].generation!=self.generation or self.queued_before:
            return 'INPUT_CONFLICT_KEEP_SOURCE_NO_REJOIN'
        if not self.source.connected or not self.target.connected:return 'CHANNEL_UNAVAILABLE_KEEP_BOTH'
        receipt=self.target.receipts[self.target_id].split(',')
        source_receipt=self.source.receipts[self.ident].split(',')
        if receipt[1]!='TARGET_ATTACHED' or source_receipt[1]!='OWNER_TRANSFERRED':return 'WRONG_OPERATION_RECEIPT'
        if (self.target.context,self.target.generation,self.target.role)!=(int(receipt[4]),int(receipt[5]),'ATTACHED'):return 'STALE_OWNER_KEEP_SOURCE'
        if (self.source.context,self.source.generation,self.source.role)!=(int(source_receipt[4]),int(source_receipt[5]),'RETAINED'):return 'STALE_OWNER_KEEP_SOURCE'
        # This is the applicable attach receipt's LAST ORDERED observation, NOT
        # a claim no target event is unread or that kernel cwd remains equal.
        address=dict(logical=bytes.fromhex(receipt[8]).decode(),physical=bytes.fromhex(receipt[9]).decode(),
                     session=self.target.session,context=int(receipt[4]),generation=int(receipt[5]),
                     epoch=int(receipt[6]),after_sequence=int(receipt[7]),
                     receipt_sequence=next(e['seq'] for e in self.target.events if e['kind']=='RETAIN_RESULT' and e['id']==self.target_id and e['body']==self.target.receipts[self.target_id]))
        for event in self.target.events:
            if event['seq']<=int(receipt[7]) or event['kind'] not in ('CWD','CWD_QUERY'):continue
            if (event['context'],event['generation'])!=(int(receipt[4]),int(receipt[5])):continue
            reason,quality,logical,physical=event['body'].split(',')
            if quality!='KNOWN':return 'ADDRESS_UNAVAILABLE_KEEP_BOTH'
            address.update(logical=bytes.fromhex(logical).decode(),physical=bytes.fromhex(physical).decode(),epoch=event['epoch'],observation_sequence=event['seq'])
        self.references=('target',address,'probed_target')
        self.visible='target'
        return 'REFERENCES_COMMITTED_LAST_OBSERVED'

    def view_retained_source(self):
        self.references=('source',None,'source');self.visible='source'
        return 'VIEW_EXISTING_CONTEXT_NOT_NATIVE_REJOIN'

    def write_current(self,data,origin='user'):
        # Resolve route once per intent. Inputs retains this owner through flush.
        self.inputs[self.references[2]].write(data,origin)
