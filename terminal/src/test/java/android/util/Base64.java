// SPDX-License-Identifier: AGPL-3.0-or-later
package android.util;

/** Takes the place of Android's class, which only returns null in host tests. Skips other characters as Android does. */
public final class Base64 {
    public static byte[] decode(String text, int flags) {
        return java.util.Base64.getMimeDecoder().decode(text);
    }

    public static String encodeToString(byte[] bytes, int flags) {
        return java.util.Base64.getEncoder().encodeToString(bytes);
    }
}
