package com.savindu.slate.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.savindu.slate.model.DriveSyncUiState
import com.savindu.slate.model.SyncStatus
import com.savindu.slate.ui.theme.LocalSlatePalette

/**
 * Liquid Glass Sync Status Chip (Synced / Syncing / Offline / Error).
 * Uses `Modifier.liquidGlass(CircleShape)` with an animated rotating sync icon during active sync.
 */
@Composable
fun DriveSyncStatusChip(
    status: SyncStatus,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    testTagName: String = "drive_sync_status_chip"
) {
    val palette = LocalSlatePalette.current
    val (label, dotColor) = when (status) {
        SyncStatus.SYNCING -> stringResource(R.string.sync_status_syncing) to Color(0xFF0EA5E9)
        SyncStatus.OFFLINE -> stringResource(R.string.sync_status_offline) to Color(0xFFF59E0B)
        SyncStatus.ERROR -> stringResource(R.string.sync_status_error) to Color(0xFFF43F5E)
        else -> stringResource(R.string.sync_status_synced) to Color(0xFF10B981)
    }

    val spinTransition = rememberInfiniteTransition(label = "syncSpin")
    val spinDeg by spinTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1100, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "syncSpinAngle"
    )

    GlassPillButton(
        onClick = onClick,
        modifier = modifier.testTag(testTagName)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (status == SyncStatus.SYNCING) {
                SlateVectorIcon(
                    icon = SlateIconType.SYNC_ARROWS,
                    contentDescription = label,
                    size = 16.dp,
                    tint = dotColor,
                    modifier = Modifier.graphicsLayer { rotationZ = spinDeg }
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(8.5.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp
                ),
                color = palette.textPrimary,
                maxLines = 1
            )
        }
    }
}

/**
 * Top-bar Google Drive control on HomeScreen:
 * - When signed out: shows the Liquid Glass "Sync with Google Drive" pill button.
 * - When signed in: shows the Liquid Glass Sync Status Chip (Synced / Syncing / Offline / Error).
 */
