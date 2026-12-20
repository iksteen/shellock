package org.thegraveyard.shellock.vault

import org.thegraveyard.shellock.data.ShellockDatabase

/** Opens the part of the vault for secrets that ask every time, or for the others. */
suspend fun <T> Vault.access(alwaysAsk: Boolean, block: (Sealer) -> T): T =
    if (alwaysAsk) accessAskingAlways(block) else access(block)

/**
 * Makes a key ask every time, or stop doing so. Both take an unlock, also if the vault is open.
 *
 * @throws VaultException if that fails. The key then stays as it was.
 */
suspend fun ShellockDatabase.setAlwaysAsk(vault: Vault, keyId: Long, alwaysAsk: Boolean) {
    val key = keys().get(keyId)?.takeIf { it.alwaysAsk != alwaysAsk } ?: return
    if (!alwaysAsk) {
        // Otherwise the key could be used without asking through another connection.
        identities().askingForKey(keyId)?.let { error("The identity “${it.name}” asks every time, so its key has to") }
    }
    val plain = vault.access(key.alwaysAsk) { it.open(Secret.PRIVATE_KEY, key.privateKey) }
    try {
        keys().reseal(keyId, vault.access(alwaysAsk) { it.seal(Secret.PRIVATE_KEY, plain) }, alwaysAsk)
    } finally {
        plain.fill(0)
    }
}
