// SPDX-License-Identifier: Apache-2.0
// Original factual escape-byte checks against existing emulator, HOST ONLY.
import com.termux.terminal.*;
import java.nio.charset.StandardCharsets;
public final class EmulatorDataTest {
    static int bells;
    static TerminalEmulator emulator(){return new TerminalEmulator(new TerminalOutput(){
        public void write(byte[] b,int o,int n){}
        public void titleChanged(String a,String b){}
        public void onCopyTextToClipboard(String t){}
        public void onPasteTextFromClipboard(){}
        public void onBell(){bells++;}
        public void onColorsChanged(){}
    },80,24,100,new TerminalSessionClient(){});}
    static void feed(TerminalEmulator e,String s){byte[] b=s.getBytes(StandardCharsets.UTF_8);e.append(b,b.length);}
    public static void main(String[] args){
        TerminalEmulator e=emulator();feed(e,"\033[3;4H");assert e.getCursorRow()==2&&e.getCursorCol()==3;
        feed(e,"\r");assert e.getCursorCol()==0;
        feed(e,"\n");assert e.getCursorRow()==3;
        feed(e,"AB\b");assert e.getCursorCol()==1;
        feed(e,"\007");assert bells==1;
        feed(e,"\033[H\033[2J");assert e.getCursorRow()==0&&e.getCursorCol()==0&&e.getScreen().getTranscriptText().isEmpty();
        feed(e,"ABC\033[1;2H\033[K");assert e.getScreen().getTranscriptText().equals("A");
        e=emulator();feed(e,"\033[31mR\033[0mN");assert TextStyle.decodeForeColor(e.getScreen().getStyleAt(0,0))==1;
        assert TextStyle.decodeForeColor(e.getScreen().getStyleAt(0,1))==TextStyle.COLOR_INDEX_FOREGROUND;
        e=emulator();feed(e,"X".repeat(80)+"Y");assert e.getCursorRow()==1&&e.getCursorCol()==1;
        System.out.println("PASS authored BEL/CR/LF/BS/CUP/clear/EL/SGR0/autowrap facts against actual emulator at 80x24; not TUI compatibility");
    }
}
