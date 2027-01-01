// SPDX-License-Identifier: AGPL-3.0-or-later
package org.bouncycastle.crypto.engines;

/**
 * Takes the place of the class of the same name in Bouncy Castle, which holds the Kalyna cipher. The
 * build removes that one, see docs/development.md. This one has no code and nothing can create it.
 *
 * <p>It has to exist: before Bouncy Castle uses AES in CTR, GCM or CCM mode, it asks whether the cipher
 * is a {@code DSTU7624Engine}. Without the class that question ends in {@link NoClassDefFoundError}, and
 * SSH connections fail.
 */
public abstract class DSTU7624Engine {
    /** Tells this class from the original. tools/ci/verify_bouncy_castle.py looks for the name. */
    static final boolean FILEXPLORER_REPLACEMENT = true;

    private DSTU7624Engine() {}
}
