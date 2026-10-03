/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.innertube.utils

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import moe.rukamori.archivetune.innertube.YouTube
import moe.rukamori.archivetune.innertube.models.distinctByPlaylistEntry
import moe.rukamori.archivetune.innertube.pages.LibraryPage
import moe.rukamori.archivetune.innertube.pages.PlaylistContinuationPage
import moe.rukamori.archivetune.innertube.pages.PlaylistPage
import java.security.MessageDigest

private const val COMPLETION_MAX_REQUESTS = 500

/** Attempts per continuation page, so a single network hiccup does not end the walk. */
private const val CONTINUATION_ATTEMPTS = 3
private const val CONTINUATION_RETRY_BASE_DELAY_MILLIS = 750L

/**
 * Consecutive empty pages (that still point to a next page) after which the walk stops and the
 * list is reported as partial, instead of following a token chain that yields nothing.
 */
private const val MAX_CONSECUTIVE_EMPTY_PAGES = 2

@JvmName("completedLibrary")
suspend fun Result<PlaylistPage>.completed(): Result<PlaylistPage> =
    runCatching {
        val page = getOrThrow()
        completePlaylistPage(page) { continuation ->
            YouTube.playlistContinuation(continuation, page.playlist.id).getOrThrow()
        }
    }.onFailure { if (it is CancellationException) throw it }

/**
 * Loads every continuation of [page]. A failed page is retried; if it keeps failing, or the
 * walk repeats a token, keeps returning empty pages, or hits the page limit, the songs loaded so
 * far are returned with [PlaylistPage.isComplete] = false instead of failing the whole request.
 * Only a failure of the first page (the receiver) fails the result.
 */
internal suspend fun completePlaylistPage(
    page: PlaylistPage,
    fetchContinuationPage: suspend (String) -> PlaylistContinuationPage?,
): PlaylistPage {
    val songs = page.songs.toMutableList()
    val complete =
        walkContinuations(
            first = page.songsContinuation.normalizedContinuation() ?: page.continuation.normalizedContinuation(),
            fetch = { continuation ->
                fetchContinuationPage(continuation)?.let { next ->
                    songs += next.songs
                    ContinuationStep(entries = next.songs.size, next = next.continuation.normalizedContinuation())
                }
            },
        )
    return page.copy(
        songs = songs.distinctByPlaylistEntry(),
        songsContinuation = null,
        continuation = null,
        isComplete = complete,
    )
}

/**
 * Loads every continuation of a library page with the same tolerance as playlists: a partial
 * library is returned with [LibraryPage.isComplete] = false rather than failing on one bad page.
 */
@JvmName("completedPlaylist")
suspend fun Result<LibraryPage>.completed(): Result<LibraryPage> =
    runCatching {
        val page = getOrThrow()
        val items = page.items.toMutableList()
        val complete =
            walkContinuations(
                first = page.continuation.normalizedContinuation(),
                fetch = { continuation ->
                    val next = YouTube.libraryContinuation(continuation).getOrThrow()
                    items += next.items
                    ContinuationStep(entries = next.items.size, next = next.continuation.normalizedContinuation())
                },
            )
        page.copy(
            items = items.distinctBy { it.id },
            continuation = null,
            isComplete = complete,
        )
    }.onFailure { if (it is CancellationException) throw it }

private class ContinuationStep(
    val entries: Int,
    val next: String?,
)

/**
 * Follows continuation tokens from [first]. [fetch] loads one page (appending its entries) and
 * returns the next token, or null/throws when the page could not be loaded.
 *
 * @return true when the walk reached the real end; false when it stopped early and the caller
 *   holds only part of the list.
 */
private suspend fun walkContinuations(
    first: String?,
    fetch: suspend (String) -> ContinuationStep?,
): Boolean {
    var continuation = first
    val seenContinuations = mutableSetOf<String>()
    var requestCount = 0
    var consecutiveEmptyPages = 0

    while (continuation != null) {
        // Page limit hit or YouTube looping on a token: keep what was loaded, flag it as partial.
        if (requestCount >= COMPLETION_MAX_REQUESTS || !seenContinuations.add(continuation)) return false
        requestCount++

        // Still failing after the retries: keep the partial list instead of failing everything.
        val step = fetchWithRetry(continuation, fetch) ?: return false
        if (step.entries == 0) {
            consecutiveEmptyPages++
            if (consecutiveEmptyPages >= MAX_CONSECUTIVE_EMPTY_PAGES && step.next != null) return false
        } else {
            consecutiveEmptyPages = 0
        }
        continuation = step.next
    }
    return true
}

