package org.thegraveyard.shellock.session

import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.FontSizes
import org.thegraveyard.shellock.data.Identity
import org.thegraveyard.shellock.data.KnownHost
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.Snippet
import org.thegraveyard.shellock.data.Settings
import org.thegraveyard.shellock.data.SshKey
import org.thegraveyard.shellock.ui.nextOpen
import org.thegraveyard.shellock.ui.checkLink
import org.thegraveyard.shellock.core.HostKey
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRulesTest {
    private val blob = ByteArray(40)
    private fun key(id: Long, alwaysAsk: Boolean = false) =
        SshKey(id, "key $id", "ssh-ed25519", null, "", "", alwaysAsk, blob)

    private fun login(connection: Connection, identity: Identity? = null, vararg keys: SshKey): Login {
        val id = Login.keyId(connection, identity)
        return Login.of(connection, identity, keys.find { it.id == id })
    }

    @Test
    fun aConnectionNeedsNoIdentity() {
        val nothing = login(Connection(host = "a"))
        assertNull(nothing.username)
        assertFalse(nothing.hasPassword || nothing.hasKey || nothing.alwaysAsk)
        val own = login(Connection(host = "a", username = "me", password = blob, keyId = 1), null, key(1))
        assertEquals("me", own.username)
        assertTrue(own.hasPassword && own.hasKey)
    }

    @Test
    fun eachFieldIsOverriddenSeparately() {
        val identity = Identity(1, "work", "work-me", blob, 1, alwaysAsk = false)
        val inherited = login(Connection(identityId = 1), identity, key(1))
        assertEquals("work-me", inherited.username)
        assertTrue(inherited.hasPassword && inherited.hasKey)
        val renamed = login(Connection(identityId = 1, username = "root"), identity, key(1))
        assertEquals("root", renamed.username)
        assertTrue(renamed.hasPassword && renamed.hasKey)
        assertEquals(2L, Login.keyId(Connection(identityId = 1, keyId = 2), identity))
    }

    @Test
    fun alwaysAskFollowsTheSecretsThatAreUsed() {
        val strict = Identity(1, "strict", "me", blob, 1, alwaysAsk = true)
        assertTrue(login(Connection(identityId = 1), strict, key(1)).alwaysAsk)
        // Also when the identity only contributes an ordinary key.
        val keyOnly = Identity(1, "strict", "me", null, 1, alwaysAsk = true)
        assertTrue(login(Connection(identityId = 1), keyOnly, key(1)).alwaysAsk)
        // And when only the key asks.
        val relaxed = Identity(1, "relaxed", "me", blob, 1, alwaysAsk = false)
        assertTrue(login(Connection(identityId = 1), relaxed, key(1, alwaysAsk = true)).alwaysAsk)
        assertFalse(login(Connection(identityId = 1), relaxed, key(1)).alwaysAsk)
        // Not when the connection replaces everything.
        val replaced = Connection(identityId = 1, password = blob, keyId = 2)
        assertFalse(login(replaced, strict, key(1), key(2)).alwaysAsk)
        assertTrue(login(replaced, strict, key(1), key(2, alwaysAsk = true)).alwaysAsk)
    }

    @Test
    fun telnetGetsAPasswordOnlyWhenAskedTo() {
        val identity = Identity(1, "work", "me", blob, 1, alwaysAsk = true)
        val telnet = Connection(protocol = Protocol.TELNET, identityId = 1)
        val manual = login(telnet, identity, key(1))
        assertFalse(manual.hasPassword || manual.hasKey || manual.alwaysAsk)
        val automatic = login(telnet.copy(telnetAutoLogin = true), identity, key(1))
        assertTrue(automatic.hasPassword && automatic.alwaysAsk)
        assertFalse(automatic.hasKey)
    }

    @Test
    fun hostKeysAreComparedPerType() {
        val known = KnownHost("a", 22, "ssh-ed25519", "ssh-ed25519 AAAA", "SHA256:a")
        fun presented(algorithm: String, key: String) = HostKey("a", 22u, algorithm, "SHA256:?", "$algorithm $key")
        assertEquals(HostKeyVerdict.Trusted, judgeHostKey(listOf(known), presented("ssh-ed25519", "AAAA")))
        assertEquals(HostKeyVerdict.Changed(known), judgeHostKey(listOf(known), presented("ssh-ed25519", "BBBB")))
        // Otherwise an impostor could avoid the warning by offering another type of key.
        assertEquals(HostKeyVerdict.Changed(known), judgeHostKey(listOf(known), presented("ssh-rsa", "AAAA")))
        assertEquals(HostKeyVerdict.Unknown, judgeHostKey(emptyList(), presented("ssh-rsa", "AAAA")))
    }

    @Test
    fun onlyTheLoginThatWorkedIsKept() {
        assertTrue(Learned().isEmpty)
        // A password that was refused, followed by a key.
        val learned = Learned("me").withLogin(blob, null).withLogin(null, 7)
        assertEquals("me", learned.username)
        assertNull(learned.password)
        assertEquals(7L, learned.keyId)
        // Then one that the user does not want to save.
        assertNull(learned.withLogin(null, null).keyId)
    }

    @Test
    fun fontStepsStopAtTheLimits() {
        assertEquals(13, Settings(fontSize = 12).withFontStep(larger = true).fontSize)
        assertEquals(11, Settings(fontSize = 12).withFontStep(larger = false).fontSize)
        assertEquals(FontSizes.last, Settings(fontSize = FontSizes.last).withFontStep(larger = true).fontSize)
        assertEquals(FontSizes.first, Settings(fontSize = FontSizes.first).withFontStep(larger = false).fontSize)
    }

    @Test
    fun holdingTheSessionsButtonGoesToTheNextOpenSession() {
        val open = setOf("a", "c", "d")
        fun next(current: String, sessions: List<String> = listOf("a", "b", "c", "d")) = nextOpen(sessions, current) { it in open }
        assertEquals("c", next("a"))
        assertEquals("d", next("c"))
        assertEquals("a", next("d"))
        // From a closed session, too.
        assertEquals("c", next("b"))
        assertNull(next("a", listOf("a", "b")))
        assertNull(next("a", listOf("a")))
    }

    @Test
    fun onlyWebLinksOpen() {
        assertEquals("https://a.org/x?y=1:2", checkLink("https://a.org/x?y=1:2").opens)
        assertEquals("https://a.org/b", checkLink("a.org/b").opens)
        assertEquals("a.org", checkLink("HTTPS://A.org./b").host)
        listOf(
            "tel:112", "intent://x#Intent;end", "javascript:alert(1)", "file:///etc/hosts", "https://a.org/\u0007",
            "app:x/y", "https://a.org/x y", "https://a.org/\u202egpj.exe", "https://a\u200b.org", "https:///x",
            "https://goo%67le.com/", "https://a.org/" + "x".repeat(9000),
        ).forEach {
            val check = checkLink(it)
            assertNull(it, check.opens)
            assertTrue(it, check.refusal != null)
        }
    }

    @Test
    fun aFileLinkSaysWhichComputerItIsOn() {
        val check = checkLink("file://build-box/home/me/notes.txt", "notes.txt")
        assertEquals("build-box", check.host)
        assertTrue(check.refusal!!.contains("the computer build-box"))
        assertTrue(checkLink("file:///etc/hosts").refusal!!.contains("the remote computer"))
    }

    @Test
    fun linksThatLookLikeOtherSitesAreFlagged() {
        fun warnings(target: String, text: String? = null) = checkLink(target, text).warnings
        assertEquals(emptyList<String>(), warnings("https://docs.github.com/x", "github.com"))
        assertEquals(emptyList<String>(), warnings("https://www.a.org/x", "https://a.org/x"))
        assertEquals(emptyList<String>(), warnings("https://a.org/x", "the manual"))
        assertTrue(warnings("https://evil.example/x", "https://bank.example/login").single().contains("shows bank.example"))
        assertTrue(warnings("https://evil.example/", "Bank.example").single().contains("leads to evil.example"))
        // Before the @ is only a user name, and a backslash ends the host, as in a browser.
        assertTrue(warnings("https://bank.example@evil.example/").single().contains("user name"))
        assertEquals("evil.example", checkLink("https://evil.example\\@bank.example/").host)
        val lookalike = checkLink("https://аpple.com/")
        assertEquals("xn--pple-43d.com", lookalike.host)
        assertTrue(lookalike.warnings.single().contains("outside the Latin alphabet"))
        assertTrue(checkLink("https://xn--pple-43d.com/").warnings.single().contains("аpple.com"))
        assertTrue(warnings("https://192.168.1.1:8080/").single().contains("numeric"))
        assertTrue(warnings("https://[::1]/").single().contains("numeric"))
        assertTrue(warnings("http://a.org/").single().contains("not encrypted"))
        // The text is shown only when it says something other than the address.
        assertNull(checkLink("https://a.org/", "https://a.org/").text)
        assertEquals("the manual", checkLink("https://a.org/", "the manual").text)
    }

    @Test
    fun localAddressesAreRecognised() {
        fun local(address: String) = LocalNetwork.isLocal(InetAddress.getByName(address))
        listOf("192.168.1.1", "10.0.2.2", "172.16.0.1", "169.254.1.1", "100.64.0.1", "100.127.0.1", "fd00::1", "fe80::1")
            .forEach { assertTrue(it, local(it)) }
        listOf("8.8.8.8", "100.63.0.1", "100.128.0.1", "172.32.0.1", "127.0.0.1", "::1", "2001:db8::1")
            .forEach { assertFalse(it, local(it)) }
    }

    @Test
    fun snippetsAreTypedLikeAKeyboardWould() {
        assertEquals("a\rb\r", Snippet(name = "", text = "a\r\nb").typed)
        assertEquals("ls ", Snippet(name = "", text = "ls ", enter = false).typed)
    }

    @Test
    fun addressesShowOnlyUnusualPorts() {
        assertEquals("host", Connection(host = "host").address)
        assertEquals("host:2222", Connection(host = "host", port = 2222).address)
        assertEquals("[::1]:2222", Connection(host = "::1", port = 2222).title)
    }
}
