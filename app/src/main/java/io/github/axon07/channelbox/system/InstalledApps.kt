package io.github.axon07.channelbox.system

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build

/** One TV app for the in-app apps list (cablebox: the stock launcher may be disabled). */
data class TvAppEntry(val label: String, val packageName: String, val icon: Drawable?)

/**
 * The box's own apps list: everything with a Leanback or plain launcher entry, minus ourselves.
 * [visibleEntries] is the pure part (filter + sort), so it has unit tests.
 */
object InstalledApps {

    fun list(context: Context): List<TvAppEntry> {
        val pm = context.packageManager
        // Leanback entries first, so a TV-tuned activity wins when a package has both.
        val intents = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
        )
        val seen = HashSet<String>()
        val all = ArrayList<TvAppEntry>()
        for (intent in intents) {
            for (info in query(pm, intent)) {
                val activity = info.activityInfo ?: continue
                if (!seen.add(activity.packageName)) continue
                val label = info.loadLabel(pm)?.toString()?.ifBlank { null } ?: activity.packageName
                all += TvAppEntry(label, activity.packageName, runCatching { info.loadIcon(pm) }.getOrNull())
            }
        }
        return visibleEntries(all, context.packageName)
    }

    /** Everything but our own package, sorted by name – the rows the apps list shows. */
    fun visibleEntries(all: List<TvAppEntry>, ownPackage: String): List<TvAppEntry> =
        all.filter { it.packageName != ownPackage }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })

    private fun query(pm: PackageManager, intent: Intent) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
}