private suspend fun fetchWithRetry(
    continuation: String,
    fetch: suspend (String) -> ContinuationStep?,
): ContinuationStep? {
    repeat(CONTINUATION_ATTEMPTS) { attempt ->
        try {
            fetch(continuation)?.let { return it }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (@Suppress("UNUSED_PARAMETER") ignored: Exception) {
            // Retried below; the final outcome is reported through the page's isComplete flag.
        }
        if (attempt < CONTINUATION_ATTEMPTS - 1) delay(CONTINUATION_RETRY_BASE_DELAY_MILLIS * (attempt + 1))
    }
    return null
}

fun ByteArray.toHex(): String = joinToString(separator = "") { eachByte -> "%02x".format(eachByte) }

fun sha1(str: String): String = MessageDigest.getInstance("SHA-1").digest(str.toByteArray()).toHex()

fun parseCookieString(cookie: String): Map<String, String> =
    cookie
        .split(";")
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .mapNotNull { part ->
            val splitIndex = part.indexOf('=')
            if (splitIndex == -1) {
                null
            } else {
                val key = part.substring(0, splitIndex).trim()
                if (key.isEmpty()) null else key to part.substring(splitIndex + 1).trim()
            }
        }.toMap()

fun hasYouTubeLoginCookie(cookie: String?): Boolean = youtubeLoginCookieValue(cookie) != null

fun hasCompleteYouTubeLoginCookies(cookie: String?): Boolean {
    val cookieMap = cookie?.let(::parseCookieString).orEmpty()
    return !cookieMap["LOGIN_INFO"].isNullOrBlank() &&
        YOUTUBE_LOGIN_COOKIE_NAMES.any { cookieName -> !cookieMap[cookieName].isNullOrBlank() }
}

fun youtubeLoginCookieValue(cookie: String?): String? {
    val cookieMap = cookie?.let(::parseCookieString).orEmpty()
    return YOUTUBE_LOGIN_COOKIE_NAMES.firstNotNullOfOrNull { cookieName ->
        cookieMap[cookieName]?.takeIf(String::isNotBlank)
    }
}

private val YOUTUBE_LOGIN_COOKIE_NAMES =
    listOf(
        "SAPISID",
        "__Secure-3PAPISID",
        "__Secure-1PAPISID",
    )

fun String.parseTime(): Int? {
    val normalized =
        buildString(length) {
            for (char in this@parseTime) {
                val digit = Character.digit(char, 10)
                when {
                    digit >= 0 -> append(digit)
                    char.isDurationSeparator() -> append(':')
                    char.isIgnorableDurationChar() -> Unit
                    else -> return null
                }
            }
        }

    val parts = normalized.split(':')
    if (parts.any { it.isBlank() || it.length > 3 }) return null
    if (parts.size !in 2..3) return null
    if (parts.drop(1).any { it.length !in 1..2 }) return null

    val values = parts.map { it.toIntOrNull() ?: return null }
    if (values.drop(1).any { it !in 0..59 }) return null

    return when (values.size) {
        2 -> values[0] * 60 + values[1]
        3 -> values[0] * 3600 + values[1] * 60 + values[2]
        else -> null
    }
}

private fun Char.isDurationSeparator(): Boolean =
    this == ':' ||
        this == '.' ||
        this == ',' ||
        this == '：' ||
        this == '．' ||
        this == '﹕' ||
        this == '꞉' ||
        this == '∶' ||
        this == '٫'

private fun Char.isIgnorableDurationChar(): Boolean =
    isWhitespace() ||
        Character.getType(this) == Character.FORMAT.toInt()

fun isPrivateId(browseId: String): Boolean = browseId.contains("privately")

private fun String?.normalizedContinuation(): String? = this?.takeUnless(String::isBlank)
