package org.thegraveyard.shellock

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import org.connectbot.terminal.Terminal
import org.connectbot.terminal.TerminalEmulatorFactory
import org.thegraveyard.shellock.core.KeySpec
import org.thegraveyard.shellock.core.generateKey

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val emulator = TerminalEmulatorFactory.create()
        val key = generateKey(KeySpec.MlDsa44Ed25519, "emulator")
        emulator.writeInput("\u001b[32m${key.algorithm}\u001b[0m\r\n${key.fingerprint}\r\n".toByteArray())
        setContent { Terminal(emulator, Modifier.fillMaxSize().safeDrawingPadding()) }
    }
}
