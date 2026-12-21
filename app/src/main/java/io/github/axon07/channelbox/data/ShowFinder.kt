package io.github.axon07.channelbox.data

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.net.URLEncoder

/**
 * Where a show can be watched, from TMDB's watch/providers list (JustWatch data).
 *
 * A title search is the first page of `/search/tv` and `/search/movie` merged by popularity.
 * Providers are `results.US` with the buckets flatrate, free, ads, rent and buy. The active
 * provider comes first, then dad's other service (greyed: it may not be subscribed), then
 * installed free apps, then other installed subscriptions, then rent/buy, then anything not
 * installed. Rent, buy and not-installed rows stay launchable.
 */
object ShowFinder {

    const val REGION = "US"
    const val TITLE_LIMIT = 15

    /** An app we can open for a watch provider. [dad] is a service the lineup already tunes. */
    data class StreamingApp(
        val key: String,
        val label: String,
        val packages: List<String>,
        val dad: Provider?,
        val fast: Boolean,
        val names: Set<String>,
        val ids: Set<Int>,
    )

    val apps = listOf(
        StreamingApp(
            "yttv", "YouTube TV", listOf(KnownApps.YOUTUBE_TV), Provider.YOUTUBE_TV, false,
            setOf("youtube tv"), setOf(2528),
        ),
        StreamingApp(
            "spectrum", "Spectrum", listOf(KnownApps.SPECTRUM, KnownApps.SPECTRUM_LEGACY), Provider.SPECTRUM, false,
            setOf("spectrum", "spectrum on demand", "spectrum tv"), emptySet(),
        ),
        StreamingApp(
            "pluto", "Pluto TV", listOf("tv.pluto.android"), null, true,
            setOf("pluto tv"), setOf(300),
        ),
        StreamingApp(
            "tubi", "Tubi", listOf("com.tubitv"), null, true,
            setOf("tubi", "tubi tv"), setOf(73),
        ),
        StreamingApp(
            "youtube", "YouTube", listOf("com.google.android.youtube.tv"), null, true,
            setOf("youtube"), setOf(192),
        ),
        StreamingApp(
            "netflix", "Netflix", listOf("com.netflix.ninja"), null, false,
            setOf("netflix"), setOf(8),
        ),
        StreamingApp(
            "disney", "Disney+", listOf("com.disney.disneyplus"), null, false,
            setOf("disney plus", "disney+"), setOf(337),
        ),
        StreamingApp(
            "hulu", "Hulu", listOf("com.hulu.livingroomplus"), null, false,
            setOf("hulu"), setOf(15),
        ),
        StreamingApp(
            "max", "Max", listOf("com.wbd.stream"), null, false,
            setOf("max", "hbo max"), setOf(1899, 384),
        ),
        StreamingApp(
            "peacock", "Peacock", listOf("com.peacocktv.peacockandroid"), null, false,
            setOf("peacock", "peacock premium"), setOf(386, 387),
        ),
        StreamingApp(
            "paramount", "Paramount+", listOf("com.cbs.ott"), null, false,
            setOf("paramount plus", "paramount+"), setOf(531),
        ),
        StreamingApp(
            "prime", "Prime Video", listOf("com.amazon.amazonvideo.livingroom"), null, false,
            setOf("amazon prime video", "amazon video", "prime video"), setOf(9, 10, 119),
        ),
        StreamingApp(
            "apple", "Apple TV", listOf("com.apple.atve.androidtv.appletv"), null, false,
            setOf("apple tv", "apple tv plus"), setOf(350, 2),
        ),
    )

    private val byId = buildMap {
        apps.forEach { app -> app.ids.forEach { id -> put(id, app) } }
    }
    private val byName = buildMap {
        apps.forEach { app -> app.names.forEach { name -> put(name, app) } }
    }

    /** The app for this offer, by provider id, then by the provider's name. */
    fun appFor(offer: WatchOffer): StreamingApp? =
        byId[offer.providerId] ?: byName[offer.name.trim().lowercase()]

    /**
     * A search page the app is known to open. YouTube TV's watch links are live channels, not a
     * show search, so only the YouTube app gets one.
     */
    fun searchUri(app: StreamingApp, title: String): String? = when (app.key) {
        "youtube" -> "https://www.youtube.com/results?search_query=" +
            URLEncoder.encode(title, Charsets.UTF_8.name())
        else -> null
    }

