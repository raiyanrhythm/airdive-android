package com.airdive.agent.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.airdive.agent.AirDiveApp
import com.airdive.agent.model.AgentMode
import com.airdive.agent.model.AgentSettings
import com.airdive.agent.model.AgentUiState
import com.airdive.agent.model.GeminiPresets
import com.airdive.agent.model.MessageRole
import com.airdive.agent.model.ProviderType
import com.airdive.agent.model.SpeedPreset
import com.airdive.agent.overlay.SkydiveOverlayService
import com.airdive.agent.voice.VoiceLanguages
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AirDiveTheme {
                AirDiveMainScreen()
            }
        }
    }
}

private enum class NavTab(val label: String) {
    HOME("Agent"),
    AI_SETUP("AI & Key"),
    CONTROLS("Safety")
}

@Composable
private fun AirDiveMainScreen() {
    val context = LocalContext.current
    val runtime = AirDiveApp.instance.runtime
    val settingsRepo = AirDiveApp.instance.settingsRepository
    val uiState by runtime.uiState.collectAsState()
    val settings by settingsRepo.settingsFlow.collectAsState(initial = AgentSettings())
    val coroutineScope = rememberCoroutineScope()

    var selectedTab by remember { mutableStateOf(NavTab.HOME) }
    var permissionRefreshKey by remember { mutableIntStateOf(0) }

    // Re-check permissions every time user returns from Android Settings
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissionRefreshKey++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionRefreshKey++
        when {
            !granted -> openAppSettingsIfBlocked(context, Manifest.permission.RECORD_AUDIO)
            // A running HUD was started without microphone access and has to pick it up.
            runtime.uiState.value.isOverlayRunning -> SkydiveOverlayService.start(context)
        }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionRefreshKey++
        if (!granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            openAppSettingsIfBlocked(context, Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val hasOverlay = remember(permissionRefreshKey) { Settings.canDrawOverlays(context) }
    val hasMic = remember(permissionRefreshKey) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    val hasNotif = remember(permissionRefreshKey) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }
    val hasApiKey = settings.hasUsableCredentials

    Scaffold(
        modifier = Modifier.imePadding(),
        containerColor = AirDiveColors.Background,
        bottomBar = {
            NavigationBar(containerColor = AirDiveColors.Surface) {
                NavigationBarItem(
                    selected = selectedTab == NavTab.HOME,
                    onClick = { selectedTab = NavTab.HOME },
                    icon = { Icon(Icons.Rounded.RocketLaunch, contentDescription = null) },
                    label = { Text(NavTab.HOME.label) },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = AirDiveColors.Primary,
                        selectedTextColor = AirDiveColors.Primary,
                        indicatorColor = AirDiveColors.SurfaceVariant
                    )
                )
                NavigationBarItem(
                    selected = selectedTab == NavTab.AI_SETUP,
                    onClick = { selectedTab = NavTab.AI_SETUP },
                    icon = { Icon(Icons.Rounded.Key, contentDescription = null) },
                    label = { Text(NavTab.AI_SETUP.label) },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = AirDiveColors.Primary,
                        selectedTextColor = AirDiveColors.Primary,
                        indicatorColor = AirDiveColors.SurfaceVariant
                    )
                )
                NavigationBarItem(
                    selected = selectedTab == NavTab.CONTROLS,
                    onClick = { selectedTab = NavTab.CONTROLS },
                    icon = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                    label = { Text(NavTab.CONTROLS.label) },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = AirDiveColors.Primary,
                        selectedTextColor = AirDiveColors.Primary,
                        indicatorColor = AirDiveColors.SurfaceVariant
                    )
                )
            }
        }
    ) { padding ->
        when (selectedTab) {
            NavTab.HOME -> HomeTab(
                modifier = Modifier.padding(padding),
                uiState = uiState,
                settings = settings,
                hasApiKey = hasApiKey,
                hasOverlay = hasOverlay,
                hasMic = hasMic,
                hasNotif = hasNotif,
                onOpenApiTab = { selectedTab = NavTab.AI_SETUP },
                onRequestOverlay = {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                    )
                    context.startActivity(intent)
                },
                onOpenAccessibility = {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                },
                onRequestMic = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                onRequestNotif = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                },
                onToggleOverlayService = {
                    if (uiState.isOverlayRunning) {
                        SkydiveOverlayService.stop(context)
                    } else if (hasOverlay) {
                        SkydiveOverlayService.start(context)
                    } else {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}")
                        )
                        context.startActivity(intent)
                    }
                },
                onToggleMode = { runtime.toggleAgentMode() },
                onRunSamplePrompt = { prompt ->
                    if (!uiState.isOverlayRunning && hasOverlay) {
                        SkydiveOverlayService.start(context)
                    }
                    runtime.submitUserInstruction(prompt)
                },
                onClearSession = { runtime.clearSessionHistory() }
            )
            NavTab.AI_SETUP -> AiSetupTab(
                modifier = Modifier.padding(padding),
                settings = settings,
                onSaveSettings = { transform ->
                    coroutineScope.launch { settingsRepo.update(transform) }
                }
            )
            NavTab.CONTROLS -> ControlsTab(
                modifier = Modifier.padding(padding),
                settings = settings,
                onSaveSettings = { transform ->
                    coroutineScope.launch { settingsRepo.update(transform) }
                }
            )
        }
    }
}

