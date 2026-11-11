// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.candidate;
import java.io.File;
import java.nio.charset.StandardCharsets;
/** Linux-only JNI boundary exercise; not Android execution or packaging acceptance. */
public final class HostBoundaryTest {
    static String wait(CandidateSession s,String prefix)throws Exception{
        long end=System.nanoTime()+6_000_000_000L;
        while(System.nanoTime()<end){String r=s.report(100);if(r!=null&&r.startsWith(prefix))return r;}
        throw new AssertionError("missing "+prefix);
    }
    public static void main(String[] args)throws Exception{
        CandidateSession s=new CandidateSession(new File(args[0]),new File(args[1]));
        try {
            try{s.request("STATE",1,"");throw new AssertionError("request before READY");}catch(java.io.IOException expected){}
            wait(s,"READY|");assert s.actualShellPid()>0;
            s.input("printf 'JNI_USER_OK\\n'\r".getBytes(StandardCharsets.UTF_8),CandidateSession.InputOrigin.KEY);
            long end=System.nanoTime()+5_000_000_000L;StringBuilder out=new StringBuilder();
            while(!out.toString().contains("JNI_USER_OK\r\n")&&System.nanoTime()<end){byte[] b=s.output(100);if(b!=null)out.append(new String(b,StandardCharsets.UTF_8));}
            if(!out.toString().contains("JNI_USER_OK\r\n"))throw new AssertionError(out);
            s.request("SNAPSHOT",900000000,"");String snap=wait(s,"CWD_QUERY|900000000|");String[] f=snap.split("\\|",4),t=f[2].split(","),cwd=f[3].split(",",-1);
            if(!cwd[1].equals("KNOWN"))throw new AssertionError(snap);
            s.request("RETAIN_CONTEXT",1,t[0]+","+t[3]+","+t[4]+","+t[1]+",77,"+cwd[2]+","+cwd[3]);
            String result=wait(s,"RETAIN_RESULT|1|");if(!result.contains("|COMMITTED,OWNER_TRANSFERRED,"))throw new AssertionError(result);
            s.request("RETAIN_ACK",1,result.split("\\|",4)[3]);wait(s,"RETAIN_CONSUMED|1|");
            if(!"COMMITTED".equals(s.outcome(1)))throw new AssertionError("lost final outcome");
            s.input("printf 'JNI_RETAINED_LIVE\\n'\r".getBytes(StandardCharsets.UTF_8),CandidateSession.InputOrigin.IME);
            System.out.println("PASS real host JNI PTY/control/actual-shell-credentials/READY/cwd/ownership/input boundary");
        } finally{s.terminateFixture(true);}
        try{s.input(new byte[]{0x41},CandidateSession.InputOrigin.KEY);throw new AssertionError("retired handle accepted input");}catch(java.io.IOException expected){}
        System.out.println("PASS explicit bounded fixture termination and stale handle rejection");
    }
}
