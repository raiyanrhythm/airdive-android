package com.airdive.agent.accessibility

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

/**
 * Resolves spoken/natural app names (e.g. "WhatsApp", "YouTube", "Settings")
 * to installed Android launchable packages and launches them.
 */
object AppLauncher {

    data class LaunchableApp(
        val label: String,
        val packageName: String
    )

    fun listLaunchableApps(context: Context): List<LaunchableApp> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        return activities.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
            LaunchableApp(label = label.ifEmpty { pkg }, packageName = pkg)
        }.distinctBy { it.packageName }
    }

    private val fillerWords = setOf("the", "app", "application", "open", "launch", "start", "my", "please", "a", "an")

    /** Package parts that say nothing about which app it is ("google" is in dozens of packages). */
    private val genericPackageParts = setOf(
        "com", "org", "net", "android", "google", "app", "apps", "mobile", "client", "main", "free", "in", "co", "io"
    )

    /**
     * Finds the app the user meant, tolerating filler words ("open the camera app"), spacing
     * ("you tube") and small speech-recognition slips ("watsapp"). Returns null rather than guessing.
     */
    fun findBestMatch(apps: List<LaunchableApp>, query: String): LaunchableApp? {
        val exactPackage = query.trim().lowercase()
        apps.firstOrNull { it.packageName.lowercase() == exactPackage }?.let { return it }

        val rawWords = words(query)
        if (rawWords.isEmpty()) return null
        val queryWords = rawWords.filterNot { it in fillerWords }.ifEmpty { rawWords }

        return apps
            .map { it to score(it, queryWords) }
            .filter { it.second > 0 }
            // On equal scores the shorter label is the closer match ("Maps" over "Maps Go Navigation").
            .maxWithOrNull(compareBy({ it.second }, { -it.first.label.length }))
            ?.first
    }

    private fun score(app: LaunchableApp, queryWords: List<String>): Int {
        val labelWords = words(app.label)
        val label = labelWords.joinToString("")
        val wanted = queryWords.joinToString("")
        val packageWords = app.packageName.lowercase().split('.', '_').filterNot { it in genericPackageParts }

        return when {
            label == wanted -> 100
            wanted.length >= 3 && label.startsWith(wanted) -> 90
            queryWords.all { it in labelWords } -> 85
            // "Google Maps" for an app labelled just "Maps": every label word was said,
            // and the extra words come from the package's maker.
            labelWords.isNotEmpty() && labelWords.all { it in queryWords } &&
                (queryWords - labelWords.toSet()).all { app.packageName.lowercase().contains(it) } -> 80
            wanted.length >= 4 && label.contains(wanted) -> 70
            wanted.length >= 4 && wanted in packageWords -> 60
            wanted.length >= 5 && editDistance(label, wanted) <= wanted.length / 5 -> 50
            else -> 0
        }
    }

    private fun words(text: String): List<String> =
        text.lowercase().split(Regex("[^\\p{L}\\p{M}\\p{N}]+")).filter { it.isNotEmpty() }

    private fun editDistance(a: String, b: String): Int {
        var previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val current = IntArray(b.length + 1)
            current[0] = i
            for (j in 1..b.length) {
                val substitution = previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, substitution)
            }
            previous = current
        }
        return previous[b.length]
    }

    fun launch(context: Context, appNameOrPackage: String): Result<String> = runCatching {
        val pm = context.packageManager
        val name = appNameOrPackage.trim()
        require(name.isNotEmpty()) { "No app name given" }

        val direct = if ('.' in name) pm.getLaunchIntentForPackage(name) else null
        val (intent, label) = if (direct != null) {
            direct to name
        } else {
            val match = findBestMatch(listLaunchableApps(context), name)
                ?: throw IllegalArgumentException("App \"$name\" is not installed on this phone")
            val found = pm.getLaunchIntentForPackage(match.packageName)
                ?: throw IllegalStateException("Cannot launch ${match.label}")
            found to match.label
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        context.startActivity(intent)
        "Opened $label"
    }
}