    /** One page of `/search/tv` or `/search/movie`. [media] is "tv" or "movie". */
    fun parseSearch(media: String, body: String): List<TitleHit> {
        val root = Json.parseToJsonElement(body) as? JsonObject ?: return emptyList()
        val results = root["results"] as? JsonArray ?: return emptyList()
        return results.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.int("id") ?: return@mapNotNull null
            val name = (if (media == "movie") o.str("title") else o.str("name"))?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val date = if (media == "movie") o.str("release_date") else o.str("first_air_date")
            TitleHit(
                id = id,
                media = media,
                name = name,
                year = date?.take(4)?.takeIf { it.length == 4 && it.all { c -> c.isDigit() } }.orEmpty(),
                popularity = o.dbl("popularity") ?: 0.0,
            )
        }
    }

    /** `results.<region>` buckets. A provider in more than one bucket keeps the better one. */
    fun parseProviders(body: String, region: String = REGION): List<WatchOffer> {
        val root = Json.parseToJsonElement(body) as? JsonObject ?: return emptyList()
        val country = (root["results"] as? JsonObject)?.get(region) as? JsonObject ?: return emptyList()
        val rank = listOf(
            WatchBucket.FLATRATE to "flatrate",
            WatchBucket.FREE to "free",
            WatchBucket.ADS to "ads",
            WatchBucket.RENT to "rent",
            WatchBucket.BUY to "buy",
        )
        val best = linkedMapOf<Int, WatchOffer>()
        for ((bucket, key) in rank) {
            val arr = country[key] as? JsonArray ?: continue
            for (el in arr) {
                val o = el as? JsonObject ?: continue
                val id = o.int("provider_id") ?: continue
                if (best.containsKey(id)) continue
                val name = o.str("provider_name")?.takeIf { it.isNotBlank() } ?: continue
                best[id] = WatchOffer(
                    providerId = id,
                    name = name,
                    bucket = bucket,
                    displayPriority = o.int("display_priority") ?: 999,
                )
            }
        }
        return best.values.toList()
    }

    /** TV and movie hits, most popular first, capped at [limit]. */
    fun mergeTitles(tv: List<TitleHit>, movies: List<TitleHit>, limit: Int = TITLE_LIMIT): List<TitleHit> =
        (tv + movies).sortedByDescending { it.popularity }.take(limit)

    /**
     * Order for the answer list. Lower [RankedOffer.rank] is higher on screen.
     * [installed] is the set of package names present on the box.
     */
    fun rank(offers: List<WatchOffer>, active: Provider, installed: Set<String>): List<RankedOffer> =
        offers.map { offer ->
            val app = appFor(offer)
            val present = app?.packages?.any { it in installed } == true
            val rank = when {
                app?.dad == active -> 0
                app?.dad != null -> 1
                present && (offer.bucket == WatchBucket.FREE || offer.bucket == WatchBucket.ADS || app?.fast == true) -> 2
                present && offer.bucket == WatchBucket.FLATRATE -> 3
                present -> 4
                else -> 5
            }
            val grey = when {
                app?.dad == active -> false
                app?.dad != null -> true
                !present -> true
                offer.bucket == WatchBucket.RENT || offer.bucket == WatchBucket.BUY -> true
                else -> false
            }
            RankedOffer(offer, app, present, rank, grey)
        }.sortedWith(compareBy({ it.rank }, { it.offer.displayPriority }, { it.offer.name }))

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.dbl(k: String) = (this[k] as? JsonPrimitive)?.doubleOrNull
}

/** A show or film from a title search. [media] is "tv" or "movie". */
data class TitleHit(
    val id: Int,
    val media: String,
    val name: String,
    val year: String,
    val popularity: Double,
)

/** One way to watch a title in [ShowFinder.REGION]. */
data class WatchOffer(
    val providerId: Int,
    val name: String,
    val bucket: WatchBucket,
    val displayPriority: Int,
)

enum class WatchBucket { FLATRATE, FREE, ADS, RENT, BUY }

/** [WatchOffer] placed for the answer list. [grey] is still selectable. */
data class RankedOffer(
    val offer: WatchOffer,
    val app: ShowFinder.StreamingApp?,
    val installed: Boolean,
    val rank: Int,
    val grey: Boolean,
)

/**
 * The TMDB key lives in a file on the box, not in the APK and not in git.
 * Replacing the file is enough; the next lookup reads it again.
 * The file is readable by anyone with adb on the box, so the key should be read-only at TMDB.
 */
object TmdbKey {
    const val FILE_NAME = "tmdb.key"

    fun read(context: Context): String? {
        val dirs = listOfNotNull(context.getExternalFilesDir(null), context.filesDir)
        for (dir in dirs) {
            val text = File(dir, FILE_NAME).takeIf { it.isFile }?.readText()?.trim().orEmpty()
            val key = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            if (!key.isNullOrEmpty()) return key
        }
        return null
    }
}
