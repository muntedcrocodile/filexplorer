// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.candidate;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Candidate-only exclusive control writer. In-memory knowledge, no core acknowledgement. */
public final class TypedSession {
    public enum Role { ACTIVE, RETAINED, ATTACHED }
    public enum Kind {
        RETAIN_CONTEXT("OWNER_TRANSFERRED", Role.RETAINED),
        ATTACH_CONTEXT("TARGET_ATTACHED", Role.ATTACHED),
        DETACH_CONTEXT("TARGET_DETACHED", Role.RETAINED),
        REJOIN_CONTEXT("SOURCE_REJOINED", Role.ACTIVE);
        final String effect; final Role role;
        Kind(String effect,Role role){this.effect=effect;this.role=role;}
        boolean accepts(Role from){return this==RETAIN_CONTEXT?from==Role.ACTIVE||from==Role.ATTACHED:this==ATTACH_CONTEXT?from==Role.ACTIVE:this==DETACH_CONTEXT?from==Role.ATTACHED:from==Role.RETAINED;}
    }
    public enum Stage { SENT, QUEUED, COMMITTED, CANCELLED, REJECTED, UNKNOWN }
    public static final class Owner {
        public final String session; public final long context,generation; public final Role role;
        private Owner(String s,long c,long g,Role r){session=s;context=c;generation=g;role=r;}
        boolean same(Owner o){return session.equals(o.session)&&context==o.context&&generation==o.generation&&role==o.role;}
    }
    public static final class Mapping {
        public final String quality,logicalHex,physicalHex;
        private Mapping(String q,String l,String p){quality=q;logicalHex=l;physicalHex=p;}
        public boolean known(){return quality.equals("KNOWN");}
        boolean same(Mapping m){return known()&&m.known()&&logicalHex.equals(m.logicalHex)&&physicalHex.equals(m.physicalHex);}
    }
    public static final class Observation {
        public final Owner owner; public final long sequence,epoch; public final Mapping mapping;
        private Observation(Owner o,long s,long e,Mapping m){owner=o;sequence=s;epoch=e;mapping=m;}
    }
    public static final class Request {
        public final Kind kind; public final long id,to; public final Observation expected;
        public final String payload;
        private Request(Kind k,long i,long t,Observation e){
            kind=k;id=i;to=t;expected=e;
            payload=e.owner.session+","+e.owner.context+","+e.owner.generation+","+e.epoch+","+t+","+e.mapping.logicalHex+","+e.mapping.physicalHex;
        }
    }
    public static final class Receipt {
        public final Request request; public final Stage stage; public final String reason,body;
        public final long from,fromGeneration,to,toGeneration,effectEpoch,afterSequence,reportSequence;
        private Receipt(Request r,Stage s,String why,String b,long[] n,long q){
            request=r;stage=s;reason=why;body=b;from=n[0];fromGeneration=n[1];to=n[2];toGeneration=n[3];effectEpoch=n[4];afterSequence=n[5];reportSequence=q;
        }
    }
    public static final class Event {
        public final String kind; public final long id; public final Observation observation; public final Receipt receipt;
        private Event(String k,long i,Observation o,Receipt r){kind=k;id=i;observation=o;receipt=r;}
    }
    private static final class Entry {
        final Request request; final Owner admittedOwner; Stage stage=Stage.SENT; Receipt receipt; boolean ackSent,consumed;
        Entry(Request r,Owner o){request=r;admittedOwner=o;}
        boolean settled(){return stage==Stage.COMMITTED||stage==Stage.CANCELLED||stage==Stage.REJECTED;}
    }
    private final CandidateSession transport;
    private final Map<Long,Entry> ledger=new HashMap<>();
    private Observation current; private boolean ready,live=true; private long highWater,queryId=900000000;
    private long queryPending;
    public TypedSession(File lib,File home)throws IOException{transport=new CandidateSession(lib,home);}
    public synchronized Observation observation(){return current;}
    public synchronized boolean live(){return live;}
    public synchronized boolean ready(){return ready;}
    public synchronized int ledgerSize(){return ledger.size();}
    public synchronized boolean holdsOutcomes(){return !ledger.isEmpty();}
    public synchronized Stage outcome(long id){Entry e=ledger.get(id);return e==null?null:e.stage;}
    public synchronized Receipt receipt(long id){Entry e=ledger.get(id);return e==null?null:e.receipt;}
    private static void require(boolean ok,String why)throws IOException{if(!ok)throw new IOException(why);}
    private static long number(String s,boolean zero)throws IOException{
        require(s.matches("[0-9]{1,9}"),"bounded numeric field");long n=Long.parseLong(s);require(zero||n>0,"positive field");return n;
    }
    private static void path(String hex,boolean empty)throws IOException{
        require(hex.length()<=4096&&hex.length()%2==0&&hex.matches("[0-9a-f]*"),"bounded path hex");
        if(empty&&hex.isEmpty())return;
        require(hex.startsWith("2f"),"absolute native path required");
        byte[] bytes=new byte[hex.length()/2];
        for(int i=0;i<bytes.length;i++){bytes[i]=(byte)Integer.parseInt(hex.substring(i*2,i*2+2),16);require(bytes[i]!=0,"NUL path");}
        StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes));
    }
    public synchronized Request prepare(Kind kind,long id,long to,Observation expected)throws IOException{
        require(ready&&live&&kind!=null&&expected!=null&&expected.mapping.known(),"ready/live/known mapping required");
        require(id>0&&id<900000000&&to>0&&to<=999999999&&to!=expected.owner.context,"request bounds");
        require(id>highWater&&ledger.size()<16,"request admission bound before payload allocation");
        require(current.owner.session.equals(expected.owner.session),"different session incarnation");
        path(expected.mapping.logicalHex,false);path(expected.mapping.physicalHex,false);
        return new Request(kind,id,to,expected);
    }
    public synchronized void submit(Request r)throws IOException{
        require(ready&&live&&r!=null&&r.expected.owner.session.equals(current.owner.session),"live same session required");
        Entry e=ledger.get(r.id);
        require(e==null&&r.id>highWater&&ledger.size()<16,"nonreused ID / finite ledger; no replay or eviction");
        // Admission precedes send. Any short/error write keeps UNKNOWN knowledge.
        ledger.put(r.id,new Entry(r,current.owner));highWater=r.id;
        try{transport.request(r.kind.name(),r.id,r.payload);}catch(IOException failure){lost();throw failure;}
    }
    public synchronized void snapshot()throws IOException{
        require(ready&&live&&queryPending==0&&queryId<999999999,"one bounded live query");
        queryPending=++queryId;
        try{transport.request("SNAPSHOT",queryPending,"");}catch(IOException failure){lost();throw failure;}
    }
    public synchronized void cancel(long id)throws IOException{
        require(live&&ledger.containsKey(id),"live admitted cancellation only");
        try{transport.request("RETAIN_CANCEL",id,"");}catch(IOException failure){lost();throw failure;}
    }
    /** Historical outcome query on the original live channel; never a current-location claim. */
    public synchronized void queryOutcome(long id)throws IOException{
        require(live&&ledger.containsKey(id)&&!ledger.get(id).consumed&&queryPending==0,"one live unconsumed query");
        queryPending=id;
        try{transport.request("RETAIN_QUERY",id,"");}catch(IOException failure){lost();throw failure;}
    }
    public synchronized void consume(long id)throws IOException{
        Entry e=ledger.get(id);require(live&&e!=null&&e.settled()&&e.receipt!=null&&!e.consumed&&!e.ackSent,"delivered final before consume");
        e.ackSent=true;
        try{transport.request("RETAIN_ACK",id,e.receipt.body);}catch(IOException failure){lost();throw failure;}
    }
    /** Caller must retain returned final; this is memory transfer, NOT durable retirement. */
    public synchronized Receipt retire(long id)throws IOException{
        Entry e=ledger.get(id);require(e!=null&&e.settled()&&e.consumed,"unsettled/unconsumed held");
        Receipt r=e.receipt;transport.retireOutcome(id);ledger.remove(id);return r;
    }
    private void lost(){live=false;for(Entry e:ledger.values())if(!e.settled())e.stage=Stage.UNKNOWN;}
    public synchronized Event poll(int timeout)throws IOException{
        require(live,"closed/untrusted channel: no query/reattach");
        try{String wire=transport.report(timeout);return wire==null?null:accept(wire);}catch(IOException failure){lost();throw failure;}
    }
    // Package-private deterministic validation seam; production callers never supply reports.
    synchronized Event accept(String wire)throws IOException{
        try{return validate(wire);}catch(IOException failure){lost();throw failure;}
    }
    private Event validate(String wire)throws IOException{
        require(live&&wire!=null&&wire.length()<=20000,"bounded live ingress");
        String[] f=wire.split("\\|",-1);require(f.length==4,"frame");long id=number(f[1],true);
        String[] t=f[2].split(",",-1);require(t.length==6&&t[0].matches("[0-9a-f]{16}"),"token");
        long epoch=number(t[1],false),seq=number(t[2],false),context=number(t[3],false),generation=number(t[4],false);
        Role role;try{role=Role.valueOf(t[5]);}catch(IllegalArgumentException e){throw new IOException("role",e);}
        Owner owner=new Owner(t[0],context,generation,role);
        require(seq==(current==null?1:current.sequence+1)&& (current==null||epoch>=current.epoch&&t[0].equals(current.owner.session)),"session/order");
        Mapping mapping=current==null?new Mapping("UNKNOWN","",""):current.mapping;
        Receipt receipt=null;boolean ownerEffect=false;
        if(f[0].equals("READY")){
            require(!ready&&id==0&&f[3].equals("5.9.2-native6"),"supported READY");ready=true;
        }else if(f[0].equals("CWD")||f[0].equals("CWD_QUERY")){
            if(f[0].equals("CWD_QUERY")){require(ready&&id==queryPending&&id!=0,"correlated query");queryPending=0;}
            else require(id==0,"no candidate cd inflight");
            String[] b=f[3].split(",",-1);require(b.length==4,"cwd body");
            require(b[1].matches("KNOWN|PHYSICAL_ONLY|UNKNOWN|TOO_LONG|UNREPRESENTABLE"),"mapping quality");
            path(b[2],!b[1].equals("KNOWN"));path(b[3],!b[1].equals("KNOWN"));
            require(b[1].equals("KNOWN")||b[2].isEmpty(),"unknown logical address");
            mapping=new Mapping(b[1],b[2],b[3]);
        }else{
            require(ready,"no result before READY");Entry e=ledger.get(id);require(e!=null,"unadmitted receipt");
            if(f[0].matches("RETAIN_QUEUED|RETAIN_RESULT|RETAIN_TOO_LATE|RETAIN_CONSUMED")){
                String[] b=f[3].split(",",-1);require(b.length==10,"receipt fields");
                Stage stage;try{stage=Stage.valueOf(b[0]);}catch(IllegalArgumentException ex){throw new IOException("receipt stage",ex);}
                require(stage==Stage.QUEUED||stage==Stage.COMMITTED||stage==Stage.CANCELLED||stage==Stage.REJECTED,"native final stage");
                long[] n=new long[6];for(int i=0;i<6;i++)n[i]=number(b[2+i],true);
                Request r=e.request;require(n[0]==e.admittedOwner.context&&n[1]==e.admittedOwner.generation,"admitted from/generation");
                if(stage==Stage.COMMITTED){
                    require(r.kind.accepts(r.expected.owner.role)&&n[0]==r.expected.owner.context&&n[1]==r.expected.owner.generation&&b[1].equals(r.kind.effect)&&n[2]==r.to&&n[3]==n[1]+1&&n[4]==r.expected.epoch&&n[5]>=r.expected.sequence&&n[5]<seq,"kind/from-role/to/generation/effect epoch/sequence");
                    path(b[8],false);path(b[9],false);
                    require(b[8].equals(r.expected.mapping.logicalHex)&&b[9].equals(r.expected.mapping.physicalHex),"exact requested native mapping");
                    if(e.receipt==null||e.receipt.stage==Stage.QUEUED){
                        require(current!=null&&current.owner.same(r.expected.owner)&&owner.context==r.to&&owner.generation==n[3]&&owner.role==r.kind.role&&epoch==n[4]&&seq==n[5]+1,"first effect envelope");
                        ownerEffect=true;
                        // Receipt is historical evidence. Current mapping remains last CWD observation.
                    }
                }else{
                    require(n[2]==r.to&&n[3]==0&&n[4]==0&&n[5]==0&&b[8].isEmpty()&&b[9].isEmpty(),"pre-effect empty fields");
                    require(stage==Stage.QUEUED&&b[1].equals("NO_EFFECT")||stage==Stage.CANCELLED&&b[1].equals("CANCELLED_BEFORE_EFFECT")||stage==Stage.REJECTED&&b[1].matches("STALE_SESSION|STALE_OWNER|STALE_EPOCH|MAPPING_UNKNOWN_OR_CHANGED"),"pre-effect reason");
                }
                require(ownerEffect||current!=null&&owner.same(current.owner),"unapplicable owner envelope");
                receipt=new Receipt(r,stage,b[1],f[3],n,seq);
                if(e.settled())require(e.receipt.body.equals(f[3]),"conflicting historical final");
                if(f[0].equals("RETAIN_QUEUED"))require(stage==Stage.QUEUED&&!e.settled(),"queued type");
                else require(stage!=Stage.QUEUED,"final type");
                if(f[0].equals("RETAIN_TOO_LATE"))require(stage==Stage.COMMITTED,"late cancel");
                if(f[0].equals("RETAIN_CONSUMED")){require(e.ackSent&&e.settled()&&e.receipt.body.equals(f[3]),"consume correlation");e.consumed=true;}
                if(!e.settled()){e.stage=stage;e.receipt=receipt;}
                if(queryPending==id)queryPending=0;
            }else if(f[0].matches("RETAIN_INVALID|RETAIN_STALE|RETAIN_BUSY|RETAIN_SLOT_BUSY|RETAIN_CONFLICT")){
                require(e.stage==Stage.SENT&&f[3].isEmpty(),"protocol refusal cannot overwrite accepted knowledge");
                require(current!=null&&owner.same(current.owner),"refusal owner envelope");
                // Exact local writer issued a fresh request; native admitted no slot.
                receipt=new Receipt(e.request,Stage.REJECTED,f[0],f[3],new long[]{e.request.expected.owner.context,e.request.expected.owner.generation,0,0,0,0},seq);
                e.stage=Stage.REJECTED;e.receipt=receipt;e.consumed=true;
            }else throw new IOException("unsupported/unexpected native event");
        }
        if(current==null)require(owner.context==1&&owner.generation==1&&owner.role==Role.ACTIVE,"initial owner");
        else require(ownerEffect||owner.same(current.owner),"owner changed without applicable receipt");
        current=new Observation(owner,seq,epoch,mapping);
        return new Event(f[0],id,current,receipt);
    }
    synchronized void input(byte[] bytes,CandidateSession.InputOrigin origin)throws IOException{transport.input(bytes,origin);}
    public synchronized byte[] output(int timeout)throws IOException{return transport.output(timeout);}
    synchronized void terminateFixture(boolean deliberate)throws IOException{transport.terminateFixture(deliberate);lost();}
}
