package org.thegraveyard.shellock.session

import org.thegraveyard.shellock.core.Credentials
import org.thegraveyard.shellock.core.MoshConfig
import org.thegraveyard.shellock.core.Session
import org.thegraveyard.shellock.core.SshConfig
import org.thegraveyard.shellock.core.TelnetConfig
import org.thegraveyard.shellock.core.TerminalSize

/** Starts sessions in the Rust core. Tests put something else in its place. */
open class Connector {
    open fun ssh(config: SshConfig, credentials: Credentials, size: TerminalSize, snippets: List<String>) =
        Session.connectSsh(config, credentials, emptyList(), size, snippets)

    open fun mosh(ssh: SshConfig, config: MoshConfig, credentials: Credentials, size: TerminalSize, snippets: List<String>) =
        Session.connectMosh(ssh, config, credentials, emptyList(), size, snippets)

    /** [snapshot] must be gone from the disk by now: see [SnapshotStore]. */
    open fun restoreMosh(snapshot: ByteArray, config: MoshConfig, size: TerminalSize) =
        Session.restoreMosh(snapshot, config, size)

    open fun telnet(config: TelnetConfig, credentials: Credentials, size: TerminalSize, snippets: List<String>) =
        Session.connectTelnet(config, credentials, emptyList(), size, snippets)

    open fun installKey(config: SshConfig, credentials: Credentials, publicKey: String) =
        Session.installKey(config, credentials, emptyList(), publicKey)
}
