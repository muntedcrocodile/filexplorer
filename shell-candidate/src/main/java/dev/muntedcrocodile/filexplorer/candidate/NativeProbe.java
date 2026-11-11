// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.candidate;
import java.io.IOException;
final class NativeProbe {
    static { System.loadLibrary("candidate_probe"); }
    static native long open(byte[] executableUtf8, byte[] homeUtf8) throws IOException;
    static native int pid(long handle) throws IOException;
    static native int write(long handle, byte[] bytes, boolean control) throws IOException;
    static native byte[] read(long handle, boolean control, int timeoutMs) throws IOException;
    static native void disposeFixture(long handle, boolean deliberate) throws IOException;
}
