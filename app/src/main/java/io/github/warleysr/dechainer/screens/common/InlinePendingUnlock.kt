package io.github.warleysr.dechainer.screens.common

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.data.LockPolicyEngine
import kotlinx.coroutines.delay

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
    var tick by remember { mutableLongStateOf(0L) }
    var refresh by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000L)
            tick++
        }
    }

    val item = remember(tick, refresh, actionType, targetKey) {
        LockPolicyEngine.getPendingItems(context).firstOrNull {
            !it.isRelock && it.actionType == actionType && it.targetKey == targetKey
        }
    } ?: return
    val remaining = remember(item.id, item.accumulatedMs, item.lastElapsedRealtime, tick, refresh) {
        LockPolicyEngine.getRemainingMs(context, item)
    }

    Text(
        text = stringResource(R.string.unlock_inline_badge, countdownText(remaining)),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .fillMaxWidth()
            .clickable {
                LockPolicyEngine.cancelItem(context, item.id)
                refresh++
            }
            .padding(horizontal = 16.dp, vertical = 4.dp)
    )
}
