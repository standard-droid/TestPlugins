package com.a.anizm

import com.lagradost.cloudstream3.app
import com.lagradost.nicehttp.NiceResponse
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Serves rewritten HLS playlists to the app's own player on 127.0.0.1.
 *
 * An ExtractorLink can't carry a changed playlist, so each one is registered here and the player
 * is given a local URL. Three uses:
 *  - a playlist text the provider already has and changed (Aincrad's top-quality-only master,
 *    Beta playlists with their missing discontinuities marked): served as it is, with every URI
 *    made absolute; segments go from the stream host to the player directly;
 *  - Sistenn-type hosts, which want their access token (?k=…&kx=…) on every playlist and segment
 *    request but list segments relative and without it: the playlist is fetched with the link's
 *    headers and each segment comes back here to be redirected with the current token;
 *  - disguised segments (an image header in front of the media): each segment is fetched here
 *    and passed on from where the real media starts.
 * CloudStream allows cleartext traffic (usesCleartextTraffic="true"), so http://127.0.0.1 is permitted.
 */
internal class LocalHlsServer(
    private val log: (String) -> Unit,
    // v41: how the server talks to the stream's site (Chrome's network stack when available).
    private val fetch: (String, Map<String, String>) -> NiceResponse? = { u, h ->
        try { kotlinx.coroutines.runBlocking { app.get(u, headers = h, timeout = 10L) } } catch (_: Exception) { null } },
) {
    private class Entry(val url: String, val query: String, val headers: Map<String, String>, val created: Long,
                        val strip: Boolean = false, val token: TokenState? = null, val beat: Heartbeat? = null,
                        val renewal: Renewal? = null) {
        // Hosts this entry's playlist names; /seg/ only fetches from these (v48).
        val hosts: MutableSet<String> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    }

    /**
     * v41: the page's "playing" signal. Sistenn's player calls /api/v1/player?t=… every 10 s
     * while the video plays (the same t each time; the answer is a fresh k/kx) and stops while
     * it is paused. Streams listed from the API now do the same: the signal runs while the app's
     * player is fetching this stream (playlist or segments within the last 30 s), pauses when
     * it stops, and ends after 5 idle minutes. A fresh k/kx also renews the stream token.
     */
    class Heartbeat(val url: String, val headers: Map<String, String>, val token: TokenState?) {
        @Volatile var lastUse = 0L
        @Volatile var running = false
    }
    private fun touch(b: Heartbeat) {
        b.lastUse = System.currentTimeMillis()
        synchronized(b) { if (b.running) return; b.running = true }
        Thread({
            var beats = 0
            try {
                while (true) {
                    Thread.sleep(10_000)
                    val idle = System.currentTimeMillis() - b.lastUse
                    if (idle > 5 * 60_000L) break
                    if (idle > 30_000L) continue
                    val r = fetch(b.url, b.headers) ?: continue
                    beats++
                    val o = tryParseJson<StreamToken>(r.text)
                    val k = o?.k.orEmpty(); val kx = o?.kx?.toLongOrNull() ?: 0L
                    val t = b.token
                    if (t != null && r.code in 200..299 && k.isNotBlank() && kx > 0) { t.query = "k=$k&kx=$kx"; t.expiresAtMs = TokenState.expiry(t.query) }
                    if (beats == 1) log("hls-proxy: playing signal sent (every 10 s while playing)")
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) { log("hls-proxy: playing signal stopped: ${e.javaClass.simpleName}") }
            finally { b.running = false }
        }, "anizm-hls-beat").apply { isDaemon = true }.start()
    }

    /** v35: a stream token shared by all qualities of one stream, renewed via the page's refresh URL. */
    class TokenState(initialQuery: String, val refreshUrl: String, val headers: Map<String, String>) {
        @Volatile var query: String = initialQuery
        @Volatile var expiresAtMs: Long = expiry(initialQuery)
        @Volatile var lastTryMs: Long = 0L
        companion object {
            private val kxRe = Regex("""(?:^|&)kx=(\d{9,13})""")
            fun expiry(q: String): Long = kxRe.find(q)?.groupValues?.get(1)?.toLongOrNull()
                ?.let { if (it < 100_000_000_000L) it * 1000 else it } ?: (System.currentTimeMillis() + 25 * 60_000L)
        }
    }

    /** Renew the token if it expires within 5 min (at most one attempt per 30 s). */
    private fun ensureFresh(t: TokenState) {
        val now = System.currentTimeMillis()
        if (t.expiresAtMs - now > 5 * 60_000L) return
        synchronized(t) {
            if (t.expiresAtMs - System.currentTimeMillis() > 5 * 60_000L || now - t.lastTryMs < 30_000L) return
            t.lastTryMs = now
            try {
                val r = fetch(t.refreshUrl, t.headers) ?: throw java.io.IOException("no answer")
                val o = tryParseJson<StreamToken>(r.text) ?: throw java.io.IOException("answer not JSON")
                val k = o.k.orEmpty(); val kx = o.kx?.toLongOrNull() ?: 0L
                if (r.code in 200..299 && k.isNotBlank() && kx > 0) {
                    t.query = "k=$k&kx=$kx"; t.expiresAtMs = TokenState.expiry(t.query)
                    log("hls-proxy: stream token renewed, valid ${(t.expiresAtMs - System.currentTimeMillis()) / 60000} more min")
                } else log("hls-proxy: token refresh answered http ${r.code}: ${r.text.take(120)}")
            } catch (e: Exception) { log("hls-proxy: token refresh failed: ${e.message?.take(80)}") }
        }
    }
    /**
     * v57: segment addresses renewed during playback (Aincrad). The player's playlist copies send every
     * segment here and it is redirected to the current address for that position, so the video itself
     * goes from the host to the player directly. When the player asks for the same segment again within
     * [retryWindowMs], that is its retry after a failed download (an expired link or session, a host gone
     * bad): [fetchFresh] gets a fresh link (rendition id -> segment addresses, and the headers that go with
     * them) and the following retries go to the fresh addresses. At most one renewal a minute.
     * v58: the window is 8 s, not 20 (the player retries within a few seconds; a rewind usually asks for a
     * segment fetched long before), and the fresh link is fetched in the background; only a repeat within
     * 1.5 s, which is certainly a retry, waits for it (up to 3 s). A rewind is answered at once.
     * [testBreakAfterMs] (the "simulate an expired link" setting): from that long after the first segment
     * request until the first renewal, segments are sent to an address that doesn't exist.
     */
    class Renewal(initial: Map<String, List<String>>, private val linkHeaders: Map<String, String>,
                  private val log: (String) -> Unit, private val testBreakAfterMs: Long? = null,
                  private val fetchFresh: () -> Pair<Map<String, List<String>>, Map<String, String>>?) {
        private val created = System.currentTimeMillis()
        @Volatile private var firstRequest = 0L
        @Volatile private var testLogged = false
        @Volatile private var current: Map<String, List<String>> = initial
        // Set when a renewal came with a different session cookie: the player still sends the one it was
        // given, so from then on the segments pass through here with the fresh one.
        @Volatile var relayHeaders: Map<String, String>? = null
        private val where: Map<String, Pair<String, Int>> = initial.flatMap { (id, l) -> l.mapIndexed { i, u -> u to (id to i) } }.toMap()
        private val recent = java.util.concurrent.ConcurrentHashMap<String, Long>()
        @Volatile private var lastRenew = 0L
        @Volatile private var renewals = 0

        /** The current address for the segment the player's copy lists as [orig]. */
        fun locate(orig: String): String {
            val real = where[orig]?.let { (id, i) -> current[id]?.getOrNull(i) } ?: return orig
            val t = testBreakAfterMs
            if (t != null && renewals == 0 && firstRequest > 0 && System.currentTimeMillis() - firstRequest > t) {
                if (!testLogged) { testLogged = true; log("hls-proxy: test: simulating an expired link from now on (until the next renewal)") }
                return real.substringBefore('?') + "-anizm-test-expired"
            }
            return real
        }

        /** Every segment request comes through here; a repeat of a recent one renews (in the background). */
        fun onRequest(orig: String) {
            val (id, i) = where[orig] ?: return
            if (firstRequest == 0L) firstRequest = System.currentTimeMillis()
            // Any video quality counts as the same position: the player may switch quality when one fails.
            val slot = (if (id.startsWith("v")) "v" else id) + ":" + i
            val now = System.currentTimeMillis()
            val prev = recent.put(slot, now)
            if (recent.size > 200) recent.entries.removeAll { now - it.value > 60_000L }
            if (prev != null && now - prev < retryWindowMs && now - lastRenew >= 60_000L) {
                val why = "segment $i of $id asked for again after %.1f s (the player's retry: its download failed)".format(java.util.Locale.US, (now - prev) / 1000.0)
                val job = try { renewPool.submit<Boolean> { renew(why) } } catch (_: Exception) { null }
                // A repeat within 1.5 s is the player's own retry (it retries at once, then after 1 s, 2 s…):
                // it waits up to 3 s, so the fresh address reaches it before its retries run out. A later
                // repeat may be a rewind, and is answered at once while the fresh link comes in the background.
                if (now - prev < 1_500L) try { job?.get(3, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) {}
            }
        }

        /** Fetches a fresh link unless one was fetched in the last minute; true when the addresses or the cookie changed. */
        fun renew(why: String): Boolean = synchronized(this) {
            val now = System.currentTimeMillis()
            if (now - lastRenew < 60_000L) return false
            lastRenew = now
            log("hls-proxy: $why, ${(now - created) / 60_000} min after the links were loaded — fetching a fresh link")
            val fresh = try { fetchFresh() } catch (e: Exception) { log("hls-proxy: renewal failed: ${e.javaClass.simpleName}"); null }
                ?: run { log("hls-proxy: no fresh link this time"); return false }
            val next = HashMap(current)
            var changed = 0; var same = 0
            for ((id, old) in current) {
                val n = fresh.first[id]
                when {
                    n == null -> log("hls-proxy: the fresh link has no $id playlist — kept the old one")
                    n.size != old.size -> log("hls-proxy: the fresh $id playlist has ${n.size} segments, not ${old.size} (a different upload) — kept the old one")
                    n == old -> same++
                    else -> { next[id] = n; changed++ }
                }
            }
            current = next
            val newCookie = fresh.second["Cookie"] != linkHeaders["Cookie"]
            relayHeaders = if (newCookie) fresh.second else null
            renewals++
            log("hls-proxy: renewal #$renewals: $changed playlist(s) with new segment addresses, $same unchanged" +
                (if (newCookie) "; new session cookie, so segments now pass through here with it" else "") +
                (if (changed == 0 && !newCookie) " — the link is the same, so the failure is on the host's side" else ""))
            changed > 0 || newCookie
        }

        companion object {
            const val retryWindowMs = 8_000L
            // One thread for every stream's renewals; a renewal is a handful of small requests.
            private val renewPool = java.util.concurrent.ThreadPoolExecutor(0, 1, 60L, java.util.concurrent.TimeUnit.SECONDS,
                java.util.concurrent.LinkedBlockingQueue(8)) { r -> Thread(r, "anizm-hls-renew").apply { isDaemon = true } }
        }
    }

    private val entries = java.util.concurrent.ConcurrentHashMap<String, Entry>()
    @Volatile private var socket: java.net.ServerSocket? = null
    private val uriAttrRe = Regex("""URI="([^"]+)"""")
    private val entryTtlMs = 6 * 60 * 60 * 1000L

    // v48: the same playlist text registered again gets the address it already has. Every load of
    // an episode used to add a new entry (and a new 75-150 KB copy, kept 6 h), and handed the app a
    // different URL for the same stream, which it then listed twice.
    private val byContent = java.util.concurrent.ConcurrentHashMap<String, String>() // url + text hash -> key
    private val maxEntries = 96 // v57: 48 before; an Aincrad link now takes three (master, video, audio)

    /** Returns the local URL for this playlist, or null if the server could not start. */
    @Synchronized
    fun register(url: String, query: String, headers: Map<String, String>, cachedText: String? = null, stripSegments: Boolean = false,
                 token: TokenState? = null, beat: Heartbeat? = null, renewal: Renewal? = null): String? {
        val port = ensureStarted() ?: return null
        val now = System.currentTimeMillis()
        entries.entries.removeAll { now - it.value.created > entryTtlMs }
        val text = cachedText?.takeIf { it.trimStart().startsWith("#EXTM3U") }
        // The playlist's own address only matters when it lists something relative to it; a text of
        // absolute addresses (Beta: its /m3/<token> address changes, its text doesn't) is the same stream.
        val relative = text?.lineSequence()?.map { it.trim() }?.any { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("http") } == true ||
            text?.contains("URI=\"/") == true
        val contentKey = if (text != null && token == null && beat == null && renewal == null)
            "${if (relative) url.substringBefore('?') else ""}|$query|$stripSegments|${text.hashCode()}|${text.length}|${headers.hashCode()}" else null
        contentKey?.let { ck -> byContent[ck]?.takeIf { entries.containsKey(it) }?.let { return "http://127.0.0.1:$port/hls/$it.m3u8" } }
        // Oldest out first when there are many (a long session of episodes).
        while (entries.size >= maxEntries) entries.entries.minByOrNull { it.value.created }?.let { entries.remove(it.key) } ?: break
        rewritten.keys.retainAll(entries.keys)
        byContent.values.retainAll(entries.keys)
        val key = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        val entry = Entry(url, query, headers, now, strip = stripSegments, token = token, beat = beat, renewal = renewal)
        entries[key] = entry
        // A copy in hand is rewritten here, once, and only the result is kept.
        text?.let { rewritten[key] = rewrite(it, entry, key, port).toByteArray(Charsets.UTF_8) }
        contentKey?.let { byContent[it] = key }
        return "http://127.0.0.1:$port/hls/$key.m3u8"
    }

    /**
     * v57: one file passed through to the player (Drive's original upload). Every request the player
     * makes (with its Range) goes to [url] with [headers]; an answer that isn't the video (Google's
     * HTML pages come back as 200 text/html, which the player fails with 3003) is logged, and [refresh]
     * is asked once for a fresh link, given what was answered.
     */
    class FileSource(@Volatile var url: String, @Volatile var headers: Map<String, String>,
                     val refresh: ((String) -> Pair<String, Map<String, String>>?)? = null) {
        @Volatile var created = System.currentTimeMillis()
        @Volatile var served = false
    }
    private val files = java.util.concurrent.ConcurrentHashMap<String, FileSource>()

    /** The local address for [id]'s file (the same one each time, so a repeat load lists the same link), or null. */
    fun registerFile(id: String, src: FileSource): String? {
        val port = ensureStarted() ?: return null
        val now = System.currentTimeMillis()
        files.entries.removeAll { now - it.value.created > entryTtlMs }
        val key = java.util.UUID.nameUUIDFromBytes(id.toByteArray(Charsets.UTF_8)).toString().replace("-", "").take(16)
        files[key] = src
        return "http://127.0.0.1:$port/file/$key"
    }

    /** v57: whether a local playlist address, and every local playlist it lists, is still served (old ones are dropped). */
    fun has(localUrl: String): Boolean {
        val port = socket?.takeIf { !it.isClosed }?.localPort ?: return false
        if (!localUrl.startsWith("http://127.0.0.1:$port/hls/")) return false
        val key = localUrl.substringAfter("/hls/").substringBefore('.')
        if (!entries.containsKey(key)) return false
        val body = rewritten[key]?.toString(Charsets.UTF_8) ?: return true
        return localListRe.findAll(body).all { entries.containsKey(it.groupValues[1]) }
    }
    private val localListRe = Regex("""127\.0\.0\.1:\d+/hls/([0-9a-f]{16})\.m3u8""")

    // Pooled threads: idle ones are reused and dropped after 60 s. v48: at most 16 at once (it was
    // unbounded); a player asks for a handful of things at a time, and a request beyond that is refused
    // rather than left to pile up threads on a TV box.
    // v66: 48. CloudStream's seek-bar preview opens ~15–30 connections at once across the episode (and
    // drops them without closing; v64 frees those after 20 s), so with 16 it took every slot and the
    // player's own requests were refused (box, 2026-12-02, emulator layout, previews on).
    private val maxConnections = 48
    private val pool = java.util.concurrent.ThreadPoolExecutor(0, maxConnections, 60L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.SynchronousQueue()) { r -> Thread(r, "anizm-hls-conn").apply { isDaemon = true } }
    @Volatile private var lastRefusedLog = 0L
    private val seenAgents: MutableSet<String> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    // A VOD playlist never changes, so it is rewritten once per entry.
    private val rewritten = java.util.concurrent.ConcurrentHashMap<String, ByteArray>() // key -> body

    @Synchronized private fun ensureStarted(): Int? {
        socket?.takeIf { !it.isClosed }?.let { return it.localPort }
        return try {
            val ss = java.net.ServerSocket(0, maxConnections, java.net.InetAddress.getByName("127.0.0.1"))
            socket = ss
            Thread({
                while (!ss.isClosed) {
                    val c = try { ss.accept() } catch (_: Exception) { break }
                    try { pool.execute { handle(c) } } catch (_: Exception) {
                        // v66: said once a minute; it used to be silent, so a full pool looked like a slow host.
                        val now = System.currentTimeMillis()
                        if (now - lastRefusedLog > 60_000L) { lastRefusedLog = now; log("hls-proxy: all $maxConnections connections busy, refused a request") }
                        try { c.close() } catch (_: Exception) {}
                    }
                }
            }, "anizm-hls").apply { isDaemon = true }.start()
            log("hls-proxy: listening on 127.0.0.1:${ss.localPort}")
            ss.localPort
        } catch (e: Exception) { log("hls-proxy: could not start: ${e.message}"); null }
    }

    private fun handle(c: java.net.Socket) {
        try {
            c.use { sock ->
                sock.soTimeout = 15_000
                // v43: headers and body are separate writes; without this, Nagle's algorithm can hold
                // the body back ~40 ms per segment waiting for an ACK.
                try { sock.tcpNoDelay = true } catch (_: Exception) {}
                val input = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val requestLine = input.readLine() ?: return
                var range: String? = null
                var agent = ""
                while (true) {
                    val l = input.readLine() ?: break; if (l.isEmpty()) break
                    if (l.startsWith("range:", ignoreCase = true)) range = l.substringAfter(':').trim()
                    else if (l.startsWith("user-agent:", ignoreCase = true)) agent = l.substringAfter(':').trim()
                }
                // v66: which programs use the proxy (the player, the seek-bar preview…), once each, so a
                // later version can tell them apart if the preview ever crowds the player out again.
                val agentKey = agent.take(80).ifEmpty { "(none)" }
                if (seenAgents.size < 20 && seenAgents.add(agentKey)) {
                    val kind = "/" + requestLine.split(' ').getOrNull(1).orEmpty().trimStart('/').substringBefore('/') // /hls, /seg or /file
                    log("hls-proxy: new client '$agentKey' (first request: $kind)")
                }
                val parts = requestLine.split(' ')
                val method = parts.getOrNull(0) ?: ""
                val target = parts.getOrNull(1) ?: ""
                if (target.startsWith("/file/")) {
                    val src = files[target.substringAfter("/file/").substringBefore('?').substringBefore('/')]
                    if (src == null) {
                        sock.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                        return
                    }
                    serveFile(src, method, range, sock)
                    return
                }
                val isSeg = target.startsWith("/seg/")
                val key = (if (isSeg) target.substringAfter("/seg/", "") else target.substringAfter("/hls/", ""))
                    .substringBefore('.').substringBefore('?').substringBefore('/')
                val entry = entries[key]
                val out = sock.getOutputStream()
                fun reply(code: Int, reason: String, body: ByteArray, type: String) {
                    out.write(("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                        "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                    if (method != "HEAD") out.write(body)
                    out.flush()
                }
                if (entry == null) { reply(404, "Not Found", ByteArray(0), "text/plain"); return }
                entry.beat?.let { touch(it) }
                if (isSeg) {
                    val segUrl = try { java.net.URLDecoder.decode(target.substringAfter("?u=", ""), "UTF-8") } catch (_: Exception) { "" }
                    if (!segUrl.startsWith("http")) { reply(400, "Bad Request", ByteArray(0), "text/plain"); return }
                    // v48: only addresses on the hosts this entry's own playlist named. The link's headers
                    // (cookies among them) go out with the request, so it must not be an arbitrary one.
                    // v49: fail closed. The hosts are learned when the playlist is rewritten, which always
                    // happens before the player can know any /seg/ address; an entry with none yet has no
                    // legitimate segment, so nothing is fetched for it (it used to fetch anything).
                    val segHost = segUrl.toHttpUrlOrNull()?.host
                    if (segHost == null || segHost !in entry.hosts) { reply(403, "Forbidden", ByteArray(0), "text/plain"); return }
                    // v35: tokenised streams: send the player straight to the host with the current token.
                    // v41: streams with a playing signal come through here too (so it knows they are
                    // playing) and are sent on unchanged.
                    // v57: renewable segments (Aincrad): redirected to the current address, or passed through
                    // here once a renewal brought a session cookie the player doesn't have.
                    val rn = entry.renewal
                    rn?.onRequest(segUrl)
                    val relay = rn?.relayHeaders
                    if (!entry.strip && relay == null) {
                        val t = entry.token
                        val loc = if (t != null) { ensureFresh(t); segUrl.substringBefore('?') + "?" + t.query } else rn?.locate(segUrl) ?: segUrl
                        out.write(("HTTP/1.1 302 Found\r\nLocation: $loc\r\nContent-Length: 0\r\nCache-Control: no-store\r\n" +
                            "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                        out.flush(); return
                    }
                    // v36: streamed, not buffered. v35 downloaded the whole disguised segment before
                    // sending a byte; after a seek the player gave up waiting (device log 2026-09-26:
                    // "seeked 10 minutes forward and it didn't play"). Now only the head is read until
                    // the real media start is found, then the rest is piped through as it arrives.
                    // timeout = 0: no whole-call timeout, which would cut long transfers off.
                    // v49: but a stalled host is given up on: the answer must start within
                    // segmentStartTimeoutMs, and the body is closed when no bytes arrive for
                    // segmentStallTimeoutMs (it used to wait forever, and 16 stalled segments took
                    // every proxy thread, so no stream played until the app restarted).
                    // v40: one retry on a network error or a 5xx/429 from the CDN, so a single hiccup
                    // doesn't reach the player as a failed segment.
                    var r: NiceResponse? = null
                    val asked = System.currentTimeMillis()
                    for (attempt in 0 until 3) {
                        val fetchUrl = rn?.locate(segUrl) ?: segUrl
                        r = try { kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(segmentStartTimeoutMs) { app.get(fetchUrl, headers = rn?.relayHeaders ?: entry.headers, timeout = 0L) } } } catch (e: Exception) { null }
                        val code = r?.code ?: 0
                        if (code in 200..299) break
                        // v57: a renewable segment that fails here gets one fresh link before the player hears of it.
                        val renewed = attempt < 2 && rn != null && code in 400..499 && code != 429 && rn.renew("segment answered http $code")
                        if (!renewed && ((code in 400..499 && code != 429) || attempt >= 1)) break
                        r?.closeQuietly()
                        if (!renewed) Thread.sleep(400)
                    }
                    val src = try { r?.okhttpResponse?.body?.byteStream() } catch (_: Exception) { null }
                    if (r == null || r.code !in 200..299 || src == null) {
                        log("hls-proxy: segment ${segUrl.substringBefore('?').takeLast(50)} -> ${r?.code ?: "error"}")
                        r?.closeQuietly()
                        reply(502, "Bad Gateway", ByteArray(0), "text/plain"); return
                    }
                    val progress = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
                    // v64: when the last write to the player started (0 = not writing). A player that drops a
                    // connection without closing it (seen with CloudStream's Cronet source after seeks) leaves
                    // the write blocked for ever: sockets have no write timeout. Box, 2026-12-01: all 16
                    // connection threads were stuck in socketWrite, so every new request was refused and
                    // Aincrad and Drive Original both buffered without end. The watchdog only closed the
                    // host's side, which doesn't free a thread stuck on the player's side.
                    val writeSince = java.util.concurrent.atomic.AtomicLong(0L)
                    val live: NiceResponse = r
                    val stall = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<*>?>(null)
                    stall.set(stallWatch.scheduleWithFixedDelay({
                        val now = System.currentTimeMillis(); val w = writeSince.get()
                        val why = when {
                            w > 0 && now - w > playerWriteTimeoutMs -> "the player stopped reading"
                            w == 0L && now - progress.get() > segmentStallTimeoutMs -> "the host stopped sending"
                            else -> null
                        }
                        if (why != null) {
                            log("hls-proxy: segment ${segUrl.substringBefore('?').takeLast(50)}: $why, closing it")
                            live.closeQuietly(); try { sock.close() } catch (_: Exception) {}
                            stall.get()?.cancel(false) // once: the thread ends on the closed sockets
                        }
                    }, 5, 5, java.util.concurrent.TimeUnit.SECONDS))
                    val firstByte = System.currentTimeMillis() - asked
                    var readMs = 0L; var got = 0L; var finished = false
                    segmentSpeed.start()
                    fun timedRead(b: ByteArray): Int {
                        val t = System.currentTimeMillis(); val n = src.read(b); readMs += System.currentTimeMillis() - t
                        if (n > 0) got += n
                        return n
                    }
                    try {
                        val headBuf = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(65_536)
                        var start: Int? = null
                        while (headBuf.size() < 262_144) {
                            val n = timedRead(buf); if (n < 0) break
                            progress.set(System.currentTimeMillis())
                            headBuf.write(buf, 0, n)
                            if (headBuf.size() >= 1_024) { start = Hls.findMediaStart(headBuf.toByteArray()); if (start != null) break }
                        }
                        val head = headBuf.toByteArray()
                        val at = start ?: Hls.findMediaStart(head) ?: 0
                        if (at > 0 && !loggedStrip) { loggedStrip = true; log("hls-proxy: segments carry a ${at}-byte disguise (${head.take(4).joinToString("") { "%02x".format(it) }}…), stripping it") }
                        val type = if (head.size > at && head[at] == 0x47.toByte()) "video/mp2t" else "video/mp4"
                        val total = try { r.okhttpResponse.body?.contentLength() ?: -1L } catch (_: Exception) { -1L }
                        fun send(b: ByteArray, off: Int, len: Int) {
                            writeSince.set(System.currentTimeMillis()); out.write(b, off, len); writeSince.set(0L)
                        }
                        // v67: partial requests. ExoPlayer reads a segment whole, but Android's media reader
                        // (CloudStream's seek-bar preview uses it) jumps around with "Range: bytes=N-"; given
                        // the whole segment from byte 0 instead, it read the wrong bytes and gave up ("Unable
                        // to instantiate an extractor", box 2026-12-02), so no thumbnail was ever made.
                        // The range counts in the stripped body (what the client sees). When the host gives
                        // no length, the segment (a few MB) is read here first so its size is known.
                        var full = if (total > at) total - at else -1L
                        var buffered: ByteArray? = null
                        var bufferedAll = false
                        // v68: at most 2 of these at once (rangeBuffers), rangeBufferCap each. The seek-bar
                        // preview sends ~30 ranged requests at once; v67 could hold 32 MB for each of them.
                        // Without a slot, or for a segment bigger than the cap, the range is ignored and the
                        // whole segment is sent, as before v67.
                        if (range != null && full < 0 && method != "HEAD" && rangeBuffers.tryAcquire()) {
                            try {
                                val all = java.io.ByteArrayOutputStream()
                                all.write(head, at, head.size - at)
                                while (all.size() < rangeBufferCap) {
                                    val n = timedRead(buf); if (n < 0) { bufferedAll = true; break }
                                    progress.set(System.currentTimeMillis()); all.write(buf, 0, n)
                                }
                                buffered = all.toByteArray()
                                if (bufferedAll) full = buffered.size.toLong()
                            } finally { rangeBuffers.release() }
                        }
                        val want = byteRange(range, full)
                        if (want != null && want.isEmpty()) {
                            out.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$full\r\nContent-Length: 0\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                            out.flush(); finished = true; return
                        }
                        val status = if (want != null) "206 Partial Content" else "200 OK"
                        val lengthHeader = when {
                            want != null -> "Content-Length: ${want.last - want.first + 1}\r\nContent-Range: bytes ${want.first}-${want.last}/$full\r\n"
                            full >= 0 -> "Content-Length: $full\r\n"
                            else -> ""
                        }
                        out.write(("HTTP/1.1 $status\r\nContent-Type: $type\r\n$lengthHeader" + (if (full >= 0) "Accept-Ranges: bytes\r\n" else "") +
                            "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                        if (method != "HEAD") {
                            // pos = how far into the stripped body this chunk starts; only the asked-for bytes go out.
                            var pos = 0L
                            fun emit(b: ByteArray, off: Int, len: Int): Boolean {
                                if (want == null) { send(b, off, len); return true }
                                val from = maxOf(pos, want.first); val to = minOf(pos + len - 1, want.last)
                                if (from <= to) send(b, off + (from - pos).toInt(), (to - from + 1).toInt())
                                pos += len
                                return pos <= want.last
                            }
                            val pre = buffered
                            // Buffered and complete: only that. Buffered but over the cap: that, then the rest.
                            val more = if (pre != null) emit(pre, 0, pre.size) && !bufferedAll else emit(head, at, head.size - at)
                            if (more) {
                                while (true) { val n = timedRead(buf); if (n < 0) break; progress.set(System.currentTimeMillis()); if (!emit(buf, 0, n)) break }
                            }
                        }
                        out.flush()
                        finished = true
                    } finally {
                        stall.get()?.cancel(false); r.closeQuietly()
                        if (finished) segmentSpeed.end(got, readMs, firstByte) else segmentSpeed.abandon()
                    }
                    return
                }
                // v33: VOD playlists (ENDLIST) don't change, so the copy the sniff page fetched
                // through the WebView is served as-is; only without one is the host asked.
                rewritten[key]?.let { body ->
                    log("hls-proxy: served ${entry.url.substringBefore('?').substringAfterLast('/')} from the page's copy")
                    reply(200, "OK", body, "application/vnd.apple.mpegurl"); return
                }
                var failure = ""
                val upstream = try {
                    kotlinx.coroutines.runBlocking { app.get(entry.url, headers = entry.headers, timeout = 15L) }
                } catch (e: Exception) { failure = "${e.javaClass.simpleName}: ${e.message?.take(80)}"; null }
                val text = upstream?.text
                if (upstream == null || upstream.code !in 200..299 || text == null || !text.trimStart().startsWith("#EXTM3U")) {
                    log("hls-proxy: upstream ${entry.url.substringBefore('?').takeLast(50)} -> ${upstream?.code ?: failure}")
                    reply(502, "Bad Gateway", ByteArray(0), "text/plain"); return
                }
                reply(200, "OK", rewrite(text, entry, key, sock.localPort).toByteArray(Charsets.UTF_8), "application/vnd.apple.mpegurl")
            }
        } catch (e: java.net.SocketException) {
            // The player closed the connection (seek, quality switch): routine, not an error.
        } catch (e: Exception) { log("hls-proxy: ${e.javaClass.simpleName}: ${e.message}") }
    }

    /** v57: one player request for a [FileSource], passed on to the host and its answer streamed back. */
    private fun serveFile(src: FileSource, method: String, range: String?, sock: java.net.Socket) {
        val out = sock.getOutputStream()
        val iso = Charsets.ISO_8859_1
        fun fail() { out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(iso)); out.flush() }
        // Upstream always ranged ("bytes=0-" when the player asked for the whole file): ranged reads are
        // what the resolve checked, and the answer then carries the file's full size.
        val want = range ?: "bytes=0-"
        var refreshed = false
        while (true) {
            val r = try {
                kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(segmentStartTimeoutMs) { app.get(src.url, headers = src.headers + mapOf("Range" to want), timeout = 0L) } }
            } catch (e: Exception) { log("drive-proxy: request failed: ${e.javaClass.simpleName}: ${e.message?.take(80)}"); null }
            if (r == null) { fail(); return }
            val body = try { r.okhttpResponse.body?.byteStream() } catch (_: Exception) { null }
            fun readSome(max: Int): ByteArray {
                val b = ByteArray(max); var n = 0
                try { while (body != null && n < max) { val k = body.read(b, n, max - n); if (k < 0) break; n += k } } catch (_: Exception) {}
                return b.copyOf(n)
            }
            val first = readSome(16)
            val ct = r.headers["Content-Type"].orEmpty()
            val isPage = ct.contains("html", true) || ct.startsWith("text/", true) || String(first, iso).trimStart().startsWith("<")
            if (r.code !in 200..299 || isPage || body == null || first.isEmpty()) {
                val page = String(first + readSome(4096), Charsets.UTF_8)
                r.closeQuietly()
                val what = "http ${r.code}, ${ct.ifEmpty { "no type" }}"
                log("drive-proxy: the player's request ($want) got $what instead of the video: ${page.replace(Regex("\\s+"), " ").take(200)}")
                val fresh = if (refreshed) null else { refreshed = true; try { src.refresh?.invoke("$what\n$page") } catch (_: Exception) { null } }
                if (fresh != null) { src.url = fresh.first; src.headers = fresh.second; log("drive-proxy: retrying with a freshly resolved link"); continue }
                fail(); return
            }
            val upRange = r.headers["Content-Range"]
            val total = upRange?.substringAfterLast('/')?.trim()?.toLongOrNull()
            val head = StringBuilder()
            if (range == null && r.code == 206 && upRange?.startsWith("bytes 0-") == true && total != null) {
                // The player asked for the whole file, so it gets the answer to that.
                head.append("HTTP/1.1 200 OK\r\nContent-Length: $total\r\n")
            } else {
                head.append("HTTP/1.1 ${r.code} ${if (r.code == 206) "Partial Content" else "OK"}\r\n")
                r.headers["Content-Length"]?.let { head.append("Content-Length: $it\r\n") }
                upRange?.let { head.append("Content-Range: $it\r\n") }
            }
            head.append("Content-Type: ${ct.ifEmpty { "application/octet-stream" }}\r\nAccept-Ranges: bytes\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
            if (!src.served) { src.served = true; log("drive-proxy: original file streaming (http ${r.code}, $ct, ${upRange ?: r.headers["Content-Length"] ?: "?"})") }
            // Closed when the host sends nothing for segmentStallTimeoutMs. While the player isn't reading
            // (its buffer is full, or it is paused) the connection is kept, but v64: only for
            // fileWriteTimeoutMs. A connection the player dropped without closing kept a thread for ever;
            // a player that was only paused opens a new one (with a Range) when it resumes.
            val progress = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
            val writeSince = java.util.concurrent.atomic.AtomicLong(0L)
            val stall = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<*>?>(null)
            stall.set(stallWatch.scheduleWithFixedDelay({
                val now = System.currentTimeMillis(); val w = writeSince.get()
                val why = when {
                    w > 0 && now - w > fileWriteTimeoutMs -> "the player stopped reading"
                    w == 0L && now - progress.get() > segmentStallTimeoutMs -> "the host stopped sending"
                    else -> null
                }
                if (why != null) {
                    log("drive-proxy: $why, closing the connection")
                    r.closeQuietly(); try { sock.close() } catch (_: Exception) {}
                    stall.get()?.cancel(false)
                }
            }, 5, 5, java.util.concurrent.TimeUnit.SECONDS))
            // v65: speed counted in 4 MB stretches (a file connection lasts the whole episode). v68: timed by
            // the clock, and a stretch where handing the data to the player took over a fifth of the time is
            // left out: while the player isn't reading, the host fills the socket buffer, and the reads after
            // that return at once (v65 counted only read time and logged "89043 KB/s").
            var got = 0L; var stretchStart = System.currentTimeMillis(); var writeMs = 0L
            fun closeStretch() {
                val wall = System.currentTimeMillis() - stretchStart
                if (got > 0 && wall > 0 && writeMs * 5 <= wall) fileSpeed.end(got, wall, 0) else fileSpeed.abandon()
            }
            fileSpeed.start()
            try {
                out.write(head.toString().toByteArray(iso))
                if (method != "HEAD") {
                    out.write(first)
                    val buf = ByteArray(65_536)
                    while (true) {
                        val n = body.read(buf); if (n < 0) break
                        got += n
                        val w = System.currentTimeMillis()
                        writeSince.set(w); out.write(buf, 0, n); writeSince.set(0L)
                        writeMs += System.currentTimeMillis() - w
                        progress.set(System.currentTimeMillis())
                        if (got >= 4_194_304) { closeStretch(); fileSpeed.start(); got = 0; writeMs = 0; stretchStart = System.currentTimeMillis() }
                    }
                }
                out.flush()
            } finally {
                stall.get()?.cancel(false); r.closeQuietly()
                closeStretch()
            }
            return
        }
    }

    private fun tokenised(ref: String, entry: Entry): String {
        val abs = try { java.net.URI(entry.url).resolve(ref.trim()).toString() } catch (_: Exception) { ref.trim() }
        // v49: the same parser /seg/ checks with, so the two can't read a host differently.
        abs.toHttpUrlOrNull()?.host?.let { entry.hosts += it }
        return if (abs.contains('?') || entry.query.isEmpty()) abs else "$abs?${entry.query}"
    }

    @Volatile private var loggedStrip = false

    // v49: limits for a segment fetched through /seg/ (see there).
    private val segmentStartTimeoutMs = 30_000L
    private val segmentStallTimeoutMs = 45_000L
    // v64: how long a write to the player may block before its connection is closed. A segment is a few
    // MB that ExoPlayer reads straight through; a progressive file is read only as its buffer drains.
    private val playerWriteTimeoutMs = 20_000L
    private val fileWriteTimeoutMs = 120_000L
    // v68: ranged requests on segments of unknown length, buffered to learn their size (see the segment path).
    private val rangeBuffers = java.util.concurrent.Semaphore(2)
    private val rangeBufferCap = 8 * 1_048_576
    /**
     * v65: how fast the hosts send, for the log. Only the time spent waiting in read() on the host's
     * answer counts (not the time the player took to take it), so it measures the host and the
     * network, not the player. One summary per kind every 30 s of activity:
     *   "speed: proxied segments, last 31 s: 7 done, 14.2 MB, host 412 KB/s (each 180–650), first byte avg 320 ms, up to 2 at once"
     * The video needs roughly its size / its length: a 630 MB, 24-minute episode about 440 KB/s.
     */
    private class Speedometer(private val label: String, private val log: (String) -> Unit) {
        private var since = 0L; private var done = 0; private var bytes = 0L; private var readMs = 0L
        private var firstByteMs = 0L; private var minKBs = Long.MAX_VALUE; private var maxKBs = 0L
        private var active = 0; private var maxActive = 0
        private var lastEnd = 0L
        @Synchronized fun start() {
            val now = System.currentTimeMillis()
            // A new window after 30 s with nothing running (pause, menus), so the idle time isn't averaged in.
            if (since == 0L || (active == 0 && now - lastEnd > 30_000L)) {
                since = now; done = 0; bytes = 0; readMs = 0; firstByteMs = 0; minKBs = Long.MAX_VALUE; maxKBs = 0; maxActive = 0
            }
            active++; if (active > maxActive) maxActive = active
        }
        @Synchronized fun end(b: Long, readTimeMs: Long, firstByte: Long) {
            active--; done++; bytes += b; readMs += readTimeMs; firstByteMs += firstByte; lastEnd = System.currentTimeMillis()
            if (b > 256_000 && readTimeMs > 0) { val k = b * 1000 / 1024 / readTimeMs; minKBs = minOf(minKBs, k); maxKBs = maxOf(maxKBs, k) }
            val now = System.currentTimeMillis()
            if (now - since < 30_000L) return
            val kbs = if (readMs > 0) bytes * 1000 / 1024 / readMs else 0
            log("speed: $label, last ${(now - since) / 1000} s: $done done, ${"%.1f".format(java.util.Locale.US, bytes / 1_048_576.0)} MB, " +
                "host $kbs KB/s" + (if (maxKBs > 0) " (each $minKBs–$maxKBs)" else "") +
                (if (firstByteMs > 0) ", first byte avg ${firstByteMs / done} ms" else "") + ", up to $maxActive at once")
            since = now; done = 0; bytes = 0; readMs = 0; firstByteMs = 0; minKBs = Long.MAX_VALUE; maxKBs = 0; maxActive = active
        }
        @Synchronized fun abandon() { active--; lastEnd = System.currentTimeMillis() }
    }
    private val segmentSpeed = Speedometer("proxied segments", log)
    private val fileSpeed = Speedometer("drive file", log)

    private val stallWatch = java.util.concurrent.ScheduledThreadPoolExecutor(1) { r -> Thread(r, "anizm-hls-stall").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true }

    private fun rewrite(playlist: String, entry: Entry, key: String, port: Int): String = playlist.lineSequence().joinToString("\n") { raw ->
        val line = raw.trimEnd('\r')
        when {
            line.isBlank() -> line
            line.startsWith("#") && (entry.token != null || entry.beat != null) && !entry.strip -> uriAttrRe.replace(line) { m ->
                "URI=\"http://127.0.0.1:$port/seg/$key?u=" + java.net.URLEncoder.encode(tokenised(m.groupValues[1], entry), "UTF-8") + "\"" }
            line.startsWith("#") -> uriAttrRe.replace(line) { m -> "URI=\"${tokenised(m.groupValues[1], entry)}\"" }
            // v35: disguised segments come back through here to be cut down to the real media;
            // tokenised ones come back to be redirected with a fresh token.
            entry.strip || entry.token != null || entry.beat != null || entry.renewal != null -> "http://127.0.0.1:$port/seg/$key?u=" + java.net.URLEncoder.encode(tokenised(line, entry), "UTF-8")
            else -> tokenised(line, entry)
        }
    }
}

/** Sistenn's /api/v1/player answer: a fresh stream token (k) and its expiry (kx, epoch seconds or ms). */
@Serializable
internal data class StreamToken(val k: Str? = null, val kx: Str? = null)
