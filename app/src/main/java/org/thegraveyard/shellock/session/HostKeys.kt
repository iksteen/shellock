package org.thegraveyard.shellock.session

import org.thegraveyard.shellock.core.HostKey
import org.thegraveyard.shellock.data.KnownHost

sealed interface HostKeyVerdict {
    data object Trusted : HostKeyVerdict

    /** The first contact with this host. */
    data object Unknown : HostKeyVerdict

    /**
     * Another key than the known one: either reinstalled or impersonated.
     *
     * A key of another type counts too. Known types are negotiated first, so a server that
     * still has the known key would have presented it.
     */
    data class Changed(val known: KnownHost) : HostKeyVerdict
}

fun judgeHostKey(known: List<KnownHost>, presented: HostKey): HostKeyVerdict {
    val expected = known.find { it.algorithm == presented.algorithm } ?: known.firstOrNull()
    return when (expected?.publicKey) {
        null -> HostKeyVerdict.Unknown
        presented.publicKey -> HostKeyVerdict.Trusted
        else -> HostKeyVerdict.Changed(expected)
    }
}
