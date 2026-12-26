package com.airdive.agent

import com.airdive.agent.accessibility.AppLauncher
import com.airdive.agent.accessibility.AppLauncher.LaunchableApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppLauncherTest {

    private val apps = listOf(
        LaunchableApp("Calendar", "com.google.android.calendar"),
        LaunchableApp("Camera", "com.android.camera2"),
        LaunchableApp("Chrome", "com.android.chrome"),
        LaunchableApp("Drive", "com.google.android.apps.docs"),
        LaunchableApp("Google", "com.google.android.googlequicksearchbox"),
        LaunchableApp("Google Pay", "com.google.android.apps.nbu.paisa.user"),
        LaunchableApp("Maps", "com.google.android.apps.maps"),
        LaunchableApp("Maps Go Navigation", "com.google.android.apps.navlite"),
        LaunchableApp("Messenger", "com.facebook.orca"),
        LaunchableApp("Messages", "com.google.android.apps.messaging"),
        LaunchableApp("WhatsApp", "com.whatsapp"),
        LaunchableApp("YouTube", "com.google.android.youtube"),
        LaunchableApp("YouTube Music", "com.google.android.apps.youtube.music"),
        LaunchableApp("বিকাশ", "com.bKash.customerapp")
    )

    private fun match(query: String) = AppLauncher.findBestMatch(apps, query)?.label

    @Test
    fun understandsHowPeopleSayAppNames() {
        assertEquals("Camera", match("open the camera app"))
        assertEquals("YouTube", match("you tube"))
        assertEquals("YouTube Music", match("youtube music"))
        assertEquals("WhatsApp", match("Whats App"))
        assertEquals("WhatsApp", match("watsapp"))
        assertEquals("Maps", match("Google Maps"))
        assertEquals("Google Pay", match("google pay"))
        assertEquals("Google", match("Google"))
        assertEquals("Messages", match("messages"))
        assertEquals("বিকাশ", match("বিকাশ"))
    }

    @Test
    fun refusesToGuessWhenTheAppIsNotInstalled() {
        listOf("Google Lens", "X", "Spotify", "app", "Uber", "Signal").forEach { assertNull(it, match(it)) }
    }
}
