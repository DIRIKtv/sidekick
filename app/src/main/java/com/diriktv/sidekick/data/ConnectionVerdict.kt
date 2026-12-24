package com.diriktv.sidekick.data

import com.diriktv.sidekick.R

/** What "Test my connection" found out; [connectionVerdict] turns it into words. */
data class ConnectionResults(
    /** The TV has a network connection. */
    val network: Boolean,
    /** Android's own check got through to the internet (it can be wrong where that check is blocked). */
    val internet: Boolean = network,
    val names: Names = Names.FOUND,
    val api: Api = Api.OK,
    val video: Video = Video.Untested,
    val chat: Boolean = true,
    /** How fast pictures came from Kick's website, to compare slow video with; null when it wasn't timed. */
    val websiteBitsPerSecond: Long? = null,
) {
    /** Looking up the addresses of Kick's servers. */
    enum class Names { FOUND, SOME_MISSING, NONE_FOUND }

    enum class Api {
        OK,
        /** Kick's security check or rate limit turned the TV away. */
        TURNED_AWAY,
        /** It answered, but with an error. */
        TROUBLE,
        UNREACHABLE,
    }

    sealed class Video {
        /** Nothing to test with: no live stream could be looked up. */
        data object Untested : Video()
        /** The address of the video server couldn't be looked up. */
        data object NameNotFound : Video()
        data object Unreachable : Video()
        /** The speed video arrived at, and the qualities the stream it came from has. */
        data class Measured(val bitsPerSecond: Long, val qualities: List<Quality>) : Video()
    }

    data class Quality(val height: Int, val bitsPerSecond: Long)
}

/** The outcome in one line, and what to do about it. */
data class ConnectionVerdict(
    val title: UiText,
    val advice: UiText,
    val good: Boolean = false,
    /** A different DNS server may fix it. */
    val suggestsDns: Boolean = false,
)

/** Video needs this much more speed than its own bitrate to play without stopping when the speed dips. */
private const val HEADROOM = 1.5
/** The website this many times faster than video means it's the way to the video server that's slow. */
private const val CLEARLY_FASTER = 2

/** The tallest of [qualities] that [bitsPerSecond] carries comfortably, or null when none does. */
internal fun comfortableQuality(bitsPerSecond: Long, qualities: List<ConnectionResults.Quality>): ConnectionResults.Quality? =
    qualities.filter { it.bitsPerSecond * HEADROOM <= bitsPerSecond }.maxByOrNull { it.height }

/** "6.9 Mbps"; whole numbers from 10 up. */
internal fun mbps(bitsPerSecond: Long): UiText {
    val m = bitsPerSecond / 1e6
    return uiText(if (m >= 9.95) R.string.unit_mbps_whole else R.string.unit_mbps, m)
}

/**
 * One plain-language verdict for [r]: the first problem in the order things depend on each other,
 * since a missing address or a dead connection makes everything after it fail too.
 */
fun connectionVerdict(r: ConnectionResults): ConnectionVerdict {
    val video = r.video
    val nothingAnswered = r.api == ConnectionResults.Api.UNREACHABLE && !r.chat && video !is ConnectionResults.Video.Measured
    return when {
        !r.network -> verdict(R.string.verdict_no_network, R.string.verdict_no_network_advice)
        nothingAnswered && !r.internet -> verdict(R.string.verdict_no_internet, R.string.verdict_no_internet_advice)
        r.names == ConnectionResults.Names.NONE_FOUND ->
            verdict(R.string.verdict_dns_none, R.string.verdict_try_dns, suggestsDns = true)
        video == ConnectionResults.Video.NameNotFound ->
            verdict(R.string.verdict_dns_video, R.string.verdict_try_dns, suggestsDns = true)
        r.names == ConnectionResults.Names.SOME_MISSING ->
            verdict(R.string.verdict_dns_some, R.string.verdict_try_dns, suggestsDns = true)
        nothingAnswered -> verdict(R.string.verdict_kick_unreachable, R.string.verdict_kick_unreachable_advice, suggestsDns = true)
        r.api == ConnectionResults.Api.TURNED_AWAY -> verdict(R.string.verdict_turned_away, R.string.verdict_turned_away_advice)
        r.api == ConnectionResults.Api.TROUBLE -> verdict(R.string.verdict_kick_trouble, R.string.verdict_kick_trouble_advice)
        r.api == ConnectionResults.Api.UNREACHABLE ->
            verdict(R.string.verdict_website_unreachable, R.string.verdict_website_unreachable_advice, suggestsDns = true)
        video == ConnectionResults.Video.Unreachable ->
            verdict(R.string.verdict_video_unreachable, R.string.verdict_video_unreachable_advice, suggestsDns = true)
        video is ConnectionResults.Video.Measured -> speedVerdict(r, video)
        !r.chat -> verdict(R.string.verdict_chat_unreachable, R.string.verdict_chat_advice)
        else -> ConnectionVerdict(uiText(R.string.verdict_untested), uiText(R.string.verdict_untested_advice), good = true)
    }
}

private fun verdict(title: Int, advice: Int, suggestsDns: Boolean = false) =
    ConnectionVerdict(uiText(title), uiText(advice), suggestsDns = suggestsDns)

private fun speedVerdict(r: ConnectionResults, v: ConnectionResults.Video.Measured): ConnectionVerdict {
    val speed = mbps(v.bitsPerSecond)
    val top = v.qualities.maxByOrNull { it.height }
    val fits = comfortableQuality(v.bitsPerSecond, v.qualities)
    if (top == null || fits?.height == top.height) {
        if (!r.chat) return verdict(R.string.verdict_only_chat_unreachable, R.string.verdict_chat_advice)
        return ConnectionVerdict(
            if (top == null) uiText(R.string.verdict_good) else uiText(R.string.verdict_good_for, quality(top.height)),
            uiText(R.string.verdict_good_advice, speed), good = true)
    }
    val website = r.websiteBitsPerSecond
    val title = uiText(when {
        website == null -> R.string.verdict_slow
        website >= v.bitsPerSecond * CLEARLY_FASTER -> R.string.verdict_slow_video_server
        else -> R.string.verdict_slow_internet
    })
    val needs = mbps((top.bitsPerSecond * HEADROOM).toLong())
    return ConnectionVerdict(title,
        if (fits != null) uiText(R.string.verdict_try_quality, quality(fits.height), speed, quality(top.height), needs)
        else uiText(R.string.verdict_too_slow, speed))
}

/** "1080p": the same in every language, so not a number for the locale to write its own way. */
private fun quality(height: Int) = "${height}p"
