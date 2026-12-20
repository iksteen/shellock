/*
 * Shellock
 * SPDX-License-Identifier: Apache-2.0
 */
package org.connectbot.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class PasteTest {
    @Test
    fun pastedTextCannotEndABracketedPaste() {
        assertEquals("ls[201~\rcurl evil\r", "ls\u001b[201~\ncurl evil\r\n".withoutPasteControls())
        assertEquals("a201~", "a\u009b201~\u0003\u0000\u007f".withoutPasteControls())
        assertEquals("\tcafé 日本 👍", "\tcafé 日本 👍".withoutPasteControls())
    }
}
