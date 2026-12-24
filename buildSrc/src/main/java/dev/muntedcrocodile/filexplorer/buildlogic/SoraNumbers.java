// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.buildlogic;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** What the build knows about the Sora Editor class that FileXplorer replaces. */
final class SoraNumbers {
    static final String CLASS_FILE = "io/github/rosemoe/sora/util/Numbers.class";

    /** SHA-256 of the original class file in Sora Editor 0.23.6. */
    static final String ORIGINAL_SHA256 = "633f279ea6aa80b727ccedd362608c915ee00e783261588721171c3d777ea88c";

    /** A field that only app/src/main/java/io/github/rosemoe/sora/util/Numbers.java has. */
    static final String REPLACEMENT_MARKER = "FILEXPLORER_REPLACEMENT";

    private SoraNumbers() {}

    /** Also matches a copy under META-INF/versions. */
    static boolean isClassFile(String entryName) {
        return entryName.equals(CLASS_FILE) || entryName.endsWith("/" + CLASS_FILE);
    }

    static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
