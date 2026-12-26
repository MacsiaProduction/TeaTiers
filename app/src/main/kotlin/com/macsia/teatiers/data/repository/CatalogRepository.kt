package com.macsia.teatiers.data.repository

import com.macsia.teatiers.data.db.CatalogDao
import com.macsia.teatiers.data.db.toCacheEntity
import com.macsia.teatiers.data.db.toDomain
import com.macsia.teatiers.data.remote.CatalogApi
import com.macsia.teatiers.data.remote.dto.ResolveRequestDto
import com.macsia.teatiers.data.remote.dto.TeaLifecycleDto
import com.macsia.teatiers.data.remote.teaTypeFromWire
import com.macsia.teatiers.data.remote.toDomain
import com.macsia.teatiers.domain.model.CatalogTea
import com.macsia.teatiers.domain.model.CatalogTeaDetail
import com.macsia.teatiers.domain.model.TeaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.HttpException
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Outcome of a catalog search. [Loaded.fromCache] means the network failed and these are reused. */
sealed interface CatalogSearchResult {
    data class Loaded(val teas: List<CatalogTea>, val fromCache: Boolean) : CatalogSearchResult

    /** Network unreachable and the cache had nothing for this query. */
    data object Offline : CatalogSearchResult

    /** The per-client/edge request budget is spent (HTTP 429/503, UX2-P1-5) and the cache had nothing —
     *  distinct from a generic error so the UI can say "try again shortly" instead of "something broke". */
    data object RateLimited : CatalogSearchResult

    /** The server answered with an error (and the cache had nothing). */
    data object Error : CatalogSearchResult
}

/**
 * Outcome of one page of catalog browse (`GET /teas/search` with no `q` — the server lists the
 * whole catalog cursor-paginated by id, #42 follow-up). [Loaded.nextCursor] is null when the last
 * page was reached. Browse is online-only: a failure surfaces a typed state for a retry rather than
 * a stale partial offline copy (unlike search, which falls back to the per-query cache).
 */
sealed interface CatalogBrowseResult {
    data class Loaded(val teas: List<CatalogTea>, val nextCursor: Long?) : CatalogBrowseResult

    /** Network unreachable. */
    data object Offline : CatalogBrowseResult

    /** The per-client/edge request budget is spent (HTTP 429/503, UX2-P1-5) — distinct from a generic
     *  error so the UI can say "try again shortly" instead of "something broke". */
    data object RateLimited : CatalogBrowseResult

    /** The server answered with an error (4xx/5xx). */
    data object Error : CatalogBrowseResult
}

/** Outcome of loading one catalog tea's full detail (plan §5, `GET /teas/{id}`). */
sealed interface CatalogDetailResult {
    data class Loaded(val detail: CatalogTeaDetail, val fromCache: Boolean = false) : CatalogDetailResult

    /**
     * The tea was withdrawn from the catalog: retracted, or merged with a broken survivor chain
     * (server returns 410 + a content-free lifecycle body, #137). [supersededByPublicId] points at the
     * survivor to re-cache when the server knows it. The app must drop stale content, not show it.
     */
    data class Retracted(val supersededByPublicId: String?) : CatalogDetailResult

    /** Network unreachable. */
    data object Offline : CatalogDetailResult

    /** The per-client request budget is spent (HTTP 429, UX-P1-6) — distinct from a generic error
     *  so the sheet can say "try again shortly" instead of the same message as a real server fault. */
    data object RateLimited : CatalogDetailResult

    /** The server answered with an error (4xx/5xx other than 429). */
    data object Error : CatalogDetailResult
}

/** Outcome of `POST /teas/resolve` (plan §6) — the optimistic enrich-on-add call. */
sealed interface ResolveResult {
    /** A ready row: a cache/dedup hit (MATCHED) or a fresh Wikidata import (ENRICHED). */
    data class Matched(val detail: CatalogTeaDetail) : ResolveResult

    /** Wikidata missed; the server is enriching a PENDING stub — poll `detail([catalogTeaId])`. */
    data class Enriching(val catalogTeaId: Long) : ResolveResult

    /** No match and the server's LLM tier is off — nothing was created. */
    data object Unresolved : ResolveResult

    /** Network unreachable — the caller queues the tea and retries on reconnect. */
    data object Offline : ResolveResult

