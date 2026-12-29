@file:Suppress("DestructingShortFormNameMismatch")

package com.tabslify.tabs.tiktok

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import com.tabslify.core.logging.Log
import com.tabslify.core.logging.LogThrottle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

class TikTokDmException(message: String) : Exception(message)

object TikTokDmClient {

    private const val INIT_URL = "https://im-api.tiktok.com/v2/message/get_by_user_init"
    private const val CONV_URL = "https://im-api.tiktok.com/v1/message/get_by_conversation"
    private const val SEND_URL = "https://im-api.tiktok.com/v1/message/send"
    private const val CONV_MARK_READ_URL = "https://im-api.tiktok.com/v3/conversation/mark_read"
    private const val RECALL_URL = "https://im-api.tiktok.com/v1/message/recall"
    private const val DELETE_URL = "https://im-api.tiktok.com/v1/message/delete"
    private const val REACTION_URL = "https://im-api.tiktok.com/v1/message/set_property"
    private const val ACK_URL = "https://im-api.tiktok.com/v1/message/batch_ack"
    private const val PEERS_READ_INDEX_URL = "https://im-api.tiktok.com/v3/conversation/get_read_index"
    private const val TAG = "TikTokTab"
    private const val PROFILE_URL = "https://www.tiktok.com/tiktok/v1/im/user/profile/"
    private const val UNMASK_URL =
        "https://api16-normal-useastred.tiktokv.eu/tiktok/v1/im/media_message/unmask"
    private const val UNMASK_INBOX_TYP = 0
    private const val UNMASK_SZENE = 3
    private const val APP_VERSION_NAME = "39.8.2"
    private const val APP_VERSION_CODE = "390802"
    private const val APP_CHANNEL = "googleplay"
    private const val APP_DEVICE_TYPE = "Pixel 7"
    private const val APP_OS_VERSION = "13"
    private const val APP_USER_AGENT =
        "com.zhiliaoapp.musically/2023508030 (Linux; U; Android 13; de_DE; Pixel 7; " +
            "Build/TD1A.220804.031; Cronet/58.0.2991.0)"
    private const val PREFS_STREAK = "tiktok_streaks_v2"
    private const val CACHE_MESSAGE_LIMIT = 2000
    private const val CACHE_RETENTION_MS = 90L * 24L * 60L * 60L * 1000L
    private const val FEED_MESSAGE_LIMIT = 5000
    private const val URL_ERNEUERUNG_SPERRE_MS = 5000L
    private const val POLL_INTERVAL_MS = 30_000L
    private const val ACTIVE_POLL_INTERVAL_MS = 5_000L
    private const val READ_BURST_INTERVAL_MS = 1_500L
    private const val READ_BURST_WINDOW_MS = 60_000L
    private const val MARK_READ_INTERVAL_MS = 2_000L
    private const val FRONTIER_FOLLOWUP_DELAY_MS = 1_200L
    private const val READ_STATE_CACHE_MS = 8_000L
    private const val USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64; rv:157.0) Gecko/20100101 Firefox/157.0"

    private val _feed = MutableStateFlow(TikTokFeed(emptyList(), emptyList()))
    val feed: StateFlow<TikTokFeed> = _feed.asStateFlow()

    private val _missingSession = MutableStateFlow<String?>(null)
    val missingSession: StateFlow<String?> = _missingSession.asStateFlow()

    private val _loadingConversation = MutableStateFlow<String?>(null)
    val loadingConversation: StateFlow<String?> = _loadingConversation.asStateFlow()

    private val hasMoreConv = mutableMapOf<String, Boolean>()
    private val olderCursor = mutableMapOf<String, Long>()
    private val profileCache = mutableMapOf<String, Pair<Long, TikTokProfile>>()
    private val profileAttempts = mutableMapOf<String, Long>()
    private var selfId = ""
    private var context: Application? = null
    private var pollScope: CoroutineScope? = null
    private var pollJob: Job? = null
    private var pollRefs = 0
    private var lastUrlRenewal = 0L
    private val lastUrlRenewalByConv = ConcurrentHashMap<String, Long>()
    private var cachedFingerprint: String = ""
    private var streakFingerprintSaved: String = ""
    private var openConvId: String = ""
    private var openConvJob: Job? = null
    private var followUpJob: Job? = null
    private var isForeground: Boolean = true
    private val _foreground = MutableStateFlow(true)
    val foreground: StateFlow<Boolean> = _foreground.asStateFlow()
    private val lastMarkReadAt = mutableMapOf<String, Long>()
    private val lastMarkedIndex = mutableMapOf<String, Long>()
    private val lastMarkedTimestamp = mutableMapOf<String, Long>()
    private val readWatermarkUs = ConcurrentHashMap<String, Long>()
    private val readStateCache = mutableMapOf<String, Pair<Long, Boolean>>()
    private val pendingSent = mutableMapOf<String, TikTokMessage>()
    private val deletedKeys = ConcurrentHashMap.newKeySet<String>()
    private val deletedThrough = ConcurrentHashMap<String, Long>()
    private const val PENDING_SENT_MAX = 40
    private val loadMutex = Mutex()
    private val feedMutex = Mutex()
    private val cacheWriteMutex = Mutex()
    private val conversationFetches = mutableMapOf<String, Mutex>()
    private fun conversationFetch(convId: String): Mutex = synchronized(conversationFetches) {
        conversationFetches.getOrPut(convId) { Mutex() }
    }
    @Volatile private var readBurstUntil = 0L

    private var streakDays: Map<String, TikTokStreakStore.DayStreak> = emptyMap()

    fun currentSelfId(): String = selfId

    fun frontierParams(session: TikTokSession): Map<String, String> = buildParams(session)

    fun frontierIndices(): List<Long> =
        _feed.value.convMeta.values
            .map { it.convShortId }
            .filter { it > 0L }
            .distinct()

    fun currentConversation(convId: String): TikTokConversation? =
        _feed.value.conversations.firstOrNull { it.convId == convId }

    fun openConversationId(): String = openConvId

    fun startPolling(context: Context) {
        val app = context.applicationContext
        this@TikTokDmClient.context = app as Application
        synchronized(this) {
            pollRefs++
            if (pollJob?.isActive == true) return
            pollScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            pollJob = pollScope?.launch {
                TikTokFrontier.start(app)
                while (isActive) {
                    try {
                        if (isForeground) load(app)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        LogThrottle.warn(TAG, "tiktok-poll", "TikTok-Chats konnten nicht aktualisiert werden: ${e.javaClass.simpleName}")
                    }
                    delay(POLL_INTERVAL_MS.milliseconds)
                }
            }
        }
    }

    fun stopPolling() {
        synchronized(this) {
            if (pollRefs > 0) pollRefs--
            if (pollRefs > 0 || pollJob?.isActive != true) return
            pollJob?.cancel()
            pollJob = null
            pollScope?.cancel()
            pollScope = null
            openConvJob?.cancel()
            openConvJob = null
            followUpJob?.cancel()
            followUpJob = null
            TikTokFrontier.stop()
        }
    }

    fun setOpenConversation(convId: String) {
        val app = context ?: return
        synchronized(this) {
            if (openConvId == convId) return
            openConvId = convId
            openConvJob?.cancel()
            openConvJob = null
            if (convId.isEmpty()) return
            val scope = pollScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO).also {
                pollScope = it
            }
            openConvJob = scope.launch {
                while (isActive) {
                    if (openConvId != convId) break
                    if (isForeground) {
                        val peerRead = async {
                            try {
                                refreshPeersReadIndex(app, convId)
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                Log.w(TAG, "Peer read-index failed: ${error.message}")
                            }
                        }
                        runCatching { openConversation(app, convId, mergeOnly = true) }
                            .onFailure { Log.w(TAG, "Live sync failed: ${it.message}") }
                        peerRead.await()
                        if (openConvId != convId) break
                    }
                    val burst = System.currentTimeMillis() < readBurstUntil
                    delay(
                        (if (burst) READ_BURST_INTERVAL_MS else ACTIVE_POLL_INTERVAL_MS)
                            .milliseconds
                    )
                }
            }
        }
    }

    fun setForeground(foreground: Boolean) {
        isForeground = foreground
        _foreground.value = foreground
    }

    private fun markReadWaitMs(convId: String): Long {
        val now = System.currentTimeMillis()
        return (MARK_READ_INTERVAL_MS - (now - (lastMarkReadAt[convId] ?: 0L))).coerceAtLeast(0L)
    }

    fun refreshOpenConversationSoon(convId: String = openConvId) {
        if (convId.isEmpty()) return
        val app = context ?: return
        val scope = pollScope ?: return
        synchronized(this) {
            followUpJob?.cancel()
            followUpJob = scope.launch {
                delay(FRONTIER_FOLLOWUP_DELAY_MS.milliseconds)
                if (openConvId == convId && isForeground) {
                    runCatching { openConversation(app, convId, mergeOnly = true) }
                        .onFailure { Log.w(TAG, "Frontier follow-up failed: ${it.message}") }
                    runCatching { refreshPeersReadIndex(app, convId) }
                        .onFailure { Log.w(TAG, "Peer read-index failed: ${it.message}") }
                }
                if (openConvId == convId && isForeground) load(app)
            }
        }
    }

    fun markConversationSeen(context: Context, convId: String) {
        if (convId.isEmpty()) return
        val app = context.applicationContext as Application
        this@TikTokDmClient.context = app
        val newestUs = _feed.value.messages
            .asSequence()
            .filter { it.convId == convId && !it.isOwn }
            .maxOfOrNull { it.timestampUs } ?: 0L
        val previousWatermark = readWatermarkUs[convId] ?: 0L
        if (newestUs > 0L) {
            readWatermarkUs.merge(convId, newestUs) { old, value -> maxOf(old, value) }
        }
        _feed.update { feed ->
            feed.copy(
                conversations = feed.conversations.map {
                    if (it.convId == convId) it.copy(unread = 0) else it
                }
            )
        }
        if (newestUs <= 0L || newestUs <= previousWatermark) return
        val scope = pollScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO).also {
            pollScope = it
        }
        scope.launch {
            try {
                if (markRead(app, convId)) ackMessages(app, convId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Gelesen-Markierung beim Verlassen fehlgeschlagen: ${error.message}")
            }
        }
    }

    suspend fun markVisibleRead(context: Context, convId: String) {
        if (!isForeground || openConvId != convId) return
        val waitMs = feedMutex.withLock {
            val newest = _feed.value.messages.asSequence()
                .filter { it.convId == convId && !it.isOwn }
                .maxOfOrNull { it.timestampUs } ?: 0L
            if (newest <= (readWatermarkUs[convId] ?: 0L)) return
            markReadWaitMs(convId)
        }
        if (waitMs > 0L) delay(waitMs.milliseconds)
        val needed = feedMutex.withLock {
            if (!isForeground || openConvId != convId) return@withLock false
            val newest = _feed.value.messages.asSequence()
                .filter { it.convId == convId && !it.isOwn }
                .maxOfOrNull { it.timestampUs } ?: 0L
            if (newest <= (readWatermarkUs[convId] ?: 0L)) return@withLock false
            lastMarkReadAt[convId] = System.currentTimeMillis()
            true
        }
        if (!needed) return
        if (markRead(context, convId)) ackMessages(context, convId)
    }

    suspend fun load(context: Context): TikTokFeed = withContext(Dispatchers.IO) {
        this@TikTokDmClient.context = context.applicationContext as Application
        if (!loadMutex.tryLock()) return@withContext _feed.value
        try {
            try {
                val prefs = context.getSharedPreferences("tiktok_feed_cache", Context.MODE_PRIVATE)
                val cachedOwner = prefs.getString("owner", "").orEmpty()
                val localSession = cacheSessionKey(TikTokCookieRepository.cachedCookie(context))
                if (localSession.isNotEmpty() && localSession == prefs.getString("session", "") &&
                    cachedOwner.isNotEmpty() && _feed.value.conversations.isEmpty()
                ) {
                    restoreCachedFeed(cachedOwner)
                }
                val session = TikTokCookieRepository.session(context)
                _missingSession.value = null
                val beforeFetch = _feed.value.messages
                val parsed = fetch(session)
                if (_feed.value.conversations.isEmpty()) restoreCachedFeed(parsed.selfId)
                val named = parsed.copy(messages = parsed.messages.filterNot { isDeletedMessage(it) })
                feedMutex.withLock {
                val previous = _feed.value
                if (previous.selfId.isNotEmpty() && previous.selfId != named.selfId) {
                    hasMoreConv.clear()
                    olderCursor.clear()
                    profileCache.clear()
                    profileAttempts.clear()
                    cachedFingerprint = ""
                    _feed.value = TikTokFeed(emptyList(), emptyList())
                }
                selfId = named.selfId
                val current = _feed.value
                val baseline = beforeFetch.takeIf { previous.selfId == named.selfId }.orEmpty()
                val reconciled = reconcileFetchedMessages(baseline, current.messages, named.messages)
                val streaks = mergeStreaks(
                    mergeStreaks(current.streaks, persistedStreaks(named.selfId)),
                    named.streaks
                )
                val messages = reconciled.sortedBy { it.timestamp }.let { list ->
                    if (list.size > FEED_MESSAGE_LIMIT) {
                        Log.i("TikTokTab", "Feed auf $FEED_MESSAGE_LIMIT Nachrichten begrenzt (war ${list.size})")
                        list.takeLast(FEED_MESSAGE_LIMIT)
                    } else list
                }
                val activeRow = current.conversations.firstOrNull { it.convId == openConvId }
                val rows = if (activeRow != null && named.conversations.none { it.convId == activeRow.convId }) {
                    named.conversations + activeRow
                } else named.conversations
                val merged = named.copy(
                    messages = messages,
                    hasMore = current.hasMore,
                    peerReadIndex = current.peerReadIndex,
                    streaks = streaks,
                    conversations = rows.map { conversation ->
                        val alt = current.conversations.firstOrNull { it.convId == conversation.convId }
                        val deletedAt = deletedThrough[conversation.convId] ?: 0L
                        val base = if (alt != null && (alt.lastTimestamp > conversation.lastTimestamp ||
                                (deletedAt > 0L && conversation.lastTimestamp <= deletedAt))
                        ) {
                            alt
                        } else {
                            conversation
                        }
                        val watermark = readWatermarkUs[conversation.convId] ?: 0L
                        val newestUs = messages.asSequence()
                            .filter { it.convId == conversation.convId && !it.isOwn }
                            .maxOfOrNull { it.timestampUs } ?: 0L
                        val unread = if (watermark > 0L && newestUs > 0L && newestUs <= watermark) {
                            0
                        } else {
                            conversation.unread
                        }
                        base.copy(
                            name = conversation.name.ifEmpty { alt?.name.orEmpty() },
                            avatarUrl = conversation.avatarUrl.ifEmpty { alt?.avatarUrl.orEmpty() },
                            handle = conversation.handle.ifEmpty { alt?.handle.orEmpty() },
                            unread = unread,
                            streak = streaks[conversation.convId]
                                ?: alt?.streak
                                ?: TikTokStreak()
                        )
                    }
                        .sortedByDescending { it.lastTimestamp }
                )
                _feed.value = applyStreaks(merged)
                }
                prefs.edit {
                    putString("owner", named.selfId)
                    putString("session", cacheSessionKey(session.cookie))
                }
                applyScrapedStreaks()
                persistIfChanged(named.selfId, _feed.value)
                val profiles = resolveNames(session.cookie, _feed.value).conversations.associateBy { it.convId }
                feedMutex.withLock {
                    val current = _feed.value
                    if (current.selfId == named.selfId) {
                        val conversations = current.conversations.map { conversation ->
                            val profile = profiles[conversation.convId] ?: return@map conversation
                            conversation.copy(
                                name = profile.name.ifEmpty { conversation.name },
                                avatarUrl = profile.avatarUrl.ifEmpty { conversation.avatarUrl },
                                handle = profile.handle.ifEmpty { conversation.handle }
                            )
                        }
                        if (conversations != current.conversations) _feed.value = current.copy(conversations = conversations)
                    }
                }
                persistIfChanged(named.selfId, _feed.value)
                _feed.value
            } catch (error: TikTokDmException) {
                _feed.value.takeIf { it.conversations.isNotEmpty() } ?: throw error
            } catch (error: TikTokCookieException) {
                _missingSession.value = error.message
                _feed.value.takeIf { it.conversations.isNotEmpty() } ?: throw error
            }
        } finally {
            loadMutex.unlock()
        }
    }

    private suspend fun applyScrapedStreaks() {
        val days = TikTokStreakStore.load()
        if (days.isEmpty()) return
        if (days == streakDays) return
        feedMutex.withLock {
            streakDays = days
            _feed.value = applyStreaks(_feed.value)
        }
        persistIfChanged(_feed.value.selfId.ifEmpty { selfId }, _feed.value)
        Log.i(TAG, "Serienzahlen aus der IM-API uebernommen (${days.size})")
    }

    private fun feedFingerprint(feed: TikTokFeed): String {
        return "${feed.selfId}|${feed.messages.hashCode()}|${feed.conversations.hashCode()}"
    }

    private fun streakFingerprint(streaks: Map<String, TikTokStreak>): String =
        streaks.entries.sortedBy { it.key }.joinToString(";") {
            $$"${entry.key}=${entry.value.active},${entry.value.restorable}," +
                    $$"${entry.value.value},${entry.value.changedAt}"
        }

    private fun persistIfChanged(selfId: String, feed: TikTokFeed) {
        val messages = feedFingerprint(feed)
        if (messages != cachedFingerprint) {
            cachedFingerprint = messages
            scopeWrite { writeCache(feed) }
        }
        val streaks = streakFingerprint(feed.streaks)
        if (streaks != streakFingerprintSaved) {
            streakFingerprintSaved = streaks
            persistStreaks(selfId, feed.streaks)
        }
    }

    private fun scopeWrite(block: suspend () -> Unit) {
        pollScope?.launch(Dispatchers.IO) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "TikTok-Cache konnte nicht gespeichert werden: ${e.message}")
            }
        }
    }

    private suspend fun clearCacheWindow(convId: String, serverseitig: List<TikTokMessage>) {
        val ctx = context ?: return
        try {
            val dao = TikTokCacheDatabase.get(ctx).messageDao()
            val behalten = (serverseitig
                .filter { it.convId == convId }
                .map { messageKey(it) } +
                pendingSent.values.filter { it.convId == convId }.map { messageKey(it) })
                .distinct()
            if (behalten.isEmpty()) {
                dao.deleteByConversation(convId)
                return
            }
            val limitBytes = serverseitig
                .filter { it.convId == convId }
                .minOfOrNull { it.timestamp }
                ?: return
            dao.deleteStaleImFenster(convId, limitBytes, behalten)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Veraltete Nachrichten nicht bereinigt: ${e.message}")
        }
    }

    private suspend fun cacheDeletion(messageId: Long) {
        val ctx = context ?: return
        try {
            TikTokCacheDatabase.get(ctx).messageDao().deleteByKey(messageId.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Cache-Bereinigung fehlgeschlagen: ${e.message}")
        }
    }

    private suspend fun writeCache(feed: TikTokFeed) {
        cacheWriteMutex.withLock {
        if (feed !== _feed.value) return@withLock
        val ctx = context ?: return@withLock
        try {
            val db = TikTokCacheDatabase.get(ctx)
            val rows = feed.messages.takeLast(CACHE_MESSAGE_LIMIT).map { it.toCached(messageKey(it)) }
            val newest = rows.groupBy { it.convId }.mapValues { [_, list] ->
                list.maxByOrNull { it.timestamp }
            }
            val stored = db.conversationDao().all().associateBy { it.convId }
            db.conversationDao().upsertAll(feed.conversations.map { conversation ->
                val current = newest[conversation.convId]
                val alt = stored[conversation.convId]
                val row = conversation.toCached(feed.convMeta[conversation.convId])
                val withNames = if (row.name.isEmpty() && alt != null) {
                    row.copy(name = alt.name)
                } else {
                    row
                }
                val withImage = if (withNames.avatarUrl.isEmpty() && alt != null) {
                    withNames.copy(avatarUrl = alt.avatarUrl, handle = withNames.handle.ifEmpty { alt.handle })
                } else {
                    withNames
                }
                if (current == null) withImage
                else withImage.copy(
                    lastTimestamp = current.timestamp,
                    preview = current.text,
                    lastKind = current.mediaKind,
                    lastIsOwn = current.isOwn
                )
            })
            db.messageDao().insertAll(rows)
            val cutoff = System.currentTimeMillis() - CACHE_RETENTION_MS
            db.conversationDao().deleteOlderThan(cutoff)
            db.messageDao().deleteOlderThan(cutoff)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "TikTok-Cache konnte nicht geschrieben werden: ${e.message}")
        }
        }
    }

    private fun cacheSessionKey(cookie: String): String {
        val fields = parseCookies(cookie)
        val session = fields["uid_tt"] ?: fields["uid_tt_ss"] ?: fields["sessionid"] ?: return ""
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(session.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private suspend fun restoreCachedFeed(owner: String) {
        if (owner.isEmpty()) return
        val cached = readCache(owner) ?: return
        feedMutex.withLock {
            if (_feed.value.conversations.isEmpty() && _feed.value.selfId in listOf("", owner)) {
                selfId = owner
                _feed.value = cached
            }
        }
    }

    private suspend fun readCache(owner: String): TikTokFeed? {
        val ctx = context ?: return null
        if (streakDays.isEmpty()) {
            TikTokStreakStore.load().let { geladen ->
                if (geladen.isNotEmpty()) streakDays = geladen
            }
        }
        return runCatching {
            val db = TikTokCacheDatabase.get(ctx)
            val conversations = db.conversationDao().all()
                .filter { it.peerId != owner && owner in it.convId.split(':') }
            if (conversations.isEmpty()) return@runCatching null
            val conversationIds = conversations.mapTo(HashSet()) { it.convId }
            val messages = db.messageDao().all().filter { it.convId in conversationIds }.map { it.toMessage() }
            TikTokFeed(
                conversations = conversations.map { row ->
                    TikTokConversation(
                        convId = row.convId,
                        peerId = row.peerId,
                        name = row.name,
                        lastTimestamp = row.lastTimestamp,
                        lastMessage = row.preview,
                        unread = row.unread,
                        streak = streakDays[row.convId]?.let { eintrag ->
                            TikTokStreak(
                                active = !eintrag.grey,
                                grey = eintrag.grey,
                                value = eintrag.days
                            )
                        } ?: TikTokStreak(),
                        reactions = emptyList(),
                        avatarUrl = row.avatarUrl,
                        handle = row.handle,
                        lastKind = row.lastKind,
                        lastIsOwn = row.lastIsOwn
                    )
                },
                messages = messages,
                selfId = owner,
                convMeta = emptyMap()
            )
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            null
        }
    }

    private fun TikTokConversation.toCached(meta: TikTokConvMeta?) = CachedConversation(
        convId = convId,
        peerId = peerId,
        name = name,
        lastTimestamp = lastTimestamp,
        preview = lastMessage,
        unread = unread,
        streakValue = streak.value ?: 0,
        streakActive = streak.active,
        streakRestorable = streak.restorable,
        updatedAt = System.currentTimeMillis(),
        maxIndex = meta?.maxIndex ?: 0L,
        readIndex = meta?.readIndex ?: 0L,
        avatarUrl = avatarUrl,
        handle = handle,
        lastKind = lastKind,
        lastIsOwn = lastIsOwn
    )

    private fun TikTokMessage.toCached(key: String) = CachedMessage(
        key = key,
        messageId = id,
        convId = convId,
        convHash = convHash,
        senderId = senderId,
        senderSecUid = senderSecUid,
        text = text,
        timestamp = timestamp,
        timestampUs = timestampUs,
        isOwn = isOwn,
        mediaUrl = mediaUrl,
        mediaKind = mediaKind,
        mediaKey = mediaKey,
        reactions = reactions.joinToString(","),
        mediaStream = mediaStream,
        mediaDuration = mediaDuration,
        mediaWave = mediaWave,
        mediaVid = mediaVid,
        mediaComment = mediaComment,
        unknownType = unknownType,
        myReaction = myReaction,
        peerReaction = peerReaction,
        replyToId = replyToId,
        replyToText = replyToText,
        replyToQuote = replyToQuote
    )

    private fun CachedMessage.toMessage() = TikTokMessage(
        id = messageId,
        convId = convId,
        convHash = convHash,
        senderId = senderId,
        senderSecUid = senderSecUid,
        text = text,
        timestamp = timestamp,
        timestampUs = timestampUs,
        isOwn = isOwn,
        mediaUrl = mediaUrl,
        mediaKind = mediaKind,
        mediaKey = mediaKey,
        reactions = reactions.split(',').filter { it.isNotEmpty() },
        mediaStream = mediaStream,
        mediaDuration = mediaDuration,
        mediaWave = mediaWave,
        mediaVid = mediaVid,
        mediaComment = mediaComment,
        unknownType = unknownType,
        myReaction = myReaction,
        peerReaction = peerReaction,
        replyToId = replyToId,
        replyToText = replyToText,
        replyToQuote = replyToQuote
    )

    private fun applyStreaks(feed: TikTokFeed): TikTokFeed =
        feed.copy(
            conversations = feed.conversations.map { conversation ->
                val eintrag = streakDays[conversation.convId]
                val merged = if (eintrag != null) {
                    conversation.streak.copy(
                        value = eintrag.days,
                        active = !eintrag.grey,
                        grey = eintrag.grey,
                        restorable = false
                    )
                } else {
                    TikTokStreak()
                }
                if (merged == conversation.streak) conversation else conversation.copy(streak = merged)
            }
        )

    private fun persistedStreaks(ownerId: String): Map<String, TikTokStreak> = runCatching {
        if (ownerId.isEmpty()) return emptyMap()
        val prefs = context?.getSharedPreferences(PREFS_STREAK, Context.MODE_PRIVATE)
            ?: return emptyMap()
        val stored = prefs.getString(PREFS_STREAK, null) ?: return emptyMap()
        val obj = JSONObject(stored).optJSONObject(ownerId) ?: return emptyMap()
        val out = HashMap<String, TikTokStreak>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val convId = keys.next()
            val entry = obj.optJSONObject(convId) ?: continue
            val days = entry.takeIf { it.has("value") }?.optInt("value", 0)?.takeIf { it > 0 }
            if (days == null) continue
            out[convId] = TikTokStreak(
                active = entry.optInt("grey", 0) == 0,
                grey = entry.optInt("grey", 0) != 0,
                restorable = entry.optInt("restorable", 0) != 0,
                value = days,
                changedAt = entry.optLong("changedAt", 0L)
            )
        }
        out
    }.getOrDefault(emptyMap())

    private fun persistStreaks(ownerId: String, streaks: Map<String, TikTokStreak>) {
        if (ownerId.isEmpty()) return
        val prefs = context?.getSharedPreferences(PREFS_STREAK, Context.MODE_PRIVATE) ?: return
        val obj = runCatching {
            val stored = prefs.getString(PREFS_STREAK, null)
            if (stored.isNullOrEmpty()) JSONObject() else JSONObject(stored)
        }.getOrElse { JSONObject() }
        val account = JSONObject()
        for ([convId, streak] in streaks) {
            if (!hasStreakEvidence(streak)) continue
            account.put(
                convId,
                JSONObject()
                    .put("active", if (streak.active) 1 else 0)
                    .put("grey", if (streak.grey) 1 else 0)
                    .put("restorable", if (streak.restorable) 1 else 0)
                    .put("changedAt", streak.changedAt)
                    .apply { streak.value?.let { put("value", it) } }
            )
        }
        if (account.length() == 0) obj.remove(ownerId) else obj.put(ownerId, account)
        prefs.edit { putString(PREFS_STREAK, obj.toString()) }
    }

    suspend fun applyFrontierReaction(
        serverMessageId: Long,
        emoji: String,
        add: Boolean
    ) = withContext(Dispatchers.IO) {
        feedMutex.withLock {
        val current = _feed.value
        val key = serverMessageId.toString()
        var getroffen = false
        val messages = current.messages.map { m ->
            if (m.id != key) m
            else {
                getroffen = true
                val neu = if (add) (m.reactions + emoji).distinct()
                else m.reactions.filterNot { it == emoji }
                m.copy(
                    reactions = neu,
                    peerReaction = if (add) emoji else if (m.peerReaction == emoji) "" else m.peerReaction
                )
            }
        }
        if (!getroffen) return@withLock
        val conversations = current.conversations.map { c ->
            c.copy(
                reactions = messages
                    .filter { it.convId == c.convId }
                    .flatMap { it.reactions }
                    .distinct()
            )
        }
        _feed.value = current.copy(messages = messages, conversations = conversations)
        }
        writeCache(_feed.value)
    }

    suspend fun applyFrontierMessages(messages: List<TikTokMessage>) = withContext(Dispatchers.IO) {
        if (messages.isEmpty()) return@withContext
        val allowed = messages.filterNot { isDeletedMessage(it) }
        if (allowed.isEmpty()) return@withContext
        val freshCount = feedMutex.withLock {
        val current = _feed.value
        val known = current.messages.mapTo(HashSet()) { messageKey(it) }
        val fresh = allowed.filter { !known.contains(messageKey(it)) }
        if (fresh.isEmpty()) return@withLock 0
        if (fresh.any { it.isOwn }) {
            readBurstUntil = System.currentTimeMillis() + READ_BURST_WINDOW_MS
        }
        val merged = (current.messages + fresh).sortedBy { it.timestamp }
        _feed.value = applyStreaks(
            current.copy(
                messages = merged,
                conversations = mergeConversationRows(current.conversations, fresh)
            )
        )
        fresh.size
        }
        if (freshCount == 0) return@withContext
        persistIfChanged(_feed.value.selfId.ifEmpty { selfId }, _feed.value)
        writeCache(_feed.value)
        Log.i(TAG, "Frontier messages: $freshCount")
    }

    private fun mergeConversationRows(
        existing: List<TikTokConversation>,
        fresh: List<TikTokMessage>
    ): List<TikTokConversation> {
        if (fresh.isEmpty()) return existing
        val byConv = fresh.groupBy { it.convId }
        val updated = existing.map { conversation ->
            val newMessages = byConv[conversation.convId] ?: return@map conversation
            deriveConversationRow(
                conversation = conversation,
                latest = newMessages.maxByOrNull { it.timestamp },
                incoming = newMessages.count { !it.isOwn }
            )
        }
        val knownIds = existing.mapTo(HashSet()) { it.convId }
        val created = byConv.entries
            .filter { it.key !in knownIds }
            .map { [convId, list] ->
                val latest = list.maxByOrNull { it.timestamp } ?: list.first()
                TikTokConversation(
                    convId = convId,
                    peerId = list.firstOrNull { it.senderId.isNotEmpty() && !it.isOwn }?.senderId.orEmpty(),
                    name = "",
                    lastTimestamp = latest.timestamp,
                    lastMessage = latest.text,
                    unread = list.count { !it.isOwn },
                    lastKind = latest.mediaKind,
                    lastIsOwn = latest.isOwn
                )
            }
        return (updated + created).sortedByDescending { it.lastTimestamp }
    }

    private fun deriveConversationRow(
        conversation: TikTokConversation,
        latest: TikTokMessage?,
        incoming: Int
    ): TikTokConversation {
        if (latest == null || latest.timestamp < conversation.lastTimestamp) return conversation
        val effectiveIncoming = if (openConvId == conversation.convId) 0 else incoming
        val nextUnread = when {
            effectiveIncoming <= 0 -> conversation.unread
            else -> (conversation.unread + effectiveIncoming).coerceAtMost(999)
        }
        val hasContent = latest.text.isNotEmpty() || latest.mediaKind.isNotEmpty()
        return conversation.copy(
            lastTimestamp = maxOf(conversation.lastTimestamp, latest.timestamp),
            lastMessage = if (hasContent) latest.text else conversation.lastMessage,
            lastKind = if (hasContent) latest.mediaKind else conversation.lastKind,
            lastIsOwn = latest.isOwn,
            unread = nextUnread
        )
    }

    suspend fun saveStreak(convId: String, incoming: TikTokStreak) = withContext(Dispatchers.IO) {
        applyScrapedStreaks()
        val (owner, streaks) = feedMutex.withLock {
        val current = _feed.value
        val existing = current.streaks[convId] ?: TikTokStreak()
        val streak = newerStreak(existing, incoming)
        val streaks = current.streaks + (convId to streak)
        _feed.value = applyStreaks(current.copy(streaks = streaks))
        current.selfId.ifEmpty { selfId } to streaks
        }
        persistStreaks(owner, streaks)
    }

    private fun mergeStreaks(
        existing: Map<String, TikTokStreak>,
        incoming: Map<String, TikTokStreak>
    ): Map<String, TikTokStreak> = incoming.entries.fold(existing) { merged, [convId, state] ->
        merged + (convId to newerStreak(merged[convId] ?: TikTokStreak(), state))
    }

    private fun newerStreak(current: TikTokStreak, incoming: TikTokStreak): TikTokStreak =
        TikTokProto.latestStreak(current, incoming)

    private fun hasStreakEvidence(streak: TikTokStreak): Boolean = streak.visible

    private fun messageKey(message: TikTokMessage): String =
        message.id.ifEmpty { "${message.convId}:${message.timestamp}:${message.text}" }

    private fun deletedKey(convId: String, messageId: String): String = "$convId:$messageId"

    private fun isDeletedMessage(message: TikTokMessage): Boolean =
        message.id.isNotEmpty() && deletedKeys.contains(deletedKey(message.convId, message.id))

    private fun rememberDeletion(convId: String, messageId: String, timestamp: Long) {
        if (messageId.isEmpty()) return
        deletedKeys.add(deletedKey(convId, messageId))
        deletedThrough.merge(convId, timestamp) { old, value -> maxOf(old, value) }
    }

    suspend fun setReaction(
        context: Context,
        message: TikTokMessage,
        emoji: String,
        add: Boolean
    ): String = withContext(Dispatchers.IO) {
        val session = TikTokCookieRepository.session(context)
        val meta = convMeta(context, message.convId) ?: throw TikTokDmException("Chat-Metadaten fehlen")
        val id = message.id.toLongOrNull() ?: throw TikTokDmException("Nachricht ohne Server-ID")
        val before = message.myReaction
        if (add && before.isNotEmpty() && before != emoji) {
            val removal = TikTokProto.buildReactionRequest(
                buildParams(session),
                session.deviceId,
                meta.convId,
                meta.convType,
                meta.convShortId,
                id,
                before,
                false
            )
            ensureOk(post(REACTION_URL, session.cookie, removal), "Alte Reaktion entfernen")
            applyOwnReaction(message.id, message.convId, before, false)
        }
        if (!add && before.isEmpty()) throw TikTokDmException("Keine eigene Reaktion vorhanden")
        val body = TikTokProto.buildReactionRequest(
            buildParams(session),
            session.deviceId,
            meta.convId,
            meta.convType,
            meta.convShortId,
            id,
            emoji,
            add
        )
        ensureOk(post(REACTION_URL, session.cookie, body), "Reaktion")
        applyOwnReaction(message.id, message.convId, emoji, add)
        if (add) "Reaktion gesetzt" else "Reaktion entfernt"
    }

    private suspend fun applyOwnReaction(messageId: String, convId: String, emoji: String, add: Boolean) {
        feedMutex.withLock {
        val current = _feed.value
        val messages = current.messages.map { m ->
            if (m.id != messageId) {
                m
            } else if (add) {
                m.copy(
                    reactions = (m.reactions + emoji).distinct(),
                    myReaction = emoji
                )
            } else {
                m.copy(
                    reactions = m.reactions.filterNot { it == emoji || it == m.myReaction },
                    myReaction = ""
                )
            }
        }
        val conversations = current.conversations.map { c ->
            if (c.convId != convId) c
            else c.copy(
                reactions = messages
                    .filter { it.convId == c.convId }
                    .flatMap { it.reactions }
                    .distinct()
            )
        }
        _feed.value = current.copy(messages = messages, conversations = conversations)
        }
    }

    suspend fun recall(context: Context, convId: String, messageId: Long): String =
        withContext(Dispatchers.IO) {
            val session = TikTokCookieRepository.session(context)
            val meta = convMeta(context, convId) ?: throw TikTokDmException("Chat-Metadaten fehlen")
            val body = TikTokProto.buildRecallRequest(
                buildParams(session), session.deviceId, meta, messageId
            )
            ensureOk(post(RECALL_URL, session.cookie, body), "Nachricht zurückrufen")
            val existing = _feed.value.messages.firstOrNull { it.convId == convId && it.id == messageId.toString() }
            rememberDeletion(convId, messageId.toString(), existing?.timestamp ?: System.currentTimeMillis())
            removeMessageLocal(convId, messageId.toString())
            cacheDeletion(messageId)
            writeCache(_feed.value)
            "Nachricht zurückgerufen"
        }

    suspend fun deleteMessage(context: Context, convId: String, messageId: Long): String =
        withContext(Dispatchers.IO) {
            val session = TikTokCookieRepository.session(context)
            val meta = convMeta(context, convId) ?: throw TikTokDmException("Chat-Metadaten fehlen")
            val body = TikTokProto.buildDeleteRequest(
                buildParams(session), session.deviceId, meta, messageId
            )
            ensureOk(post(DELETE_URL, session.cookie, body), "Nachricht löschen")
            val existing = _feed.value.messages.firstOrNull { it.convId == convId && it.id == messageId.toString() }
            rememberDeletion(convId, messageId.toString(), existing?.timestamp ?: System.currentTimeMillis())
            removeMessageLocal(convId, messageId.toString())
            cacheDeletion(messageId)
            writeCache(_feed.value)
            "Nachricht gelöscht"
        }

    private suspend fun removeMessageLocal(convId: String, messageId: String) {
        feedMutex.withLock {
            val current = _feed.value
            val removed = current.messages.firstOrNull { it.convId == convId && it.id == messageId }
            val remaining = current.messages.filterNot { it.convId == convId && it.id == messageId }
            val latest = remaining.filter { it.convId == convId }.maxByOrNull { it.timestamp }
            val conversations = current.conversations.map { conversation ->
                if (conversation.convId != convId) {
                    conversation
                } else if (removed != null && removed.timestamp >= conversation.lastTimestamp) {
                    conversation.copy(
                        lastTimestamp = latest?.timestamp ?: 0L,
                        lastMessage = latest?.text.orEmpty(),
                        lastKind = latest?.mediaKind.orEmpty(),
                        lastIsOwn = latest?.isOwn ?: false
                    )
                } else {
                    conversation
                }
            }.sortedByDescending { it.lastTimestamp }
            _feed.value = current.copy(messages = remaining, conversations = conversations)
        }
    }

    suspend fun markRead(context: Context, convId: String) = withContext(Dispatchers.IO) {
        val session = runCatching { TikTokCookieRepository.session(context) }.getOrNull()
            ?: return@withContext false
        val current = _feed.value
        var meta = current.convMeta[convId]
        if (meta == null || meta.convShortId == 0L) {
            val fetchedMeta = runCatching { fetch(session).convMeta[convId] }.getOrNull()
                ?: return@withContext false
            meta = fetchedMeta
            feedMutex.withLock {
                _feed.value = _feed.value.copy(convMeta = _feed.value.convMeta + (convId to fetchedMeta))
            }
        }
        val latestUs = _feed.value.messages
            .asSequence()
            .filter { it.convId == convId }
            .filter { !it.isOwn }
            .maxOfOrNull { it.timestampUs }
        val readMessageTimestampUs = latestUs?.takeIf { it > 0L }
            ?: (System.currentTimeMillis() * 1000L)
        val body = TikTokProto.buildMarkReadRequest(
            buildParams(session),
            session.deviceId,
            meta,
            readMessageTimestampUs,
            0L,
            0L
        )
        val response = runCatching {
            ensureOk(post(CONV_MARK_READ_URL, session.cookie, body), "Als gelesen markieren")
        }
        if (response.isSuccess) {
            val newerUnread = feedMutex.withLock {
            lastMarkedIndex[convId] = meta.maxIndex
            lastMarkedTimestamp[convId] = _feed.value.messages
                .asSequence()
                .filter { it.convId == convId }
                .maxOfOrNull { it.timestamp } ?: 0L
            readWatermarkUs[convId] = maxOf(
                readWatermarkUs[convId] ?: 0L,
                readMessageTimestampUs
            )
            val newerUnread = _feed.value.messages.count {
                it.convId == convId && !it.isOwn && it.timestampUs > readMessageTimestampUs
            }
            val updatedMeta = _feed.value.convMeta[convId]?.copy(
                unread = newerUnread,
                readIndex = meta.maxIndex
            ) ?: meta.copy(unread = newerUnread, readIndex = meta.maxIndex)
            _feed.value = _feed.value.copy(
                conversations = _feed.value.conversations.map {
                    if (it.convId == convId) it.copy(unread = newerUnread) else it
                },
                convMeta = _feed.value.convMeta + (convId to updatedMeta)
            )
            newerUnread
            }
            if (newerUnread == 0) {
                cancelTikTokPushNotification(context, convId)
                TikTokPushStore.forgetNotification(context, convId)
            }
        } else {
            Log.w(TAG, "markRead fehlgeschlagen: ${response.exceptionOrNull()?.message}")
        }
        response.isSuccess
    }

    /**
     * Checks the authoritative conversation state with the app session without
     * changing the currently displayed feed. A null result is intentionally
     * fail-open for notification delivery.
     */
    suspend fun isConversationRead(context: Context, convId: String): Boolean? =
        withContext(Dispatchers.IO) {
            if (!TikTokCookieRepository.hasCachedAppSession(context)) return@withContext null
            val meta = _feed.value.convMeta[convId]
            if (meta != null && meta.maxIndex > 0L &&
                meta.unread == 0 && (lastMarkedIndex[convId] ?: -1L) >= meta.maxIndex
            ) {
                return@withContext true
            }
            val now = System.currentTimeMillis()
            readStateCache[convId]?.let { (at, read) ->
                if (now - at < READ_STATE_CACHE_MS) return@withContext read
            }
            val session = runCatching { TikTokCookieRepository.session(context) }.getOrNull()
                ?: return@withContext null
            if (!TikTokCookieRepository.hasCachedAppSession(context)) return@withContext null
            val read = runCatching { fetch(session).convMeta[convId]?.let { it.unread == 0 } }
                .getOrNull()
            if (read != null) readStateCache[convId] = now to read
            read
        }

    suspend fun ackMessages(context: Context, convId: String) = withContext(Dispatchers.IO) {
        val session = runCatching { TikTokCookieRepository.session(context) }.getOrNull()
            ?: return@withContext
        val ids = _feed.value.messages
            .asSequence()
            .filter { it.convId == convId && !it.isOwn }
            .filter { it.id.isNotEmpty() && it.id.toLongOrNull() != null }
            .map { it.id }
            .distinct()
            .toList()
        if (ids.isEmpty()) return@withContext
        val body = TikTokProto.buildBatchAckRequest(
            buildParams(session),
            session.deviceId,
            ids
        )
        runCatching {
            ensureOk(post(ACK_URL, session.cookie, body), "Nachrichten bestätigen")
        }.onFailure {
            Log.w(TAG, "ackMessages fehlgeschlagen: ${it.message}")
        }
    }

    suspend fun refreshPeersReadIndex(context: Context, convId: String) =
        withContext(Dispatchers.IO) {
            val meta = _feed.value.convMeta[convId] ?: return@withContext
            if (meta.convShortId == 0L) return@withContext
            val session = runCatching { TikTokCookieRepository.session(context) }.getOrNull()
                ?: return@withContext
            val body = TikTokProto.buildParticipantsReadIndexRequest(
                buildParams(session),
                session.deviceId,
                meta.convShortId,
                meta.convType,
                convId
            )
            val result = runCatching {
                val response = post(PEERS_READ_INDEX_URL, session.cookie, body)
                ensureOk(response, "Lesezeitpunkt abfragen")
                TikTokProto.parseParticipantsReadIndex(response)
            }.getOrElse {
                Log.w(TAG, "Peer-Lesezeitpunkt nicht abrufbar: ${it.message}")
                return@withContext
            }
            val self = selfId.ifEmpty { _feed.value.selfId }
            val peerReadUs = result.entries
                .firstOrNull { it.key != self }
                ?.value ?: 0L
            if (peerReadUs <= 0L) return@withContext
            feedMutex.withLock {
                val current = _feed.value
                if (peerReadUs > (current.peerReadIndex[convId] ?: 0L)) {
                    _feed.value = current.copy(peerReadIndex = current.peerReadIndex + (convId to peerReadUs))
                }
            }
        }

    private fun ensureOk(bytes: ByteArray, what: String) {
        val code = TikTokProto.statusCode(bytes)
        if (code == 0) return
        val desc = TikTokProto.errorDesc(bytes)
        Log.w(
            TAG,
            "$what abgelehnt: code=$code desc='$desc' roh=${bytes.joinToString("") { "%02x".format(it) }}"
                .take(400)
        )
        throw TikTokDmException("$what fehlgeschlagen (Code $code${if (desc.isNotEmpty()) ": $desc" else ""})")
    }

    suspend fun refreshVideoStream(context: Context, message: TikTokMessage): String =
        withContext(Dispatchers.IO) {
            val timestamp = message.timestampUs.takeIf { it > 0L } ?: message.timestamp * 1000L
            if (timestamp <= 0L || message.id.isEmpty()) return@withContext ""
            val session = TikTokCookieRepository.session(context)
            val meta = convMeta(context, message.convId) ?: return@withContext ""
            conversationFetch(message.convId).withLock {
                val page = fetchConversationPage(session, meta, timestamp + 1L)
                val updated = page.messages.firstOrNull {
                    it.convId == message.convId && it.id == message.id && it.mediaKind == "video"
                } ?: return@withLock ""
                usableVideoUrls(listOf(updated.mediaStream)).firstOrNull().orEmpty()
            }
        }

    suspend fun renewMediaUrl(context: Context, convId: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        val previous = lastUrlRenewalByConv[convId] ?: 0L
        if (!force && now - previous < URL_ERNEUERUNG_SPERRE_MS) return
        lastUrlRenewalByConv[convId] = now
        lastUrlRenewal = now
        runCatching { openConversation(context, convId, waitForFetch = true) }
            .onFailure { Log.w(TAG, "Medien-URL-Erneuerung fehlgeschlagen: ${it.message}") }
    }

    suspend fun openConversation(
        context: Context,
        convId: String,
        mergeOnly: Boolean = false,
        waitForFetch: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val fetchLock = conversationFetch(convId)
        if (waitForFetch) fetchLock.lock() else if (!fetchLock.tryLock()) return@withContext
        if (!mergeOnly && openConvId == convId) _loadingConversation.value = convId
        try {
            val session = TikTokCookieRepository.session(context)
            val meta = convMeta(context, convId) ?: return@withContext
            val page = fetchConversationPage(session, meta, System.currentTimeMillis() * 1000L)
            if (mergeOnly && (openConvId != convId || !isForeground)) return@withContext
            if (convId !in hasMoreConv) {
                hasMoreConv[convId] = page.hasMore
                if (page.nextCursor > 0L) olderCursor[convId] = page.nextCursor
            }
            merge(convId, page, replace = false)
            if (!mergeOnly) clearCacheWindow(convId, page.messages)
        } finally {
            if (_loadingConversation.value == convId) _loadingConversation.value = null
            fetchLock.unlock()
        }
    }

    suspend fun loadMore(context: Context, convId: String) = withContext(Dispatchers.IO) {
        if (hasMoreConv[convId] != true) return@withContext
        val fetchLock = conversationFetch(convId)
        fetchLock.lock()
        try {
            val beforeKeys = _feed.value.messages
                .filter { it.convId == convId }
                .mapTo(HashSet()) { messageKey(it) }
            val oldest = _feed.value.messages
                .filter { it.convId == convId }
                .minOfOrNull { it.timestamp }
            if (oldest == null) return@withContext
            if (openConvId == convId) _loadingConversation.value = convId
            val session = TikTokCookieRepository.session(context)
            val meta = convMeta(context, convId) ?: return@withContext
            val page = fetchConversationPage(session, meta, olderCursor[convId] ?: oldest * 1000L)
            val allowed = page.messages.filterNot { isDeletedMessage(it) }
            val added = allowed.any { messageKey(it) !in beforeKeys }
            hasMoreConv[convId] = page.hasMore && added
            if (page.nextCursor > 0L && added) olderCursor[convId] = page.nextCursor
            merge(convId, page, replace = false)
        } finally {
            if (_loadingConversation.value == convId) _loadingConversation.value = null
            fetchLock.unlock()
        }
    }

    suspend fun resolvePeerName(context: Context, peerId: String): String? = withContext(Dispatchers.IO) {
        if (peerId.isBlank()) return@withContext null
        val session = runCatching { TikTokCookieRepository.session(context) }.getOrNull()
            ?: return@withContext null
        fetchProfiles(session.cookie, listOf(peerId))[peerId]?.name
    }

    suspend fun resolveProfile(context: Context, uid: String): TikTokProfile? =
        withContext(Dispatchers.IO) {
            if (uid.isBlank()) return@withContext null
            val session = runCatching { TikTokCookieRepository.session(context) }.getOrNull()
                ?: return@withContext null
            fetchProfiles(session.cookie, listOf(uid))[uid]
        }

    suspend fun send(
        context: Context,
        convId: String,
        text: String,
        replyTo: TikTokMessage? = null
    ): String =
        withContext(Dispatchers.IO) {
            val clean = text.trim()
            if (clean.isEmpty()) throw TikTokDmException("Leere Nachricht")
            val session = TikTokCookieRepository.session(context)
            var meta = _feed.value.convMeta[convId]
            if (meta == null || meta.ticket.isEmpty() || meta.convShortId == 0L) {
                meta = fetch(session).convMeta[convId]
            }
            if (meta == null || meta.ticket.isEmpty() || meta.convShortId == 0L) {
                throw TikTokDmException("Chat-Metadaten (Ticket/ShortId) nicht found")
            }
            val antwortId = replyTo?.id.orEmpty()
            val content = if (antwortId.isEmpty()) {
                JSONObject().put("aweType", 0).put("text", clean).toString()
            } else {
                TikTokProto.replyContentJson(clean)
            }
            val clientMessageId = "${System.currentTimeMillis()}${(100..999).random()}"
            val body = TikTokProto.buildSendRequest(
                params = buildParams(session),
                deviceId = session.deviceId,
                meta = meta,
                contentJson = content,
                clientMessageId = clientMessageId,
                replyToId = antwortId,
                replyToUid = replyTo?.senderId.orEmpty(),
                replyToSecUid = replyTo?.senderSecUid.orEmpty(),
                replyToContent = if (antwortId.isEmpty()) "" else {
                    JSONObject()
                        .put("aweType", 0)
                        .put("text", replyTo?.text.orEmpty())
                        .toString()
                }
            )
            val result = TikTokProto.parseSendResponse(post(SEND_URL, session.cookie, body))
            if (result.newTicket.isNotEmpty()) {
                feedMutex.withLock { _feed.value = _feed.value.copy(
                    convMeta = _feed.value.convMeta + (convId to meta.copy(ticket = result.newTicket))
                ) }
            }
            if (result.statusCode != 0) {
                throw TikTokDmException(
                    "TikTok: ${result.errorDesc.ifEmpty { "Status ${result.statusCode}" }}"
                )
            }
            if (result.innerStatus != 0) {
                throw TikTokDmException("TikTok: Nachricht abgelehnt (Status ${result.innerStatus})")
            }
            if (result.serverMessageId > 0L) {
                val videoReply = antwortId.isNotEmpty() && replyTo?.mediaKind == "video"
                val message = TikTokMessage(
                    id = result.serverMessageId.toString(),
                    convId = convId,
                    convHash = meta.convShortId,
                    senderId = _feed.value.selfId,
                    text = clean,
                    timestamp = System.currentTimeMillis(),
                    timestampUs = 0L,
                    isOwn = true,
                    replyToId = antwortId,
                    replyToText = if (videoReply) "[Video]" else replyTo?.text.orEmpty(),
                    replyToQuote = when {
                        antwortId.isEmpty() -> ""
                        videoReply -> "[Video]"
                        else -> replyTo?.text.orEmpty()
                    }
                )
                feedMutex.withLock { pendingSent[message.id] = message }
                merge(convId, TikTokPage(listOf(message), 0L, false), replace = false)
                readBurstUntil = System.currentTimeMillis() + READ_BURST_WINDOW_MS
            }
            "Gesendet ($clientMessageId)"
        }

    private suspend fun convMeta(context: Context, convId: String): TikTokConvMeta? {
        val session = TikTokCookieRepository.session(context)
        return convMeta(session, convId)
    }

    private suspend fun convMeta(session: TikTokSession, convId: String): TikTokConvMeta? {
        val cached = _feed.value.convMeta[convId]
        if (cached != null) return cached
        val fresh = fetch(session).convMeta[convId] ?: return null
        feedMutex.withLock {
            _feed.value = _feed.value.copy(convMeta = _feed.value.convMeta + (convId to fresh))
        }
        return fresh
    }

    private fun mediaUrl(
        session: TikTokSession,
        meta: TikTokConvMeta,
        message: TikTokMessage
    ): String {
        if (message.id.isEmpty() || meta.convId.isEmpty()) return ""
        val fields = appParams(session) + mapOf(
            "conversation_type" to meta.convType.toString(),
            "conversation_id" to meta.convId,
            "conversation_short_id" to meta.convShortId.toString(),
            "inbox_type" to UNMASK_INBOX_TYP.toString(),
            "selected_server_message_id" to message.id,
            "scene" to UNMASK_SZENE.toString()
        )
        val query = fields.entries
            .sortedBy { it.key }
            .joinToString("&") { (key, value) ->
                "$key=" + URLEncoder.encode(value, "UTF-8")
            }
        val unix = System.currentTimeMillis() / 1000L
        val header = runCatching {
            TikTokSignatur.signiere(
                params = query,
                payload = "",
                cookie = session.cookie,
                unix = unix,
                deviceId = session.deviceId,
                versionName = APP_VERSION_NAME,
                deviceType = APP_DEVICE_TYPE,
                osVersion = APP_OS_VERSION,
                channel = APP_CHANNEL
            )
        }.getOrNull() ?: return ""
        val response = runCatching {
            postMitKopf("$UNMASK_URL?$query", session.cookie, APP_USER_AGENT, header)
        }.getOrNull() ?: return ""
        val url = TikTokProto.parseResponseUrl(response)
        Log.i(
            TAG,
            "Unmask msg=${message.id} status=${TikTokProto.statusCode(response)} " +
                "url=${if (url.isEmpty()) "-" else "ja"}"
        )
        return url
    }

    private fun appParams(session: TikTokSession): Map<String, String> {
        val time = System.currentTimeMillis()
        val identifier = session.deviceId.ifEmpty { "0" }
        val hex = identifier.toLongOrNull()?.let { String.format("%016x", it) } ?: identifier
        return linkedMapOf(
            "ab_version" to APP_VERSION_NAME,
            "ac" to "wifi",
            "ac2" to "wifi5g",
            "aid" to "1233",
            "app_language" to "de",
            "app_name" to "musical_ly",
            "app_type" to "normal",
            "build_number" to APP_VERSION_NAME,
            "carrier_region" to "DE",
            "cdid" to "cdid-$identifier",
            "channel" to APP_CHANNEL,
            "current_region" to "DE",
            "device_brand" to "Google",
            "device_id" to identifier,
            "device_platform" to "android",
            "device_type" to APP_DEVICE_TYPE,
            "dpi" to "420",
            "host_abi" to "arm64-v8a",
            "iid" to identifier,
            "install_id" to identifier,
            "is_pad" to "0",
            "language" to "de",
            "last_install_time" to (time / 1000L - 86_400L * 30L).toString(),
            "locale" to "de_DE",
            "manifest_version_code" to APP_VERSION_CODE,
            "openudid" to hex,
            "os" to "android",
            "os_api" to "33",
            "os_version" to APP_OS_VERSION,
            "region" to "DE",
            "residence" to "DE",
            "resolution" to "1080*2400",
            "ssmix" to "0",
            "timezone_name" to "Europe/Berlin",
            "timezone_offset" to "7200",
            "ts" to (time / 1000L).toString(),
            "uoo" to "0",
            "update_version_code" to APP_VERSION_CODE,
            "version_code" to APP_VERSION_CODE,
            "version_name" to APP_VERSION_NAME,
            "_rticket" to time.toString()
        )
    }

    private fun postMitKopf(
        url: String,
        cookie: String,
        userAgent: String,
        header: Map<String, String>
    ): ByteArray {
        val source = sourceOf(url)
        TikTokDump.write(context, source, "anfrage", url.toByteArray())
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("Cookie", cookie)
            for ([name, value] in header) connection.setRequestProperty(name, value)
            connection.outputStream.use { it.write(ByteArray(0)) }
            val code = connection.responseCode
            val response = if (code in 200..299) {
                connection.inputStream.use { it.readBytes() }
            } else {
                connection.errorStream?.use { it.readBytes() } ?: ByteArray(0)
            }
            TikTokDump.write(context, source, "antwort", response, code)
            return response
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun merge(convId: String, page: TikTokPage, replace: Boolean) {
        val (before, after) = feedMutex.withLock {
        val current = _feed.value
        val kept = current.messages.filterNot { it.convId == convId }
        val existing = if (replace) emptyList() else current.messages.filter { it.convId == convId }
        val incomingMessages = page.messages.filterNot { isDeletedMessage(it) }
        val vorher = current.messages
            .filter { it.convId == convId }
            .associateBy { messageKey(it) }
        val byId = LinkedHashMap<String, TikTokMessage>()
        for (message in existing + incomingMessages) {
            val key = message.id.ifEmpty { "${message.convId}:${message.timestamp}:${message.text}" }
            val previous = byId[key] ?: vorher[key]
            byId[key] = stabilizeMessage(previous, message)
        }
        val vomServer = incomingMessages.mapNotNull { it.id.takeIf { id -> id.isNotEmpty() } }.toSet()
        if (vomServer.isNotEmpty()) {
            pendingSent.keys.removeAll { it in vomServer }
        }
        if (pendingSent.size > PENDING_SENT_MAX) {
            pendingSent.entries
                .sortedByDescending { it.value.timestamp }
                .drop(PENDING_SENT_MAX)
                .forEach { pendingSent.remove(it.key) }
        }
        for (message in pendingSent.values.filter { it.convId == convId && it.id !in byId }) {
            byId[message.id] = message
        }
        val merged = (kept + byId.values).sortedBy { it.timestamp }
        val streaks = mergeStreaks(current.streaks, page.streaks.filterKeys { it == convId })
        val latest = merged.asSequence()
            .filter { it.convId == convId }
            .maxByOrNull { it.timestamp }
        val previousConversation = current.conversations.firstOrNull { it.convId == convId }
        val previousLatest = maxOf(
            previousConversation?.lastTimestamp ?: 0L,
            current.messages.asSequence()
                .filter { it.convId == convId }
                .maxOfOrNull { it.timestamp } ?: 0L
        )
        val freshIncoming = countFreshIncoming(
            messages = incomingMessages,
            knownKeys = vorher.keys,
            previousLatest = previousLatest,
            conversationOpen = openConvId == convId
        )
        val basis = _feed.value
        _feed.value = applyStreaks(
            current.copy(
                messages = merged,
                hasMore = hasMoreConv.filterValues { it }.keys.toSet(),
                streaks = streaks,
                peerReadIndex = current.peerReadIndex + basis.peerReadIndex,
                conversations = current.conversations
                    .map { conversation ->
                        val withStreak = streaks[conversation.convId]
                            ?.let { state -> conversation.copy(streak = state) }
                            ?: conversation
                        if (withStreak.convId == convId) {
                            deriveConversationRow(withStreak, latest, freshIncoming)
                        } else {
                            withStreak
                        }
                    }
                    .sortedByDescending { it.lastTimestamp }
            )
        )
        current.messages to merged
        }
        persistIfChanged(selfId, _feed.value)
        reportIncoming(context, before, after, selfId)
    }

    private suspend fun reportIncoming(
        ctx: Context?,
        before: List<TikTokMessage>,
        after: List<TikTokMessage>,
        self: String
    ) {
        if (ctx == null || self.isEmpty()) return
        val known = before.mapTo(HashSet()) { messageKey(it) }
        val fresh = after.filter { !known.contains(messageKey(it)) && !it.isOwn }
        val names = _feed.value.conversations.associateBy { it.convId }
        for ((_, convId, _, _, text) in fresh) {
            val conversation = names[convId]
            try {
                TikTokPushStore.report(
                    ctx,
                    convId,
                    conversation?.peerId.orEmpty(),
                    conversation?.name.orEmpty(),
                    text
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Eingehende TikTok-Nachricht konnte nicht gemeldet werden: ${e.message}")
            }
        }
        val missingNames = names.values
            .filter { it.peerId.isNotEmpty() && it.name.isEmpty() }
        if (missingNames.isNotEmpty()) {
            val cookie = runCatching { TikTokCookieRepository.session(ctx).cookie }.getOrNull()
            if (!cookie.isNullOrEmpty()) {
                for ((convId, peerId) in missingNames) {
                    val profil = runCatching { fetchProfiles(cookie, listOf(peerId)) }
                        .getOrNull()
                        ?.get(peerId)
                        ?: continue
                    val name = profil.name.takeIf { it.isNotEmpty() } ?: continue
                    try {
                        TikTokPushStore.reportName(ctx, convId, peerId, name)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "TikTok-Name konnte nicht gemeldet werden: ${e.message}")
                    }
                }
            }
        }
    }

    private fun fetch(session: TikTokSession): TikTokFeed {
        val params = buildParams(session)
        val body = TikTokProto.buildInitRequest(params, session.deviceId)
        return TikTokProto.parse(post(INIT_URL, session.cookie, body))
    }

    private fun fetchConversationPage(
        session: TikTokSession,
        meta: TikTokConvMeta,
        anchorIndex: Long
    ): TikTokPage {
        val params = buildParams(session)
        val body = TikTokProto.buildConversationRequest(params, session.deviceId, meta, anchorIndex)
        val page = TikTokProto.parseConversationPage(post(CONV_URL, session.cookie, body), selfId)
        return page.copy(messages = page.messages.map { message ->
            if (message.mediaStream.isNotEmpty()) return@map message
            when (message.mediaKind) {
                "voice" -> {
                    val url = mediaUrl(session, meta, message)
                    if (url.isEmpty()) message else message.copy(mediaUrl = url, mediaStream = url)
                }

                "video" -> {
                    if (message.mediaVid.isNotEmpty()) return@map message
                    val url = mediaUrl(session, meta, message)
                    if (url.isEmpty()) message else message.copy(mediaStream = url)
                }

                else -> message
            }
        })
    }

    private fun resolveNames(cookie: String, feed: TikTokFeed): TikTokFeed {
        val peerIds = feed.conversations.map { it.peerId }.filter { it.isNotEmpty() }.distinct()
        if (peerIds.isEmpty()) return feed
        val now = System.currentTimeMillis()
        val missing = peerIds.filter { id ->
            val cached = profileCache[id]
            val ttl = if (cached?.second?.avatarUrl.isNullOrEmpty()) 30_000L else 6L * 60L * 60L * 1000L
            (cached == null || now - cached.first >= ttl) &&
                now - (profileAttempts[id] ?: 0L) >= 30_000L
        }
        for (id in missing) profileAttempts[id] = now
        val fresh = if (missing.isEmpty()) emptyMap() else fetchProfiles(cookie, missing)
        for ((id, profile) in fresh) {
            val previous = profileCache[id]?.second
            profileCache[id] = now to profile.copy(
                avatarUrl = profile.avatarUrl.ifEmpty { previous?.avatarUrl.orEmpty() },
                handle = profile.handle.ifEmpty { previous?.handle.orEmpty() }
            )
        }
        val profiles = peerIds.mapNotNull { id -> profileCache[id]?.second?.let { id to it } }.toMap()
        if (profiles.isEmpty()) return feed
        return feed.copy(conversations = feed.conversations.map { conversation ->
            val profile = profiles[conversation.peerId] ?: return@map conversation
            conversation.copy(
                name = profile.name.ifEmpty { conversation.name },
                avatarUrl = profile.avatarUrl.ifEmpty { conversation.avatarUrl },
                handle = profile.handle.ifEmpty { conversation.handle }
            )
        })
    }

    private fun buildParams(session: TikTokSession): Map<String, String> {
        val cookies = parseCookies(session.cookie)
        val verifyFp = cookies["s_v_web_id"].orEmpty()
        val msToken = cookies["msToken"].orEmpty()
        return linkedMapOf(
            "aid" to "1988",
            "app_name" to "tiktok_web",
            "channel" to "web",
            "device_platform" to "web_pc",
            "device_id" to session.deviceId,
            "region" to "DE",
            "priority_region" to "DE",
            "os" to "linux",
            "referer" to "https://www.tiktok.com/messages",
            "root_referer" to "",
            "cookie_enabled" to "true",
            "screen_width" to "1920",
            "screen_height" to "1080",
            "browser_language" to "de",
            "browser_platform" to "Linux x86_64",
            "browser_name" to "Mozilla",
            "browser_version" to "5.0 (X11)",
            "browser_online" to "true",
            "verifyFp" to verifyFp,
            "app_language" to "de-DE",
            "webcast_language" to "de-DE",
            "tz_name" to "Europe/Berlin",
            "is_page_visible" to "true",
            "focus_state" to "true",
            "is_fullscreen" to "false",
            "history_len" to "2",
            "user_is_login" to "true",
            "data_collection_enabled" to "true",
            "from_appID" to "1988",
            "locale" to "de-DE",
            "user_agent" to USER_AGENT,
            "Web-Sdk-Ms-Token" to msToken
        )
    }

    private fun fetchProfiles(cookie: String, uids: List<String>): Map<String, TikTokProfile> {
        val result = mutableMapOf<String, TikTokProfile>()
        for (chunk in uids.chunked(20)) {
            val ids = chunk.joinToString(",", "[", "]") { "\"$it\"" }
            val url = "$PROFILE_URL?aid=1988&user_ids=${URLEncoder.encode(ids, "UTF-8")}"
            val body = get(url, cookie) ?: continue
            val users = runCatching { JSONObject(body).optJSONArray("users") }.getOrNull() ?: continue
            for (index in 0 until users.length()) {
                val profile = users.optJSONObject(index)?.optJSONObject("im_user_profile") ?: continue
                val uid = profile.optString("user_id_str").ifEmpty { profile.optString("user_id") }
                if (uid.isEmpty()) continue
                val name = profile.optString("nick_name").ifEmpty { profile.optString("unique_id") }
                if (name.isEmpty()) continue
                result[uid] = TikTokProfile(
                    uid = uid,
                    name = name,
                    handle = profile.optString("unique_id"),
                    signature = profile.optString("signature"),
                    avatarUrl = TikTokAvatarStore.avatarUrl(profile),
                    following = profile.optInt("follow_status", 0) == 1
                )
            }
        }
        return result
    }

    private fun parseCookies(cookie: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (part in cookie.split(';')) {
            val trimmed = part.trim()
            val separator = trimmed.indexOf('=')
            if (separator <= 0) continue
            result[trimmed.substring(0, separator)] = trimmed.substring(separator + 1)
        }
        return result
    }

    private fun post(url: String, cookie: String, body: ByteArray): ByteArray {
        val source = sourceOf(url)
        TikTokDump.write(context, source, "anfrage", body)
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/x-protobuf")
            connection.setRequestProperty("Accept", "application/x-protobuf")
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Origin", "https://www.tiktok.com")
            connection.setRequestProperty("Referer", "https://www.tiktok.com/")
            connection.setRequestProperty("Cookie", cookie)
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                TikTokDump.write(context, source, "antwort", detail.toByteArray(), code)
                throw TikTokDmException(detail.ifEmpty { "HTTP $code" })
            }
            val response = connection.inputStream.use { it.readBytes() }
            TikTokDump.write(context, source, "antwort", response, TikTokProto.statusCode(response))
            return response
        } finally {
            connection.disconnect()
        }
    }

    private fun get(url: String, cookie: String): String? {
        val source = sourceOf(url)
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Origin", "https://www.tiktok.com")
            connection.setRequestProperty("Referer", "https://www.tiktok.com/")
            connection.setRequestProperty("Cookie", cookie)
            if (connection.responseCode !in 200..299) return null
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            TikTokDump.write(context, source, "antwort", text.toByteArray())
            text
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun sourceOf(url: String): String = when {
        url.contains("get_by_user_init") -> "init"
        url.contains("get_by_conversation") -> "conversation"
        url.endsWith("/send") -> "send"
        url.contains("mark_read") -> "markread"
        url.contains("recall") -> "recall"
        url.contains("delete") -> "delete"
        url.contains("set_property") -> "property"
        url.contains("/profile/") -> "profil"
        else -> url.substringAfterLast('/').take(24).ifEmpty { "unbekannt" }
    }
}
