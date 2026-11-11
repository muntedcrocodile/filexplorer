// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.candidate;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Candidate test actor, not the production TerminalSessions interface. */
public final class CandidateSession {
    public enum InputOrigin { KEY, IME, PASTE, TERMINAL_RESPONSE }
    private long handle;
    private boolean ready, channelLive=true;
    private String session,role="ACTIVE";
    private long sequence,epoch,context=1,generation=1,inputGeneration;
    public static final int LEDGER_CAPACITY=16, MAX_FRAME_BYTES=16384, MAX_BODY_CHARS=12000;
    private long mutationHighWater;
    private static final class Entry {
        final String kind,payload; String stage="SENT",reportedBody; boolean consumed;
        Entry(String k,String p){kind=k;payload=p;}
        boolean terminal(){return !stage.equals("SENT")&&!stage.equals("QUEUED")&&!stage.equals("UNKNOWN_CONNECTION_LOST");}
    }
    /** Explicit knowledge transfer on retirement, NOT an applicable transaction receipt. */
    public static final class OutcomeSnapshot {
        public final String kind,payload,reportedStage,reportedBody;
        private OutcomeSnapshot(Entry e){kind=e.kind;payload=e.payload;reportedStage=e.stage;reportedBody=e.reportedBody;}
    }
    private final Map<Long,Entry> outcomes=new HashMap<>();
    private static int utf8Length(String text,int max) throws IOException {
        if(text==null||text.length()>max)throw new IOException("text bound");
        int bytes=0;
        for(int i=0;i<text.length();i++){
            char c=text.charAt(i);if(c==0)throw new IOException("NUL rejected");
            if(Character.isHighSurrogate(c)){
                if(i+1>=text.length()||!Character.isLowSurrogate(text.charAt(++i)))throw new IOException("unpaired surrogate");
                bytes+=4;
            }else if(Character.isLowSurrogate(c))throw new IOException("unpaired surrogate");
            else bytes+=c<128?1:c<2048?2:3;
            if(bytes>max)throw new IOException("UTF8 byte bound");
        }
        return bytes;
    }
    private static byte[] pathUtf8(String text) throws IOException {utf8Length(text,4095);return text.getBytes(StandardCharsets.UTF_8);}
    public CandidateSession(File nativeLibraryDir, File home) throws IOException {
        if(nativeLibraryDir==null||home==null)throw new IOException("paths required");
        utf8Length(nativeLibraryDir.getPath(),4095);utf8Length(home.getPath(),4095);
        File executable=new File(nativeLibraryDir,"libfilexplorer_zsh_candidate.so").getCanonicalFile();
        if(!executable.getParentFile().equals(nativeLibraryDir.getCanonicalFile()) || !executable.isFile())
            throw new IOException("candidate executable must be installed in supplied nativeLibraryDir");
        handle=NativeProbe.open(pathUtf8(executable.getPath()),pathUtf8(home.getCanonicalPath()));
    }
    public synchronized int actualShellPid() throws IOException { return NativeProbe.pid(handle); }
    public synchronized long inputGeneration() {return inputGeneration;}
    /** All keys/IME/paste/emulator replies use this single registered writer. No key logging. */
    public synchronized void input(byte[] bytes, InputOrigin origin) throws IOException {
        if(origin==null||bytes==null||bytes.length==0||bytes.length>16384)throw new IOException("bounded input bytes and origin required");
        ++inputGeneration; // intent before write; partial error is UNKNOWN, never retried
        NativeProbe.write(handle,bytes,false);
    }
    public synchronized byte[] output(int timeoutMs) throws IOException { return NativeProbe.read(handle,false,timeoutMs); }
    private static long positive(String text) throws IOException {
        if(!text.matches("[0-9]{1,9}"))throw new IOException("invalid bounded number");
        long n=Long.parseLong(text);if(n<1 || n>999999999)throw new IOException("invalid number");return n;
    }
    private void lost() {
        channelLive=false;
        for(Entry e:outcomes.values())if(!e.terminal())e.stage="UNKNOWN_CONNECTION_LOST";
    }
    /** Returns an observation, never a core SAFE/DirectoryConfirmed acknowledgement. */
    public synchronized String report(int timeoutMs) throws IOException {
        if(!channelLive)throw new IOException("no report/query after retired channel");
        try {
            byte[] data=NativeProbe.read(handle,true,timeoutMs);if(data==null)return null;
            String text;
            try { text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString(); }
            catch(CharacterCodingException failure){throw new IOException("invalid native report UTF8",failure);}
            String[] fields=text.split("\\|",4);if(fields.length!=4)throw new IOException("framing");
            long id=fields[1].equals("0")?0:positive(fields[1]);
            String[] token=fields[2].split(",",-1);if(token.length!=6 || !token[0].matches("[0-9a-f]{16}"))throw new IOException("token");
            long e=positive(token[1]),q=positive(token[2]),c=positive(token[3]),g=positive(token[4]);String r=token[5];
            if(!r.equals("ACTIVE")&&!r.equals("RETAINED")&&!r.equals("ATTACHED"))throw new IOException("role");
            if(session!=null&&!session.equals(token[0]) || q!=sequence+1 || e<epoch)throw new IOException("session/order");
            if(g==generation) {if(c!=context || !r.equals(role))throw new IOException("owner without generation");}
            else if(g!=generation+1 || c==context || !(role.equals("ACTIVE")&&(r.equals("RETAINED")||r.equals("ATTACHED")) || role.equals("ATTACHED")&&r.equals("RETAINED") || role.equals("RETAINED")&&r.equals("ACTIVE")))throw new IOException("owner transition");
            if(!ready && !fields[0].equals("READY") && !fields[0].equals("CWD"))throw new IOException("result before READY");
            if(fields[0].equals("READY")) {if(ready||id!=0||!fields[3].equals("5.9.2-native6"))throw new IOException("unsupported READY");ready=true;}
            session=token[0];epoch=e;sequence=q;context=c;generation=g;role=r;
            Entry entry=outcomes.get(id);
            if(entry!=null) {
                String kind=fields[0];
                if(kind.equals("RETAIN_QUEUED")&&!entry.terminal())entry.stage="QUEUED";
                if(kind.equals("RETAIN_RESULT")||kind.equals("RETAIN_TOO_LATE")) {
                    String[] body=fields[3].split(",",-1);
                    if(body.length!=10 || !(body[0].equals("COMMITTED")||body[0].equals("CANCELLED")||body[0].equals("REJECTED")))throw new IOException("ownership result framing");
                    // Authenticated reported stage only. Full kind/from/to/mapping
                    // applicability is intentionally NOT implemented in this fixture.
                    if(entry.terminal()&&!fields[3].equals(entry.reportedBody))throw new IOException("conflicting final report");
                    entry.stage=body[0];entry.reportedBody=fields[3];
                }
                if(kind.matches("RETAIN_INVALID|RETAIN_STALE|RETAIN_BUSY|RETAIN_SLOT_BUSY|RETAIN_CONFLICT")&&!entry.terminal()){
                    entry.stage="REJECTED_PROTOCOL";entry.reportedBody=fields[3];entry.consumed=true; // no native slot admitted
                }
                if(kind.equals("RETAIN_CONSUMED")){
                    if(!entry.terminal()||entry.reportedBody==null||!entry.reportedBody.equals(fields[3]))throw new IOException("uncorrelated consume report");
                    entry.consumed=true;
                }
            }
            return text;
        } catch(IOException failure) {lost();throw failure;}
    }
    public synchronized String outcome(long id) {Entry e=outcomes.get(id);return e==null?null:e.stage;}
    public synchronized int ledgerSize(){return outcomes.size();}
    public synchronized OutcomeSnapshot retireOutcome(long id) throws IOException {
        Entry e=outcomes.get(id);if(e==null||!e.terminal()||!e.consumed)throw new IOException("unsettled/unconsumed outcome held");
        OutcomeSnapshot knowledge=new OutcomeSnapshot(e);outcomes.remove(id);return knowledge;
    }
    public synchronized void request(String kind,long id,String body) throws IOException {
        if(!ready||!channelLive)throw new IOException("supported READY/live channel required");
        if(id<1||id>999999999||kind==null||kind.length()>32||body==null||body.length()>MAX_BODY_CHARS)throw new IOException("request bounds");
        if(body.indexOf('|')>=0)throw new IOException("framing");
        int bytes=utf8Length(body,MAX_FRAME_BYTES-64); // before concatenation/encoding/ledger mutation
        if(!kind.matches("RETAIN_CONTEXT|ATTACH_CONTEXT|REJOIN_CONTEXT|DETACH_CONTEXT|RETAIN_CANCEL|RETAIN_ACK|RETAIN_QUERY|SNAPSHOT|STATE|BOUNDARY|CHECK"))throw new IOException("candidate operation");
        boolean mutation=kind.endsWith("_CONTEXT");Entry entry=outcomes.get(id);
        if(mutation){
            if(entry!=null){if(!entry.kind.equals(kind)||!entry.payload.equals(body))throw new IOException("conflicting local identity");}
            else if(id<=mutationHighWater||outcomes.size()>=LEDGER_CAPACITY)throw new IOException("retired identity or full ledger; no eviction");
        }
        if(kind.equals("RETAIN_ACK")&&(entry==null||!entry.terminal()||entry.reportedBody==null||!entry.reportedBody.equals(body)))throw new IOException("no delivered final body to consume");
        // Header has at most 32+2+9 bytes; all variable allocations follow bounds/admission.
        if(bytes+kind.length()+11>MAX_FRAME_BYTES)throw new IOException("frame byte bound");
        byte[] frame=(kind+"|"+id+"|"+body).getBytes(StandardCharsets.UTF_8);
        if(mutation&&entry==null){outcomes.put(id,new Entry(kind,body));mutationHighWater=id;}
        try {NativeProbe.write(handle,frame,true);}
        catch(IOException failure){lost();throw failure;}
    }
    /** Explicit teardown of bounded owned instrumentation commands only. Not app job cleanup. */
    public synchronized void terminateFixture(boolean deliberate) throws IOException {
        NativeProbe.disposeFixture(handle,deliberate);handle=0;lost();
    }
}
