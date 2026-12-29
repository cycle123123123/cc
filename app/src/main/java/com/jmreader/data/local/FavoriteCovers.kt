package com.jmreader.data.local

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.jmreader.core.CoverSignature
import com.jmreader.core.closestFavorite
import com.jmreader.core.favoriteAuthor
import com.jmreader.core.favoriteTitle
import com.jmreader.core.splitFavoriteAuthors
import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.JmRepository
import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.FavoritePage
import com.jmreader.data.model.JmException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

internal class CoverIndex(
    val uid: String = "",
    val entries: Map<String, AlbumBrief> = emptyMap(),
    val signatures: Map<String, CoverSignature> = emptyMap(),
    val syncing: Boolean = false,
    val catalogReady: Boolean = false,
) {
    private val titles = entries.values.mapNotNull { album ->
        val title = favoriteTitle(album.name) ?: return@mapNotNull null
        album.localAuthors.ifEmpty { splitFavoriteAuthors(album.author) }
            .map(::favoriteAuthor).filter(String::isNotEmpty)
            .map { author -> (author to title) to album.id }
    }.flatten().toMap()

    fun byTitle(title: String, authors: List<String>): String? {
        val key = favoriteTitle(title) ?: return null
        return authors.firstNotNullOfOrNull { titles[favoriteAuthor(it) to key] }
    }
}