    /** The per-client/edge request budget is spent (HTTP 429/503, UX2-P1-5) — transient, not a real
     *  failure; the caller queues the tea for a later retry instead of marking it permanently failed. */
    data object RateLimited : ResolveResult

    /** The server (or an unexpected payload) errored — the caller marks the tea retryable. */
    data object Error : ResolveResult
}

/**
 * Outcome of `GET /teas/facets` (UX-F-1): which tea types currently exist in the catalog, so Browse
 * can offer type-filter chips without having to page through the whole catalog first to discover them.
 */
sealed interface CatalogFacetsResult {
    data class Loaded(val types: List<TeaType>) : CatalogFacetsResult
    data object Offline : CatalogFacetsResult
    data object Error : CatalogFacetsResult
}

/** Outcome of `POST /teas/ocr` (slice 1b) — recognizing text from a scanned packaging image. */
sealed interface OcrResult {
    /**
     * Recognition ran. [text] is the raw OCR; [corrected] is the description-safe cleaned text
     * (decision #125) the UI shows for review. Both may be blank when nothing legible was found.
     */
    data class Recognized(val text: String, val corrected: String, val preview: Boolean = false) : OcrResult

    /** Network unreachable. */
    data object Offline : OcrResult

    /** The image exceeded the server's size cap (HTTP 413). */
    data object TooLarge : OcrResult

    /** The OCR tier is off / the sidecar is down (HTTP 503/502). */
    data object Unavailable : OcrResult

    /** The sidecar rejected the image itself as undecodable (HTTP 422, UX2-P1-7) — a bad/corrupt photo,
     *  not a transient outage. Distinct from [Unavailable] so the app tells the user to retake the
     *  photo instead of "try again later" (which won't fix an unreadable image). */
    data object UnreadableImage : OcrResult

    /** The per-client scan budget is spent (HTTP 429). */
    data object RateLimited : OcrResult

    /** Any other server/payload error. */
    data object Error : OcrResult
}

internal class OfflineBuild : IOException("Offline build")

interface CatalogRepository {
    /** Network-first search; on failure falls back to the offline cache (plan §4b/§6 step 1).
     *  [type], when set, narrows to one category (UX-F-1) — ignored by the offline cache fallback. */
    /** No network access: a label may contain private text which has not been reviewed yet. */
    suspend fun suggestNames(raw: String, corrected: String): List<String> = emptyList()
    suspend fun cachedChineseName(name: String): CatalogTea? = null

    suspend fun search(query: String, type: TeaType? = null, limit: Int = DEFAULT_LIMIT): CatalogSearchResult

    /**
     * Browses the whole catalog one page at a time (no query), ordered by id. [cursor] is the
     * [CatalogBrowseResult.Loaded.nextCursor] from the previous page (null for the first). [type],
     * when set, narrows to one category (UX-F-1). Hits the network and caches each page for the
     * offline search fallback; never reads the cache itself.
     */
    suspend fun browse(cursor: Long? = null, type: TeaType? = null, limit: Int = BROWSE_LIMIT): CatalogBrowseResult

    /** Which tea types currently exist in the catalog (UX-F-1), for the Browse type-filter chips. */
    suspend fun facets(): CatalogFacetsResult

    /** Reuse a recent active detail only when the network is unreachable. */
    suspend fun detail(id: Long): CatalogDetailResult

    /**
     * Resolves a typed tea name against the shared catalog (plan §6): dedup/Wikidata first, LLM
     * enrich on a miss. [sourceText] is an optional pasted vendor blurb that grounds the profile (#25).
     */
    suspend fun resolve(name: String, locale: String? = null, sourceText: String? = null): ResolveResult

    /**
     * Recognizes text in a scanned packaging image via the OCR sidecar (slice 1b). [imageBytes] is the
     * already-normalized JPEG or PNG; the recognized text is returned for the user to review before it
     * becomes a resolve `sourceText`. Opt-in per scan; the image is never stored.
     */
    suspend fun ocr(imageBytes: ByteArray, preview: Boolean = false): OcrResult

    companion object {
        const val DEFAULT_LIMIT = 20

        /** Browse page size; matches the server's per-request cap (TeaCatalogService.MAX_LIMIT). */
        const val BROWSE_LIMIT = 50
    }
}

