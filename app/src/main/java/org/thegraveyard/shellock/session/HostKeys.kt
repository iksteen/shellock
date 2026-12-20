package org.thegraveyard.shellock.session

import org.thegraveyard.shellock.core.HostKey
import org.thegraveyard.shellock.data.KnownHost

sealed interface HostKeyVerdict {
    data object Trusted : HostKeyVerdict

    /** Never seen, or only with keys of other types. */
    data class Unknown(val hasOtherKeys: Boolean) : HostKeyVerdict

    /** A different key of the same type: either reinstalled or impersonated. */
    data class Changed(val known: KnownHost) : HostKeyVerdict
}

fun judgeHostKey(known: List<KnownHost>, presented: HostKey): HostKeyVerdict {
    val sameType = known.find { it.algorithm == presented.algorithm }
    return when (sameType?.publicKey) {
        null -> HostKeyVerdict.Unknown(known.isNotEmpty())
        presented.publicKey -> HostKeyVerdict.Trusted
        else -> HostKeyVerdict.Changed(sameType)
    }
}
