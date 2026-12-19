package com.simohypers.limusic.data.listentogether

import com.simohypers.limusic.data.db.datasource.LocalDataSource
import com.simohypers.limusic.domain.data.entities.SearchHistory
import com.simohypers.limusic.domain.data.entities.DownloadState
import com.simohypers.limusic.domain.data.entities.SongEntity
import com.simohypers.limusic.domain.manager.DataStoreManager
import com.simohypers.limusic.listentogether.DeviceLinkSession
import com.simohypers.limusic.listentogether.LinkConnection
import com.simohypers.limusic.listentogether.LinkEvent
import com.simohypers.limusic.logger.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * What linked devices share besides playback: listening history both ways, recent searches, and the
 * look for devices that match it. It rides the link's `remote` messages addressed to one device
 * (`sync_*` actions); the server passes them on unread and keeps nothing, so two devices share while
 * both are connected.
 *
 * A device that sees another come online sends it `sync_hello` (with `reply`), and the other answers
 * with its own; each hello says what its sender shares with the recipient and the newest play it
 * already has from it. History and searches move only when both devices said yes to each other,
 * the look only when both have Match switched on. Each device sends only its own plays.
 */
@OptIn(ExperimentalTime::class, FlowPreview::class)
internal class LinkSync(
    private val session: DeviceLinkSession,
    private val dataStore: DataStoreManager,
    private val local: LocalDataSource,
    private val scope: CoroutineScope,
    /** Queues songs mirrored from another device locally; the lambda resolves lazily (Koin). */
    private val download: suspend (List<SongEntity>) -> Unit,
) {
    @Serializable
    private data class Peer(
        /** Null until the user answered "share with this device?". */
        val share: Boolean? = null,
        /** The newest play (unix secs) received from this device. */
        @SerialName("plays_since") val playsSince: Long = 0,
        /** The newest mirror-download event id received from this device. */
        @SerialName("downloads_since") val downloadsSince: Long = 0,
    )

    /** What an online device said in its last hello. */
    private data class Heard(
        val history: Boolean,
        val searches: Boolean,
        val theme: Boolean,
    )

    private val peers: StateFlow<Map<String, Peer>> =
        dataStore
            .getString(KEY_PEERS)
            .map(::parsePeers)
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())
    private val peersLock = Mutex()

    /** Answered devices: true shares history and searches with them. */
    val shares: StateFlow<Map<String, Boolean>> =
        peers
            .map { all -> all.mapNotNull { (id, p) -> p.share?.let { id to it } }.toMap() }
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    private val _prompt = MutableStateFlow<String?>(null)

    /** A device that speaks sync and hasn't been answered yet, by id. */
    val prompt: StateFlow<String?> = _prompt.asStateFlow()

    val matchTheme: StateFlow<Boolean> =
        dataStore.getString(KEY_MATCH_THEME).map { it == TRUE }.stateIn(scope, SharingStarted.Eagerly, false)

    /** Mirror downloads: user-started downloads are also queued on linked devices (and theirs here). */
    val mirror: StateFlow<Boolean> =
        dataStore.getString(KEY_MIRROR_DOWNLOADS).map { it == "true" }.stateIn(scope, SharingStarted.Eagerly, false)

    private val mirrorLock = Mutex()

    private suspend fun mirrorNow(): Boolean = dataStore.getString(KEY_MIRROR_DOWNLOADS).first() == "true"

    fun setMirrorDownloads(on: Boolean) {
        scope.launch {
            dataStore.putString(KEY_MIRROR_DOWNLOADS, if (on) "true" else "false")
            // Hello online devices so both directions exchange anything logged while one was
            // closed (a pending download catches up here or there right away).
            online().forEach { runCatching { hello(it, reply = true) } }
            retryPendingDownloads()
        }
    }

    /**
     * Record a user-started download in the persistent mirror log (so a device that was closed
     * catches up on its next hello) and push it to every linked device online now. Receiving never
     * echoes back: the receiver queues locally with mirror=false.
     */
    suspend fun shareDownloads(songs: List<SongEntity>) {
        if (songs.isEmpty() || !mirrorNow()) return
        val entries = recordDownloads(songs)
        if (entries.isEmpty()) return
        val targets = online()
        if (targets.isEmpty()) return
        entries.chunked(MIRROR_PAGE).forEach { chunk ->
            val msg =
                buildJsonObject {
                    put("kind", "sync_download")
                    put("seq", chunk.last().first)
                    put("songs", JsonArray(chunk.map { it.second }))
                }
            for (to in targets) session.sync(to, msg)
        }
    }

    /** Append [songs] to the persisted log and return `(seq, wire)` for each. */
    private suspend fun recordDownloads(songs: List<SongEntity>): List<Pair<Long, JsonObject>> =
        mirrorLock.withLock {
            var seq = dataStore.getString(KEY_MIRROR_SEQ).first()?.toLongOrNull() ?: 0L
            val existing = parseMirrorLog(dataStore.getString(KEY_MIRROR_LOG).first())
            val added = mutableListOf<Pair<Long, JsonObject>>()
            for (song in songs.distinctBy { it.videoId }) {
                val wire = runCatching { song.toDownloadWire() }.getOrNull() ?: continue
                seq += 1
                added += seq to wire
            }
            if (added.isEmpty()) return@withLock emptyList()
            val rows =
                existing +
                    added.map { (at, song) ->
                        buildJsonObject {
                            put("seq", at)
                            put("song", song)
                        }
                    }
            val trimmed = rows.takeLast(MIRROR_LOG_MAX)
            dataStore.putString(KEY_MIRROR_LOG, JsonArray(trimmed).toString())
            dataStore.putString(KEY_MIRROR_SEQ, seq.toString())
            added
        }

    private fun parseMirrorLog(raw: String?): List<JsonObject> =
        raw
            ?.let { runCatching { json.parseToJsonElement(it) as? JsonArray }.getOrNull() }
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()

    /** Send logged mirror events newer than [since] to [to], 100 songs per message. */
    private suspend fun sendDownloads(to: String, since: Long) {
        val log = parseMirrorLog(dataStore.getString(KEY_MIRROR_LOG).first())
        val pending = log.filter { (it.str("seq")?.toLongOrNull() ?: 0L) > since }
        if (pending.isEmpty()) return
        pending.chunked(MIRROR_PAGE).forEach { chunk ->
            val seq = chunk.maxOf { it.str("seq")?.toLongOrNull() ?: 0L }
            val wire = chunk.mapNotNull { it["song"] as? JsonObject }
            if (wire.isEmpty()) return@forEach
            session.sync(
                to,
                buildJsonObject {
                    put("kind", "sync_download")
                    put("seq", seq)
                    put("songs", JsonArray(wire))
                },
            )
        }
    }

    private val heard = MutableStateFlow<Map<String, Heard>>(emptyMap())

    /** Each device's own answer, from its last hello: true when it shares with this phone. */
    val theirShares: StateFlow<Map<String, Boolean>> =
        heard.map { all -> all.mapValues { it.value.history } }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /** Per device, the newest own play sent to it; the next push starts there. */
    private val sentUpTo = mutableMapOf<String, Long>()

    /** The look this class wrote last, so its own write isn't taken for a change by the user. */
    private var appliedTheme: String? = null

    fun start() {
        scope.launch {
            session.events.collect { e ->
                when (e) {
                    is LinkEvent.PeerOnline -> hello(e.id, reply = true)
                    is LinkEvent.Sync -> runCatching { onSync(e.from, e.action) }.onFailure { Logger.e(TAG, "sync from ${e.from}: ${it.message}") }
                    // Back in the room: the others say hello again and say what they share.
                    LinkEvent.Joined, LinkEvent.Kicked -> {
                        heard.value = emptyMap()
                        sentUpTo.clear()
                    }
                    else -> Unit
                }
            }
        }
        scope.launch { retryPendingDownloads() }
        // A new play of ours was counted: the one before it is final now, so both go out.
        scope.launch { local.ownListenCount().distinctUntilChanged().drop(1).collect { pushPlays() } }
        scope.launch {
            combine(local.searchHistoryFlow(), dataStore.getString(KEY_SEARCHES)) { rows, tombs -> rows to tombs }
                .distinctUntilChanged()
                .drop(1)
                .debounce(500)
                .collect { forEachSharing({ it.searches }) { sendSearches(it) } }
        }
        scope.launch {
            dataStore.getString(KEY_APPEARANCE).distinctUntilChanged().drop(1).collect { raw ->
                if (raw == appliedTheme) {
                    // Only that one write: the user picking the same look again later is a change.
                    appliedTheme = null
                    return@collect
                }
                dataStore.putString(KEY_THEME_AT, nowMs().toString())
                // To every device that follows this one's look, whatever this one's own switch says.
                forEachOnline({ it.theme }) { sendTheme(it) }
            }
        }
        scope.launch {
            // The stored value, not the StateFlow: its placeholder false would read as a switch.
            dataStore.getString(KEY_MATCH_THEME).map { it == TRUE }.distinctUntilChanged().drop(1).collect { on ->
                // Switched on: the other device's look wins, even one never changed there (stamp 0).
                if (on) dataStore.putString(KEY_THEME_AT, "-1")
                online().forEach { hello(it, reply = on) }
            }
        }
    }

    /** The answer to "share with this device?", from the prompt or its switch on Devices. */
    fun setSharing(
        deviceId: String,
        on: Boolean,
    ) {
        if (_prompt.value == deviceId) _prompt.value = null
        scope.launch {
            update(deviceId) { it.copy(share = on) }
            // Another device may have said hello while this one was being asked about.
            if (_prompt.value == null) {
                val all = peersNow()
                _prompt.value = heard.value.keys.firstOrNull { it in online() && all[it]?.share == null }
            }
            if (deviceId in online()) hello(deviceId, reply = on)
        }
    }

    fun setMatchTheme(on: Boolean) {
        scope.launch { dataStore.putString(KEY_MATCH_THEME, if (on) TRUE else FALSE) }
    }

    private suspend fun hello(
        to: String,
        reply: Boolean,
    ) {
        val p = peersNow()[to]
        session.sync(
            to,
            buildJsonObject {
                put("kind", "sync_hello")
                put("v", 1)
                put("reply", reply)
                put("history", p?.share == true)
                put("searches", p?.share == true)
                put("theme", matchNow())
                put("plays_since", p?.playsSince ?: 0L)
                put("downloads", mirrorNow())
                put("downloads_since", p?.downloadsSince ?: 0L)
            },
        )
    }

    private suspend fun onSync(
        from: String,
        a: JsonObject,
    ) {
        val known = peersNow()[from]
        val sharing = known?.share == true
        when (a.str("kind")) {
            "sync_hello" -> {
                val h = Heard(a.bool("history"), a.bool("searches"), a.bool("theme"))
                heard.value += from to h
                if (known?.share == null && _prompt.value == null) _prompt.value = from
                if (a.bool("reply")) hello(from, reply = false)
                if (sharing && h.history) sendPlays(from, a.long("plays_since"))
                if (sharing && h.searches) sendSearches(from)
                if (h.theme) sendTheme(from)
                // Mirror downloads (both toggles on): send our log from the cursor the other
                // device says it last received, so a closed device catches up on opening.
                if (mirrorNow() && a.bool("downloads")) sendDownloads(from, a.long("downloads_since"))
                if (mirrorNow() && a.bool("downloads")) retryPendingDownloads()
            }
            "sync_pull" -> if (sharing && heard.value[from]?.history == true) sendPlays(from, a.long("plays_since"))
            "sync_plays" -> if (sharing) receivePlays(from, a)
            "sync_searches" -> if (sharing) receiveSearches(a)
            "sync_theme" -> if (matchNow()) receiveTheme(a)
            "sync_download" -> if (mirrorNow()) receiveDownloads(from, a)
        }
    }

    // ---- Plays ----

    private suspend fun sendPlays(
        to: String,
        since: Long,
    ) {
        val rows = local.getOwnListensSince(since, PAGE)
        sentUpTo[to] = rows.lastOrNull()?.playedAt ?: since
        if (rows.isEmpty()) return
        session.sync(
            to,
            buildJsonObject {
                put("kind", "sync_plays")
                put("more", rows.size == PAGE)
                put("plays", JsonArray(rows.map { it.toWire() }))
            },
        )
    }

    private suspend fun pushPlays() {
        forEachSharing({ it.history }) { id -> sentUpTo[id]?.let { sendPlays(id, it) } }
    }

    private suspend fun receivePlays(
        from: String,
        a: JsonObject,
    ) {
        val plays = (a["plays"] as? JsonArray).orEmpty().mapNotNull { it.toPlay() }
        if (plays.isEmpty()) return
        // IGNORE plus the usual repair: a song this phone knows keeps its row.
        local.insertSongs(plays.map { it.second })
        local.saveListens(from, plays.map { it.first })
        val newest = plays.maxOf { it.first.playedAt }
        val before = update(from) { it.copy(playsSince = maxOf(it.playsSince, newest)) }
        // Only a page that moved the cursor asks for the next, so a repeat page (two hellos
        // crossing, a switch flipped twice) ends its chain instead of paging the history again.
        if (a.bool("more") && newest > before.playsSince) {
            session.sync(
                from,
                buildJsonObject {
                    put("kind", "sync_pull")
                    put("plays_since", newest)
                },
            )
        }
    }

    /** Download mirror: queue the sender's songs on this phone when mirror is on here too. */
    private suspend fun receiveDownloads(from: String, a: JsonObject) {
        val songs = (a["songs"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.toDownloadSong() }
        if (songs.isNotEmpty()) {
            // Persist before queueing and before the cursor advances below: the sender sends each
            // event once, so a song that fails here (VPN off, app killed) would never come again
            // unless we keep it ourselves (see retryPendingDownloads).
            addMirrorPending(songs)
            download(songs)
        }
        val seq = a.long("seq")
        if (seq > 0) update(from) { it.copy(downloadsSince = maxOf(it.downloadsSince, seq)) }
    }

    private fun parseMirrorPending(raw: String?): List<JsonObject> =
        raw
            ?.let { runCatching { json.parseToJsonElement(it) as? JsonArray }.getOrNull() }
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()

    /** Remember mirrored songs until they are downloaded here, deduped by video id. */
    private suspend fun addMirrorPending(songs: List<SongEntity>) {
        val wires = songs.distinctBy { it.videoId }.mapNotNull { runCatching { it.toDownloadWire() }.getOrNull() }
        if (wires.isEmpty()) return
        mirrorLock.withLock {
            val existing = parseMirrorPending(dataStore.getString(KEY_MIRROR_PENDING).first())
            val known = existing.mapNotNull { (it["song"] as? JsonObject)?.str("id") }.toSet()
            val fresh = wires.filter { it.str("id") !in known }
            if (fresh.isEmpty()) return@withLock
            val rows =
                (existing +
                    fresh.map { wire ->
                        buildJsonObject {
                            put("song", wire)
                            put("attempts", 0)
                        }
                    })
                    .takeLast(MIRROR_PENDING_MAX)
            dataStore.putString(KEY_MIRROR_PENDING, JsonArray(rows).toString())
        }
    }

    /**
     * Retry mirrored downloads that never landed: drop the downloaded and the exhausted ones,
     * re-queue the rest that are not already in flight. Runs at start, on a peer's hello and when
     * mirror is switched on, so a failure while the VPN was off is picked up again once the
     * network (or just the app) is back, instead of being lost with the advanced cursor.
     */
    private suspend fun retryPendingDownloads() {
        if (!mirrorNow()) return
        val retry =
            mirrorLock.withLock {
                val pending = parseMirrorPending(dataStore.getString(KEY_MIRROR_PENDING).first())
                if (pending.isEmpty()) return@withLock emptyList()
                val keep = mutableListOf<JsonObject>()
                val again = mutableListOf<SongEntity>()
                for (entry in pending) {
                    val wire = entry["song"] as? JsonObject ?: continue
                    val song = wire.toDownloadSong() ?: continue
                    val attempts = entry.long("attempts")
                    val state = local.getSong(song.videoId)?.downloadState
                    when {
                        state == DownloadState.STATE_DOWNLOADED -> Unit // landed: drop
                        attempts >= MIRROR_PENDING_MAX_ATTEMPTS ->
                            Logger.w(TAG, "dropping mirror download ${song.videoId} after $attempts failed attempts")
                        state == DownloadState.STATE_DOWNLOADING || state == DownloadState.STATE_PREPARING ->
                            keep += entry // in flight: leave it for a later pass
                        else -> {
                            keep +=
                                buildJsonObject {
                                    put("song", wire)
                                    put("attempts", attempts + 1)
                                }
                            again += song
                        }
                    }
                }
                dataStore.putString(KEY_MIRROR_PENDING, JsonArray(keep).toString())
                again
            }
        if (retry.isNotEmpty()) {
            Logger.i(TAG, "retrying ${retry.size} pending mirror download(s)")
            download(retry)
        }
    }

    // ---- Searches ----

    private suspend fun searchState(): SearchState {
        val tombs = dataStore.getString(KEY_SEARCHES).first().let(::parseTombs)
        val items = local.getSearchHistory().map { SearchMark(it.query, it.at) }.sortedByDescending { it.at }.take(MAX_SEARCHES)
        return tombs.copy(items = items)
    }

    private suspend fun sendSearches(to: String) {
        val s = searchState()
        val body = json.encodeToJsonElement(SearchState.serializer(), s) as JsonObject
        session.sync(to, JsonObject(mapOf("kind" to JsonPrimitive("sync_searches")) + body))
    }

    private suspend fun receiveSearches(a: JsonObject) {
        val theirs = runCatching { json.decodeFromJsonElement(SearchState.serializer(), a) }.getOrNull() ?: return
        val mine = searchState()
        val merged = mine.merge(theirs)
        // Written only where something changed, so the echo back to the sender stops there.
        val keep = merged.items.toSet()
        mine.items.filter { it !in keep }.forEach { local.deleteSearchQuery(it.q) }
        (merged.items - mine.items.toSet()).forEach { local.insertSearchHistory(SearchHistory(query = it.q, at = it.at)) }
        val tombs = merged.copy(items = emptyList())
        if (tombs != mine.copy(items = emptyList())) {
            // Merged into what is stored now, not the snapshot above: a removal made meanwhile stays.
            val now = parseTombs(dataStore.getString(KEY_SEARCHES).first()).merge(tombs)
            dataStore.putString(KEY_SEARCHES, json.encodeToString(SearchState.serializer(), now))
        }
    }

    // ---- Theme ----

    private suspend fun sendTheme(to: String) {
        val at = dataStore.getString(KEY_THEME_AT).first()?.toLongOrNull() ?: 0L
        session.sync(to, parseObject(dataStore.getString(KEY_APPEARANCE).first()).toThemeWire(at))
    }

    private suspend fun receiveTheme(a: JsonObject) {
        val at = a.long("at_ms")
        val mine = dataStore.getString(KEY_THEME_AT).first()?.toLongOrNull() ?: 0L
        if (at <= mine) return
        val raw = a.withTheme(parseObject(dataStore.getString(KEY_APPEARANCE).first())).toString()
        appliedTheme = raw
        dataStore.putString(KEY_APPEARANCE, raw)
        dataStore.putString(KEY_THEME_AT, at.toString())
    }

    // ---- Helpers ----

    private fun online(): List<String> {
        val s = session.state.value
        if (s.connection != LinkConnection.CONNECTED) return emptyList()
        return s.users.filter { it.isConnected && it.userId != s.selfId }.map { it.userId }
    }

    /** Online devices that said hello with [wants], and that this phone shares with. */
    private suspend fun forEachSharing(
        wants: (Heard) -> Boolean,
        send: suspend (String) -> Unit,
    ) {
        val all = peersNow()
        forEachOnline({ h -> wants(h) }) { id -> if (all[id]?.share == true) send(id) }
    }

    private suspend fun forEachOnline(
        wants: (Heard) -> Boolean,
        send: suspend (String) -> Unit,
    ) {
        online().forEach { id -> if (heard.value[id]?.let(wants) == true) send(id) }
    }

    /** Changes one device's entry and returns it as it was. */
    private suspend fun update(
        id: String,
        change: (Peer) -> Peer,
    ): Peer =
        peersLock.withLock {
            val all = peersNow().toMutableMap()
            val before = all[id] ?: Peer()
            all[id] = change(before)
            dataStore.putString(KEY_PEERS, json.encodeToString(all))
            before
        }

    // Read from the store each time, never from [peers] or [matchTheme]: those follow it a moment
    // late, and a write built on them could undo the one just before it.
    private suspend fun peersNow(): Map<String, Peer> = parsePeers(dataStore.getString(KEY_PEERS).first())

    private suspend fun matchNow(): Boolean = dataStore.getString(KEY_MATCH_THEME).first() == TRUE

    private fun parsePeers(raw: String?): Map<String, Peer> =
        raw?.let { runCatching { json.decodeFromString<Map<String, Peer>>(it) }.getOrNull() }.orEmpty()

    private fun nowMs() = Clock.System.now().toEpochMilliseconds()

    companion object {
        private const val TAG = "LinkSync"
        private const val PAGE = 200
        private const val TRUE = "TRUE"
        private const val FALSE = "FALSE"
        private const val KEY_PEERS = "link_sync_peers"
        const val KEY_MATCH_THEME = "link_match_theme"
        private const val KEY_THEME_AT = "appearance_at"
        private const val KEY_MIRROR_DOWNLOADS = "mirror_downloads"
        private const val KEY_MIRROR_PENDING = "mirror_download_pending"
        private const val KEY_MIRROR_LOG = "mirror_download_log"
        private const val KEY_MIRROR_SEQ = "mirror_download_seq"
        private const val MIRROR_PAGE = 100
        private const val MIRROR_LOG_MAX = 500
        private const val MIRROR_PENDING_MAX = 500
        private const val MIRROR_PENDING_MAX_ATTEMPTS = 10L

        /** Appearance.KEY in the app module. */
        private const val KEY_APPEARANCE = "appearance"

        /** Search removals and the last clear, written by the search repository. */
        internal const val KEY_SEARCHES = "search_sync"

        private val json =
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            }

        internal fun parseTombs(raw: String?): SearchState =
            raw?.let { runCatching { json.decodeFromString(SearchState.serializer(), it) }.getOrNull() } ?: SearchState()

        internal fun encodeTombs(s: SearchState): String = json.encodeToString(SearchState.serializer(), s.copy(items = emptyList()))
    }
}
