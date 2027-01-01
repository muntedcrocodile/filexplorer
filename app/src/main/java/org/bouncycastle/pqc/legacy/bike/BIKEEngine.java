// SPDX-License-Identifier: AGPL-3.0-or-later
package org.bouncycastle.pqc.legacy.bike;

/**
 * Takes the place of the class of the same name in Bouncy Castle, which holds the BIKE method. The build
 * removes that one, see docs/development.md. This one does nothing.
 *
 * <p>It has to exist: {@code BIKEParameters} creates one for each size, and Bouncy Castle needs that class
 * for its list of all post-quantum keys. Without this class, every key on that list would fail.
 */
class BIKEEngine {
    /** Tells this class from the original. tools/ci/verify_bouncy_castle.py looks for the name. */
    static final boolean FILEXPLORER_REPLACEMENT = true;

    BIKEEngine(int r, int w, int t, int l, int nbIter, int tau) {}
}
