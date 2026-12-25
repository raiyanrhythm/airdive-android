package com.airdive.agent.overlay

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.LayersClear
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.airdive.agent.model.AgentMode
import com.airdive.agent.model.AgentPhase
import com.airdive.agent.model.AgentUiState
import com.airdive.agent.model.MessageRole

interface HudCallbacks {
    fun onDrag(dx: Float, dy: Float)
    fun onToggleListening()
    fun onSubmitText(text: String)
    fun onStopAgent()
    fun onClearAnnotations()
    fun onToggleMode()
    fun onApproveConfirmation(approved: Boolean)
    fun onOpenMainApp()
    fun onCloseOverlay()
    fun onExpandedChange(expanded: Boolean)
}

@Composable
fun SkydiveHudContent(
    state: AgentUiState,
    expanded: Boolean,
    callbacks: HudCallbacks
) {
    var draftText by remember { mutableStateOf("") }
    val textFocus = remember { FocusRequester() }
    var openKeyboard by remember { mutableStateOf(false) }

    val isBusy = state.phase == AgentPhase.THINKING || state.phase == AgentPhase.ACTING
    val isListening = state.phase == AgentPhase.LISTENING

    val orbColor by animateColorAsState(
        targetValue = when (state.phase) {
            AgentPhase.LISTENING -> Color(0xFF38BDF8)
            AgentPhase.THINKING -> Color(0xFFA78BFA)
            AgentPhase.ACTING -> Color(0xFF34D399)
            AgentPhase.WAITING_CONFIRMATION -> Color(0xFFFBBF24)
            AgentPhase.ERROR -> Color(0xFFF87171)
            AgentPhase.IDLE -> Color(0xFF60A5FA)
        },
        label = "orbColor"
    )

    val infiniteTransition = rememberInfiniteTransition(label = "orbPulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 0.92f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(
            animation = tween(700, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )

    Column(
        modifier = Modifier
            .widthIn(min = 260.dp, max = 360.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(Color(0xEB0B1120))
            .border(
                width = 1.2.dp,
                brush = Brush.linearGradient(
                    listOf(orbColor.copy(alpha = 0.85f), Color(0xFF334155))
                ),
                shape = RoundedCornerShape(24.dp)
            )
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        // Primary draggable Skydive pill bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .pointerInput(Unit) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        callbacks.onDrag(dragAmount.x, dragAmount.y)
                    }
                },
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Animated status orb (tap to toggle expand)
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .scale(if (isListening || isBusy) pulseScale else 1f)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            listOf(orbColor, orbColor.copy(alpha = 0.25f))
                        )
                    )
                    .clickable {
                        callbacks.onExpandedChange(!expanded)
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.AutoAwesome,
                    contentDescription = if (expanded) "Collapse AirDive" else "Expand AirDive",
                    tint = Color.White,
                    modifier = Modifier.size(18.dp)
                )
            }

            Spacer(Modifier.width(8.dp))

            // Live status or partial transcript
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable {
                        callbacks.onExpandedChange(!expanded)
                    }
            ) {
                Text(
                    text = if (state.partialTranscript.isNotBlank()) {
                        "\"${state.partialTranscript}\""
                    } else {
                        state.statusLine
                    },
                    color = Color.White,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    // Questions and errors have to be readable without opening the drawer.
                    maxLines = if (isBusy) 1 else 3,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildString {
                        append(state.mode.shortLabel)
                        if (isBusy && state.currentStep > 0) {
                            append(" · Step ${state.currentStep}/${state.maxSteps}")
                        }
                    },
                    color = Color(0xFF94A3B8),
                    fontSize = 10.5.sp,
                    maxLines = 1
                )
            }

            // Mic button (start / stop voice or barge-in steer!)
            IconButton(
                onClick = { callbacks.onToggleListening() },
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(if (isListening) Color(0xFF0284C7) else Color(0xFF1E293B))
            ) {
                Icon(
                    imageVector = if (isListening) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                    contentDescription = if (isListening) "Finish speaking" else "Speak",
                    tint = Color.White,
                    modifier = Modifier.size(18.dp)
                )
            }

            Spacer(Modifier.width(10.dp))

            // Switch to typing button (Skydive voice <-> text in one session)
            IconButton(
                onClick = {
                    openKeyboard = !expanded
                    callbacks.onExpandedChange(!expanded)
                },
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(if (expanded) Color(0xFF4F46E5) else Color(0xFF1E293B))
            ) {
                Icon(
                    imageVector = Icons.Rounded.Keyboard,
                    contentDescription = "Type",
                    tint = Color.White,
                    modifier = Modifier.size(17.dp)
                )
            }

            // Stop button while active, or Clear Marks when annotations are visible
            if (isBusy || state.phase == AgentPhase.WAITING_CONFIRMATION) {
                Spacer(Modifier.width(10.dp))
                IconButton(
                    onClick = { callbacks.onStopAgent() },
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFDC2626))
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Stop,
                        contentDescription = "Stop",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else if (state.annotations.isNotEmpty()) {
                Spacer(Modifier.width(10.dp))
                IconButton(
                    onClick = { callbacks.onClearAnnotations() },
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF334155))
                ) {
                    Icon(
                        imageVector = Icons.Rounded.LayersClear,
                        contentDescription = "Clear marks",
                        tint = Color.White,
                        modifier = Modifier.size(17.dp)
                    )
                }
            }
        }

        // Inline Sensitive Action Confirmation Banner
        val pending = state.pendingConfirmation
        AnimatedVisibility(visible = pending != null) {
            if (pending != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF2B2108))
                        .border(1.dp, Color(0xFFF59E0B), RoundedCornerShape(14.dp))
                        .padding(10.dp)
                ) {
                    Text(
                        text = "Allow this?",
                        color = Color(0xFFFCD34D),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "${pending.summary} (${pending.reason})",
                        color = Color.White,
                        fontSize = 12.sp,
                        maxLines = 4
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(
                            color = Color(0xFF16A34A),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .clickable { callbacks.onApproveConfirmation(true) }
                        ) {
                            Row(
                                modifier = Modifier.padding(vertical = 12.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.Check, null, tint = Color.White, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Allow", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        Surface(
                            color = Color(0xFFDC2626),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .clickable { callbacks.onApproveConfirmation(false) }
                        ) {
                            Row(
                                modifier = Modifier.padding(vertical = 12.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.Close, null, tint = Color.White, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Skip", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }

        // Expandable text steering & mini-history drawer
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
            ) {
                // Quick controls row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = Color(0xFF1E293B),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.clickable { callbacks.onToggleMode() }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (state.mode == AgentMode.FULL_CONTROL) Icons.Rounded.TouchApp else Icons.Rounded.Visibility,
                                contentDescription = null,
                                tint = Color(0xFF38BDF8),
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = state.mode.shortLabel,
                                color = Color(0xFFE2E8F0),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        IconButton(
                            onClick = { callbacks.onOpenMainApp() },
                            modifier = Modifier.size(40.dp)
                        ) {
                            Icon(Icons.Rounded.OpenInNew, "Open App", tint = Color(0xFF94A3B8), modifier = Modifier.size(16.dp))
                        }
                        IconButton(
                            onClick = {
                                callbacks.onExpandedChange(false)
                                callbacks.onCloseOverlay()
                            },
                            modifier = Modifier.size(40.dp)
                        ) {
                            Icon(Icons.Rounded.Close, "Close Overlay", tint = Color(0xFFF87171), modifier = Modifier.size(16.dp))
                        }
                    }
                }

                // Recent turns
                if (state.messages.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 140.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF0F172A))
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        reverseLayout = true
                    ) {
                        items(state.messages.takeLast(8).reversed(), key = { it.id }) { msg ->
                            val prefix = when (msg.role) {
                                MessageRole.USER -> "You"
                                MessageRole.AGENT -> "AirDive"
                                MessageRole.SYSTEM -> "System"
                            }
                            val prefixColor = when (msg.role) {
                                MessageRole.USER -> Color(0xFF38BDF8)
                                MessageRole.AGENT -> Color(0xFFA78BFA)
                                MessageRole.SYSTEM -> Color(0xFF94A3B8)
                            }
                            Column {
                                Text(
                                    text = "$prefix: ${msg.text}",
                                    color = Color(0xFFE2E8F0),
                                    fontSize = 11.5.sp,
                                    lineHeight = 15.sp
                                )
                                if (!msg.actionSummary.isNullOrBlank()) {
                                    Text(
                                        text = "↳ ${msg.actionSummary}",
                                        color = prefixColor,
                                        fontSize = 10.5.sp
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))

                LaunchedEffect(openKeyboard) {
                    if (openKeyboard) {
                        openKeyboard = false
                        textFocus.requestFocus()
                    }
                }

                // Text / mid-task steering input bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF1E293B))
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        if (draftText.isEmpty()) {
                            Text(
                                text = if (isBusy) "Steer mid-task…" else "Tell AirDive what to do…",
                                color = Color(0xFF64748B),
                                fontSize = 12.5.sp
                            )
                        }
                        BasicTextField(
                            value = draftText,
                            onValueChange = { draftText = it },
                            textStyle = TextStyle(color = Color.White, fontSize = 12.5.sp),
                            cursorBrush = SolidColor(Color(0xFF38BDF8)),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(
                                onSend = {
                                    val clean = draftText.trim()
                                    if (clean.isNotEmpty()) {
                                        callbacks.onSubmitText(clean)
                                        draftText = ""
                                        callbacks.onExpandedChange(false)
                                    }
                                }
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(textFocus)
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF38BDF8))
                            .clickable {
                                val clean = draftText.trim()
                                if (clean.isNotEmpty()) {
                                    callbacks.onSubmitText(clean)
                                    draftText = ""
                                    callbacks.onExpandedChange(false)
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Send,
                            contentDescription = "Send",
                            tint = Color(0xFF0B1120),
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }
        }
    }
}
