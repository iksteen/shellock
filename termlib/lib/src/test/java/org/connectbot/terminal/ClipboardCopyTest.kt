/*
 * ConnectBot Terminal
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.connectbot.terminal

import android.os.Looper
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ClipboardCopyTest {
    private fun copied(vararg output: String): List<String> {
        val copied = mutableListOf<String>()
        val replies = mutableListOf<String>()
        TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
            onKeyboardInput = { replies += String(it) },
            onClipboardCopy = { copied += it },
        ).use { terminal ->
            output.forEach { terminal.writeInput(it.toByteArray()) }
            repeat(50) {
                Thread.sleep(2)
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
        assertEquals("nothing may be sent back", emptyList<String>(), replies)
        return copied
    }

    private fun request(text: String, selection: String = "c") =
        "\u001b]52;$selection;${Base64.getEncoder().encodeToString(text.toByteArray())}\u0007"

    @Test
    fun copiesExactlyWhatWasSent() {
        // The first two are valid base64 themselves, and the third looks like a question.
        for (text in listOf("deadbeef", "main", "?", "a;b", "één ⏵ 🙂\nsecond line", "x".repeat(20_000))) {
            assertEquals(listOf(text), copied(request(text)))
        }
    }

    @Test
    fun acceptsWhatTmuxSends() = assertEquals(listOf("main"), copied(request("main", selection = "")))

    @Test
    fun acceptsRequestsInPieces() {
        val request = request("some longer text")
        assertEquals(listOf("some longer text"), copied(request.take(12), request.substring(12, 21), request.drop(21)))
    }

    @Test
    fun neverAnswersQuestions() = assertEquals(emptyList<String>(), copied("\u001b]52;c;?\u0007"))
}
