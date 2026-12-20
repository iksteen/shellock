package org.thegraveyard.shellock

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import org.thegraveyard.shellock.ui.App
import org.thegraveyard.shellock.ui.ShellockTheme

class MainActivity : AppCompatActivity() {
    /** Takes the volume keys away from the system while it is set. */
    var onVolumeKey: ((up: Boolean) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        container.gateway.attach(this)
        setContent { ShellockTheme { App(container) } }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val action = onVolumeKey
        if (action == null || event.keyCode != KeyEvent.KEYCODE_VOLUME_UP && event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.dispatchKeyEvent(event)
        }
        // A key that is held repeats about twenty times per second, which is too fast to aim.
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount % 4 == 0) action(event.keyCode == KeyEvent.KEYCODE_VOLUME_UP)
        return true
    }

    override fun onDestroy() {
        container.gateway.detach(this)
        super.onDestroy()
    }
}
