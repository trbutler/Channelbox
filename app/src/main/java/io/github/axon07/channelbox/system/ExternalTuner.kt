package io.github.axon07.channelbox.system

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import io.github.axon07.channelbox.data.ExternalChannel
import io.github.axon07.channelbox.data.TuneMethod

/** Cablebox fork: hands a channel to the app that tunes it (YouTube TV deep link, Spectrum, MLB…). */
class ExternalTuner(private val context: Context) {

    sealed interface Result {
        data object Launched : Result
        data class NotInstalled(val packages: List<String>) : Result
        data class Failed(val message: String) : Result
    }

    fun launch(method: TuneMethod): Result {
        val spec = ExternalChannel.launchSpec(method)
        val pm = context.packageManager
        val pkg = spec.packages.firstOrNull { installed(pm, it) } ?: return Result.NotInstalled(spec.packages)
        val intent = if (spec.uri != null) {
            Intent(Intent.ACTION_VIEW, Uri.parse(spec.uri)).setPackage(pkg)
        } else {
            pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg) ?: return Result.NotInstalled(listOf(pkg))
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return start(intent)
    }

    /**
     * Opens the first installed of [packages] on a show. [uri] is used when that app resolves it
     * (a search page). Otherwise the app's own search activity, when it publishes one that takes
     * [searchTitle], then the app's launcher. Most TV apps have no search activity; the launcher
     * is the fallback and the row says so.
     */
    fun openApp(packages: List<String>, uri: String?, searchTitle: String?): Result {
        val pm = context.packageManager
        val pkg = packages.firstOrNull { installed(pm, it) } ?: return Result.NotInstalled(packages)
        if (uri != null) {
            val view = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (resolves(pm, view)) return start(view)
        }
        if (!searchTitle.isNullOrBlank()) {
            val search = Intent(Intent.ACTION_SEARCH).setPackage(pkg)
                .putExtra(SearchManager.QUERY, searchTitle)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (resolves(pm, search)) return start(search)
        }
        val launch = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)
            ?: return Result.NotInstalled(listOf(pkg))
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return start(launch)
    }

    /** The Play Store page for [pkg], for a provider that isn't installed. */
    fun openStore(pkg: String): Result {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return start(intent)
    }

    private fun start(intent: Intent): Result = try {
        context.startActivity(intent)
        Result.Launched
    } catch (e: Exception) {
        Result.Failed(e.message ?: e.javaClass.simpleName)
    }

    @Suppress("DEPRECATION")
    private fun resolves(pm: PackageManager, intent: Intent): Boolean =
        pm.resolveActivity(intent, 0) != null

    @Suppress("DEPRECATION")
    private fun installed(pm: PackageManager, pkg: String): Boolean = try {
        pm.getPackageInfo(pkg, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }
}
