package io.github.axon07.channelbox.data

/**
 * Cablebox fork: paid channels are pseudo-M3U entries that another app tunes, written by the
 * cablebox lineup generator (trbutler/cablebox tools/build-lineup.pl):
 *
 *   external://tune/<number>?spectrum=<channel>&yttv=<code>     yttv=app:mlb launches an app
 *
 * One number carries a tuning method per [Provider]. The active provider picks the method, and
 * numbers it has none for are hidden from the guide and skipped when surfing.
 */
/** CB-18: how a provider's channels play: in its own app, or in the inline web player. */
enum class PlayMode(val key: String) {
    NATIVE("native"),
    INLINE("inline");

    fun next(): PlayMode = entries[(ordinal + 1) % entries.size]

    companion object {
        val DEFAULT = NATIVE
        fun fromKey(key: String?): PlayMode = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

/** [webHome] is what the inline player warms up on when there is no last channel to use. */
enum class Provider(val key: String, val label: String, val webHome: String) {
    YOUTUBE_TV("yttv", "YouTube TV", "https://tv.youtube.com/"),
    SPECTRUM("spectrum", "Spectrum", "https://watch.spectrum.net/livetv?tmsid=66268");

    fun next(): Provider = entries[(ordinal + 1) % entries.size]

    companion object {
        val DEFAULT = YOUTUBE_TV
        fun fromKey(key: String?): Provider = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

sealed interface TuneMethod {
    /** A YouTube TV live channel, by its watch code (tv.youtube.com/watch?v=<code>). */
    data class YouTubeTv(val code: String) : TuneMethod

    /** A Spectrum channel number: the Spectrum app tunes it (digit pass-through). */
    data class SpectrumChannel(val channel: Int) : TuneMethod

    /** Another app, by alias ([KnownApps.aliases]) or package name. */
    data class App(val target: String) : TuneMethod
}

/** What to start for a tuning method: a VIEW of [uri] (or the app's launcher) in the first installed of [packages]. */
data class LaunchSpec(val packages: List<String>, val uri: String? = null)

object KnownApps {
    const val YOUTUBE_TV = "com.google.android.youtube.tvunplugged"
    // Verified on the test box Dec 16-17, 2026: Spectrum TV for Android TV.
    const val SPECTRUM = "com.spectrum.stva.androidtv"
    val aliases = mapOf("mlb" to listOf("com.bamnetworks.mobile.android.gameday.atbat"))
    val names = mapOf("mlb" to "the MLB app")
}

data class ExternalChannel(
    val number: Int,
    val methods: Map<Provider, TuneMethod>,
    /** CB-18: Gracenote tmsGuideId for the inline web player (specweb= in the lineup), when known. */
    val webTmsId: Long? = null
) {

    fun methodFor(provider: Provider): TuneMethod? = methods[provider]

    /** The page the inline player tunes this channel by, or null when [provider] can't play it on the web. */
    fun webUrl(provider: Provider): String? = when (val method = methodFor(provider)) {
        is TuneMethod.YouTubeTv -> "https://tv.youtube.com/watch/" + method.code
        is TuneMethod.SpectrumChannel -> webTmsId?.let { "https://watch.spectrum.net/livetv?tmsid=$it" }
        else -> null
    }

    companion object {
        private const val SCHEME = "external://"
        private const val PREFIX = SCHEME + "tune/"
        private val code = Regex("[A-Za-z0-9_-]+")
        private val target = Regex("[A-Za-z0-9_.]+")

        fun isExternal(url: String?): Boolean = url?.startsWith(SCHEME) == true

        /** The channel's tuning methods, or null when [url] isn't an external://tune/ link. Bad methods are dropped. */
        fun parse(url: String?): ExternalChannel? {
            if (url == null || !url.startsWith(PREFIX)) return null
            val number = url.substring(PREFIX.length).substringBefore('?').toIntOrNull() ?: return null
            val webTmsId = url.substringAfter('?', "").split('&')
                .firstOrNull { it.substringBefore('=') == "specweb" }
                ?.substringAfter('=', "")?.toLongOrNull()?.takeIf { it > 0 }
            val methods = url.substringAfter('?', "").split('&').mapNotNull { pair ->
                val provider = Provider.entries.firstOrNull { it.key == pair.substringBefore('=') } ?: return@mapNotNull null
                val value = pair.substringAfter('=', "")
                val method = when {
                    value.startsWith("app:") -> value.removePrefix("app:").takeIf { target.matches(it) }?.let { TuneMethod.App(it) }
                    provider == Provider.YOUTUBE_TV -> value.takeIf { code.matches(it) }?.let { TuneMethod.YouTubeTv(it) }
                    else -> value.toIntOrNull()?.takeIf { it > 0 }?.let { TuneMethod.SpectrumChannel(it) }
                }
                method?.let { provider to it }
            }.toMap()
            return ExternalChannel(number, methods, webTmsId)
        }

        /** Streams play with any provider; external channels only when [provider] has a method for them. */
        fun availableOn(url: String?, provider: Provider): Boolean =
            !isExternal(url) || parse(url)?.methodFor(provider) != null

        fun launchSpec(method: TuneMethod): LaunchSpec = when (method) {
            is TuneMethod.YouTubeTv -> LaunchSpec(listOf(KnownApps.YOUTUBE_TV), "https://tv.youtube.com/watch?v=" + method.code)
            is TuneMethod.SpectrumChannel -> LaunchSpec(listOf(KnownApps.SPECTRUM))
            is TuneMethod.App -> LaunchSpec(KnownApps.aliases[method.target] ?: listOf(method.target))
        }

        /** The app a method needs, for messages ("… needs YouTube TV"). */
        fun appName(method: TuneMethod): String = when (method) {
            is TuneMethod.YouTubeTv -> Provider.YOUTUBE_TV.label
            is TuneMethod.SpectrumChannel -> Provider.SPECTRUM.label
            is TuneMethod.App -> KnownApps.names[method.target] ?: method.target
        }
    }
}
