package io.github.axon07.channelbox.system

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
        return try {
            context.startActivity(intent)
            Result.Launched
        } catch (e: Exception) {
            Result.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    @Suppress("DEPRECATION")
    private fun installed(pm: PackageManager, pkg: String): Boolean = try {
        pm.getPackageInfo(pkg, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }
}
