package io.github.axon07.channelbox.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShowFinderTest {

    @Test
    fun mergesTvAndMoviesByPopularity() {
        val body = """
            {"results":[
              {"id":1,"name":"Bluey","first_air_date":"2018-10-01","popularity":40},
              {"id":2,"title":"ignored because this is tv"}
            ]}
        """.trimIndent()
        val tv = ShowFinder.parseSearch("tv", body)
        val movies = ShowFinder.parseSearch(
            "movie",
            """{"results":[{"id":9,"title":"Bluey","release_date":"2024-01-02","popularity":80}]}""",
        )
        val merged = ShowFinder.mergeTitles(tv, movies)
        assertEquals(listOf(9, 1), merged.map { it.id })
        assertEquals("2018", merged[1].year)
        assertEquals("movie", merged[0].media)
    }

    @Test
    fun parsesUsBucketsAndKeepsTheBetterOne() {
        val body = """
            {"id":1,"results":{"US":{
              "flatrate":[{"provider_id":2528,"provider_name":"YouTube TV","display_priority":4}],
              "free":[{"provider_id":73,"provider_name":"Tubi TV","display_priority":20}],
              "ads":[{"provider_id":300,"provider_name":"Pluto TV","display_priority":30}],
              "rent":[{"provider_id":10,"provider_name":"Amazon Video","display_priority":2}],
              "buy":[
                {"provider_id":10,"provider_name":"Amazon Video","display_priority":2},
                {"provider_id":8,"provider_name":"Netflix","display_priority":1}
              ]
            },"GB":{"flatrate":[{"provider_id":8,"provider_name":"Netflix","display_priority":0}]}}}
        """.trimIndent()
        val offers = ShowFinder.parseProviders(body)
        assertEquals(listOf(2528, 73, 300, 10, 8), offers.map { it.providerId })
        assertEquals(WatchBucket.RENT, offers.first { it.providerId == 10 }.bucket)
        assertTrue(ShowFinder.parseProviders("""{"results":{}}""").isEmpty())
    }

    @Test
    fun activeServiceFirstThenTheOtherDadServiceThenFree() {
        val offers = listOf(
            WatchOffer(8, "Netflix", WatchBucket.FLATRATE, 1),
            WatchOffer(73, "Tubi TV", WatchBucket.FREE, 20),
            WatchOffer(2528, "YouTube TV", WatchBucket.FLATRATE, 4),
            WatchOffer(1, "Spectrum On Demand", WatchBucket.FLATRATE, 50),
            WatchOffer(10, "Amazon Video", WatchBucket.BUY, 2),
            WatchOffer(999, "Nowhere", WatchBucket.FLATRATE, 1),
        )
        val installed = setOf(
            KnownApps.YOUTUBE_TV,
            "com.tubitv",
            "com.netflix.ninja",
            "com.amazon.amazonvideo.livingroom",
            KnownApps.SPECTRUM,
        )
        val yttv = ShowFinder.rank(offers, Provider.YOUTUBE_TV, installed)
        assertEquals(listOf(2528, 1, 73, 8, 10, 999), yttv.map { it.offer.providerId })
        assertEquals(false, yttv.first().grey)
        assertEquals(true, yttv[1].grey)
        assertEquals(true, yttv.first { it.offer.providerId == 999 }.grey)

        val spectrum = ShowFinder.rank(offers, Provider.SPECTRUM, installed)
        assertEquals(1, spectrum.first().offer.providerId)
        assertEquals(2528, spectrum[1].offer.providerId)
        assertNull(ShowFinder.searchUri(ShowFinder.appFor(offers[2])!!, "Bluey"))
        assertTrue(ShowFinder.searchUri(ShowFinder.apps.first { it.key == "youtube" }, "Bluey")!!.contains("Bluey"))
    }
}
