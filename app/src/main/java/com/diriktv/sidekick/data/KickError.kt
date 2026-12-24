package com.diriktv.sidekick.data

import com.diriktv.sidekick.R
import java.io.IOException

/** Why a call to Kick failed, so screens can say it in plain words instead of "HTTP 403 for /api/…". */
class KickException(val kind: Kind, val code: Int = 0, message: String = kind.name) : IOException(message) {
    enum class Kind {
        /** Cloudflare's bot check (or another 403) turned the request away. */
        BLOCKED,
        RATE_LIMITED,
        /** The account's session is no longer accepted (401 on a signed-in call). */
        SIGNED_OUT,
        NOT_FOUND,
        /** Kick's side failed (5xx). */
        SERVER,
        OTHER,
    }
}

object KickErrors {
    /** A short, friendly sentence for [e], in the same voice as the player's error card. */
    fun describe(e: Throwable?): UiText = uiText(when {
        e is KickException -> when (e.kind) {
            KickException.Kind.BLOCKED -> R.string.error_kick_blocked
            KickException.Kind.RATE_LIMITED -> R.string.error_kick_rate_limited
            KickException.Kind.SIGNED_OUT -> R.string.error_sign_in_expired
            KickException.Kind.NOT_FOUND -> R.string.error_kick_not_found
            KickException.Kind.SERVER -> R.string.error_kick_server
            KickException.Kind.OTHER -> R.string.error_kick_unexpected
        }
        isOffline(e) -> R.string.error_kick_offline
        else -> R.string.error_kick_other
    })

    /** No connection at all (as opposed to Kick answering with an error). */
    fun isOffline(e: Throwable?): Boolean {
        var t = e
        while (t != null) {
            if (t is KickException) return false
            if (t is java.net.UnknownHostException || t is java.net.SocketException ||
                t is java.io.InterruptedIOException || t is java.io.EOFException ||
                t is java.net.NoRouteToHostException || t is javax.net.ssl.SSLException
            ) return true
            t = t.cause
        }
        return false
    }
}
