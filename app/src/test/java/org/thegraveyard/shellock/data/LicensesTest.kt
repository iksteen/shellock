package org.thegraveyard.shellock.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LicensesTest {
    @Test
    fun `every component comes with its licence`() = runTest {
        val licenses = Licenses.load(ApplicationProvider.getApplicationContext<Context>())
        val texts = licenses.components.associate { it.name to it.texts.joinToString("\n", transform = licenses.texts::get) }
        texts.forEach { (name, text) -> assertTrue(name, text.length > 200) }
        // One from each source.
        assertTrue("MIT" in texts.getValue("libffi"))
        assertTrue("Apache License" in texts.getValue("androidx.compose.ui"))
        assertTrue("QOS.ch" in texts.getValue("org.slf4j"))
        assertTrue("Mozilla Public License" in texts.getValue("uniffi_core"))
        assertTrue("Apache License" in texts.getValue("russh"))
    }

    @Test
    fun `texts are wrapped to the screen but keep their structure`() {
        val text = """
            |                              MIT License
            |
            |Copyright (c) 2020 Somebody With A Rather Long Name <somebody@example.org>
            |Copyright (c) 2021 Somebody else
            |
            |  Permission is hereby granted, free of charge, to any person
            |  obtaining a copy, provided that the following conditions are met:
            |  * Redistributions of source code must retain the above copyright
            |    notice.
            |  (b) You must keep this.
            |----------
            |The end
        """.trimMargin()
        assertEquals(
            listOf(
                "MIT License",
                "Copyright (c) 2020 Somebody With A Rather Long Name <somebody@example.org>\nCopyright (c) 2021 Somebody else",
                "Permission is hereby granted, free of charge, to any person obtaining a copy, provided that the following " +
                    "conditions are met:\n* Redistributions of source code must retain the above copyright notice.\n(b) You must keep this.",
                "The end",
            ),
            paragraphs(text),
        )
    }
}
