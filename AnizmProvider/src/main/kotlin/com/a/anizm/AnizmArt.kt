package com.a.anizm

import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

// v59: wide artwork for CloudStream's TV home header. On TV the header is a full-width strip (about
// 1920x800 on a 1080p box, cropped near the top), and with no background it stretched the site's
// 230px portrait cover ~8x. Anizm has no wide images except the slider's, so these come from TMDB
// (a backdrop for 26 of 30 home-page shows in a 2026-11 survey, most 3840x2160, plus title logos)
// and, as a fallback that needs no key, ani.zip's TVDB fanart (15 of 30, 1920x1080).
// Only the reading and choosing is here, with no network, Android or CloudStream classes beyond
// AppUtils, so tools/check-units.sh tests it. The requests are in AnizmArtwork.kt.

internal object AnizmArt {
    /** A TMDB title: kind is "tv" or "movie". */
    data class TmdbPick(val kind: String, val id: String)
    /** What the header gets: a wide backdrop and a title logo, either may be missing. */
    data class Art(val backdrop: String?, val logo: String?) {
        val isEmpty get() = backdrop == null && logo == null
    }

    private const val ANIMATION_GENRE = 16

    // Season markers at the end of a title, removed (repeatedly) for the second search and for
    // matching: TMDB lists one show for all its seasons ("Ao no Hako Season 2" is "Blue Box").
    // A lone 2-9 counts as a season, except after "No." ("Kaiju No. 8").
    private val seasonTailRe = Regex(
        """(?<!\bno\.)(?:\s*[:\-–]\s*|\s+)(?:\d+(?:st|nd|rd|th)\s+season|season\s*\d+|\d+\.\s*sezon|(?:part|cour)\s*\d+|""" +
            """(?:second|third|final)\s+season|\d+(?:st|nd|rd|th)\s+(?:part|cour)|ii+|[2-9])\s*$""",
        RegexOption.IGNORE_CASE)

    /** [title] without trailing season markers ("Aoashi 2nd Season" → "Aoashi"); unchanged if nothing is left. */
    fun baseTitle(title: String): String {
        var t = title.trim()
        while (true) {
            val next = t.replace(seasonTailRe, "").trim()
            if (next == t || next.length < 2) return t
            t = next
        }
    }

    private fun key(s: String) = AnizmParser.squash(s)

    /** Comparison keys for [titles]: each as written and without its season markers, 3+ characters. */
    fun keys(titles: List<String>): Set<String> =
        titles.flatMap { listOf(key(it), key(baseTitle(it))) }.filter { it.length >= 3 }.toSet()

    /** What to search for, best first, at most 3: the title, the title without season markers, the English name. */
    fun queries(title: String, english: String?): List<String> =
        listOfNotNull(title, baseTitle(title), english, english?.let { baseTitle(it) })
            .map { it.trim() }.filter { it.length >= 2 }.distinct().take(3)

    private fun yearOf(date: String?): Int? = date?.take(4)?.toIntOrNull()?.takeIf { it in 1900..2100 }

    /**
     * TMDB /search/multi answer → the show for [titles] / [year], or null.
     *  1. A TV show or movie with the Animation genre whose name (or original name) matches a title.
     *  2. Otherwise the first animated result, as TMDB orders them: its search also matches
     *     alternative titles (the romaji names Anizm uses) that the answer doesn't list.
     * Year check, when both are known: a series may have started earlier (a later season's year is
     * Anizm's), but not more than a year after; a movie must be within a year.
     */
    fun tmdbPick(text: String, titles: List<String>, year: Int?): TmdbPick? {
        val results = (tryParseJson<JsonElement>(text) ?: return null).arr("results") ?: return null
        val wanted = keys(titles)
        data class Cand(val pick: TmdbPick, val names: List<String>)
        val cands = results.mapNotNull { r ->
            val kind = r.str("media_type") ?: return@mapNotNull null
            if (kind != "tv" && kind != "movie") return@mapNotNull null
            val genres = (r.field("genre_ids") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }.orEmpty()
            if (ANIMATION_GENRE !in genres) return@mapNotNull null
            val y = yearOf(r.str(if (kind == "tv") "first_air_date" else "release_date"))
            val yearOk = year == null || y == null || (if (kind == "tv") y <= year + 1 else kotlin.math.abs(y - year) <= 1)
            if (!yearOk) return@mapNotNull null
            val id = r.str("id") ?: return@mapNotNull null
            Cand(TmdbPick(kind, id), listOfNotNull(r.str("name"), r.str("original_name"), r.str("title"), r.str("original_title")))
        }
        return (cands.firstOrNull { c -> c.names.any { key(it) in wanted || key(baseTitle(it)) in wanted } } ?: cands.firstOrNull())?.pick
    }

