package com.nutomic.syncthingandroid.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Maps the legacy fixed status colors (text_red/text_blue/...) onto
 * Material 3 color scheme roles so status text follows the app theme.
 */
enum class StatusKind { ERROR, SYNCING, OK, WARNING, PAUSED }

/**
 * Fixed colors for check/validation results that have no MaterialTheme role
 * equivalent (e.g. the custom certificate check rows).
 */
val statusSuccess = Color(0xFF2E7D32)
val statusWarning = Color(0xFFF9A825)

/** Alpha of disabled content (icons, labels) not covered by an MD3 role. */
const val DISABLED_ALPHA = 0.38f

@Composable
fun statusColor(kind: StatusKind): Color = when (kind) {
    StatusKind.ERROR -> MaterialTheme.colorScheme.error
    StatusKind.SYNCING -> MaterialTheme.colorScheme.primary
    StatusKind.OK -> MaterialTheme.colorScheme.tertiary
    StatusKind.WARNING -> MaterialTheme.colorScheme.secondary
    StatusKind.PAUSED -> MaterialTheme.colorScheme.onSurfaceVariant
}

/** Read-only list metadata, visually distinct from clickable chips. */
@Composable
fun StatusLabel(text: String, kind: StatusKind, modifier: Modifier = Modifier) {
    val color = statusColor(kind)
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).background(color, CircleShape))
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = color,
            modifier = Modifier.padding(start = 6.dp),
        )
    }
}
