package org.thegraveyard.shellock.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.net.IDN

/**
 * What a tapped link leads to, as the person should see it before it opens.
 *
 * The remote side chooses both the address and, for OSC 8 links, the text, so they can say
 * different things, and the address can be written to look like another one.
 */
internal data class LinkCheck(
    /** The address as the terminal gave it. */
    val target: String,
    /** The address to open, or null when Shellock does not open it. */
    val opens: String?,
    /** Where it leads: the host in its plain ASCII form, or for a file, the computer it is on. */
    val host: String?,
    /** The text of the link, when that is something other than the address. */
    val text: String?,
    /** Reasons to look twice. Shown before the person decides. */
    val warnings: List<String>,
    /** Why the link does not open, if it does not. */
    val refusal: String?,
)

private const val MAX_LINK = 8192

/** For the address bar of a browser, the host ends at the first of these. */
private val endOfHost = charArrayOf('/', '\\', '?', '#')

private val domain = Regex("""^(?:[a-z][a-z0-9+.-]*://)?(?:[^\s/\\?#@]*@)?((?:[\p{L}\p{N}_-]+\.)+\p{L}{2,24})\.?(?::\d+)?(?:[/\\?#]\S*)?$""", RegexOption.IGNORE_CASE)

internal fun checkLink(target: String, text: String? = null): LinkCheck {
    val shown = text?.trim()?.takeIf { it.isNotEmpty() && it != target }
    fun refused(why: String, host: String? = null) = LinkCheck(target, null, host, shown, emptyList(), why)

    if (target.length > MAX_LINK) return refused("The address is too long to check.")
    // Bidirectional overrides and invisible characters can make an address read as another.
    if (target.any { it.isISOControl() || it.isWhitespace() || Character.getType(it) == Character.FORMAT.toInt() }) {
        return refused("The address contains spaces or hidden characters.")
    }
    val separator = target.indexOf("://")
    val scheme = if (separator > 0) target.substring(0, separator).lowercase() else ""
    val address = when {
        scheme == "http" || scheme == "https" -> target
        scheme == "file" -> {
            val computer = target.substring(separator + 3).substringBefore('/').ifEmpty { null }
            return refused(
                "It is a file on ${computer?.let { "the computer $it" } ?: "the remote computer"}, not on this phone. " +
                    "Shellock opens only web links.",
                computer,
            )
        }
        scheme.isNotEmpty() -> return refused("It is a “$scheme” link. Shellock opens only web links, which start with https or http.")
        // Like tel:, mailto: or javascript:.
        ':' in target.substringBefore('/') -> {
            val kind = target.substringBefore(':')
            return refused("It is a “$kind” link. Shellock opens only web links, which start with https or http.")
        }
        else -> "https://$target"
    }

    val rest = address.substringAfter("://")
    val authority = rest.substring(0, rest.indexOfAny(endOfHost).takeIf { it >= 0 } ?: rest.length)
    val user = authority.substringBeforeLast('@', "")
    val hostAndPort = authority.substringAfterLast('@')
    val name = if (hostAndPort.startsWith('[')) {
        hostAndPort.substringBefore(']') + "]"
    } else {
        hostAndPort.substringBefore(':')
    }.trimEnd('.').lowercase()
    if (name.isEmpty()) return refused("The address has no host.")
    val host = if (name.startsWith('[')) {
        name
    } else {
        runCatching { IDN.toASCII(name, IDN.ALLOW_UNASSIGNED) }.getOrNull()
            ?.takeIf { ascii -> ascii.isNotEmpty() && ascii.all { it in 'a'..'z' || it in '0'..'9' || it in ".-_" } }
            ?: return refused("The host “$name” is not a valid name.")
    }

    val warnings = mutableListOf<String>()
    shown?.let { textHost(it) }?.let { claimed ->
        if (!sameSite(claimed, host)) warnings += "The text shows $claimed, but the link leads to $host."
    }
    if (user.isNotEmpty()) {
        warnings += "The part before @, “$user”, is a user name for the site, not where the link leads."
    }
    val unicode = runCatching { IDN.toUnicode(host, IDN.ALLOW_UNASSIGNED) }.getOrDefault(host)
    if (unicode != host) {
        warnings += "The name $unicode has letters from outside the Latin alphabet, which can look like Latin ones. Its plain form is $host."
    }
    if (name.startsWith('[') || host.substringAfterLast('.').let { it.all(Char::isDigit) || it.startsWith("0x") }) {
        warnings += "It leads to a numeric address, not a name."
    }
    if (scheme == "http") warnings += "The page is not encrypted, so others on the network can read and change it."
    return LinkCheck(target, address, host, shown, warnings, null)
}

/** The web address that the text of a link seems to show, if it seems to show one. */
private fun textHost(text: String): String? {
    val name = domain.matchEntire(text)?.groupValues?.get(1)?.lowercase() ?: return null
    return runCatching { IDN.toASCII(name, IDN.ALLOW_UNASSIGNED) }.getOrDefault(name)
}

/** The same host, or a part of the one that the text names. */
private fun sameSite(claimed: String, host: String): Boolean {
    val shown = claimed.removePrefix("www.")
    val real = host.removePrefix("www.")
    return real == shown || real.endsWith(".$shown")
}

/** Asks before a link opens, with what it leads to first and the reasons to look twice. */
@Composable
internal fun LinkDialog(check: LinkCheck, onOpen: (String) -> Unit, onCopy: () -> Unit, onDismiss: () -> Unit) {
    val opens = check.opens
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (opens != null) "Open this link?" else "Shellock can’t open this link") },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                check.refusal?.let { Text(it) }
                if (opens != null && check.host != null) {
                    Column {
                        Text("Leads to", style = MaterialTheme.typography.labelMedium)
                        Text(check.host, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    }
                }
                for (warning in check.warnings) {
                    Text(warning, color = MaterialTheme.colorScheme.error)
                }
                check.text?.let {
                    Column {
                        Text("The text of the link", style = MaterialTheme.typography.labelMedium)
                        Text(it.take(500), maxLines = 4)
                    }
                }
                Column {
                    Text("Full address", style = MaterialTheme.typography.labelMedium)
                    SelectionContainer { Text(check.target, fontFamily = FontFamily.Monospace) }
                }
            }
        },
        confirmButton = {
            if (opens != null) {
                TextButton({ onOpen(opens) }) { Text(if (check.warnings.isEmpty()) "Open" else "Open anyway") }
            } else {
                TextButton(onCopy) { Text("Copy") }
            }
        },
        dismissButton = {
            // In a row of their own, as the dialog would reverse them.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onDismiss) { Text(if (opens != null) "Cancel" else "Close") }
                if (opens != null) TextButton(onCopy) { Text("Copy") }
            }
        },
    )
}
