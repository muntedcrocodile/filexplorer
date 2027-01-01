// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.Signature;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;

import static org.junit.Assert.*;

/**
 * The build removes parts of Bouncy Castle. In the minified app its provider must still start and
 * have what SSH, SMB and WebDAV connections use. BouncyCastleTest checks the same library in detail.
 * This finds the app's classes by name, so that it keeps no app code alive in R8.
 */
public final class MinifiedCryptoTest {
    @Test public void cryptoProviderStarts() throws Exception {
        ClassLoader app = InstrumentationRegistry.getInstrumentation().getTargetContext().getClassLoader();
        Provider provider = (Provider) app.loadClass("org.bouncycastle.jce.provider.BouncyCastleProvider")
                .getConstructor().newInstance();

        KeyPairGenerator x25519 = KeyPairGenerator.getInstance("X25519", provider);
        KeyPair ours = x25519.generateKeyPair();
        KeyPair theirs = x25519.generateKeyPair();
        assertArrayEquals(agree(provider, ours, theirs), agree(provider, theirs, ours));
        KeyPair key = KeyPairGenerator.getInstance("Ed25519", provider).generateKeyPair();
        Signature signature = Signature.getInstance("Ed25519", provider);
        signature.initSign(key.getPrivate());
        byte[] signed = signature.sign();
        signature.initVerify(key.getPublic());
        assertTrue(signature.verify(signed));

        for (String name : new String[] {"DH", "ECDH"}) KeyAgreement.getInstance(name, provider);
        for (String name : new String[] {"EC", "RSA", "ML-KEM-768"}) KeyPairGenerator.getInstance(name, provider);
        for (String name : new String[] {"SHA256withECDSA", "SHA512withRSA"}) Signature.getInstance(name, provider);
        for (String name : new String[] {"AES/CTR/NoPadding", "AES/GCM/NoPadding", "AES/CCM/NoPadding", "CHACHA"}) Cipher.getInstance(name, provider);
        for (String name : new String[] {"HmacSHA256", "HmacSHA512", "POLY1305"}) Mac.getInstance(name, provider);
        // Android builds the trust store for WebDAV on this one.
        KeyStore.getInstance("BKS", provider).load(null, null);

        Object smb = app.loadClass("com.hierynomus.security.bc.BCSecurityProvider").getConstructor().newInstance();
        for (String name : new String[] {"HmacSHA256", "AesCmac"}) {
            assertNotNull(smb.getClass().getMethod("getMac", String.class).invoke(smb, name));
        }

        assertThrows(NoSuchAlgorithmException.class, () -> Cipher.getInstance("ZUC-128", provider));
        assertThrows(NoSuchAlgorithmException.class, () -> Cipher.getInstance("DSTU7624", provider));
        assertThrows(NoSuchAlgorithmException.class, () -> MessageDigest.getInstance("DSTU7564-256", provider));
        assertThrows(NoSuchAlgorithmException.class, () -> MessageDigest.getInstance("GOST3411-2012-256", provider));

        // Bouncy Castle offers BIKE only in its second provider, for post-quantum methods.
        Provider postQuantum = (Provider) app.loadClass("org.bouncycastle.pqc.jcajce.provider.BouncyCastlePQCProvider")
                .getConstructor().newInstance();
        KeyFactory.getInstance("NTRU", postQuantum);
        assertThrows(NoSuchAlgorithmException.class, () -> KeyFactory.getInstance("BIKE", postQuantum));
        assertThrows(NoSuchAlgorithmException.class, () -> KeyPairGenerator.getInstance("BIKE", postQuantum));
    }

    private static byte[] agree(Provider provider, KeyPair ours, KeyPair theirs) throws Exception {
        KeyAgreement agreement = KeyAgreement.getInstance("X25519", provider);
        agreement.init(ours.getPrivate());
        agreement.doPhase(theirs.getPublic(), true);
        return agreement.generateSecret();
    }
}
