package io.github.warleysr.dechainer.activities

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Pattern
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.warleysr.dechainer.R
import io.github.warleysr.dechainer.security.DelayLockManager
import io.github.warleysr.dechainer.security.PatternAuthManager
import io.github.warleysr.dechainer.ui.theme.DechainerCard
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

enum class PatternMode {
    VERIFY,
    CREATE,
    CHANGE,
    DISABLE
}

private enum class PatternStage {
    VERIFY_CURRENT,
    DRAW_NEW,
    CONFIRM_NEW,
    CONFIRM_DISABLE
}

@Composable
fun PatternLockScreen(
    mode: PatternMode,
    onSuccess: () -> Unit,
    onCancel: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var stage by remember(mode) {
        mutableStateOf(
            when (mode) {
                PatternMode.VERIFY -> PatternStage.VERIFY_CURRENT
                PatternMode.CREATE -> PatternStage.DRAW_NEW
                PatternMode.CHANGE -> {
                    if (!PatternAuthManager.isPatternSet(context) ||
                        DelayLockManager.isUnlocked(context, DelayLockManager.KEY_PATTERN_RESET)
                    ) PatternStage.DRAW_NEW
                    else PatternStage.VERIFY_CURRENT
                }
                PatternMode.DISABLE -> {
                    if (!PatternAuthManager.isPatternSet(context) ||
                        DelayLockManager.isUnlocked(context, DelayLockManager.KEY_PATTERN_RESET)
                    ) PatternStage.CONFIRM_DISABLE
                    else PatternStage.VERIFY_CURRENT
                }
            }
        )
    }

    var verifiedCurrentDots by remember(mode) { mutableStateOf<List<Int>?>(null) }
    var firstDrawnDots by remember(mode) { mutableStateOf<List<Int>?>(null) }
    var errorMessage by remember(mode) { mutableStateOf<String?>(null) }
    var isGridError by remember { mutableStateOf(false) }

    var cooldownRemainingMs by remember { mutableLongStateOf(PatternAuthManager.getCooldownRemainingMs(context)) }
    var resetEntry by remember { mutableStateOf(DelayLockManager.getEntry(context, DelayLockManager.KEY_PATTERN_RESET)) }

    LaunchedEffect(Unit) {
        while (true) {
            cooldownRemainingMs = PatternAuthManager.getCooldownRemainingMs(context)
            resetEntry = DelayLockManager.getEntry(context, DelayLockManager.KEY_PATTERN_RESET)
            delay(1.seconds)
        }
    }

    fun flashError(message: String) {
        errorMessage = message
        isGridError = true
        scope.launch {
            delay(650.milliseconds)
            isGridError = false
        }
    }

    val titleText = when (stage) {
        PatternStage.VERIFY_CURRENT -> when (mode) {
            PatternMode.VERIFY -> stringResource(R.string.pattern_verify_title)
            PatternMode.CHANGE -> stringResource(R.string.pattern_verify_current_title)
            PatternMode.DISABLE -> stringResource(R.string.pattern_verify_disable_title)
            PatternMode.CREATE -> stringResource(R.string.pattern_create_title)
        }
        PatternStage.DRAW_NEW -> stringResource(R.string.pattern_create_title)
        PatternStage.CONFIRM_NEW -> stringResource(R.string.pattern_confirm_title)
        PatternStage.CONFIRM_DISABLE -> stringResource(R.string.pattern_disable_confirm_title)
    }

    val subtitleText = when {
        cooldownRemainingMs > 0L && stage == PatternStage.VERIFY_CURRENT -> stringResource(
            R.string.pattern_locked_out,
            DelayLockManager.formatCountdownShort(cooldownRemainingMs)
        )
        stage == PatternStage.VERIFY_CURRENT -> stringResource(R.string.pattern_verify_subtitle)
        stage == PatternStage.DRAW_NEW -> stringResource(R.string.pattern_create_subtitle)
        stage == PatternStage.CONFIRM_NEW -> stringResource(R.string.pattern_confirm_subtitle)
        else -> stringResource(R.string.pattern_disable_confirm_subtitle)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        DechainerCard(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 420.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Pattern,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(34.dp)
                )
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (cooldownRemainingMs > 0L && stage == PatternStage.VERIFY_CURRENT) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    textAlign = TextAlign.Center
                )

                if (stage == PatternStage.CONFIRM_DISABLE) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Button(
                        onClick = {
                            when (PatternAuthManager.disablePattern(context, verifiedCurrentDots)) {
                                PatternAuthManager.ChangeResult.Success -> onSuccess()
                                else -> flashError(context.getString(R.string.pattern_incorrect))
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.pattern_disable_button))
                    }
                } else {
                    val gridEnabled = stage != PatternStage.VERIFY_CURRENT || cooldownRemainingMs <= 0L
                    PatternLockGrid(
                        enabled = gridEnabled,
                        isError = isGridError,
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 280.dp)
                            .aspectRatio(1f),
                        onPatternComplete = { dots ->
                            errorMessage = null
                            if (!PatternAuthManager.isValidPattern(dots)) {
                                flashError(context.getString(R.string.pattern_too_short))
                                return@PatternLockGrid
                            }

                            when (stage) {
                                PatternStage.VERIFY_CURRENT -> {
                                    when (val result = PatternAuthManager.verify(context, dots)) {
                                        PatternAuthManager.VerifyResult.Success -> {
                                            when (mode) {
                                                PatternMode.VERIFY -> onSuccess()
                                                PatternMode.CHANGE -> {
                                                    verifiedCurrentDots = dots
                                                    stage = PatternStage.DRAW_NEW
                                                }
                                                PatternMode.DISABLE -> {
                                                    verifiedCurrentDots = dots
                                                    when (PatternAuthManager.disablePattern(context, dots)) {
                                                        PatternAuthManager.ChangeResult.Success -> onSuccess()
                                                        else -> flashError(context.getString(R.string.pattern_incorrect))
                                                    }
                                                }
                                                PatternMode.CREATE -> onSuccess()
                                            }
                                        }
                                        PatternAuthManager.VerifyResult.NotConfigured -> onSuccess()
                                        is PatternAuthManager.VerifyResult.Failed -> {
                                            cooldownRemainingMs = result.cooldownMs
                                            if (result.cooldownMs > 0L) {
                                                flashError(
                                                    context.getString(
                                                        R.string.pattern_locked_out,
                                                        DelayLockManager.formatCountdownShort(result.cooldownMs)
                                                    )
                                                )
                                            } else {
                                                val left = (PatternAuthManager.MAX_FAILED_ATTEMPTS - result.failedAttempts)
                                                    .coerceAtLeast(1)
                                                flashError(
                                                    context.resources.getQuantityString(
                                                        R.plurals.pattern_incorrect_attempts_left,
                                                        left,
                                                        left
                                                    )
                                                )
                                            }
                                        }
                                        is PatternAuthManager.VerifyResult.LockedOut -> {
                                            cooldownRemainingMs = result.remainingMs
                                            flashError(
                                                context.getString(
                                                    R.string.pattern_locked_out,
                                                    DelayLockManager.formatCountdownShort(result.remainingMs)
                                                )
                                            )
                                        }
                                    }
                                }

                                PatternStage.DRAW_NEW -> {
                                    firstDrawnDots = dots
                                    stage = PatternStage.CONFIRM_NEW
                                }

                                PatternStage.CONFIRM_NEW -> {
                                    if (dots != firstDrawnDots) {
                                        firstDrawnDots = null
                                        stage = PatternStage.DRAW_NEW
                                        flashError(context.getString(R.string.pattern_mismatch))
                                    } else {
                                        val saved = if (mode != PatternMode.CREATE) {
                                            PatternAuthManager.changePattern(
                                                context,
                                                verifiedCurrentDots,
                                                dots
                                            ) == PatternAuthManager.ChangeResult.Success
                                        } else {
                                            PatternAuthManager.setPattern(context, dots)
                                        }
                                        if (saved) onSuccess()
                                        else flashError(context.getString(R.string.pattern_incorrect))
                                    }
                                }

                                PatternStage.CONFIRM_DISABLE -> Unit
                            }
                        }
                    )
                }

                if (errorMessage != null) {
                    Text(
                        text = errorMessage!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                }

                if (stage == PatternStage.VERIFY_CURRENT) {
                    val currentReset = resetEntry
                    when {
                        currentReset == null -> {
                            TextButton(
                                onClick = {
                                    DelayLockManager.queueUnlock(
                                        context = context,
                                        key = DelayLockManager.KEY_PATTERN_RESET,
                                        label = context.getString(R.string.pattern_reset_delay_label)
                                    )
                                    resetEntry = DelayLockManager.getEntry(
                                        context,
                                        DelayLockManager.KEY_PATTERN_RESET
                                    )
                                }
                            ) {
                                Text(stringResource(R.string.pattern_forgot))
                            }
                        }
                        currentReset.status == DelayLockManager.EntryStatus.PENDING -> {
                            Text(
                                text = stringResource(
                                    R.string.pattern_reset_pending,
                                    DelayLockManager.formatDurationDhm(currentReset.countdownRemainingMs)
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.tertiary,
                                textAlign = TextAlign.Center
                            )
                        }
                        else -> {
                            Button(
                                onClick = {
                                    when (mode) {
                                        PatternMode.DISABLE -> {
                                            if (PatternAuthManager.disablePattern(context, null) ==
                                                PatternAuthManager.ChangeResult.Success
                                            ) {
                                                onSuccess()
                                            } else {
                                                resetEntry = DelayLockManager.getEntry(
                                                    context,
                                                    DelayLockManager.KEY_PATTERN_RESET
                                                )
                                                flashError(context.getString(R.string.pattern_incorrect))
                                            }
                                        }
                                        else -> {
                                            verifiedCurrentDots = null
                                            stage = PatternStage.DRAW_NEW
                                            errorMessage = null
                                        }
                                    }
                                }
                            ) {
                                Text(
                                    stringResource(
                                        if (mode == PatternMode.DISABLE) R.string.pattern_disable_button
                                        else R.string.pattern_reset_ready_button
                                    )
                                )
                            }
                        }
                    }
                }

                if (onCancel != null) {
                    TextButton(onClick = onCancel) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }
        }
    }
}

