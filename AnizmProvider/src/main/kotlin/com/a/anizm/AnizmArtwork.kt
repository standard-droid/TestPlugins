package com.a.anizm

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody

// v59: the requests behind AnizmArt (see there for why). One lookup per anime, the first time
// CloudStream loads it (its TV home header loads 3 random home-page anime, then one per swipe),
// remembered on the device: found art for 30 days, "nothing found" for 3 days. A lookup where a
// service didn't answer is not remembered, so the next load tries again.

/**
 * True when CloudStream shows its TV or emulator layout. Both use the TV screens, where the home
 * header is a wide strip, so both get the same artwork.
 * Asks CloudStream's own Globals.isLayout(TV or EMULATOR), so a layout forced in its settings counts.
 * v62: if that class ever moves, CloudStream's saved layout setting decides (1 = TV, 2 = emulator,
 * 0 = phone), and only for "automatic" (-1) Android's TV mode.
 */
internal fun isTvLayout(): Boolean {
    try {
        val g = Class.forName("com.lagradost.cloudstream3.ui.settings.Globals")
        val flags = g.getField("TV").getInt(null) or g.getField("EMULATOR").getInt(null)
        return g.getMethod("isLayout", Int::class.javaPrimitiveType).invoke(g.getField("INSTANCE").get(null), flags) as Boolean
    } catch (_: Throwable) {}
    return try {
        val ctx = com.lagradost.cloudstream3.CloudStreamApp.context ?: return false
        // CloudStream's default preferences (androidx PreferenceManager's file name).
        when (ctx.getSharedPreferences("${ctx.packageName}_preferences", android.content.Context.MODE_PRIVATE).getInt("app_layout_key", -1)) {
            1, 2 -> return true
            0 -> return false
        }
        val ui = ctx.getSystemService(android.content.Context.UI_MODE_SERVICE) as? android.app.UiModeManager
        ui?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
    } catch (_: Throwable) { false }
}

/** The screen's long side in pixels (a 1080p box: 1920), or 1920 when it can't be read. */
private fun screenLongSidePx(): Int = try {
    val dm = com.lagradost.cloudstream3.CloudStreamApp.context!!.resources.displayMetrics
    maxOf(dm.widthPixels, dm.heightPixels).takeIf { it > 0 } ?: 1920
} catch (_: Throwable) { 1920 }

/** Artwork for the TV header, or null (not on TV, turned off, or nothing found). Never throws. */
internal suspend fun AnizmProvider.tvArtwork(url: String, anime: AnizmParser.Anime, english: String?): AnizmArt.Art? {
    if (!settings.tvArtwork || !isTvLayout()) return null
    return try { artwork(url, anime, english) }
    catch (e: CancellationException) { throw e }
    catch (e: Exception) { log("artwork: ${e.javaClass.simpleName}"); null }
}

internal suspend fun AnizmProvider.artwork(url: String, anime: AnizmParser.Anime, english: String?): AnizmArt.Art? {
    val key = url.substringBefore('?').trimEnd('/').substringAfterLast('/').ifBlank { return null }
    fun saved(): AnizmArt.Art? = artStore.get(key)?.let { AnizmArt.decode(it) }
    saved()?.let { return it }
    if (artMisses.get(key) != null) return null
    if (System.currentTimeMillis() < artOffUntil) return null
    if (artLocks.size > 40) artLocks.entries.removeAll { !it.value.isLocked }
    // CloudStream can load the same anime twice at once (header + details); one lookup serves both.
    return artLocks.getOrPut(key) { Mutex() }.withLock {
        saved()?.let { return@withLock it }
        if (artMisses.get(key) != null) return@withLock null
        if (System.currentTimeMillis() < artOffUntil) return@withLock null
        val lookup = ArtLookup()
        // null = the whole lookup timed out: nothing is saved, the next load tries again.
        val art = withTimeoutOrNull(7_000L) { findArtwork(anime, english, lookup) }
        when {
            art == null -> Unit
            !art.isEmpty -> artStore.put(key, AnizmArt.encode(art))
            lookup.answered -> artMisses.put(key, "1")
        }
        // v68: a timeout, or nothing found because a service didn't answer: give the services 10 minutes.
        val backOff = art == null || (art.isEmpty && !lookup.answered)
        if (backOff) artOffUntil = System.currentTimeMillis() + artBackoffMs
        log("artwork: '${anime.title}' → " + (if (backOff) "[no lookups for ${artBackoffMs / 60_000} min] " else "") + when {
            art == null -> "timed out"
            art.isEmpty -> "nothing" + (if (lookup.answered) "" else " (a service didn't answer, not saved)")
            else -> "backdrop ${art.backdrop?.substringAfter("//")?.substringBefore('/') ?: "none"}, logo ${if (art.logo != null) "yes" else "no"} (${lookup.via})"
        })
        art?.takeIf { !it.isEmpty }
    }
}