@Composable
fun HomeTopBarDriveControl(
    driveState: DriveSyncUiState,
    compactLabel: Boolean,
    onSignInClick: () -> Unit,
    onSyncNowClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalSlatePalette.current
    if (!driveState.isSignedIn) {
        GlassPillButton(
            onClick = onSignInClick,
            modifier = modifier.testTag("home_top_sync_drive_button")
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SlateVectorIcon(
                    icon = SlateIconType.CLOUD_SYNC,
                    contentDescription = null,
                    size = 20.dp,
                    tint = palette.iconTint
                )
                Text(
                    text = if (compactLabel) {
                        stringResource(R.string.sync_with_drive_short)
                    } else {
                        stringResource(R.string.sync_with_drive)
                    },
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp
                    ),
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    } else {
        DriveSyncStatusChip(
            status = driveState.status,
            onClick = onSyncNowClick,
            modifier = modifier,
            testTagName = "home_top_sync_status_chip"
        )
    }
}

/**
 * Google Drive Sync & Scope section inside the Home Settings Liquid Glass panel:
 * - "Sync with Google Drive" button when signed out
 * - Signed-in account email + Sync Status Chip + Sync Now + Sign Out when signed in
 * - "Use drive.file instead so slates appear in my Drive" frosted toggle
 */
@Composable
fun DriveSettingsGlassSection(
    driveState: DriveSyncUiState,
    onSignInClick: () -> Unit,
    onSyncNowClick: () -> Unit,
    onSignOutClick: () -> Unit,
    onToggleDriveFileScope: (Boolean) -> Unit
) {
    val palette = LocalSlatePalette.current

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!driveState.isSignedIn) {
            // Glass "Sync with Google Drive" action pill
            Row(
                modifier = Modifier
                    .testTag("settings_sync_drive_button")
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(CircleShape)
                    .background(palette.glassBubbleActive)
                    .border(1.dp, Color.White.copy(alpha = 0.55f), CircleShape)
                    .clickable(onClick = onSignInClick)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SlateVectorIcon(
                    icon = SlateIconType.CLOUD_SYNC,
                    contentDescription = null,
                    size = 22.dp,
                    tint = palette.iconTint
                )
                Text(
                    text = stringResource(R.string.sync_with_drive),
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    color = palette.textPrimary
                )
            }
        } else {
            // Signed-in Account Card + Sync Status Chip + Sign Out
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(Color.White.copy(alpha = if (palette.isDark) 0.08f else 0.16f))
                    .border(1.dp, Color.White.copy(alpha = 0.42f), RoundedCornerShape(22.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        if (!driveState.displayName.isNullOrBlank()) {
                            Text(
                                text = driveState.displayName,
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = palette.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = driveState.signedInEmail.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("settings_signed_in_email")
                        )
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    DriveSyncStatusChip(
                        status = driveState.status,
                        onClick = onSyncNowClick,
                        testTagName = "settings_sync_status_chip"
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 44.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = if (palette.isDark) 0.08f else 0.18f))
                            .border(1.dp, Color.White.copy(alpha = 0.40f), CircleShape)
                            .clickable(onClick = onSyncNowClick)
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .testTag("settings_sync_now_button"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        SlateVectorIcon(
                            icon = SlateIconType.SYNC_ARROWS,
                            contentDescription = null,
                            size = 18.dp,
                            tint = palette.iconTint
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.sync_now),
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = palette.textPrimary
                        )
                    }

                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 44.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = if (palette.isDark) 0.08f else 0.18f))
                            .border(1.dp, Color.White.copy(alpha = 0.40f), CircleShape)
                            .clickable(onClick = onSignOutClick)
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .testTag("settings_sign_out_button"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        SlateVectorIcon(
                            icon = SlateIconType.LOGOUT,
                            contentDescription = null,
                            size = 18.dp,
                            tint = palette.iconTint
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.sign_out),
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textPrimary
                        )
                    }
                }
            }
        }

        // Toggle: "Use drive.file instead so slates appear in my Drive"
        val isDriveFile = driveState.useDriveFileScope
        val thumbOffset by animateDpAsState(
            targetValue = if (isDriveFile) 20.dp else 2.dp,
            animationSpec = spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMedium),
            label = "driveScopeThumbOffset"
        )

        Row(
            modifier = Modifier
                .testTag("settings_drive_file_scope_toggle")
                .fillMaxWidth()
                .defaultMinSize(minHeight = 56.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(
                    if (isDriveFile) {
                        palette.glassBubbleActive
                    } else {
                        Color.White.copy(alpha = if (palette.isDark) 0.07f else 0.14f)
                    }
                )
                .border(1.dp, Color.White.copy(alpha = 0.42f), RoundedCornerShape(22.dp))
                .clickable { onToggleDriveFileScope(!isDriveFile) }
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SlateVectorIcon(
                icon = SlateIconType.FOLDER,
                contentDescription = null,
                size = 21.dp,
                tint = palette.iconTint
            )

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.drive_file_scope_toggle),
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontWeight = FontWeight.Medium,
                        lineHeight = 18.sp
                    ),
                    color = palette.textPrimary
                )
                Text(
                    text = if (isDriveFile) {
                        stringResource(R.string.drive_file_scope_subtitle_on)
                    } else {
                        stringResource(R.string.drive_file_scope_subtitle_off)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary
                )
            }

            // Custom Liquid Glass Capsule Toggle Switch
            Box(
                modifier = Modifier
                    .size(width = 44.dp, height = 26.dp)
                    .clip(CircleShape)
                    .background(
                        if (isDriveFile) {
                            Color(0xFF0EA5E9).copy(alpha = 0.55f)
                        } else {
                            palette.iconTint.copy(alpha = 0.18f)
                        }
                    )
                    .border(1.dp, Color.White.copy(alpha = 0.50f), CircleShape),
                contentAlignment = Alignment.CenterStart
            ) {
                Box(
                    modifier = Modifier
                        .offset(x = thumbOffset)
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.92f))
                )
            }
        }
    }
}

/**
 * Reusable "Share slate" collaboration section (invite collaborator by email via Drive Permissions API).
 * Requires `drive.file` scope; offers one-tap "Enable Drive & Share" if not yet enabled.
 */