@Composable
fun PatternSettingsScreen() {
    val context = LocalContext.current
    var patternSet by remember { mutableStateOf(PatternAuthManager.isPatternSet(context)) }
    var resetEntry by remember { mutableStateOf(DelayLockManager.getEntry(context, DelayLockManager.KEY_PATTERN_RESET)) }
    var activeMode by remember { mutableStateOf<PatternMode?>(null) }

    fun refresh() {
        patternSet = PatternAuthManager.isPatternSet(context)
        resetEntry = DelayLockManager.getEntry(context, DelayLockManager.KEY_PATTERN_RESET)
    }

    LifecycleResumeEffect(Unit) {
        refresh()
        onPauseOrDispose {}
    }

    LaunchedEffect(Unit) {
        while (true) {
            resetEntry = DelayLockManager.getEntry(context, DelayLockManager.KEY_PATTERN_RESET)
            delay(1.seconds)
        }
    }

    if (activeMode != null) {
        BackHandler { activeMode = null }
        PatternLockScreen(
            mode = activeMode!!,
            onSuccess = {
                activeMode = null
                refresh()
            },
            onCancel = { activeMode = null }
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        DechainerCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (patternSet) Icons.Outlined.Lock else Icons.Outlined.LockOpen,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.pattern_lock_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(
                                if (patternSet) R.string.pattern_status_enabled
                                else R.string.pattern_status_disabled
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.pattern_settings_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (!patternSet) {
                    Button(
                        onClick = { activeMode = PatternMode.CREATE },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.pattern_setup_button))
                    }
                } else {
                    Button(
                        onClick = { activeMode = PatternMode.CHANGE },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.pattern_change_button))
                    }
                    OutlinedButton(
                        onClick = { activeMode = PatternMode.DISABLE },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.pattern_disable_button))
                    }
                }

                resetEntry?.let { entry ->
                    Text(
                        text = if (entry.status == DelayLockManager.EntryStatus.UNLOCKED) {
                            stringResource(
                                R.string.pattern_reset_unlocked_banner,
                                DelayLockManager.formatCountdownShort(entry.windowRemainingMs)
                            )
                        } else {
                            stringResource(
                                R.string.pattern_reset_pending,
                                DelayLockManager.formatDurationDhm(entry.countdownRemainingMs)
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
            }
        }
    }
}

