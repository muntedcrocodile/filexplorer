// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.candidate;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Actual Linux PTYs + authenticated native6 reports; deterministic corruption tests are labeled. */
public final class TypedBridgeTest {
    interface Action {void run()throws Exception;}
    static void reject(Action a)throws Exception{try{a.run();throw new AssertionError("unsafe operation accepted");}catch(IOException expected){}}
    static void check(boolean b,String why){if(!b)throw new AssertionError(why);}
    static void pass(String s){System.out.println("PASS "+s);}
    static byte[] bytes(String s){return s.getBytes(StandardCharsets.UTF_8);}
    static TypedSession.Event wait(ContextRegistry r,ContextRegistry.ContextKey k,String kind)throws Exception{
        long end=System.nanoTime()+6_000_000_000L;
        while(System.nanoTime()<end){TypedSession.Event e=r.poll(k,100);if(e!=null&&e.kind.equals(kind))return e;}
        throw new AssertionError("missing "+kind);
    }
    static TypedSession.Event wait(TypedSession s,String kind)throws Exception{
        long end=System.nanoTime()+6_000_000_000L;
        while(System.nanoTime()<end){TypedSession.Event e=s.poll(100);if(e!=null&&e.kind.equals(kind))return e;}
        throw new AssertionError("missing "+kind);
    }
    static void output(ContextRegistry r,ContextRegistry.ContextKey k,String text)throws Exception{
        long end=System.nanoTime()+6_000_000_000L;StringBuilder out=new StringBuilder();
        while(System.nanoTime()<end){byte[] b=r.output(k,100);if(b!=null)out.append(new String(b,StandardCharsets.UTF_8));if(out.toString().contains(text))return;}
        throw new AssertionError("missing user output "+text+" in "+out);
    }
    static void output(TypedSession s,String text)throws Exception{
        long end=System.nanoTime()+6_000_000_000L;StringBuilder out=new StringBuilder();
        while(System.nanoTime()<end){byte[] b=s.output(100);if(b!=null)out.append(new String(b,StandardCharsets.UTF_8));if(out.toString().contains(text))return;}
        throw new AssertionError("missing user output "+text);
    }
    static void settle(ContextRegistry r,ContextRegistry.ContextKey k,long id)throws Exception{r.consume(k,id);wait(r,k,"RETAIN_CONSUMED");check(r.retire(k,id)!=null,"final knowledge transfer");}
    static void operation(ContextRegistry r,ContextRegistry.ContextKey k,TypedSession.Kind kind,long id,long to)throws Exception{
        r.snapshot(k);wait(r,k,"CWD_QUERY");r.submit(k,r.prepare(k,kind,id,to,r.observation(k)));TypedSession.Event e=wait(r,k,"RETAIN_RESULT");
        check(e.receipt.stage==TypedSession.Stage.COMMITTED&&e.receipt.request.kind==kind,"applicable kind");
    }
    static void multi(File lib,File home)throws Exception{
        ContextRegistry r=new ContextRegistry();ContextRegistry.ContextKey s=r.open(lib,home),t=r.open(lib,home);
        wait(r,s,"READY");wait(r,t,"READY");
        check(r.observation(s).owner.context==1&&r.observation(t).owner.context==1&&!r.observation(s).owner.session.equals(r.observation(t).owner.session),"session incarnation key");
        reject(()->new ContextRegistry().snapshot(s));
        ContextRegistry.Reference sr=r.reference(s),tr=r.reference(t);
        ContextRegistry.Writer sw=r.writer(s,CandidateSession.InputOrigin.KEY),tw=r.writer(t,CandidateSession.InputOrigin.IME);
        check(r.size()==2,"two real native handles");pass("independent authenticated sessions both context=1; foreign registry capability refused");
        ContextRegistry.IntentFence fence=r.fence(s);
        ContextRegistry.InputTicket old=r.enqueue(sw,bytes("printf 'SOURCE_PINNED\\n'\r"));
        TypedSession.Owner original=old.originalIntentOwner;
        check(!r.noIntentSince(fence),"source intent since enqueue must conflict");
        r.snapshot(s);wait(r,s,"CWD_QUERY");
        TypedSession.Request foreign=r.prepare(s,TypedSession.Kind.RETAIN_CONTEXT,1,77,r.observation(s));
        reject(()->r.submit(t,foreign)); // identical context=1 never authorizes another session
        operation(r,s,TypedSession.Kind.RETAIN_CONTEXT,1,77);operation(r,t,TypedSession.Kind.ATTACH_CONTEXT,1,88);
        check(r.observation(s).owner.context==77&&original.context==1,"native label changes independently");
        reject(()->r.release(sw));reject(()->r.terminateOwnedFixture(s,true));reject(()->r.retire(s,1));
        r.flush(old);reject(()->r.flush(old));output(r,s,"SOURCE_PINNED\r\n");
        ContextRegistry.InputTicket target=r.enqueue(tw,bytes("printf 'TARGET_PINNED\\n'\r"));r.flush(target);output(r,t,"TARGET_PINNED\r\n");
        ContextRegistry.IntentFence afterAttach=r.fence(s);
        ContextRegistry.InputTicket later=r.enqueue(sw,bytes("printf 'AFTER_ATTACH_SOURCE\\n'\r"));
        check(!r.noIntentSince(afterAttach),"source intent after target attach conflicts");r.flush(later);output(r,s,"AFTER_ATTACH_SOURCE\r\n");
        pass("retain+attach receipt correlation; queued source bytes flush SAME retained PTY, not target; enqueue intent blocks UI switch");
        settle(r,s,1);settle(r,t,1);
        operation(r,t,TypedSession.Kind.DETACH_CONTEXT,2,89);settle(r,t,2);
        operation(r,s,TypedSession.Kind.REJOIN_CONTEXT,2,78);settle(r,s,2);
        operation(r,s,TypedSession.Kind.ATTACH_CONTEXT,3,79);settle(r,s,3);
        operation(r,s,TypedSession.Kind.RETAIN_CONTEXT,4,80);settle(r,s,4);
        operation(r,t,TypedSession.Kind.REJOIN_CONTEXT,3,90);settle(r,t,3);
        pass("typed DETACH/REJOIN/ATTACHED-to-RETAIN across real multiple navigation lifecycle operations");
        // Register each origin. Queue bound is checked before copying caller bytes.
        List<ContextRegistry.Writer> all=new ArrayList<>();
        for(CandidateSession.InputOrigin o:CandidateSession.InputOrigin.values())all.add(r.writer(s,o));
        List<ContextRegistry.InputTicket> q=new ArrayList<>();
        for(int i=0;i<32;i++)q.add(r.enqueue(all.get(i%4),bytes(i==31?"printf '多🙂\\n'\r":""+(char)7)));
        reject(()->r.enqueue(sw,bytes("over-cap")));check(r.queuedCount()==32,"ticket cap");
        reject(()->r.flush(q.get(1))); // FIFO within original PTY, including different origin writers
        for(ContextRegistry.InputTicket ticket:q)r.flush(ticket);
        output(r,s,"多🙂\r\n");for(ContextRegistry.Writer w:all)r.release(w);
        pass("KEY/IME/PASTE/terminal-response registrations; multibyte owned tickets, cap, no split or replay");
        r.release(sw);r.release(tw);r.release(sr);r.release(tr);
        r.terminateOwnedFixture(s,true);r.terminateOwnedFixture(t,true);
        reject(()->r.snapshot(s));check(r.size()==0,"explicit released fixture closure");
        pass("references/writers/tickets/outcomes hold context; explicit fixture-only disposal and stale capability rejection");
    }
    static void unknown(File lib,File home)throws Exception{
        TypedSession s=new TypedSession(lib,home);
        try{
            wait(s,"READY");s.snapshot();wait(s,"CWD_QUERY");TypedSession.Request r=s.prepare(TypedSession.Kind.RETAIN_CONTEXT,1,77,s.observation());
            s.input(bytes("exec "),CandidateSession.InputOrigin.KEY);s.submit(r);wait(s,"RETAIN_QUEUED");
            s.input(bytes("/usr/bin/cat\r"),CandidateSession.InputOrigin.PASTE);
            reject(()->{for(int i=0;i<100;i++)s.poll(100);});
            check(s.outcome(1)==TypedSession.Stage.UNKNOWN&&s.holdsOutcomes(),"unknown held after loss");
            reject(()->s.submit(r));reject(s::snapshot);reject(()->s.retire(1));
            s.input(bytes("LIVE_AFTER_LOSS\r"),CandidateSession.InputOrigin.IME);
            output(s,"LIVE_AFTER_LOSS\r\n");
            pass("actual control close: pending UNKNOWN held, no replay/query/retire, ordinary input remains live");
        }finally{s.terminateFixture(true);}
    }
    static void cancelledAndStale(File lib,File home)throws Exception{
        TypedSession s=new TypedSession(lib,home);
        try{
            wait(s,"READY");s.snapshot();wait(s,"CWD_QUERY");TypedSession.Observation before=s.observation();
            s.input(bytes("print -r -- BUSY"),CandidateSession.InputOrigin.KEY);
            s.submit(s.prepare(TypedSession.Kind.RETAIN_CONTEXT,1,77,before));wait(s,"RETAIN_QUEUED");s.cancel(1);
            check(wait(s,"RETAIN_RESULT").receipt.stage==TypedSession.Stage.CANCELLED,"cancel no effect fields");
            s.consume(1);wait(s,"RETAIN_CONSUMED");s.retire(1);
            s.input(bytes("\r"),CandidateSession.InputOrigin.KEY);
            s.submit(s.prepare(TypedSession.Kind.RETAIN_CONTEXT,2,77,before));
            TypedSession.Receipt stale=wait(s,"RETAIN_RESULT").receipt;check(stale.stage==TypedSession.Stage.REJECTED&&stale.reason.equals("STALE_EPOCH"),"stale epoch honest rejection");
            s.consume(2);wait(s,"RETAIN_CONSUMED");s.retire(2);
            pass("actual queued cancellation and stale epoch rejection validate legitimate zero/empty pre-effect fields");
        }finally{s.terminateFixture(true);}
    }
    static void historical(File lib,File home)throws Exception{
        TypedSession s=new TypedSession(lib,home);
        try{
            wait(s,"READY");s.snapshot();wait(s,"CWD_QUERY");
            s.submit(s.prepare(TypedSession.Kind.RETAIN_CONTEXT,1,77,s.observation()));
            TypedSession.Receipt old=wait(s,"RETAIN_RESULT").receipt;
            s.input(bytes("cd /; print -r -- CWD_CHANGED\r"),CandidateSession.InputOrigin.KEY);
            output(s,"CWD_CHANGED\r\n");
            s.snapshot();wait(s,"CWD_QUERY");TypedSession.Observation changed=s.observation();
            check(changed.mapping.physicalHex.equals("2f")&&changed.epoch>old.effectEpoch,"actual changed cwd/input epoch");
            s.queryOutcome(1);TypedSession.Event history=wait(s,"RETAIN_RESULT");
            check(history.receipt.body.equals(old.body)&&s.observation().mapping.physicalHex.equals("2f")&&s.observation().epoch==changed.epoch,"historical result replaced current cwd");
            s.cancel(1);check(wait(s,"RETAIN_TOO_LATE").receipt.body.equals(old.body),"late cancel changed historical effect");
            s.consume(1);wait(s,"RETAIN_CONSUMED"); // keep consumed entry while a later operation changes owner
            s.snapshot();wait(s,"CWD_QUERY");s.submit(s.prepare(TypedSession.Kind.REJOIN_CONTEXT,2,78,s.observation()));
            wait(s,"RETAIN_RESULT");TypedSession.Observation newer=s.observation();
            // Supplemental replay-format validation; native6 itself retires the old slot on consume.
            String token=newer.owner.session+","+newer.epoch+","+(newer.sequence+1)+",78,"+newer.owner.generation+",ACTIVE";
            TypedSession.Event replay=s.accept("RETAIN_RESULT|1|"+token+"|"+old.body);
            check(replay.receipt.from==1&&s.observation().owner.context==78&&s.observation().mapping.physicalHex.equals("2f"),"historical from/to minted stale owner");
            s.retire(1);
            pass("actual live query/late cancel preserve changed cwd; supplemental old receipt/newer owner envelope does not restore stale owner");
        }finally{s.terminateFixture(true);}
    }
    static void finite(File lib,File home)throws Exception{
        TypedSession s=new TypedSession(lib,home);
        try{
            wait(s,"READY");s.snapshot();wait(s,"CWD_QUERY");TypedSession.Observation old=s.observation();
            s.input(bytes("print -r -- NEW_EPOCH\r"),CandidateSession.InputOrigin.KEY);
            for(int id=1;id<=16;id++){
                s.submit(s.prepare(TypedSession.Kind.RETAIN_CONTEXT,id,77,old));
                check(wait(s,"RETAIN_RESULT").receipt.stage==TypedSession.Stage.REJECTED,"stale rejection");
                s.consume(id);wait(s,"RETAIN_CONSUMED");
            }
            reject(()->s.prepare(TypedSession.Kind.RETAIN_CONTEXT,17,77,old));check(s.ledgerSize()==16,"non-evicting cap");
            TypedSession.Receipt saved=s.retire(1);check(saved.stage==TypedSession.Stage.REJECTED,"retired knowledge");
            reject(()->s.prepare(TypedSession.Kind.RETAIN_CONTEXT,1,77,old));
            s.input(bytes("exec /usr/bin/cat\r"),CandidateSession.InputOrigin.KEY);
            reject(()->{for(int i=0;i<100;i++)s.poll(100);});
            check(s.outcome(2)==TypedSession.Stage.REJECTED&&s.ledgerSize()==15,"loss erased delivered final");
            pass("16 typed finals retained through ACK/cap; explicit retirement/tombstone; delivered knowledge survives actual channel loss");
        }finally{s.terminateFixture(true);}
        ContextRegistry registry=new ContextRegistry();List<ContextRegistry.ContextKey> contexts=new ArrayList<>();
        try{
            for(int i=0;i<8;i++){ContextRegistry.ContextKey k=registry.open(lib,home);contexts.add(k);wait(registry,k,"READY");}
            reject(()->registry.open(lib,home));reject(()->new CandidateSession(lib,home));
            List<ContextRegistry.Reference> refs=new ArrayList<>();for(int i=0;i<64;i++)refs.add(registry.reference(contexts.get(0)));
            reject(()->registry.reference(contexts.get(0)));reject(()->registry.writer(contexts.get(0),CandidateSession.InputOrigin.KEY));
            for(ContextRegistry.Reference ref:refs)registry.release(ref);
            pass("eight actual independent native PTYs and 64 reference/writer tokens bound before admission; no eviction");
        }finally{for(ContextRegistry.ContextKey k:contexts)registry.terminateOwnedFixture(k,true);}
    }
    static void unknownMapping(File lib,File home)throws Exception{
        File old=new File(home,"old-name"),renamed=new File(home,"renamed");check(old.mkdir(),"mapping fixture");
        TypedSession s=new TypedSession(lib,old);
        try{
            wait(s,"READY");s.snapshot();wait(s,"CWD_QUERY");check(s.observation().mapping.known(),"initial native mapping");
            Files.move(old.toPath(),renamed.toPath());s.snapshot();wait(s,"CWD_QUERY");
            check(s.observation().mapping.quality.equals("PHYSICAL_ONLY")&&!s.observation().mapping.known(),"physical only is not binding");
            reject(()->s.prepare(TypedSession.Kind.RETAIN_CONTEXT,1,77,s.observation()));
            pass("actual externally renamed cwd yields PHYSICAL_ONLY observation; unknown logical mapping cannot admit ownership request");
        }finally{s.terminateFixture(true);}
    }
    static String wire(String kind,long q,long c,long g,String role,String body){return kind+"|1|0123456789abcdef,1,"+q+","+c+","+g+","+role+"|"+body;}
    static void corruption(File lib,File home)throws Exception{
        // Supplemental parser seam: actual admitted request/PTY, then altered authenticated-boundary evidence.
        String[] changes={"effect","from","to","generation","epoch","mapping","afterseq","session","kind-envelope"};
        for(String change:changes){TypedSession s=new TypedSession(lib,home);try{
            wait(s,"READY");s.snapshot();wait(s,"CWD_QUERY");TypedSession.Observation o=s.observation();
            TypedSession.Request r=s.prepare(TypedSession.Kind.RETAIN_CONTEXT,1,77,o);s.submit(r);
            String reason=change.equals("effect")?"TARGET_ATTACHED":"OWNER_TRANSFERRED";
            long from=change.equals("from")?2:1,to=change.equals("to")?78:77,gen=change.equals("generation")?3:2,ep=change.equals("epoch")?o.epoch+1:o.epoch;
            String mapping=change.equals("mapping")?"2f":o.mapping.logicalHex;
            long after=change.equals("afterseq")?o.sequence+99:o.sequence;
            String body="COMMITTED,"+reason+","+from+",1,"+to+","+gen+","+ep+","+after+","+mapping+","+o.mapping.physicalHex;
            String token=(change.equals("session")?"ffffffffffffffff":o.owner.session)+","+o.epoch+","+(o.sequence+1)+",77,2,"+(change.equals("kind-envelope")?"ATTACHED":"RETAINED");
            reject(()->s.accept("RETAIN_RESULT|1|"+token+"|"+body));
            check(s.outcome(1)==TypedSession.Stage.UNKNOWN,"invalid evidence minted final authority: "+change);
        }finally{s.terminateFixture(true);}}
        pass("supplemental altered evidence refuses effect/from/to/generation/epoch/mapping/after-sequence/session/role without minting final authority");
    }
    public static void main(String[] args)throws Exception{
        File lib=new File(args[0]),home=Files.createTempDirectory(new File(args[1]).toPath(),"typed-").toFile();
        multi(lib,home);cancelledAndStale(lib,home);historical(lib,home);finite(lib,home);unknownMapping(lib,home);unknown(lib,home);corruption(lib,home);
        System.out.println("RESULT typed candidate host proof; no Android execution, durable owner, production saga or full close claim");
    }
}
