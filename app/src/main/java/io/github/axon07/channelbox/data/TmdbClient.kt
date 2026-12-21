package io.github.axon07.channelbox.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A title search, or why it failed. The message never includes the request or the key. */
sealed interface FindLookup {
    data class Hits(val titles: List<TitleHit>) : FindLookup
    data class Failed(val message: String) : FindLookup
}

/**
 * TMDB v3 reads. A v3 key is sent as the `api_key` query parameter. A v4 token (it starts with
 * `eyJ`) is sent as `Authorization: Bearer` instead, and is not put in the URL. Nothing here
 * logs the request. Connect and read time out at 20 seconds. A dropped connection is tried once;
 * a refusal (401, 403, 429) is not.
 *
 * Provider lists are kept for the session, at most 32 titles. The key is read again on each call.
 */
class TmdbClient(
    http: OkHttpClient,
    private val key: () -> String?,
) {
    private val http = http.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    private val providers = LinkedHashMap<String, List<WatchOffer>>()

    suspend fun search(query: String): FindLookup = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.length < 2) return@withContext FindLookup.Hits(emptyList())
        val apiKey = key()?.takeIf { it.isNotEmpty() }
            ?: return@withContext FindLookup.Failed("Find a Show needs its lookup key on this box")
        try {
            val common = mapOf("query" to q, "include_adult" to "false", "language" to "en-US")
            val tv = ShowFinder.parseSearch("tv", get("/3/search/tv", apiKey, common))
            val movies = ShowFinder.parseSearch("movie", get("/3/search/movie", apiKey, common))
            FindLookup.Hits(ShowFinder.mergeTitles(tv, movies))
        } catch (e: LookupRefusal) {
            FindLookup.Failed(e.message ?: "Show lookup failed")
        } catch (e: IOException) {
            FindLookup.Failed("Couldn't reach the show lookup")
        } catch (e: SerializationException) {
            FindLookup.Failed("Show lookup sent an unexpected answer")
        }
    }

    /** Watch providers for [hit] in the US. Empty when TMDB has no US row. Cached for the session. */
    suspend fun providers(hit: TitleHit): List<WatchOffer> = withContext(Dispatchers.IO) {
        val cacheKey = hit.media + ":" + hit.id
        synchronized(providers) { providers[cacheKey] }?.let { return@withContext it }
        val apiKey = key()?.takeIf { it.isNotEmpty() }
            ?: throw LookupRefusal("Find a Show needs its lookup key on this box")
        val path = if (hit.media == "movie") "/3/movie/${hit.id}/watch/providers" else "/3/tv/${hit.id}/watch/providers"
        val list = try {
            ShowFinder.parseProviders(get(path, apiKey, emptyMap()))
        } catch (e: SerializationException) {
            throw LookupRefusal("Show lookup sent an unexpected answer")
        }
        synchronized(providers) {
            providers[cacheKey] = list
            while (providers.size > 32) {
                val eldest = providers.keys.firstOrNull() ?: break
                providers.remove(eldest)
            }
        }
        list
    }

    /**
     * GET [path] on api.themoviedb.org. Throws [LookupRefusal] for an HTTP status, [IOException]
     * when the connection fails (tried a second time).
     */
    private fun get(path: String, apiKey: String, query: Map<String, String>): String {
        var dropped: IOException? = null
        repeat(2) {
            try {
                return once(path, apiKey, query)
            } catch (e: LookupRefusal) {
                throw e
            } catch (e: IOException) {
                dropped = e
            }
        }
        throw dropped ?: IOException("Couldn't reach the show lookup")
    }

    private fun once(path: String, apiKey: String, query: Map<String, String>): String {
        val url = "https://api.themoviedb.org$path".toHttpUrl().newBuilder()
        query.forEach { (k, v) -> url.addQueryParameter(k, v) }
        val builder = Request.Builder().header("Accept", "application/json")
        if (apiKey.startsWith("eyJ")) {
            builder.header("Authorization", "Bearer $apiKey")
        } else {
            url.addQueryParameter("api_key", apiKey)
        }
        builder.url(url.build())
        http.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) throw LookupRefusal(statusMessage(response.code))
            return response.body?.string().orEmpty()
        }
    }

    private fun statusMessage(code: Int) = when (code) {
        401, 403 -> "The lookup key was refused"
        429 -> "The show lookup is busy — try again in a moment"
        else -> "Show lookup answered $code"
    }
}

/** An HTTP status from TMDB. Not retried. [message] has no URL and no key. */
class LookupRefusal(message: String) : IOException(message)
