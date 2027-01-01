package org.thegraveyard.shellock.session

import org.thegraveyard.shellock.core.Credentials
import org.thegraveyard.shellock.core.Hop
import org.thegraveyard.shellock.core.MoshConfig
import org.thegraveyard.shellock.core.Session
import org.thegraveyard.shellock.core.SshConfig
import org.thegraveyard.shellock.core.TelnetConfig
import org.thegraveyard.shellock.core.TerminalSize

/** Starts sessions in the Rust core. Tests put something else in its place. [hops]: in order from the phone. */
open class Connector {
    open fun ssh(config: SshConfig, credentials: Credentials, hops: List<Hop>, size: TerminalSize, snippets: List<String>) =
        Session.connectSsh(config, credentials, hops, size, snippets)

    open fun mosh(ssh: SshConfig, config: MoshConfig, credentials: Credentials, hops: List<Hop>, size: TerminalSize, snippets: List<String>) =
        Session.connectMosh(ssh, config, credentials, hops, size, snippets)

    /**
     * [snapshot] must be gone from the disk by now: see [SnapshotStore]. [host]: where the server is
     * on this network, if that may have changed.
     */
    open fun restoreMosh(snapshot: ByteArray, config: MoshConfig, host: String?, size: TerminalSize) =
        Session.restoreMosh(snapshot, config, host, size)

    open fun telnet(config: TelnetConfig, credentials: Credentials, hops: List<Hop>, size: TerminalSize, snippets: List<String>) =
        Session.connectTelnet(config, credentials, hops, size, snippets)

    open fun testRoute(config: SshConfig, credentials: Credentials, hops: List<Hop>, logIn: Boolean) =
        Session.testRoute(config, credentials, hops, logIn)

    open fun files(config: SshConfig, credentials: Credentials, hops: List<Hop>) = Session.connectFiles(config, credentials, hops)

    open fun installKey(config: SshConfig, credentials: Credentials, hops: List<Hop>, publicKey: String) =
        Session.installKey(config, credentials, hops, publicKey)
}
