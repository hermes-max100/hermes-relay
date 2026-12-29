package com.hermesandroid.relay.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.hermesandroid.relay.R
import com.hermesandroid.relay.accessibility.ScreenReader
import com.hermesandroid.relay.bridge.ReservedSafetyControlBounds
import com.hermesandroid.relay.ui.theme.appearanceRoundedCornerShape

/**
 * Phase 3 — safety-rails `bridge-safety-rails`
 *
 * Unified confirmation modal rendered inside a [BridgeStatusOverlay]
 * SYSTEM_ALERT_WINDOW ComposeView.
 *
 * Shows the exact requested action + approval mode:
 *  - Tap-only actions (spending, secrets/sign-ins, permanent deletion, trades,
 *    contracts, legal filings, installs, privileged routes): explicit tap
 *    required, voice approval disabled, no "Don't ask again" bypass.
 *  - Everyday owner-ordered actions: allows voice-matched spoken "yes" or tap.
 */
@Composable
fun DestructiveVerbConfirmDialog(
    method: String,
    verb: String,
    fullText: String,
    onAllow: (trustVerb: Boolean) -> Unit,
    onDeny: () -> Unit,
    allowSpokenYes: Boolean = false,
    canRememberTrust: Boolean = verb.isNotBlank(),
) {
    var trustVerb by remember { mutableStateOf(false) }
    val canTrust = canRememberTrust && verb.isNotBlank()
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Card(
            modifier = Modifier
                .widthIn(max = 360.dp)
                .fillMaxWidth(0.92f)
                .padding(horizontal = 16.dp),
            shape = appearanceRoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Warning,
                        contentDescription = null,
                        tint = Color(0xFFFFA726),
                    )
                    Text(
                        text = stringResource(R.string.destructive_confirm_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }

                Text(
                    text = "The Hermes agent is about to ${verbPhrase(method, verb)}.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.surfaceVariant,
                            appearanceRoundedCornerShape(10.dp)
                        )
                        .padding(12.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = labelFor(method),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = fullText.ifBlank { stringResource(R.string.destructive_no_text) },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                Text(
                    text = if (allowSpokenYes) {
                        "Owner voice match confirmed: say \"yes\" to approve once, or tap Allow / Deny."
                    } else {
                        "Explicit tap required. Spoken approval is disabled for this action."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Text(
                    text = stringResource(R.string.destructive_confirm_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (canTrust) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { trustVerb = !trustVerb }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(
                            checked = trustVerb,
                            onCheckedChange = { trustVerb = it },
                        )
                        Text(
                            text = "Don't ask again for \"$verb\"",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        modifier = Modifier.weight(1f),
                        onClick = onDeny,
                    ) {
                        Text(stringResource(R.string.destructive_confirm_deny))
                    }
                    OutlinedButton(
                        modifier = Modifier
                            .weight(1f)
                            .semantics {
                                contentDescription = ReservedSafetyControlBounds.RESERVED_ALLOW_TAG
                            },
                        onClick = { onAllow(trustVerb && canTrust) },
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = Color(0xFFE65100),
                        ),
                    ) {
                        Text(stringResource(R.string.destructive_confirm_allow))
                    }
                }
            }
        }
    }
}

@Composable
private fun labelFor(method: String): String = when (method) {
    "/tap_text" -> stringResource(R.string.destructive_label_tap_text)
    "/type" -> stringResource(R.string.destructive_label_type)
    else -> stringResource(R.string.destructive_label_payload)
}

@Composable
private fun verbPhrase(method: String, verb: String): String {
    val action = when (method) {
        "/tap_text" -> "tap a button containing"
        "/type" -> "type text containing"
        else -> "perform an action with"
    }
    return if (verb.isBlank()) "$action a destructive keyword" else "$action the word \"$verb\""
}

/**
 * Floating status chip with a persistent physical-user STOP control.
 *
 * The STOP pill's screen bounds are published to [ReservedSafetyControlBounds]
 * so model-issued taps/gestures are hard-blocked from interacting with it.
 */
@Composable
fun BridgeStatusOverlayChip(
    unattended: Boolean = false,
    onEmergencyStop: (() -> Unit)? = null,
    onStopBoundsChanged: ((ScreenReader.Bounds) -> Unit)? = null,
) {
    val dotColor = if (unattended) Color(0xFFFFA000) else Color(0xFFE53935)
    val label = if (unattended) stringResource(R.string.destructive_chip_unattended) else stringResource(R.string.destructive_chip_active)
    Box(
        modifier = Modifier
            .onGloballyPositioned { coords ->
                val rect = coords.boundsInWindow()
                onStopBoundsChanged?.invoke(
                    ScreenReader.Bounds(
                        left = rect.left.toInt(),
                        top = rect.top.toInt(),
                        right = rect.right.toInt(),
                        bottom = rect.bottom.toInt(),
                    )
                )
            }
            .background(
                color = Color(0xFF1A1A2E).copy(alpha = 0.90f),
                shape = appearanceRoundedCornerShape(14.dp),
            )
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .height(8.dp)
                    .widthIn(min = 8.dp, max = 8.dp)
                    .background(dotColor, RoundedCornerShape(50))
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                fontWeight = FontWeight.Medium,
            )
            if (onEmergencyStop != null) {
                Box(
                    modifier = Modifier
                        .background(
                            color = Color(0xFFD32F2F),
                            shape = appearanceRoundedCornerShape(8.dp),
                        )
                        .semantics {
                            contentDescription = ReservedSafetyControlBounds.RESERVED_STOP_TAG
                        }
                        .clickable { onEmergencyStop() }
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = "STOP",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFFFFFFFF)
@Composable
private fun BridgeStatusOverlayChipPreview() {
    MaterialTheme {
        Box(modifier = Modifier.padding(24.dp)) {
            BridgeStatusOverlayChip()
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0x99000000)
@Composable
private fun DestructiveVerbConfirmDialogPreview_TapText() {
    MaterialTheme {
        DestructiveVerbConfirmDialog(
            method = "/tap_text",
            verb = "Send",
            fullText = "Send $500 to Alice",
            onAllow = { _ -> },
            onDeny = {},
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0x99000000)
@Composable
private fun DestructiveVerbConfirmDialogPreview_Type() {
    MaterialTheme {
        DestructiveVerbConfirmDialog(
            method = "/type",
            verb = "delete",
            fullText = "delete all messages in #general",
            onAllow = { _ -> },
            onDeny = {},
        )
    }
}