internal class FavoriteCovers(
    private val context: Context,
    private val repo: JmRepository,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val albums = ListSerializer(AlbumBrief.serializer())
    private val state = MutableStateFlow(CoverIndex())
    val index = state.asStateFlow()
    private val lock = Any()
    private val comparisonDispatcher = Dispatchers.Default.limitedParallelism(2)
    private var changesUid = ""
    private val changes = mutableMapOf<String, AlbumBrief?>()
    private val observed = mutableMapOf<String, AlbumBrief>()

    private fun prefs(uid: String) = context.getSharedPreferences("covers_v1_" + uid, Context.MODE_PRIVATE)

    fun recordFavorite(uid: String, album: AlbumBrief, added: Boolean) {
        synchronized(lock) {
            if (changesUid != uid) {
                changesUid = uid
                changes.clear()
                observed.clear()
            }
            changes[album.id] = album.takeIf { added }
            prefs(uid).edit().remove("verifiedFavoritesAt").remove("albums").apply()
            val active = state.value
            if (active.uid == uid) publish(uid, active.entries, active.signatures, active.syncing, active.catalogReady)
        }
    }

    /** Include entries just confirmed by the live cloud favorites page. */
    fun observeFavorites(uid: String, session: Any?, favorites: List<AlbumBrief>) {
        if (session == null || repo.auth.accountSession !== session) return
        synchronized(lock) {
            if (repo.auth.accountSession !== session) return
            if (changesUid != uid) {
                changesUid = uid
                changes.clear()
                observed.clear()
            }
            val active = state.value
            val existing = active.takeIf { it.uid == uid }?.entries.orEmpty()
            var updated = false
            for (album in favorites) {
                if (album.id.toLongOrNull()?.let { it > 0 } != true || changes.containsKey(album.id)) continue
                val cached = existing[album.id]
                if (cached?.name == album.name && cached.author == album.author) continue
                observed[album.id] = album
                updated = true
            }
            if (updated && active.uid == uid) {
                publish(uid, existing, active.signatures, active.syncing, active.catalogReady)
            }
        }
    }

    private fun publish(
        uid: String,
        rows: Map<String, AlbumBrief>,
        signatures: Map<String, CoverSignature>,
        syncing: Boolean,
        catalogReady: Boolean,
    ) {
        synchronized(lock) {
            val visible = rows.toMutableMap()
            if (changesUid == uid) {
                visible.putAll(observed)
                for ((id, album) in changes) {
                    if (album == null) visible.remove(id) else visible[id] = album
                }
            }
            state.value = CoverIndex(uid, visible, signatures.filterKeys { it in visible }, syncing, catalogReady)
        }
    }

    suspend fun runWhileVisible() = withContext(Dispatchers.IO) {
        repo.auth.member.map { repo.auth.accountSession }.distinctUntilChanged().collectLatest { session ->
            val uid = session?.uid
            if (uid.isNullOrBlank()) {
                state.value = CoverIndex()
                return@collectLatest
            }
            val store = prefs(uid)
            var verifyAfter = store.getLong("verifiedFavoritesAt", 0L)
            val cachedAlbums = store.getString("albums", null)
                ?.let { runCatching { json.decodeFromString(albums, it) }.getOrNull() }
            var catalogReady = verifyAfter > 0 && cachedAlbums != null
            var rows = cachedAlbums.orEmpty().associateBy(AlbumBrief::id)
            val signatures = loadSignatures(uid, rows.keys)
            var retryAt = 0L
            var seenChange = repo.favoriteChanges.value
            while (repo.auth.accountSession === session) {
                val revision = repo.favoriteChanges.value
                if (revision != seenChange) {
                    retryAt = 0
                    verifyAfter = 0
                    seenChange = revision
                }
                val now = System.currentTimeMillis()
                if (now < retryAt || (now < verifyAfter && state.value.uid == uid && signatures.keys.containsAll(rows.keys))) {
                    delay(60_000)
                    continue
                }
                publish(uid, rows, signatures, syncing = true, catalogReady = catalogReady)
                try {
                    if (System.currentTimeMillis() >= verifyAfter) {
                        val expected = repo.auth.member.value?.totalFavorites ?: 0
                        val updated = readCompleteFavoriteCatalog(
                            expected,
                            { page ->
                                if (repo.auth.accountSession !== session) throw kotlinx.coroutines.CancellationException()
                                repo.favorites(page)
                            },
                            { page ->
                                if (repo.auth.accountSession !== session) throw kotlinx.coroutines.CancellationException()
                                repo.favoritesByUpdate(page)
                            },
                        )
                        currentCoroutineContext().ensureActive()
                        if (repo.auth.accountSession !== session) return@collectLatest
                        if (revision != repo.favoriteChanges.value) continue
                        val removed = store.all.keys.filter { it.toLongOrNull() != null && it !in updated }
                        rows = synchronized(lock) {
                            val previous = rows
                            updated.mapValues { (id, album) ->
                                val known = (if (changesUid == uid) changes[id] else null) ?: previous[id]
                                album.copy(localAuthors = album.localAuthors.ifEmpty { known?.localAuthors.orEmpty() })
                            }.also { verified ->
                                if (changesUid == uid) {
                                    observed.clear()
                                    changes.entries.removeAll { (id, album) -> (id in verified) == (album != null) }
                                }
                            }
                        }
                        catalogReady = true
                        verifyAfter = System.currentTimeMillis() + 30 * 60_000L
                        val encoded = json.encodeToString(albums, rows.values.toList())
                        synchronized(lock) {
                            if (revision == repo.favoriteChanges.value) {
                                val editor = store.edit()
                                removed.forEach { editor.remove(it) }
                                editor.putString("albums", encoded)
                                    .putLong("verifiedFavoritesAt", verifyAfter).apply()
                                repo.auth.updateFavoriteCount(session, rows.size)
                            }
                        }
                        signatures.keys.retainAll(rows.keys)
                        signatures.putAll(loadSignatures(uid, rows.keys - signatures.keys))
                    }
                    publish(uid, rows, signatures, syncing = true, catalogReady = catalogReady)
                    val targets = synchronized(lock) {
                        if (changesUid == uid) rows.keys + changes.filterValues { it != null }.keys else rows.keys
                    }
                    for (batch in targets.filterNot(signatures::containsKey).chunked(24)) {
                        val editor = store.edit()
                        for (pair in batch.chunked(2)) {
                            currentCoroutineContext().ensureActive()
                            if (repo.auth.accountSession !== session) return@collectLatest
                            val allowNetwork = unmetered()
                            val acquired = coroutineScope {
                                pair.map { id -> async { id to fetch(id, allowNetwork) } }.awaitAll()
                            }
                            if (repo.auth.accountSession !== session) return@collectLatest
                            for ((id, cover) in acquired) {
                                if (cover == null) continue
                                signatures[id] = cover
                                editor.putString(id, Base64.encodeToString(cover.bytes, Base64.NO_WRAP))
                            }
                        }
                        editor.apply()
                        publish(uid, rows, signatures, syncing = true, catalogReady = catalogReady)
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (e: Exception) {
                    retryAt = System.currentTimeMillis() + 15 * 60_000L
                    Log.d(LOG_TAG, "Favorite indexing interrupted: "+e.javaClass.simpleName)
                } finally {
                    if (repo.auth.accountSession === session) publish(uid, rows, signatures, syncing = false, catalogReady = catalogReady)
                }
                delay(if (unmetered()) 60_000 else 120_000)
            }
        }
    }

    private fun loadSignatures(uid: String, ids: Set<String>): MutableMap<String, CoverSignature> {
        val store = prefs(uid)
        return ids.mapNotNull { id ->
            val bytes = store.getString(id, null)
                ?.let { runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull() }
            bytes?.let(CoverSignature::decode)?.let { id to it }
        }.toMap(mutableMapOf())
    }

    private fun unmetered(): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val caps = manager.getNetworkCapabilities(manager.activeNetwork)
        return caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
    }

    private fun signature(bitmap: Bitmap): CoverSignature {
        val w = CoverSignature.WIDTH
        val h = CoverSignature.HEIGHT
        val small = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        return CoverSignature.fromPixels(pixels)
    }

    private suspend fun fetch(id: String, allowNetwork: Boolean): CoverSignature? = runCatchingCancellable {
        val request = ImageRequest.Builder(context)
            .data(repo.coverUrl(id, tall = true))
            .size(CoverSignature.WIDTH, CoverSignature.HEIGHT)
            .allowHardware(false)
            .networkCachePolicy(if (allowNetwork) CachePolicy.ENABLED else CachePolicy.DISABLED)
            .build()
        val result = context.imageLoader.execute(request) as? SuccessResult
        (result?.drawable as? BitmapDrawable)?.bitmap?.let(::signature)
    }.getOrNull()

    suspend fun match(
        index: CoverIndex,
        id: String,
        bitmap: Bitmap? = null,
        title: String = "",
        authors: List<String> = emptyList(),
        tryDiskCache: Boolean = false,
    ): String? =
        withContext(comparisonDispatcher) {
            if (id in index.entries || index.entries.isEmpty() || repo.auth.accountSession?.uid != index.uid) {
                return@withContext null
            }
            val begin = SystemClock.elapsedRealtimeNanos()
            val cover = when {
                index.signatures.isEmpty() -> null
                bitmap != null -> runCatching { signature(bitmap) }.getOrNull()
                tryDiskCache -> fetch(id, allowNetwork = false)
                else -> null
            }
            val best = cover?.let { closestFavorite(id, it, index.signatures) } ?: index.byTitle(title, authors)
            if (bitmap != null && cover != null) {
                Log.d(LOG_TAG, "reused bitmap match: us="+(SystemClock.elapsedRealtimeNanos() - begin)/1_000L+
                    " entries="+index.signatures.size)
            }
            best?.takeIf { repo.auth.accountSession?.uid == index.uid && it in state.value.entries }
        }

    private companion object {
        const val LOG_TAG = "JMFavoriteCovers"
    }
}

/** A partial traversal must never replace the last verified catalog. */
internal suspend fun readCompleteFavoriteCatalog(
    expected: Int,
    fetchNewest: suspend (Int) -> FavoritePage,
    fetchUpdated: suspend (Int) -> FavoritePage,
): Map<String, AlbumBrief> {
    val entries = linkedMapOf<String, AlbumBrief>()
    suspend fun read(fetch: suspend (Int) -> FavoritePage): Int {
        var total = 0
        val seen = hashSetOf<String>()
        for (page in 1..120) {
            currentCoroutineContext().ensureActive()
            val response = fetch(page)
            val reported = response.total.toIntOrNull()?.takeIf { it >= 0 }
                ?: throw JmException.Parse()
            total = maxOf(total, reported)
            val valid = response.list.filter { (it.id.toLongOrNull() ?: 0) > 0 }
            if (valid.size != response.list.size) throw JmException.Parse()
            if (reported == 0 && valid.isNotEmpty()) throw JmException.Parse()
            valid.forEach { entries[it.id] = it }
            if (!seen.addAll(valid.map(AlbumBrief::id)) || seen.size >= total) break
        }
        return total
    }

    val newestTotal = read(fetchNewest)
    var reportedTotal = newestTotal
    var confirmedShrink = false
    if (entries.size < maxOf(expected, newestTotal) || newestTotal >= 1200) {
        val first = entries.keys.toSet()
        val second = linkedMapOf<String, AlbumBrief>()
        val alternate = read { page ->
            fetchUpdated(page).also { response ->
                response.list.forEach { second[it.id] = it }
            }
        }
        reportedTotal = maxOf(newestTotal, alternate)
        confirmedShrink = newestTotal < expected && newestTotal == alternate &&
            first.size == newestTotal && first == second.keys && newestTotal < 1200
    }
    // At the service cap the page totals alone cannot prove that no IDs were omitted.
    if ((reportedTotal == 1200 && expected <= 1200) || (!confirmedShrink && entries.size < maxOf(expected, reportedTotal))) {
        throw JmException.Parse()
    }
    return entries
}