@Singleton
class DefaultCatalogRepository @Inject constructor(
    private val api: CatalogApi,
    private val catalogDao: CatalogDao,
    private val json: Json,
    private val details: DetailCache? = null,
) : CatalogRepository {
    override suspend fun suggestNames(raw: String, corrected: String): List<String> = withContext(Dispatchers.Default) {
        try {
            val recent = catalogDao.search("", null, 500).map { it.toDomain() }
            labelSuggestions(raw, corrected, recent)
        } catch (_: android.database.sqlite.SQLiteException) {
            emptyList()
        }
    }

    override suspend fun cachedChineseName(name: String): CatalogTea? = try {
        catalogDao.search(escapeLike(name), null, 500).asSequence().map { it.toDomain() }
            .filter { tea ->
                tea.verificationStatus.equals("verified", true) &&
                    tea.names.any { it.locale.startsWith("zh") && it.name == name }
            }.singleOrNull()
    } catch (_: android.database.sqlite.SQLiteException) {
        null
    }

    private suspend fun cacheResults(teas: List<CatalogTea>) {
        if (teas.isEmpty()) return
        val now = System.currentTimeMillis()
        teas.forEach { tea ->
            val cached = details?.read(tea.id)
            if (cached != null && tea.publicId != cached.publicId) details?.forget(tea.id)
        }
        catalogDao.upsertAll(teas.map { it.toCacheEntity(now) })
    }

    override suspend fun search(query: String, type: TeaType?, limit: Int): CatalogSearchResult {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return CatalogSearchResult.Loaded(emptyList(), fromCache = false)
        return withContext(Dispatchers.IO) {
            try {
                val teas = api.search(query = trimmed, type = type?.name, limit = limit).items.map { it.toDomain() }
                cacheResults(teas)
                CatalogSearchResult.Loaded(teas, fromCache = false)
            } catch (_: IOException) {
                cachedOr(trimmed, type, limit, CatalogSearchResult.Offline)
            } catch (e: HttpException) {
                cachedOr(trimmed, type, limit, if (e.isRateLimitedOrOverloaded()) CatalogSearchResult.RateLimited else CatalogSearchResult.Error)
            }
        }
    }

    override suspend fun browse(cursor: Long?, type: TeaType?, limit: Int): CatalogBrowseResult =
        withContext(Dispatchers.IO) {
            try {
                // No `q` => browse mode; the server paginates by id and returns nextCursor.
                val page = api.search(query = null, type = type?.name, cursor = cursor, limit = limit)
                val teas = page.items.map { it.toDomain() }
                cacheResults(teas)
                CatalogBrowseResult.Loaded(teas, page.nextCursor)
            } catch (_: IOException) {
                CatalogBrowseResult.Offline
            } catch (e: HttpException) {
                if (e.isRateLimitedOrOverloaded()) CatalogBrowseResult.RateLimited else CatalogBrowseResult.Error
            }
        }

    override suspend fun facets(): CatalogFacetsResult = withContext(Dispatchers.IO) {
        try {
            val types = api.facets().types.map { teaTypeFromWire(it) }.distinct()
            CatalogFacetsResult.Loaded(types)
        } catch (_: IOException) {
            CatalogFacetsResult.Offline
        } catch (_: HttpException) {
            CatalogFacetsResult.Error
        }
    }

    override suspend fun detail(id: Long): CatalogDetailResult = withContext(Dispatchers.IO) {
        try {
            val response = api.detail(id)
            val body = response.body()
            when {
                response.isSuccessful && body != null -> {
                    details?.remember(id, body)
                    CatalogDetailResult.Loaded(body.toDomain())
                }
                response.code() == 404 -> {
                    details?.forget(id)
                    CatalogDetailResult.Error
                }
                // 410 Gone => withdrawn (retracted, or merged with a broken chain). The body is a
                // content-free lifecycle marker; decode it to follow the survivor when one is given.
                response.code() == 410 -> {
                    details?.forget(id)
                    val lifecycle = response.errorBody()?.string()
                        ?.let { runCatching { json.decodeFromString<TeaLifecycleDto>(it) }.getOrNull() }
                    CatalogDetailResult.Retracted(lifecycle?.supersededByPublicId)
                }
                // UX-P1-6: distinct from a generic error so the sheet can say "try again shortly"
                // instead of the same message as a real server fault.
                response.code() == 429 -> CatalogDetailResult.RateLimited
                else -> CatalogDetailResult.Error
            }
        } catch (_: IOException) {
            details?.read(id)?.let { CatalogDetailResult.Loaded(it.toDomain(), fromCache = true) }
                ?: CatalogDetailResult.Offline
        } catch (_: HttpException) {
            CatalogDetailResult.Error
        }
    }

    override suspend fun resolve(name: String, locale: String?, sourceText: String?): ResolveResult =
        withContext(Dispatchers.IO) {
            val trimmed = name.trim()
            if (trimmed.isEmpty()) return@withContext ResolveResult.Unresolved
            try {
                val response = api.resolve(ResolveRequestDto(name = trimmed, locale = locale, sourceText = sourceText))
                when (response.status) {
                    // MATCHED (cache/dedup) and ENRICHED (fresh Wikidata) both return a ready row.
                    "MATCHED", "ENRICHED" ->
                        response.tea?.let { ResolveResult.Matched(it.toDomain()) } ?: ResolveResult.Error
                    "ENRICHING" ->
                        response.tea?.let { ResolveResult.Enriching(it.id) } ?: ResolveResult.Error
                    "UNRESOLVED" -> ResolveResult.Unresolved
                    else -> ResolveResult.Error
                }
            } catch (_: OfflineBuild) {
                ResolveResult.Unresolved
            } catch (_: IOException) {
                ResolveResult.Offline
            } catch (e: HttpException) {
                if (e.isRateLimitedOrOverloaded()) ResolveResult.RateLimited else ResolveResult.Error
            }
        }

    override suspend fun ocr(imageBytes: ByteArray, preview: Boolean): OcrResult = withContext(Dispatchers.IO) {
        if (imageBytes.isEmpty()) return@withContext OcrResult.Error
        try {
            val png = imageBytes.size >= 8 && imageBytes[0] == 0x89.toByte() &&
                imageBytes[1] == 80.toByte() && imageBytes[2] == 78.toByte() && imageBytes[3] == 71.toByte()
            val suffix = if (png) "png" else "jpg"
            val part = MultipartBody.Part.createFormData(
                "file",
                // The existing proxy forwards only the multipart file and its name. An old
                // sidecar returns the final result without the preview acknowledgement.
                if (preview) "teatiers-preview-v1.$suffix" else "scan.$suffix",
                imageBytes.toRequestBody((if (png) "image/png" else "image/jpeg").toMediaType()),
            )
            val dto = api.ocr(part)
            val raw = dto.text.orEmpty()
            val corrected = dto.corrected ?: raw
            val prefix = "TT-PREVIEW/1\n"
            val more = preview && corrected.startsWith(prefix)
            OcrResult.Recognized(raw, if (more) corrected.removePrefix(prefix) else corrected, more)
        } catch (_: IOException) {
            OcrResult.Offline
        } catch (e: HttpException) {
            when (e.code()) {
                413 -> OcrResult.TooLarge
                422 -> OcrResult.UnreadableImage // UX2-P1-7: bad photo, not an outage — don't say "try later"
                429 -> OcrResult.RateLimited
                502, 503 -> OcrResult.Unavailable
                else -> OcrResult.Error
            }
        }
    }

    private suspend fun cachedOr(
        query: String,
        type: TeaType?,
        limit: Int,
        networkFailure: CatalogSearchResult,
    ): CatalogSearchResult {
        val cached = catalogDao.search(escapeLike(query.lowercase()), type?.name, limit).map { it.toDomain() }
        return if (cached.isNotEmpty()) {
            CatalogSearchResult.Loaded(cached, fromCache = true)
        } else {
            networkFailure
        }
    }

    /**
     * Escape SQLite LIKE wildcards so a user query of `%` or `_` matches literally, not as a wildcard
     * (AND-P2-1). Pairs with the DAO's `ESCAPE '\'`; the escape char itself is escaped first.
     */
    private fun escapeLike(q: String): String =
        q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    /**
     * UX2-P1-5: 429 is the server's per-client rate limit; 503 is `EdgeOverloadException`, the global
     * edge-bucket ceiling on /search and /resolve — both are transient/not-the-user's-fault, unlike any
     * other 4xx/5xx, so both map to the same distinct "try again shortly" result instead of a generic error.
     */
    private fun HttpException.isRateLimitedOrOverloaded(): Boolean = code() == 429 || code() == 503
}
