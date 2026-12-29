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
/** CB-18: how Spectrum channels play when Spectrum is the active provider. */
enum class SpectrumMode(val key: String, val label: String) {
    NATIVE("native", "Spectrum app"),
    INLINE("inline", "Inline player");

    fun next(): SpectrumMode = entries[(ordinal + 1) % entries.size]

    companion object {
        val DEFAULT = NATIVE
        fun fromKey(key: String?): SpectrumMode = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

enum class Provider(val key: String, val label: String) {
    YOUTUBE_TV("yttv", "YouTube TV"),
    SPECTRUM("spectrum", "Spectrum");

    fun next(): Provider = entries[(ordinal + 1) % entries.size]

    companion object {
        val DEFAULT = YOUTUBE_TV
        fun fromKey(key: String?): Provider = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

/** A2277: inline player provider identifier sent in INLINE_TUNE intents. */
enum class InlineProvider(val key: String) {
    SPECTRUM("spectrum"),
    YTT("ytt");

    companion object {
        fun fromKey(key: String?): InlineProvider? = entries.firstOrNull { it.key == key }
    }
}

/** A2277: resolved inline playback target keyed by (provider, ref). */
data class InlineTarget(
    val provider: InlineProvider,
    val ref: String,
) {
    /** Numeric Spectrum tmsGuideId when provider is SPECTRUM, else 0L. */
    val tmsid: Long get() = if (provider == InlineProvider.SPECTRUM) ref.toLongOrNull() ?: 0L else 0L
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
    val webTmsId: Long? = null,
    /** A2277: frame-verified YouTube TV watch ID for the inline web player (ytt= in the lineup), when known. */
    val yttId: String? = null,
) {

    fun methodFor(provider: Provider): TuneMethod? = methods[provider]

    /**
     * A2277 (§3): Provider routing rule for inline playback.
     *
     * When [activeProvider] is SPECTRUM (inline mode):
     *   1. Spectrum inline (`webTmsId`) if entitled/playable on Spectrum web.
     *   2. Else verified YouTube TV (`yttId`) if present.
     *   3. Else null (not available inline).
     *
     * When [activeProvider] is YOUTUBE_TV:
     *   1. Verified YouTube TV (`yttId`) if present.
     *   2. Else null.
     */
    fun resolveInlineTarget(activeProvider: Provider): InlineTarget? = when (activeProvider) {
        Provider.SPECTRUM -> when {
            webTmsId != null -> InlineTarget(InlineProvider.SPECTRUM, webTmsId.toString())
            yttId != null -> InlineTarget(InlineProvider.YTT, yttId)
            else -> null
        }
        Provider.YOUTUBE_TV -> yttId?.let { InlineTarget(InlineProvider.YTT, it) }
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
            val params = url.substringAfter('?', "").split('&')
            val webTmsId = params
                .firstOrNull { it.substringBefore('=') == "specweb" }
                ?.substringAfter('=', "")?.toLongOrNull()?.takeIf { it > 0 }
            val yttId = params
                .firstOrNull { it.substringBefore('=') == "ytt" }
                ?.substringAfter('=', "")?.takeIf { code.matches(it) }
            val methods = params.mapNotNull { pair ->
                val provider = Provider.entries.firstOrNull { it.key == pair.substringBefore('=') } ?: return@mapNotNull null
                val value = pair.substringAfter('=', "")
                val method = when {
                    value.startsWith("app:") -> value.removePrefix("app:").takeIf { target.matches(it) }?.let { TuneMethod.App(it) }
                    provider == Provider.YOUTUBE_TV -> value.takeIf { code.matches(it) }?.let { TuneMethod.YouTubeTv(it) }
                    else -> value.toIntOrNull()?.takeIf { it > 0 }?.let { TuneMethod.SpectrumChannel(it) }
                }
                method?.let { provider to it }
            }.toMap()
            return ExternalChannel(number, methods, webTmsId, yttId)
        }

        /**
         * Streams play with any provider; external channels play when [provider] has a method
         * for them, or (when [inlineEnabled] is true) when inline routing resolves a target
         * (e.g. a verified YTT channel in Spectrum inline mode).
         */
        fun availableOn(url: String?, provider: Provider, inlineEnabled: Boolean = false): Boolean {
            if (!isExternal(url)) return true
            val parsed = parse(url) ?: return false
            if (parsed.methodFor(provider) != null) return true
            if (provider == Provider.YOUTUBE_TV && parsed.yttId != null) return true
            return inlineEnabled && parsed.resolveInlineTarget(provider) != null
        }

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
