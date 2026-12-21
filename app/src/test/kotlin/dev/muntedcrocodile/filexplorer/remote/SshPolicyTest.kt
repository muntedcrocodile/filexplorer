// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import org.junit.Assert.assertTrue
import org.junit.Test

class SshPolicyTest {
    @Test fun modernNegotiationOnly() {
        Ssh.ensureCrypto()
        val config = Ssh.config()
        fun checkNames(names: List<String>, allowed: (String) -> Boolean) {
            assertTrue(names.toString(), names.isNotEmpty() && names.all(allowed))
        }
        checkNames(config.keyAlgorithms.map { it.name }) { !it.startsWith("ssh-dss") && !it.startsWith("ssh-rsa") }
        checkNames(config.keyExchangeFactories.map { it.name }) { "sha1" !in it && "group1-" !in it }
        checkNames(config.cipherFactories.map { it.name }) { "cbc" !in it && "3des" !in it && it != "none" }
        checkNames(config.getMACFactories().map { it.name }) { it.startsWith("hmac-sha2-") }
    }
}
