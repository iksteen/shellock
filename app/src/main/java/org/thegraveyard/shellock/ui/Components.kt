package org.thegraveyard.shellock.ui

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.thegraveyard.shellock.AppContainer
import org.thegraveyard.shellock.R

val LocalContainer = staticCompositionLocalOf<AppContainer> { error("no container") }
val LocalMessages = compositionLocalOf { SnackbarHostState() }

/** Runs a task whose failure is worth telling the user about. */
fun CoroutineScope.launchReporting(messages: SnackbarHostState, task: suspend () -> Unit) = launch {
    try {
        task()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        messages.showSnackbar(e.message ?: "Something went wrong")
    }
}

@Composable
fun AppIcon(@DrawableRes icon: Int, description: String?, modifier: Modifier = Modifier) =
    Icon(painterResource(icon), description, modifier)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Screen(
    title: String,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    floatingAction: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = { if (onBack != null) IconButton(onBack) { AppIcon(R.drawable.ic_back, "Back") } },
                actions = actions,
            )
        },
        snackbarHost = { SnackbarHost(LocalMessages.current) },
        floatingActionButton = floatingAction,
        content = content,
    )
}

/** A screen with one scrolling column, for forms. */
@Composable
fun FormScreen(
    title: String,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) = Screen(title, onBack, actions) { padding ->
    val area = rememberDragScroll()
    Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(), Alignment.TopCenter) {
        CompositionLocalProvider(LocalDragScroll provides area) {
            Column(
                Modifier.verticalDragScroll(area).widthIn(max = 640.dp).fillMaxWidth().padding(16.dp),
                Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) = Text(
    text,
    modifier.padding(top = 12.dp).semantics { heading() },
    color = MaterialTheme.colorScheme.primary,
    style = MaterialTheme.typography.titleSmall,
)

@Composable
fun Hint(text: String, modifier: Modifier = Modifier) = Text(
    text,
    modifier,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    style = MaterialTheme.typography.bodySmall,
)

@Composable
fun EmptyState(title: String, hint: String, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 64.dp),
        Arrangement.spacedBy(8.dp),
        Alignment.CenterHorizontally,
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(
            hint,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
    }
}

private fun imeAction(onDone: (() -> Unit)?) = if (onDone != null) ImeAction.Done else ImeAction.Unspecified

/** Text that is not prose: no capitals, corrections or suggestions. */
@Composable
fun CodeField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    supporting: String? = null,
    error: Boolean = false,
    keyboard: KeyboardType = KeyboardType.Ascii,
    singleLine: Boolean = true,
    onDone: (() -> Unit)? = null,
) = OutlinedTextField(
    value, onChange, modifier.fillMaxWidth(),
    label = { Text(label) },
    placeholder = placeholder?.let { { Text(it) } },
    supportingText = supporting?.let { { Text(it) } },
    isError = error,
    singleLine = singleLine,
    keyboardOptions = KeyboardOptions(
        KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = keyboard, imeAction = imeAction(onDone),
    ),
    keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
)

@Composable
fun NameField(value: String, onChange: (String) -> Unit, label: String = "Name", placeholder: String? = null) =
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth(),
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        singleLine = true,
        keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
    )

@Composable
fun PasswordField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    error: Boolean = false,
    enabled: Boolean = true,
    onDone: (() -> Unit)? = null,
) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value, onChange, modifier.fillMaxWidth(), enabled,
        label = { Text(label) },
        supportingText = supporting?.let { { Text(it) } },
        isError = error,
        singleLine = true,
        visualTransformation = if (visible) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = { TextButton({ visible = !visible }, enabled = enabled) { Text(if (visible) "Hide" else "Show") } },
        keyboardOptions = KeyboardOptions(
            KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = imeAction(onDone),
        ),
        keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
    )
}

/** What to do with a password that may already be stored. */
sealed interface PasswordEdit {
    data object Keep : PasswordEdit

    data class Replace(val text: String) : PasswordEdit
}

/** An empty field removes the password. A stored one is never shown. */
@Composable
fun SavedPasswordField(stored: Boolean, edit: PasswordEdit, onChange: (PasswordEdit) -> Unit, label: String, supporting: String?) {
    if (stored && edit == PasswordEdit.Keep) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label)
                Hint("Saved in the vault")
            }
            TextButton({ onChange(PasswordEdit.Replace("")) }) { Text("Replace or remove") }
        }
    } else {
        val text = (edit as? PasswordEdit.Replace)?.text.orEmpty()
        PasswordField(text, { onChange(PasswordEdit.Replace(it)) }, label, supporting = supporting)
    }
}

@Composable
fun <T> Choice(label: String, options: List<T>, selected: T, onSelect: (T) -> Unit, supporting: String? = null, name: (T) -> String) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedTextField(
            name(selected), {}, Modifier.fillMaxWidth().clearAndSetSemantics { },
            readOnly = true,
            enabled = false,
            label = { Text(label) },
            supportingText = supporting?.let { { Text(it) } },
            trailingIcon = { AppIcon(R.drawable.ic_down, null) },
            colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                disabledTextColor = MaterialTheme.colorScheme.onSurface,
                disabledBorderColor = MaterialTheme.colorScheme.outline,
                disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                disabledTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                disabledSupportingTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        )
        // Over the field, which would otherwise take the touches for itself.
        Box(
            Modifier.matchParentSize()
                .clickable(onClickLabel = "Choose", role = Role.DropdownList) { open = true }
                .semantics { contentDescription = "$label: ${name(selected)}" },
        )
        DropdownMenu(open, { open = false }) {
            options.forEach {
                DropdownMenuItem({ Text(name(it)) }, {
                    open = false
                    onSelect(it)
                })
            }
        }
    }
}

@Composable
fun SwitchRow(title: String, hint: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title)
            if (hint != null) Hint(hint)
        }
        Spacer(Modifier.size(16.dp))
        Switch(checked, null, enabled = enabled)
    }
}

@Composable
fun LinkRow(title: String, hint: String?, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(onClick = onClick).padding(vertical = 8.dp), Arrangement.Center) {
        Text(title)
        if (hint != null) Hint(hint)
    }
}

@Composable
fun ConfirmDialog(title: String, text: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = { Text(text) },
    confirmButton = {
        TextButton({
            onDismiss()
            onConfirm()
        }) { Text(action) }
    },
    dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
)

private var secureScreens by mutableIntStateOf(0)

/** Keeps this screen out of screenshots and the recent apps overview. */
@Composable
fun SecureWindow() {
    val window = LocalActivity.current?.window
    DisposableEffect(window) {
        secureScreens++
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            secureScreens--
            if (secureScreens == 0) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}
