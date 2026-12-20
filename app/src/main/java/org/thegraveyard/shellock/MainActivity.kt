package org.thegraveyard.shellock

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import org.thegraveyard.shellock.ui.App
import org.thegraveyard.shellock.ui.ShellockTheme

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        container.gateway.attach(this)
        setContent { ShellockTheme { App(container) } }
    }

    override fun onDestroy() {
        container.gateway.detach(this)
        super.onDestroy()
    }
}