@Composable
fun ShareSlateCollaboratorSection(
    driveState: DriveSyncUiState,
    isSharingCollaborator: Boolean,
    onEnableDriveFileForSharing: () -> Unit,
    onInviteCollaborator: (String) -> Unit,
    focusRequester: FocusRequester? = null
) {
    val palette = LocalSlatePalette.current
    var emailInput by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SlateVectorIcon(
                icon = SlateIconType.USER_PLUS,
                contentDescription = null,
                size = 20.dp,
                tint = palette.iconTint
            )
            Column {
                Text(
                    text = stringResource(R.string.share_slate_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.textPrimary
                )
                Text(
                    text = stringResource(R.string.share_slate_subtitle),
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary
                )
            }
        }

        if (!driveState.isSignedIn || !driveState.useDriveFileScope) {
            Text(
                text = stringResource(R.string.share_requires_drive_file),
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary
            )

            GlassPillButton(
                onClick = onEnableDriveFileForSharing,
                active = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("enable_drive_sharing_button")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SlateVectorIcon(
                        icon = SlateIconType.CLOUD_SYNC,
                        contentDescription = null,
                        size = 19.dp,
                        tint = palette.iconTint
                    )
                    Text(
                        text = stringResource(R.string.enable_drive_sharing),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = palette.textPrimary
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 46.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = if (palette.isDark) 0.10f else 0.22f))
                        .border(1.dp, Color.White.copy(alpha = 0.45f), CircleShape)
                        .padding(horizontal = 15.dp, vertical = 11.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (emailInput.isEmpty()) {
                        Text(
                            text = stringResource(R.string.collaborator_email_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textSecondary.copy(alpha = 0.65f),
                            maxLines = 1
                        )
                    }
                    BasicTextField(
                        value = emailInput,
                        onValueChange = { emailInput = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = palette.textPrimary),
                        cursorBrush = SolidColor(palette.textPrimary),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Email,
                            imeAction = ImeAction.Send
                        ),
                        keyboardActions = KeyboardActions(
                            onSend = {
                                if (emailInput.isNotBlank() && !isSharingCollaborator) {
                                    val target = emailInput
                                    emailInput = ""
                                    onInviteCollaborator(target)
                                }
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (focusRequester != null) {
                                    Modifier.focusRequester(focusRequester)
                                } else {
                                    Modifier
                                }
                            )
                            .testTag("collaborator_email_input")
                    )
                }

                GlassPillButton(
                    onClick = {
                        if (emailInput.isNotBlank() && !isSharingCollaborator) {
                            val target = emailInput
                            emailInput = ""
                            onInviteCollaborator(target)
                        }
                    },
                    active = emailInput.isNotBlank(),
                    enabled = !isSharingCollaborator,
                    modifier = Modifier.testTag("share_collaborator_button")
                ) {
                    Text(
                        text = if (isSharingCollaborator) "…" else stringResource(R.string.share_invite_button),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.textPrimary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp)
                    )
                }
            }
        }
    }
}

/**
 * Full-screen centered Liquid Glass modal for sharing a slate from HomeScreen's card context menu.
 */
@Composable
fun ShareSlateGlassModal(
    slateTitle: String,
    driveState: DriveSyncUiState,
    isSharingCollaborator: Boolean,
    onDismiss: () -> Unit,
    onEnableDriveFileForSharing: () -> Unit,
    onInviteCollaborator: (String) -> Unit
) {
    val palette = LocalSlatePalette.current
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(driveState.isSignedIn, driveState.useDriveFileScope) {
        if (driveState.isSignedIn && driveState.useDriveFileScope) {
            try {
                focusRequester.requestFocus()
            } catch (_: Throwable) {
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.08f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
            .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 290.dp, max = 356.dp)
                .liquidGlass(shape = RoundedCornerShape(32.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = slateTitle,
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                GlassCircleButton(
                    icon = SlateIconType.CLOSE,
                    contentDescription = stringResource(R.string.cancel),
                    onClick = onDismiss,
                    size = 38.dp,
                    iconSize = 18.dp
                )
            }

            ShareSlateCollaboratorSection(
                driveState = driveState,
                isSharingCollaborator = isSharingCollaborator,
                onEnableDriveFileForSharing = onEnableDriveFileForSharing,
                onInviteCollaborator = onInviteCollaborator,
                focusRequester = focusRequester
            )
        }
    }
}