@Composable
fun PatternLockGrid(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isError: Boolean = false,
    onPatternComplete: (List<Int>) -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val selectedDots = remember { mutableStateListOf<Int>() }
    var currentPointer by remember { mutableStateOf<Offset?>(null) }

    val activeColor = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val idleDotColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    val lineColor = activeColor.copy(alpha = 0.72f)
    val ringColor = activeColor.copy(alpha = 0.20f)

    fun dotCenter(index: Int, width: Float, height: Float): Offset {
        val row = index / 3
        val col = index % 3
        val cellW = width / 3f
        val cellH = height / 3f
        return Offset(cellW * (col + 0.5f), cellH * (row + 0.5f))
    }

    fun addDotWithMidpoint(index: Int) {
        if (index in selectedDots) return
        val last = selectedDots.lastOrNull()
        if (last != null) {
            val r1 = last / 3
            val c1 = last % 3
            val r2 = index / 3
            val c2 = index % 3
            if ((r1 + r2) % 2 == 0 && (c1 + c2) % 2 == 0) {
                val mid = ((r1 + r2) / 2) * 3 + ((c1 + c2) / 2)
                if (mid !in selectedDots) {
                    selectedDots.add(mid)
                }
            }
        }
        selectedDots.add(index)
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }

    fun findHitDot(pos: Offset, width: Float, height: Float): Int? {
        val hitRadius = minOf(width, height) / 3f * 0.38f
        for (i in 0..8) {
            val center = dotCenter(i, width, height)
            if (hypot((pos.x - center.x).toDouble(), (pos.y - center.y).toDouble()) <= hitRadius) {
                return i
            }
        }
        return null
    }

    LaunchedEffect(isError) {
        if (isError) {
            delay(650.milliseconds)
            selectedDots.clear()
            currentPointer = null
        }
    }

    Canvas(
        modifier = modifier
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                val w = size.width.toFloat()
                val h = size.height.toFloat()
                detectDragGestures(
                    onDragStart = { offset ->
                        selectedDots.clear()
                        currentPointer = offset
                        findHitDot(offset, w, h)?.let { addDotWithMidpoint(it) }
                    },
                    onDrag = { change, _ ->
                        change.consume()
                        currentPointer = change.position
                        findHitDot(change.position, w, h)?.let { addDotWithMidpoint(it) }
                    },
                    onDragEnd = {
                        currentPointer = null
                        if (selectedDots.isNotEmpty()) {
                            val pattern = selectedDots.toList()
                            selectedDots.clear()
                            onPatternComplete(pattern)
                        }
                    },
                    onDragCancel = {
                        selectedDots.clear()
                        currentPointer = null
                    }
                )
            }
    ) {
        val w = size.width
        val h = size.height
        val cellMin = minOf(w, h) / 3f
        val idleRadius = cellMin * 0.11f
        val activeRadius = cellMin * 0.14f
        val ringRadius = cellMin * 0.30f
        val strokeWidth = cellMin * 0.08f

        if (selectedDots.size >= 2) {
            for (i in 0 until selectedDots.lastIndex) {
                drawLine(
                    color = lineColor,
                    start = dotCenter(selectedDots[i], w, h),
                    end = dotCenter(selectedDots[i + 1], w, h),
                    strokeWidth = strokeWidth,
                    cap = StrokeCap.Round
                )
            }
        }

        val lastDot = selectedDots.lastOrNull()
        val pointer = currentPointer
        if (lastDot != null && pointer != null) {
            drawLine(
                color = lineColor.copy(alpha = 0.55f),
                start = dotCenter(lastDot, w, h),
                end = pointer,
                strokeWidth = strokeWidth,
                cap = StrokeCap.Round
            )
        }

        for (i in 0..8) {
            val center = dotCenter(i, w, h)
            val isSelected = i in selectedDots
            if (isSelected) {
                drawCircle(color = ringColor, radius = ringRadius, center = center)
                drawCircle(color = activeColor, radius = activeRadius, center = center)
            } else {
                drawCircle(color = idleDotColor, radius = idleRadius, center = center)
            }
        }
    }
}