/** How a lookup went: [answered] = every service asked gave an answer (so "nothing" is worth saving). */
internal class ArtLookup {
    @Volatile var answered = true
    @Volatile var via = ""
}

private const val TMDB = "https://api.themoviedb.org/3"
private const val artBackoffMs = 10 * 60_000L

/** A GET or POST to an artwork service: the text for 200, "" for 404 (an answer: not there), null otherwise. */
private suspend fun AnizmProvider.artRequest(what: String, lookup: ArtLookup, call: suspend () -> com.lagradost.nicehttp.NiceResponse): String? = try {
    val r = call()
    when (r.code) {
        200 -> r.text
        404 -> ""
        else -> { lookup.answered = false; log("artwork: $what HTTP ${r.code}"); null }
    }
} catch (e: CancellationException) { throw e } catch (e: Exception) {
    // The class name only: a message could contain the request URL, and with it the TMDB key.
    lookup.answered = false; log("artwork: $what ${e.javaClass.simpleName}"); null
}

/** TMDB accepts a v3 key (32 hex characters, as a parameter) or a v4 read token (as a bearer header). */
private fun tmdbAuth(key: String): Pair<Map<String, String>, Map<String, String>> =
    if (key.length == 32) mapOf("Accept" to "application/json") to mapOf("api_key" to key)
    else mapOf("Accept" to "application/json", "Authorization" to "Bearer $key") to emptyMap()

private suspend fun AnizmProvider.tmdbGet(what: String, path: String, params: Map<String, String>, key: String, lookup: ArtLookup): String? {
    val (headers, auth) = tmdbAuth(key)
    return artRequest(what, lookup) { app.get("$TMDB$path", headers = headers, params = params + auth, timeout = 4L) }
}

private suspend fun AnizmProvider.tmdbImages(pick: AnizmArt.TmdbPick, key: String, lookup: ArtLookup): AnizmArt.Art? {
    val text = tmdbGet("tmdb images", "/${pick.kind}/${pick.id}/images", mapOf("include_image_language" to "tr,en,ja,null"), key, lookup)
        ?.ifEmpty { null } ?: return null
    // The header is about as wide as the screen: 4K backdrops (~1 MB) only where w1280 (~190 KB) would be stretched.
    return AnizmArt.tmdbArt(text, if (screenLongSidePx() > 1400) "original" else "w1280")
}

/**
 * TMDB first (when a key is set): a search by title, then the show's images. Then ani.zip, found
 * through AniList: its TMDB id (when TMDB's own search missed or the show has no images yet, e.g. a
 * new season) and its TVDB fanart. Logos only come from TMDB (English, else Turkish, see AnizmArt.tmdbArt).
 */
internal suspend fun AnizmProvider.findArtwork(anime: AnizmParser.Anime, english: String?, lookup: ArtLookup): AnizmArt.Art {
    val titles = listOf(anime.title) + anime.aliases
    val key = settings.tmdbKey
    var tmdb: AnizmArt.Art? = null
    var tmdbId: AnizmArt.TmdbPick? = null
    if (key != null) {
        for (q in AnizmArt.queries(anime.title, english)) {
            val text = tmdbGet("tmdb search", "/search/multi", mapOf("query" to q, "include_adult" to "false"), key, lookup) ?: break
            tmdbId = AnizmArt.tmdbPick(text, titles, anime.year) ?: continue
            tmdb = tmdbImages(tmdbId, key, lookup)
            break
        }
    }
    // v60: ani.zip adds no logo any more, so a TMDB backdrop is the end of the lookup.
    if (tmdb?.backdrop != null) { lookup.via = "tmdb"; return tmdb }

    val body = buildJsonObject {
        put("query", AnizmArt.ANILIST_QUERY)
        putJsonObject("variables") { put("s", anime.title) }
    }.toString()
    val anilistId = artRequest("anilist", lookup) {
        app.post("https://graphql.anilist.co", headers = mapOf("Accept" to "application/json"),
            requestBody = body.toRequestBody("application/json".toMediaTypeOrNull()), timeout = 4L)
    }?.let { AnizmArt.anilistPick(it, titles, anime.year) }
    val zip = anilistId?.let { id ->
        artRequest("ani.zip", lookup) { app.get("https://api.ani.zip/mappings", params = mapOf("anilist_id" to id), timeout = 4L) }
            ?.ifEmpty { null }?.let { AnizmArt.aniZip(it) }
    }
    val viaId = if (key != null && tmdb?.backdrop == null && zip?.tmdb != null && zip.tmdb != tmdbId) tmdbImages(zip.tmdb, key, lookup) else null

    val backdrop = tmdb?.backdrop ?: viaId?.backdrop ?: zip?.fanart
    val logo = tmdb?.logo ?: viaId?.logo
    lookup.via = when (backdrop) {
        null -> ""
        tmdb?.backdrop -> "tmdb"
        viaId?.backdrop -> "tmdb via ani.zip"
        else -> "ani.zip/tvdb"
    }
    return AnizmArt.Art(backdrop, logo)
}
