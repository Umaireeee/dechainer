package io.github.warleysr.dechainer.screens.common

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.LockPolicyEngine

/**
 * Inline countdown row for an option that is waiting in the Lock & Delay queue.
 * Tapping the row cancels the pending unlock; the state stays in sync with the queue card.
 */
@Composable
fun PendingUnlockInlineRow(
    actionType: String,
    targetKey: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val pendingItems by LockPolicyEngine.pendingItems.collectAsState()

    val item = remember(pendingItems, actionType, targetKey) {
        pendingItems.firstOrNull {
            !it.isRelock && it.actionType == actionType && it.targetKey == targetKey
        }
    } ?: return

    val tick = rememberCountdownTicker(true)
    val remaining = remember(item.id, item.accumulatedMs, item.lastElapsedRealtime, tick) {
        LockPolicyEngine.getRemainingMs(context, item)
    }

    Text(
        text = stringResource(R.string.unlock_inline_badge, countdownText(remaining)),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .fillMaxWidth()
            .clickable { LockPolicyEngine.cancelItem(context, item.id) }
            .padding(horizontal = 16.dp, vertical = 4.dp)
    )
}