    // TMDB image sizes: backdrops w300/w780/w1280/original, logos up to w500/original.
    private const val TMDB_IMG = "https://image.tmdb.org/t/p/"

    /**
     * TMDB /{tv|movie}/{id}/images answer → the backdrop and logo to use.
     * Backdrop: textless first (no language), then Japanese, then English; within that, the best
     * voted, then the widest. [backdropSize] is "original" or "w1280".
     * Logo: English (or romaji, which TMDB files as English), then Turkish; PNG only (SVG may not load
     * in the app's image loader). v60: never Japanese, as the logo replaces the title text and a
     * kana/kanji one hid the romaji name; with neither, the header shows the title as text.
     */
    fun tmdbArt(text: String, backdropSize: String): Art {
        val root = tryParseJson<JsonElement>(text) ?: return Art(null, null)
        fun rank(lang: String?, order: List<String?>) = order.indexOf(lang).let { if (it < 0) order.size else it }
        fun num(e: JsonElement, k: String) = e.str(k)?.toDoubleOrNull() ?: 0.0
        val backdrop = root.arr("backdrops").orEmpty()
            .filter { it.str("file_path")?.startsWith("/") == true }
            .sortedWith(compareBy<JsonElement> { rank(it.str("iso_639_1"), listOf(null, "ja", "en")) }
                .thenByDescending { num(it, "vote_average") }.thenByDescending { num(it, "width") })
            .firstOrNull()?.str("file_path")
        val logo = root.arr("logos").orEmpty()
            .filter { l -> l.str("file_path")?.let { it.startsWith("/") && it.endsWith(".png", ignoreCase = true) } == true }
            .filter { it.str("iso_639_1") in setOf("en", "tr") }
            .sortedWith(compareBy<JsonElement> { rank(it.str("iso_639_1"), listOf("en", "tr")) }
                .thenByDescending { num(it, "vote_average") })
            .firstOrNull()?.str("file_path")
        return Art(backdrop?.let { "$TMDB_IMG$backdropSize$it" }, logo?.let { "${TMDB_IMG}w500$it" })
    }

    /** The AniList query anilistPick() reads: up to 5 anime for a title, with their names and year. */
    const val ANILIST_QUERY = "query(\$s:String){Page(perPage:5){media(search:\$s,type:ANIME){id title{romaji english native} synonyms seasonYear}}}"

    /**
     * AniList answer to [ANILIST_QUERY] → the id of the first anime one of whose names matches one of
     * [titles], within a year of [year] when both are known (v41's rule). Null when nothing matches:
     * ani.zip's art is only used for a sure match, as AniList's search is looser than TMDB's.
     */
    fun anilistPick(text: String, titles: List<String>, year: Int?): String? {
        val wanted = keys(titles)
        if (wanted.isEmpty()) return null
        val media = (tryParseJson<JsonElement>(text) ?: return null).obj("data").obj("Page").arr("media") ?: return null
        for (m in media) {
            val t = m.obj("title")
            val names = listOfNotNull(t.str("romaji"), t.str("english"), t.str("native")) +
                (m.field("synonyms") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content.nb() }.orEmpty()
            if (names.none { key(it) in wanted }) continue
            val y = m.str("seasonYear")?.toIntOrNull()
            if (year != null && y != null && kotlin.math.abs(y - year) > 1) continue
            return m.str("id")
        }
        return null
    }

    /**
     * What ani.zip /mappings says: TVDB fanart, and TMDB's id and kind for the same show. v60: its
     * clear logo isn't read, as ani.zip doesn't say its language (some were Japanese).
     */
    data class AniZip(val fanart: String?, val tmdb: TmdbPick?)

    fun aniZip(text: String): AniZip? {
        val root = tryParseJson<JsonElement>(text) ?: return null
        val images = root.arr("images").orEmpty()
        fun image(type: String) = images.firstOrNull { it.str("coverType").equals(type, ignoreCase = true) }
            ?.str("url")?.takeIf { it.startsWith("https://") }
        val m = root.obj("mappings")
        val tmdb = m.str("themoviedb_id")?.takeIf { it.all(Char::isDigit) }
            ?.let { TmdbPick(if (m.str("type").equals("movie", ignoreCase = true)) "movie" else "tv", it) }
        return AniZip(image("Fanart"), tmdb)
    }

    // Saved as one line per show: "<backdrop>\t<logo>", either part empty.
    fun encode(a: Art): String = "${a.backdrop.orEmpty()}\t${a.logo.orEmpty()}"
    fun decode(s: String): Art = Art(s.substringBefore('\t').nb(), s.substringAfter('\t', "").nb())
}
