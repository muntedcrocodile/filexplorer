// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteAnswersTest {
    @get:Rule val folder = TemporaryFolder()
    private val answers = RemoteAnswers()

    private suspend fun read(prompt: RemotePrompt) = answers.show(prompt, {}) {}

    @Test fun secondHalfOfADoubleTapDoesNotTrustTheNextServer() = runBlocking {
        val store = ConnectionStore(folder.root, folder.root, null)
        val creds = InteractiveCredentials(store)
        for (name in listOf("one", "two")) store.save(Connection(name, Protocol.SFTP, name, "$name.example", username = "me"))
        withTimeout(5000) {
            val trusted = listOf("one", "two").associateWith { name ->
                async(Dispatchers.IO) {
                    withRemoteCancellation { creds.trustNewHostKey(store.get(name)!!, TrustedHostKey("ssh-ed25519", name)) }
                }
            }
            val (first, next) = RemotePrompts.pending.first { it.size == 2 }
            read(first)
            assertTrue(answers.answer(first, PromptAnswer.Accept))
            assertTrue(trusted.getValue(first.connectionName).await())
            assertEquals(next, RemotePrompts.pending.first { it.size == 1 }.single())

            assertFalse(answers.answer(next, PromptAnswer.Accept))
            assertFalse(answers.answer(next, PromptAnswer.Cancel))
            assertEquals(listOf(next), RemotePrompts.pending.value)
            assertNull(store.get(next.connectionName)!!.hostKey)

            // The connection still waits, and the prompt can be answered once it could be read.
            read(next)
            assertTrue(answers.answer(next, PromptAnswer.Accept))
            assertTrue(trusted.getValue(next.connectionName).await())
            assertEquals(next.connectionName, store.get(next.connectionName)!!.hostKey?.fingerprint)
        }
    }
}