/** After two refusals Android no longer shows the question, so the only way left is the settings page. */
private fun openAppSettingsIfBlocked(context: Context, permission: String) {
    val activity = context as? ComponentActivity ?: return
    if (!activity.shouldShowRequestPermissionRationale(permission)) openAppSettings(context)
}

private fun openAppSettings(context: Context) {
    context.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
    )
}

@Composable
private fun HomeTab(
    modifier: Modifier,
    uiState: AgentUiState,
    settings: AgentSettings,
    hasApiKey: Boolean,
    hasOverlay: Boolean,
    hasMic: Boolean,
    hasNotif: Boolean,
    onOpenApiTab: () -> Unit,
    onRequestOverlay: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onRequestMic: () -> Unit,
    onRequestNotif: () -> Unit,
    onToggleOverlayService: () -> Unit,
    onToggleMode: () -> Unit,
    onRunSamplePrompt: (String) -> Unit,
    onClearSession: () -> Unit
) {
    val context = LocalContext.current
    val allReady = hasApiKey && hasOverlay && uiState.isAccessibilityConnected && hasMic

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(
                            Brush.linearGradient(listOf(AirDiveColors.Primary, AirDiveColors.Secondary))
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.AutoAwesome, null, tint = Color.White, modifier = Modifier.size(24.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text("AirDive", color = AirDiveColors.TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "Skydive-style Voice & Screen Agent",
                        color = AirDiveColors.TextSecondary,
                        fontSize = 13.sp
                    )
                }
            }
        }

        // Launch Hero Card
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(
                        Brush.linearGradient(
                            listOf(Color(0xFF0E1B33), Color(0xFF171835))
                        )
                    )
                    .border(
                        1.dp,
                        if (uiState.isOverlayRunning) AirDiveColors.Success else AirDiveColors.Border,
                        RoundedCornerShape(22.dp)
                    )
                    .padding(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (uiState.isOverlayRunning) "Floating HUD Active" else "Launch Floating HUD",
                            color = Color.White,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = if (uiState.isOverlayRunning) {
                                "Switch to any app and tap the floating orb to talk or type."
                            } else {
                                "Floats over all apps to see your screen, tap, type, and highlight."
                            },
                            color = AirDiveColors.TextSecondary,
                            fontSize = 13.sp
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                // Stacked, so both stay readable on narrow phones and with large text.
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        onClick = onToggleOverlayService,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (uiState.isOverlayRunning) AirDiveColors.Danger else AirDiveColors.Primary,
                            contentColor = if (uiState.isOverlayRunning) Color.White else Color(0xFF06131F)
                        )
                    ) {
                        Icon(
                            if (uiState.isOverlayRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                            contentDescription = null
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (uiState.isOverlayRunning) "Stop Floating HUD" else "Start Floating HUD",
                            fontWeight = FontWeight.Bold
                        )
                    }

                    OutlinedButton(
                        onClick = onToggleMode,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(
                            if (settings.mode == AgentMode.FULL_CONTROL) Icons.Rounded.TouchApp else Icons.Rounded.Visibility,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(settings.mode.shortLabel)
                    }
                }

                if (!allReady) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Complete the setup checklist below for full voice + auto-control.",
                        color = AirDiveColors.Warning,
                        fontSize = 12.sp
                    )
                }
            }
        }

        // Setup Checklist Card
        item {
            SectionCard(title = "Setup Checklist") {
                ChecklistRow(
                    title = "AI Key (${settings.activeModel})",
                    subtitle = if (hasApiKey) "Configured & encrypted" else "Get a free Gemini API key in 30s",
                    done = hasApiKey,
                    actionLabel = if (hasApiKey) "Edit" else "Setup",
                    onClick = onOpenApiTab
                )
                ChecklistRow(
                    title = "Draw Over Other Apps",
                    subtitle = "Shows floating voice pill, pointers & highlights",
                    done = hasOverlay,
                    actionLabel = if (hasOverlay) "OK" else "Grant",
                    onClick = onRequestOverlay
                )
                ChecklistRow(
                    title = "Accessibility Screen Control",
                    subtitle = "Lets AirDive see the screen & tap/type/scroll",
                    done = uiState.isAccessibilityConnected,
                    actionLabel = if (uiState.isAccessibilityConnected) "Active" else "Enable",
                    onClick = onOpenAccessibility
                )
                if (!uiState.isAccessibilityConnected && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Text(
                        "Switch grayed out? Tap here, then ⋮ at the top right, then \"Allow restricted settings\", and try again.",
                        color = AirDiveColors.Warning,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .clickable { openAppSettings(context) }
                            .padding(start = 32.dp, top = 6.dp, bottom = 10.dp)
                    )
                }
                ChecklistRow(
                    title = "Microphone Access",
                    subtitle = "For voice commands and mid-task steering",
                    done = hasMic,
                    actionLabel = if (hasMic) "OK" else "Allow",
                    onClick = onRequestMic
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ChecklistRow(
                        title = "Active Overlay Notification",
                        subtitle = "Keeps the floating agent alive in background",
                        done = hasNotif,
                        actionLabel = if (hasNotif) "OK" else "Allow",
                        onClick = onRequestNotif
                    )
                }
            }
        }

        // Quick Try Prompts
        item {
            SectionCard(title = "Try Saying or Tapping") {
                val samples = listOf(
                    "Open YouTube and search lo-fi beats",
                    "Set an alarm for 6:30 tomorrow",
                    "Open Settings and show me Battery usage",
                    "Highlight the main buttons on this screen",
                    "Open Chrome and search weather today"
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(samples) { prompt ->
                        Surface(
                            color = AirDiveColors.SurfaceVariant,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .border(1.dp, AirDiveColors.Border, RoundedCornerShape(14.dp))
                                .clickable { onRunSamplePrompt(prompt) }
                        ) {
                            Text(
                                text = prompt,
                                color = AirDiveColors.TextPrimary,
                                fontSize = 12.5.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                            )
                        }
                    }
                }
            }
        }

        // Session Activity Feed
        item {
            SectionCard(
                title = "Live Session Log",
                trailing = {
                    if (uiState.messages.isNotEmpty()) {
                        IconButton(onClick = onClearSession, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Rounded.DeleteSweep, "Clear", tint = AirDiveColors.TextSecondary)
                        }
                    }
                }
            ) {
                if (uiState.messages.isEmpty()) {
                    Text(
                        "No commands yet. Start the Floating HUD, switch to any app, and speak or type a task.",
                        color = AirDiveColors.TextSecondary,
                        fontSize = 13.sp
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        uiState.messages.takeLast(12).reversed().forEach { msg ->
                            val badgeColor = when (msg.role) {
                                MessageRole.USER -> AirDiveColors.Primary
                                MessageRole.AGENT -> AirDiveColors.Secondary
                                MessageRole.SYSTEM -> AirDiveColors.Warning
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(AirDiveColors.Background)
                                    .padding(10.dp)
                            ) {
                                Text(
                                    text = msg.role.name,
                                    color = badgeColor,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = msg.text,
                                    color = AirDiveColors.TextPrimary,
                                    fontSize = 13.sp
                                )
                                if (!msg.actionSummary.isNullOrBlank()) {
                                    Text(
                                        text = "Actions: ${msg.actionSummary}",
                                        color = AirDiveColors.Success,
                                        fontSize = 11.5.sp
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Text being edited. Follows the stored value until the user types, then keeps what they typed:
 * a slower save finishing in the background must not take characters back out of the field.
 */
@Composable
private fun rememberDraft(stored: String, resetKey: Any? = Unit): MutableState<String> {
    val edited = remember(resetKey) { mutableStateOf<String?>(null) }
    val current = rememberUpdatedState(stored)
    return remember(resetKey) {
        object : MutableState<String> {
            override var value: String
                get() = edited.value ?: current.value
                set(text) {
                    edited.value = text
                }

            override fun component1() = value
            override fun component2(): (String) -> Unit = { value = it }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AiSetupTab(
    modifier: Modifier,
    settings: AgentSettings,
    onSaveSettings: ((AgentSettings) -> AgentSettings) -> Unit
) {
    val context = LocalContext.current
    val llmClient = AirDiveApp.instance.runtime.llmClient
    val scope = rememberCoroutineScope()

    val isGemini = settings.provider == ProviderType.GEMINI
    var apiKeyDraft by rememberDraft(
        stored = if (isGemini) settings.apiKey else settings.openAiApiKey,
        resetKey = settings.provider
    )
    var showKey by remember { mutableStateOf(false) }
    var modelDraft by rememberDraft(settings.modelName)
    var baseUrlDraft by rememberDraft(settings.openAiBaseUrl)
    var openAiModelDraft by rememberDraft(settings.openAiModelName)

    var testing by remember { mutableStateOf(false) }
    var testStatus by remember { mutableStateOf<String?>(null) }
    var testSuccess by remember { mutableStateOf(false) }

    var fetchingModels by remember { mutableStateOf(false) }
    var fetchedModels by remember { mutableStateOf<List<String>>(emptyList()) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Text("AI Provider & Free Key", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }

        // Free Gemini API Guide Card
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xFF0C223A))
                    .border(1.dp, AirDiveColors.Primary.copy(alpha = 0.5f), RoundedCornerShape(18.dp))
                    .padding(14.dp)
            ) {
                Text(
                    "Use Gemini for Free (No Credit Card)",
                    color = AirDiveColors.Primary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "Google AI Studio gives free API access to Gemini 3.5 Flash-Lite (~15 RPM) and Gemini 3.8 Flash (~5 RPM). Note: a Gemini consumer subscription is separate from API keys, so grab a free AI Studio key below!\n\nPrivacy: on the free tier Google may use what you send, including screenshots of your screen, to improve its products. A paid key turns that off.",
                    color = AirDiveColors.TextPrimary,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp
                )
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
                    },
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.OpenInNew, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Open Google AI Studio API Keys")
                }
            }
        }

        // Provider Switch
        item {
            SectionCard(title = "Provider") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ProviderType.entries.forEach { provider ->
                        FilterChip(
                            selected = settings.provider == provider,
                            onClick = { onSaveSettings { it.copy(provider = provider) } },
                            label = {
                                Text(
                                    if (provider == ProviderType.GEMINI) "Google Gemini" else "OpenAI-Compatible",
                                    fontSize = 12.5.sp
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = AirDiveColors.Primary.copy(alpha = 0.2f),
                                selectedLabelColor = AirDiveColors.Primary
                            )
                        )
                    }
                }
            }
        }

        // Credentials & Connection Test
        item {
            SectionCard(title = "API Key & Endpoint") {
                if (settings.provider == ProviderType.OPENAI_COMPATIBLE) {
                    OutlinedTextField(
                        value = baseUrlDraft,
                        onValueChange = {
                            baseUrlDraft = it
                            onSaveSettings { s -> s.copy(openAiBaseUrl = it) }
                        },
                        label = { Text("Base URL (e.g. OpenRouter / Groq / Ollama)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = darkFieldColors()
                    )
                    Spacer(Modifier.height(10.dp))
                }

                OutlinedTextField(
                    value = apiKeyDraft,
                    onValueChange = {
                        apiKeyDraft = it
                        onSaveSettings { s -> if (isGemini) s.copy(apiKey = it) else s.copy(openAiApiKey = it) }
                    },
                    label = {
                        Text(
                            if (settings.provider == ProviderType.GEMINI) "Gemini API Key (AIza…)"
                            else "API Key (leave blank for local Ollama)"
                        )
                    },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showKey = !showKey }) {
                            Icon(
                                if (showKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "Toggle visibility"
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = darkFieldColors()
                )

                Spacer(Modifier.height(10.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            testing = true
                            testStatus = null
                            scope.launch {
                                val latest = settings.copy(
                                    apiKey = if (isGemini) apiKeyDraft.trim() else settings.apiKey,
                                    openAiApiKey = if (isGemini) settings.openAiApiKey else apiKeyDraft.trim(),
                                    modelName = modelDraft.trim(),
                                    openAiBaseUrl = baseUrlDraft.trim(),
                                    openAiModelName = openAiModelDraft.trim()
                                )
                                onSaveSettings { latest }
                                val res = llmClient.testConnection(latest)
                                testing = false
                                testSuccess = res.isSuccess
                                testStatus = res.fold(
                                    onSuccess = { it },
                                    onFailure = { it.message ?: "Connection failed" }
                                )
                            }
                        },
                        enabled = !testing,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        if (testing) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text("Test Connection")
                    }

                    if (settings.provider == ProviderType.GEMINI) {
                        OutlinedButton(
                            onClick = {
                                fetchingModels = true
                                scope.launch {
                                    val res = llmClient.fetchGeminiModels(apiKeyDraft.trim())
                                    fetchingModels = false
                                    res.onSuccess { list ->
                                        fetchedModels = list
                                        testSuccess = true
                                        testStatus = "Found ${list.size} Gemini models on your key."
                                    }.onFailure { err ->
                                        testSuccess = false
                                        testStatus = err.message ?: "Could not fetch models"
                                    }
                                }
                            },
                            enabled = !fetchingModels,
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(if (fetchingModels) "Loading…" else "Fetch Models")
                        }
                    }
                }

                if (!testStatus.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = testStatus!!,
                        color = if (testSuccess) AirDiveColors.Success else AirDiveColors.Danger,
                        fontSize = 12.5.sp
                    )
                }
            }
        }

        // Model Picker
        item {
            SectionCard(title = "Model Selection") {
                if (settings.provider == ProviderType.GEMINI) {
                    OutlinedTextField(
                        value = modelDraft,
                        onValueChange = {
                            modelDraft = it
                            onSaveSettings { s -> s.copy(modelName = it) }
                        },
                        label = { Text("Active Gemini Model ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = darkFieldColors()
                    )

                    Spacer(Modifier.height(10.dp))
                    Text("Recommended 2026 Models", color = AirDiveColors.TextSecondary, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        GeminiPresets.models.forEach { preset ->
                            val selected = modelDraft.trim() == preset.id
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (selected) Color(0xFF102A43) else AirDiveColors.Background)
                                    .border(
                                        1.dp,
                                        if (selected) AirDiveColors.Primary else AirDiveColors.Border,
                                        RoundedCornerShape(12.dp)
                                    )
                                    .clickable {
                                        modelDraft = preset.id
                                        onSaveSettings { s -> s.copy(modelName = preset.id) }
                                    }
                                    .padding(11.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(preset.displayName, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                                    Text(
                                        preset.badge,
                                        color = if (preset.badge.startsWith("FREE")) AirDiveColors.Success else AirDiveColors.Secondary,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Text(preset.id, color = AirDiveColors.Primary, fontSize = 11.5.sp)
                                Text(preset.description, color = AirDiveColors.TextSecondary, fontSize = 11.5.sp)
                            }
                        }
                    }

                    if (fetchedModels.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        Text("Fetched from your API key", color = AirDiveColors.TextSecondary, fontSize = 12.sp)
                        Spacer(Modifier.height(6.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(fetchedModels) { id ->
                                FilterChip(
                                    selected = modelDraft.trim() == id,
                                    onClick = {
                                        modelDraft = id
                                        onSaveSettings { s -> s.copy(modelName = id) }
                                    },
                                    label = { Text(id, fontSize = 11.5.sp) }
                                )
                            }
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = openAiModelDraft,
                        onValueChange = {
                            openAiModelDraft = it
                            onSaveSettings { s -> s.copy(openAiModelName = it) }
                        },
                        label = { Text("Vision Model ID (e.g. google/gemma-3-27b-it:free)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = darkFieldColors()
                    )
                }
            }
        }
    }
}

@Composable
private fun ControlsTab(
    modifier: Modifier,
    settings: AgentSettings,
    onSaveSettings: ((AgentSettings) -> AgentSettings) -> Unit
) {
    var instructionsDraft by rememberDraft(settings.customInstructions)

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Text("Controls & Safety", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }

        item {
            SectionCard(title = "Speed & Free-Tier Pacing") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SpeedPreset.entries.forEach { preset ->
                        val selected = settings.speedPreset == preset
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (selected) Color(0xFF102A43) else AirDiveColors.Background)
                                .border(
                                    1.dp,
                                    if (selected) AirDiveColors.Primary else AirDiveColors.Border,
                                    RoundedCornerShape(12.dp)
                                )
                                .clickable { onSaveSettings { it.copy(speedPreset = preset) } }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                                contentDescription = null,
                                tint = if (selected) AirDiveColors.Primary else AirDiveColors.TextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(preset.label, color = Color.White, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                                Text(
                                    "Up to ${preset.maxCallsPerMinute} AI requests a minute · Image max ${preset.maxImageDimension}px",
                                    color = AirDiveColors.TextSecondary,
                                    fontSize = 11.5.sp
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            SectionCard(title = "Voice Languages") {
                Text(
                    "Pick every language you speak, your main one first. With two or more you can mix them in one sentence. " +
                        if (settings.provider == ProviderType.GEMINI) {
                            "Your recording then goes to Google with your Gemini key, which takes a moment longer and uses some of your quota."
                        } else {
                            "This works best with Gemini as the provider. Otherwise it depends on your phone (Android 14 or newer)."
                        },
                    color = AirDiveColors.TextSecondary,
                    fontSize = 11.5.sp
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(VoiceLanguages.options) { option ->
                        FilterChip(
                            selected = if (option.tag.isEmpty()) settings.voiceLanguages.isEmpty() else option.tag in settings.voiceLanguages,
                            onClick = { onSaveSettings { it.copy(voiceLanguages = VoiceLanguages.toggle(it.voiceLanguages, option.tag)) } },
                            label = { Text(option.label, color = AirDiveColors.TextPrimary, fontSize = 12.5.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = AirDiveColors.Primary.copy(alpha = 0.3f)
                            )
                        )
                    }
                }
            }
        }

        item {
            SectionCard(title = "Voice, Vision & Guardrails") {
                ToggleRow(
                    title = "Confirm Sensitive Actions",
                    subtitle = "Ask before paying, buying, transferring, deleting, uninstalling, or typing passwords",
                    checked = settings.confirmSensitiveActions,
                    onCheckedChange = { v -> onSaveSettings { it.copy(confirmSensitiveActions = v) } }
                )
                ToggleRow(
                    title = "Speak Voice Replies (TTS)",
                    subtitle = "Turn off for silent Skydive-style on-screen text notes only",
                    checked = settings.speakReplies,
                    onCheckedChange = { v -> onSaveSettings { it.copy(speakReplies = v) } }
                )
                ToggleRow(
                    title = "Microphone Start Sound",
                    subtitle = "Turn off to silence the beep when the mic opens. Your media is muted while you speak",
                    checked = settings.micSound,
                    onCheckedChange = { v -> onSaveSettings { it.copy(micSound = v) } }
                )
                ToggleRow(
                    title = "Continuous Hands-Free Listen",
                    subtitle = "After a spoken command the mic opens again by itself. Say stop, or tap the mic, to end it. It also ends after 2 minutes of silence",
                    checked = settings.continuousListen,
                    onCheckedChange = { v -> onSaveSettings { it.copy(continuousListen = v) } }
                )
                ToggleRow(
                    title = "Set-of-Mark Visual Badges",
                    subtitle = "Number interactive elements on screenshots for pixel-accurate taps",
                    checked = settings.useSetOfMark,
                    onCheckedChange = { v -> onSaveSettings { it.copy(useSetOfMark = v) } }
                )

                Spacer(Modifier.height(8.dp))
                Text(
                    "Max steps per turn: ${settings.maxStepsPerTurn}",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
                Slider(
                    value = settings.maxStepsPerTurn.toFloat(),
                    onValueChange = { v -> onSaveSettings { it.copy(maxStepsPerTurn = v.roundToInt()) } },
                    valueRange = 5f..40f,
                    steps = 34,
                    colors = SliderDefaults.colors(
                        thumbColor = AirDiveColors.Primary,
                        activeTrackColor = AirDiveColors.Primary
                    )
                )
            }
        }

        item {
            SectionCard(title = "Custom Instructions") {
                OutlinedTextField(
                    value = instructionsDraft,
                    onValueChange = {
                        instructionsDraft = it
                        onSaveSettings { s -> s.copy(customInstructions = it) }
                    },
                    placeholder = {
                        Text(
                            "e.g. Always ask before sending WhatsApp messages. Keep spoken replies under 10 words.",
                            fontSize = 12.5.sp
                        )
                    },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                    colors = darkFieldColors()
                )
            }
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(AirDiveColors.Surface)
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.Shield, null, tint = AirDiveColors.Success, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(
                    "While a task runs, screenshots go straight from your phone to the AI provider you chose. AirDive has no servers of its own. Free Gemini keys let Google use that data to improve its products, so avoid private screens or use a paid key.",
                    color = AirDiveColors.TextSecondary,
                    fontSize = 12.sp
                )
            }
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(AirDiveColors.Surface)
            .border(1.dp, AirDiveColors.Border, RoundedCornerShape(18.dp))
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            trailing?.invoke()
        }
        Spacer(Modifier.height(10.dp))
        content()
    }
}

@Composable
private fun ChecklistRow(
    title: String,
    subtitle: String,
    done: Boolean,
    actionLabel: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .clickable { onClick() },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (done) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
            contentDescription = null,
            tint = if (done) AirDiveColors.Success else AirDiveColors.Warning,
            modifier = Modifier.size(22.dp)
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = AirDiveColors.TextSecondary, fontSize = 11.5.sp)
        }
        Surface(
            color = if (done) AirDiveColors.Success.copy(alpha = 0.16f) else AirDiveColors.Primary.copy(alpha = 0.18f),
            shape = RoundedCornerShape(10.dp)
        ) {
            Text(
                text = actionLabel,
                color = if (done) AirDiveColors.Success else AirDiveColors.Primary,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = AirDiveColors.TextSecondary, fontSize = 11.5.sp)
        }
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF06131F),
                checkedTrackColor = AirDiveColors.Primary
            )
        )
    }
}

@Composable
private fun darkFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = AirDiveColors.Primary,
    unfocusedBorderColor = AirDiveColors.Border,
    focusedTextColor = Color.White,
    unfocusedTextColor = Color.White,
    focusedLabelColor = AirDiveColors.Primary,
    unfocusedLabelColor = AirDiveColors.TextSecondary
)
