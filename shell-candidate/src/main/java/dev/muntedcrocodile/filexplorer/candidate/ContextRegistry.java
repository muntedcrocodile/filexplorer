// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.candidate;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Set;

/** Candidate-only bounded owner of stable PTY capabilities. No Activity or production close. */
public final class ContextRegistry {
    public static final int CONTEXT_CAPACITY=8, TOKEN_CAPACITY=64, INPUT_CAPACITY=32, INPUT_BYTES=65536;
    public static final class ContextKey { private ContextKey(){} }
    public static final class Reference {
        public final ContextKey context; private Reference(ContextKey k){context=k;}
    }
    public static final class Writer {
        public final ContextKey context; public final CandidateSession.InputOrigin origin;
        private Writer(ContextKey k,CandidateSession.InputOrigin o){context=k;origin=o;}
    }
    public static final class InputTicket {
        public final ContextKey context; public final TypedSession.Owner originalIntentOwner;
        public final long intent; private final Writer writer; private byte[] bytes;
        private InputTicket(Writer w,TypedSession.Owner owner,long i,byte[] b){context=w.context;writer=w;originalIntentOwner=owner;intent=i;bytes=b;}
    }
    public static final class IntentFence {
        public final ContextKey context; public final TypedSession.Owner owner; public final long intent;
        private IntentFence(ContextKey k,TypedSession.Owner o,long i){context=k;owner=o;intent=i;}
    }
    private static final class Held {
        final TypedSession session; long intent;
        final ArrayDeque<InputTicket> order=new ArrayDeque<>();
        Held(TypedSession s){session=s;}
    }
    private final Map<ContextKey,Held> contexts=new HashMap<>();
    private final Set<Reference> refs=new HashSet<>();
    private final Set<Writer> writers=new HashSet<>();
    private final Set<InputTicket> queued=new HashSet<>(),unknownWrites=new HashSet<>();
    private int queuedBytes;
    private static void require(boolean ok,String why)throws IOException{if(!ok)throw new IOException(why);}
    private Held held(ContextKey k)throws IOException{Held h=contexts.get(k);require(h!=null,"foreign/retired context capability");return h;}
    public synchronized ContextKey open(File lib,File home)throws IOException{
        require(contexts.size()<CONTEXT_CAPACITY,"context capacity; held contexts cannot evict");
        TypedSession s=new TypedSession(lib,home);ContextKey k=new ContextKey();contexts.put(k,new Held(s));return k;
    }
    public synchronized Reference reference(ContextKey k)throws IOException{
        held(k);require(refs.size()+writers.size()<TOKEN_CAPACITY,"reference/writer capacity");Reference r=new Reference(k);refs.add(r);return r;
    }
    public synchronized void release(Reference r)throws IOException{require(refs.remove(r),"foreign/released reference");}
    public synchronized Writer writer(ContextKey k,CandidateSession.InputOrigin origin)throws IOException{
        held(k);require(origin!=null&&refs.size()+writers.size()<TOKEN_CAPACITY,"writer origin/capacity");Writer w=new Writer(k,origin);writers.add(w);return w;
    }
    public synchronized void release(Writer w)throws IOException{
        require(writers.contains(w),"foreign/released writer");
        for(InputTicket t:queued)require(t.writer!=w,"writer has queued input");
        for(InputTicket t:unknownWrites)require(t.writer!=w,"writer has unknown input");
        writers.remove(w);
    }
    public synchronized IntentFence fence(ContextKey k)throws IOException{
        Held h=held(k);TypedSession.Observation o=h.session.observation();require(o!=null&&h.session.ready(),"READY owner required");return new IntentFence(k,o.owner,h.intent);
    }
    public synchronized boolean noIntentSince(IntentFence f)throws IOException{return held(f.context).intent==f.intent;}
    public synchronized InputTicket enqueue(Writer w,byte[] bytes)throws IOException{
        require(writers.contains(w)&&bytes!=null&&bytes.length>0&&bytes.length<=16384,"registered bounded input");
        Held h=held(w.context);require(h.session.ready(),"READY input capability");
        require(queued.size()+unknownWrites.size()<INPUT_CAPACITY&&bytes.length<=INPUT_BYTES-queuedBytes&&h.intent<Long.MAX_VALUE,"input queue/counter capacity");
        // Admission before copy. Stable ContextKey selects SAME PTY even if native owner label changes.
        InputTicket t=new InputTicket(w,h.session.observation().owner,++h.intent,bytes.clone());queued.add(t);h.order.add(t);queuedBytes+=bytes.length;return t;
    }
    public synchronized void flush(InputTicket t)throws IOException{
        require(queued.contains(t),"foreign/flushed/unknown input; never replay");
        Held h=held(t.context);require(h.order.peek()==t,"original PTY input order required");
        h.order.remove();queued.remove(t);byte[] bytes=t.bytes;t.bytes=null;queuedBytes-=bytes.length;
        try{h.session.input(bytes,t.writer.origin);}catch(IOException e){unknownWrites.add(t);throw e;}
    }
    public synchronized TypedSession.Event poll(ContextKey k,int timeout)throws IOException{return held(k).session.poll(timeout);}
    public synchronized TypedSession.Observation observation(ContextKey k)throws IOException{return held(k).session.observation();}
    public synchronized void snapshot(ContextKey k)throws IOException{held(k).session.snapshot();}
    public synchronized TypedSession.Request prepare(ContextKey k,TypedSession.Kind kind,long id,long to,TypedSession.Observation expected)throws IOException{return held(k).session.prepare(kind,id,to,expected);}
    public synchronized void submit(ContextKey k,TypedSession.Request r)throws IOException{held(k).session.submit(r);}
    public synchronized void cancel(ContextKey k,long id)throws IOException{held(k).session.cancel(id);}
    public synchronized void consume(ContextKey k,long id)throws IOException{held(k).session.consume(id);}
    public synchronized TypedSession.Receipt retire(ContextKey k,long id)throws IOException{return held(k).session.retire(id);}
    public synchronized TypedSession.Stage outcome(ContextKey k,long id)throws IOException{return held(k).session.outcome(id);}
    public synchronized TypedSession.Receipt receipt(ContextKey k,long id)throws IOException{return held(k).session.receipt(id);}
    public synchronized byte[] output(ContextKey k,int timeout)throws IOException{return held(k).session.output(timeout);}
    public synchronized int size(){return contexts.size();}
    public synchronized int queuedCount(){return queued.size();}
    public synchronized int unknownWriteCount(){return unknownWrites.size();}
    /** Strict held-resource check; natural exit/EOF does not satisfy it or trigger this operation. */
    public synchronized void terminateOwnedFixture(ContextKey k,boolean deliberate)throws IOException{
        Held h=held(k);require(deliberate,"deliberate bounded fixture termination required");
        for(Reference r:refs)require(r.context!=k,"referenced context held");
        for(Writer w:writers)require(w.context!=k,"writer context held");
        for(InputTicket t:queued)require(t.context!=k,"queued context held");
        for(InputTicket t:unknownWrites)require(t.context!=k,"UNKNOWN write context held");
        require(!h.session.holdsOutcomes(),"outcome/UNKNOWN context held");
        h.session.terminateFixture(true);contexts.remove(k);
    }
}
