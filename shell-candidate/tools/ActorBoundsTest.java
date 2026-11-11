// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.candidate;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
public final class ActorBoundsTest {
    interface Action {void run() throws Exception;}
    static void reject(Action a)throws Exception{try{a.run();throw new AssertionError("not refused");}catch(IOException expected){}}
    static String wait(CandidateSession s,String prefix)throws Exception{return HostBoundaryTest.wait(s,prefix);}
    static String body(CandidateSession s,long query)throws Exception{
        s.request("SNAPSHOT",query,"");String r=wait(s,"CWD_QUERY|"+query+"|");String[] f=r.split("\\|",4),t=f[2].split(","),cwd=f[3].split(",",-1);
        if(!cwd[1].equals("KNOWN"))throw new AssertionError(r);
        return t[0]+","+t[3]+","+t[4]+","+t[1]+",77,"+cwd[2]+","+cwd[3];
    }
    static String decode(String hex){byte[] b=new byte[hex.length()/2];for(int i=0;i<b.length;i++)b[i]=(byte)Integer.parseInt(hex.substring(2*i,2*i+2),16);return new String(b,StandardCharsets.UTF_8);}
    public static void main(String[] args)throws Exception{
        File root=new File(args[0]),home=new File(root,"家🙂\nhome"),lib=new File(root,"庫😀\nlib");home.mkdirs();lib.mkdirs();
        Files.copy(new File(args[1]).toPath(),new File(lib,"libfilexplorer_zsh_candidate.so").toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        new File(lib,"libfilexplorer_zsh_candidate.so").setExecutable(true,false);
        reject(()->new CandidateSession(new File(root,"bad\ud800"),home));
        reject(()->new CandidateSession(lib,new File(root,"bad\udc00")));
        reject(()->NativeProbe.open(new byte[]{'/',(byte)0xed,(byte)0xa0,(byte)0x80},home.getCanonicalPath().getBytes(StandardCharsets.UTF_8)));
        reject(()->NativeProbe.open(new byte[]{'/',0},home.getCanonicalPath().getBytes(StandardCharsets.UTF_8)));
        CandidateSession s=new CandidateSession(lib,home);
        try {
            wait(s,"READY|");s.request("SNAPSHOT",900000000,"");String snap=wait(s,"CWD_QUERY|900000000|");
            if(!decode(snap.split("\\|",4)[3].split(",",-1)[3]).equals(home.getCanonicalPath()))throw new AssertionError("nonBMP filesystem cwd mismatch");
            reject(()->s.request("RETAIN_CONTEXT",1,"x".repeat(12001)));
            reject(()->s.request("RETAIN_CONTEXT",1,"家".repeat(6000)));
            reject(()->s.request("RETAIN_CONTEXT",1,"bad\ud800"));
            reject(()->s.request("RETAIN_CONTEXT",1,"bad"+(char)0));
            if(s.ledgerSize()!=0)throw new AssertionError("preflight mutated ledger");
            for(long i=1;i<=CandidateSession.LEDGER_CAPACITY;i++){
                s.request("RETAIN_CONTEXT",i,"");wait(s,"RETAIN_INVALID|"+i+"|");
                if(!"REJECTED_PROTOCOL".equals(s.outcome(i)))throw new AssertionError("rejection not retained");
            }
            reject(()->s.request("RETAIN_CONTEXT",17,""));if(s.ledgerSize()!=16)throw new AssertionError("ledger cap");
            CandidateSession.OutcomeSnapshot first=s.retireOutcome(1);if(!first.reportedStage.equals("REJECTED_PROTOCOL"))throw new AssertionError("lost knowledge");
            reject(()->s.request("RETAIN_CONTEXT",1,"")); // high-water: retired IDs are never replayed
            String original=body(s,900000001);s.request("RETAIN_CONTEXT",17,original);String finalReport=wait(s,"RETAIN_RESULT|17|");
            if(!"COMMITTED".equals(s.outcome(17)))throw new AssertionError(finalReport);
            reject(()->s.retireOutcome(17));reject(()->s.request("DETACH_CONTEXT",17,original));
            s.request("RETAIN_CONTEXT",17,original);wait(s,"RETAIN_RESULT|17|");if(s.ledgerSize()!=16)throw new AssertionError("duplicate allocated");
            reject(()->s.request("RETAIN_ACK",17,"wrong"));
            s.request("RETAIN_ACK",17,finalReport.split("\\|",4)[3]);wait(s,"RETAIN_CONSUMED|17|");
            if(!"COMMITTED".equals(s.outcome(17)))throw new AssertionError("ACK erased outcome");
            CandidateSession.OutcomeSnapshot committed=s.retireOutcome(17);if(!committed.reportedStage.equals("COMMITTED"))throw new AssertionError("retirement lost final");
            String pendingBody=body(s,900000002);
            s.input("exec ".getBytes(StandardCharsets.UTF_8),CandidateSession.InputOrigin.KEY);
            s.request("RETAIN_CONTEXT",18,pendingBody);wait(s,"RETAIN_QUEUED|18|");reject(()->s.retireOutcome(18));
            s.input("/usr/bin/cat\r".getBytes(StandardCharsets.UTF_8),CandidateSession.InputOrigin.KEY);
            reject(()->{for(int i=0;i<100;i++)s.report(100);});
            if(!"UNKNOWN_CONNECTION_LOST".equals(s.outcome(18))||s.ledgerSize()!=16)throw new AssertionError("unknown evicted");
            reject(()->s.retireOutcome(18));reject(()->s.request("RETAIN_CONTEXT",19,""));
            if(!committed.reportedStage.equals("COMMITTED")||!"REJECTED_PROTOCOL".equals(s.outcome(2)))throw new AssertionError("final knowledge lost");
            s.input("still-live\r".getBytes(StandardCharsets.UTF_8),CandidateSession.InputOrigin.KEY);
            System.out.println("PASS finite ledger repeated rejection/cap/no eviction/duplicate/ACK/explicit retirement/unknown retention; reported stages are NOT full applicable receipt correlation");
            System.out.println("PASS real host JNI exec+cwd standardUTF8 BMP/nonBMP/newline paths, rejects NUL/CESU8/unpaired surrogates before fork");
        } finally{s.terminateFixture(true);}
    }
}
