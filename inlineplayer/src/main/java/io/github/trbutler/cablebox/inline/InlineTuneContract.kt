package io.github.trbutler.cablebox.inline

/**
 * A2277: Provider-aware inline tune contract shared by InlinePlayerActivity,
 * WarmSession, and WarmService. Pure Kotlin so every routing, keying, and
 * surf-list rule is unit-tested under :inlineplayer:testDebugUnitTest.
 */
object InlineTuneContract {
    const val PROVIDER_SPECTRUM = "spectrum"
    const val PROVIDER_YTT = "ytt"

    const val SPECTRUM_HOST = "watch.spectrum.net"
    const val YOUTUBE_TV_HOST = "tv.youtube.com"

    const val EXTRA_PROVIDER = "provider"
    const val EXTRA_PROVIDER_REF = "provider_ref"
    const val EXTRA_YTT_ID = "ytt_id"
    const val EXTRA_PROVIDERS = "providers"
    const val EXTRA_PROVIDER_REFS = "provider_refs"
    const val EXTRA_TMSID = "tmsid"
    const val EXTRA_NUMBERS = "numbers"
    const val EXTRA_TMSIDS = "tmsids"
    const val EXTRA_NAMES = "names"
    const val EXTRA_INDEX = "index"
    const val EXTRA_URL = "url"

    const val DEFAULT_SPECTRUM_TMSID = 66268L

    private val YTT_ID_REGEX = Regex("^[A-Za-z0-9_-]+$")

    /**
     * Unique channel identity in the inline player, keyed on (provider, ref)
     * rather than ref alone so Spectrum tmsids and YouTube TV IDs can never
     * collide across namespaces.
     */
    data class TuneKey(
        val provider: String,
        val ref: String,
    ) {
        fun tmsidOrZero(): Long =
            if (provider == PROVIDER_SPECTRUM) ref.toLongOrNull()?.takeIf { it > 0L } ?: 0L else 0L

        fun watchUrl(): String? = when (provider) {
            PROVIDER_SPECTRUM -> ref.toLongOrNull()?.takeIf { it > 0L }
                ?.let { "https://$SPECTRUM_HOST/livetv?tmsid=$it" }
            PROVIDER_YTT -> ref.takeIf { YTT_ID_REGEX.matches(it) }
                ?.let { "https://$YOUTUBE_TV_HOST/watch/$it" }
            else -> null
        }
    }

    /** One entry in the provider-aware inline surf list. */
    data class SurfEntry(
        val number: Int,
        val provider: String,
        val ref: String,
        val name: String,
    ) {
        val key: TuneKey get() = TuneKey(provider, ref)
    }

    fun normalizeProvider(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        PROVIDER_SPECTRUM -> PROVIDER_SPECTRUM
        PROVIDER_YTT, "yttv" -> PROVIDER_YTT
        else -> null
    }

    fun isValidYttId(id: String?): Boolean = id != null && YTT_ID_REGEX.matches(id)

    fun spectrumKey(tmsid: Long): TuneKey? =
        tmsid.takeIf { it > 0L }?.let { TuneKey(PROVIDER_SPECTRUM, it.toString()) }

    fun yttKey(yttId: String?): TuneKey? =
        yttId?.takeIf { YTT_ID_REGEX.matches(it) }?.let { TuneKey(PROVIDER_YTT, it) }

    /**
     * Parse the target channel from an INLINE_TUNE or PREWARM intent's extras.
     * Supports both the new provider-aware extras (provider + provider_ref / ytt_id)
     * and legacy Spectrum-only intents (tmsid).
     */
    fun parseTarget(
        providerExtra: String?,
        providerRefExtra: String?,
        yttIdExtra: String?,
        tmsidExtra: Long,
    ): TuneKey? {
        val normalized = normalizeProvider(providerExtra)
        return when (normalized) {
            PROVIDER_SPECTRUM -> {
                val tms = providerRefExtra?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                    ?: tmsidExtra.takeIf { it > 0L }
                tms?.let { TuneKey(PROVIDER_SPECTRUM, it.toString()) }
            }
            PROVIDER_YTT -> {
                val id = providerRefExtra?.trim()?.takeIf { YTT_ID_REGEX.matches(it) }
                    ?: yttIdExtra?.trim()?.takeIf { YTT_ID_REGEX.matches(it) }
                id?.let { TuneKey(PROVIDER_YTT, it) }
            }
            null -> {
                if (!providerExtra.isNullOrBlank()) return null
                yttIdExtra?.trim()?.takeIf { YTT_ID_REGEX.matches(it) }
                    ?.let { TuneKey(PROVIDER_YTT, it) }
                    ?: tmsidExtra.takeIf { it > 0L }?.let { TuneKey(PROVIDER_SPECTRUM, it.toString()) }
            }
            else -> null
        }
    }

    /**
     * Build the provider-aware surf list from intent extras, falling back to
     * legacy Spectrum-only tmsids when providers/provider_refs are absent.
     */
    fun buildSurfEntries(
        numbers: IntArray?,
        providers: Array<String>?,
        providerRefs: Array<String>?,
        legacyTmsids: LongArray?,
        names: Array<String>?,
    ): List<SurfEntry> {
        if (providers != null && providerRefs != null && providers.isNotEmpty()) {
            val count = minOf(providers.size, providerRefs.size)
            val out = ArrayList<SurfEntry>(count)
            for (i in 0 until count) {
                val p = normalizeProvider(providers[i]) ?: continue
                val r = providerRefs[i].trim()
                val key = TuneKey(p, r)
                if (key.watchUrl() == null) continue
                out.add(
                    SurfEntry(
                        number = numbers?.getOrNull(i) ?: 0,
                        provider = p,
                        ref = r,
                        name = names?.getOrNull(i) ?: "",
                    )
                )
            }
            return out
        }
        if (legacyTmsids != null && legacyTmsids.isNotEmpty()) {
            val out = ArrayList<SurfEntry>(legacyTmsids.size)
            for (i in legacyTmsids.indices) {
                val tms = legacyTmsids[i]
                if (tms <= 0L) continue
                out.add(
                    SurfEntry(
                        number = numbers?.getOrNull(i) ?: 0,
                        provider = PROVIDER_SPECTRUM,
                        ref = tms.toString(),
                        name = names?.getOrNull(i) ?: "",
                    )
                )
            }
            return out
        }
        return emptyList()
    }

    fun findSurfIndex(entries: List<SurfEntry>, key: TuneKey): Int =
        entries.indexOfFirst { it.key == key }

    fun findSurfByNumber(entries: List<SurfEntry>, number: Int): Int =
        entries.indexOfFirst { it.number == number }

    fun stepIndex(currentIndex: Int, delta: Int, size: Int): Int =
        if (size <= 0) 0 else ((currentIndex + delta) % size + size) % size
}
