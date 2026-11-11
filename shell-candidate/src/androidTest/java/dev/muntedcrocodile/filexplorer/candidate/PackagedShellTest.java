// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.candidate;
import android.test.InstrumentationTestCase;
import java.io.File;
import java.nio.charset.StandardCharsets;
/** COMPILED ONLY here. Requires explicit later device/runtime authorization. */
@SuppressWarnings("deprecation")
public final class PackagedShellTest extends InstrumentationTestCase {
    private String waitFor(CandidateSession s,String prefix) throws Exception {
        long end=System.nanoTime()+8_000_000_000L;
        while(System.nanoTime()<end){String report=s.report(100);if(report!=null&&report.startsWith(prefix))return report;}
        throw new AssertionError("missing authenticated "+prefix);
    }
    private String outputUntil(CandidateSession s,String marker) throws Exception {
        StringBuilder text=new StringBuilder();long end=System.nanoTime()+6_000_000_000L;
        while(!text.toString().contains(marker)&&System.nanoTime()<end){byte[] b=s.output(100);if(b!=null)text.append(new String(b,StandardCharsets.UTF_8));}
        assertTrue(text.toString(),text.toString().contains(marker));return text.toString();
    }
    private static String fromHex(String hex) {
        byte[] b=new byte[hex.length()/2];for(int i=0;i<b.length;++i)b[i]=(byte)Integer.parseInt(hex.substring(i*2,i*2+2),16);
        return new String(b,StandardCharsets.UTF_8);
    }
    private TypedSession.Event waitTyped(ContextRegistry registry,ContextRegistry.ContextKey key,String kind)throws Exception{
        long end=System.nanoTime()+8_000_000_000L;
        while(System.nanoTime()<end){TypedSession.Event event=registry.poll(key,100);if(event!=null&&event.kind.equals(kind))return event;}
        throw new AssertionError("missing typed "+kind);
    }
    /** Compiled only: installed executable, two real PTYs, typed receipt and old-ticket routing. */
    public void testTypedIndependentContextsAndRetainedInput()throws Exception{
        android.content.Context app=getInstrumentation().getTargetContext();
        File dir=new File(app.getApplicationInfo().nativeLibraryDir),installed=new File(dir,"libfilexplorer_zsh_candidate.so");
        assertTrue(installed.isFile()&&installed.canExecute());assertFalse(installed.canWrite());
        assertFalse(dir.getCanonicalPath().startsWith(app.getFilesDir().getCanonicalPath()));
        ContextRegistry registry=new ContextRegistry();ContextRegistry.ContextKey source=registry.open(dir,app.getFilesDir()),target=registry.open(dir,app.getFilesDir());
        waitTyped(registry,source,"READY");waitTyped(registry,target,"READY");
        assertEquals(1,registry.observation(source).owner.context);assertEquals(1,registry.observation(target).owner.context);
        assertFalse(registry.observation(source).owner.session.equals(registry.observation(target).owner.session));
        ContextRegistry.Writer writer=registry.writer(source,CandidateSession.InputOrigin.IME);
        ContextRegistry.IntentFence fence=registry.fence(source);
        ContextRegistry.InputTicket ticket=registry.enqueue(writer,"printf 'ORIGINAL_SOURCE\\n'\r".getBytes(StandardCharsets.UTF_8));
        assertFalse(registry.noIntentSince(fence));
        registry.snapshot(source);waitTyped(registry,source,"CWD_QUERY");
        registry.submit(source,registry.prepare(source,TypedSession.Kind.RETAIN_CONTEXT,1,77,registry.observation(source)));
        TypedSession.Receipt receipt=waitTyped(registry,source,"RETAIN_RESULT").receipt;
        assertEquals(TypedSession.Stage.COMMITTED,receipt.stage);assertEquals(77,receipt.to);
        assertEquals(1,ticket.originalIntentOwner.context);assertEquals(77,registry.observation(source).owner.context);
        registry.flush(ticket);
        StringBuilder output=new StringBuilder();long end=System.nanoTime()+6_000_000_000L;
        while(!output.toString().contains("ORIGINAL_SOURCE\r\n")&&System.nanoTime()<end){byte[] b=registry.output(source,100);if(b!=null)output.append(new String(b,StandardCharsets.UTF_8));}
        assertTrue(output.toString(),output.toString().contains("ORIGINAL_SOURCE\r\n"));
        registry.consume(source,1);waitTyped(registry,source,"RETAIN_CONSUMED");registry.retire(source,1);
        registry.release(writer);registry.terminateOwnedFixture(source,true);registry.terminateOwnedFixture(target,true);
        // Intentionally no force-close finally that would discard unresolved outcome holds.
        // A failed runtime test must explicitly clean up its owned fixture outside this actor.
    }
    public void testInstalledExecutableRealPtyControlAndOwnership() throws Exception {
        android.content.Context app=getInstrumentation().getTargetContext();
        File dir=new File(app.getApplicationInfo().nativeLibraryDir);
        File installed=new File(dir,"libfilexplorer_zsh_candidate.so");
        assertTrue("installer-managed executable missing",installed.isFile()&&installed.canExecute());
        assertFalse("installed executable must not be app-writable",installed.canWrite());
        assertFalse("never execute from writable app files",dir.getCanonicalPath().startsWith(app.getFilesDir().getCanonicalPath()));
        CandidateSession s=new CandidateSession(dir,app.getFilesDir());
        try {
            waitFor(s,"READY|");assertTrue(s.actualShellPid()>0);
            s.input("printf 'PACKAGED_RAW_OK\\n'\r".getBytes(StandardCharsets.UTF_8),CandidateSession.InputOrigin.KEY);
            StringBuilder output=new StringBuilder();long end=System.nanoTime()+5_000_000_000L;
            while(!output.toString().contains("PACKAGED_RAW_OK\r\n")&&System.nanoTime()<end){byte[] bytes=s.output(100);if(bytes!=null)output.append(new String(bytes,StandardCharsets.UTF_8));}
            assertTrue(output.toString(),output.toString().contains("PACKAGED_RAW_OK\r\n"));
            s.request("SNAPSHOT",900000000,"");String snapshot=waitFor(s,"CWD_QUERY|900000000|");
            String[] fields=snapshot.split("\\|",4), token=fields[2].split(","), cwd=fields[3].split(",",-1);
            assertEquals("KNOWN",cwd[1]);assertEquals(app.getFilesDir().getCanonicalPath(),fromHex(cwd[3]));
            String body=token[0]+","+token[3]+","+token[4]+","+token[1]+",77,"+cwd[2]+","+cwd[3];
            s.request("RETAIN_CONTEXT",1,body);String receipt=waitFor(s,"RETAIN_RESULT|1|");
            assertTrue(receipt,receipt.contains("|COMMITTED,OWNER_TRANSFERRED,"));assertEquals("COMMITTED",s.outcome(1));
            s.request("RETAIN_ACK",1,receipt.split("\\|",4)[3]);waitFor(s,"RETAIN_CONSUMED|1|");
            s.input("printf 'RETAINED_INPUT_LIVE\\n'\r".getBytes(StandardCharsets.UTF_8),CandidateSession.InputOrigin.IME);
            outputUntil(s,"RETAINED_INPUT_LIVE\r\n");
            s.input("printf 'BUILTIN_READ_READY\\n'; IFS= read -r value; printf 'LITERAL:%s\\n' \"$value\"\r".getBytes(StandardCharsets.UTF_8),CandidateSession.InputOrigin.KEY);
            outputUntil(s,"BUILTIN_READ_READY\r\n");
            s.input("literal $(not-executed)\r".getBytes(StandardCharsets.UTF_8),CandidateSession.InputOrigin.PASTE);
            outputUntil(s,"LITERAL:literal $(not-executed)\r\n");
            s.input("stty -icanon -echo min 1 time 0; printf 'RAW_READY\\n'; dd bs=1 count=3 2>/dev/null | od -An -tx1; stty icanon echo\r".getBytes(StandardCharsets.UTF_8),CandidateSession.InputOrigin.KEY);
            outputUntil(s,"RAW_READY\r\n");
            s.input(new byte[]{0x51,0x1b,0x5a},CandidateSession.InputOrigin.KEY);
            outputUntil(s,"51 1b 5a");
            s.request("STATE",2,"");waitFor(s,"STATE|2|"); // fixture foreground program has returned; not a SAFE core ack
        } finally {s.terminateFixture(true);}
    }
}
