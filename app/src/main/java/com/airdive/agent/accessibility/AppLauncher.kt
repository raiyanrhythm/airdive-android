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

    fun findBestMatch(apps: List<LaunchableApp>, query: String): LaunchableApp? {
        val normalized = query.trim().lowercase()
        if (normalized.isEmpty()) return null

        // 1. Exact package or label match
        apps.firstOrNull {
            it.packageName.lowercase() == normalized || it.label.lowercase() == normalized
        }?.let { return it }

        // 2. Label starts with query
        apps.firstOrNull {
            it.label.lowercase().startsWith(normalized)
        }?.let { return it }

        // 3. Substring match on label or package name
        apps.firstOrNull {
            it.label.lowercase().contains(normalized) || it.packageName.lowercase().contains(normalized)
        }?.let { return it }

        // 4. Token overlap match (e.g. "Google Maps" vs "Maps")
        val tokens = normalized.split(Regex("\\s+")).filter { it.length >= 2 }
        if (tokens.isNotEmpty()) {
            return apps.maxByOrNull { app ->
                val hay = "${app.label.lowercase()} ${app.packageName.lowercase()}"
                tokens.count { hay.contains(it) }
            }?.takeIf { app ->
                val hay = "${app.label.lowercase()} ${app.packageName.lowercase()}"
                tokens.any { hay.contains(it) }
            }
        }
        return null
    }

    fun launch(context: Context, appNameOrPackage: String): Result<String> {
        val pm = context.packageManager

        // Direct package attempt first
        pm.getLaunchIntentForPackage(appNameOrPackage.trim())?.let { direct ->
            direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            context.startActivity(direct)
            return Result.success("Opened $appNameOrPackage")
        }

        val apps = listLaunchableApps(context)
        val match = findBestMatch(apps, appNameOrPackage)
            ?: return Result.failure(IllegalArgumentException("App \"$appNameOrPackage\" not found on device"))

        val launchIntent = pm.getLaunchIntentForPackage(match.packageName)
            ?: return Result.failure(IllegalStateException("Cannot launch ${match.label}"))
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        context.startActivity(launchIntent)
        return Result.success("Opened ${match.label}")
    }
}
