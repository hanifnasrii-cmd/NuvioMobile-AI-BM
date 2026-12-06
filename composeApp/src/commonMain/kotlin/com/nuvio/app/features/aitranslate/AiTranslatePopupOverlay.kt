package com.nuvio.app.features.aitranslate

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private val PopupSurface = Color(0xE80D121C)
private val PopupBorder = Color(0x3894A3B8)
private val AccentCyan = Color(0xFF38BDF8)
private val SuccessGreen = Color(0xFF34D399)
private val ErrorRed = Color(0xFFF87171)

/**
 * Real-time smooth animated popup overlay shown inside the Nuvio video player
 * whenever native AI Bahasa Melayu subtitle translation is actively running.
 * Driven strictly by [AiSubtitleTranslatorEngine.popupState] — never a fake progress indicator.
 */
@Composable
internal fun AiTranslatePopupOverlay(
    modifier: Modifier = Modifier,
) {
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            AiSubtitleTranslatorEngine.cancelActive(hidePopup = true)
        }
    }
    val state by AiSubtitleTranslatorEngine.popupState.collectAsState()
    val visible = state !is AiTranslationPopupState.Hidden

    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(
            initialOffsetY = { -it },
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioMediumBouncy,
                stiffness = Spring.StiffnessMediumLow,
            ),
        ) + fadeIn(animationSpec = tween(220)),
        exit = slideOutVertically(
            targetOffsetY = { -it },
            animationSpec = tween(200),
        ) + fadeOut(animationSpec = tween(180)),
        modifier = modifier,
    ) {
        val current = state
        if (current !is AiTranslationPopupState.Hidden) {
            val shape = RoundedCornerShape(16.dp)
            Column(
                modifier = Modifier
                    .widthIn(min = 240.dp, max = 380.dp)
                    .clip(shape)
                    .background(PopupSurface)
                    .border(1.dp, PopupBorder, shape)
                    .clickable { AiSubtitleTranslatorEngine.dismissPopup() }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    when (current) {
                        is AiTranslationPopupState.Downloading,
                        is AiTranslationPopupState.Translating,
                        -> {
                            Box(contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = AccentCyan,
                                    trackColor = Color(0x3338BDF8),
                                )
                            }
                        }

                        is AiTranslationPopupState.Completed -> {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = SuccessGreen,
                                modifier = Modifier.size(18.dp),
                            )
                        }

                        is AiTranslationPopupState.Error -> {
                            Icon(
                                imageVector = Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = ErrorRed,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        val title = when (current) {
                            is AiTranslationPopupState.Downloading ->
                                "Muat turun sari kata (${current.sourceLabel})…"
                            is AiTranslationPopupState.Translating ->
                                if (current.livePreviewActive) {
                                    "Bahasa Melayu aktif · Menyambung ${current.completedChunks}/${current.totalChunks}"
                                } else {
                                    "Menterjemah ke Bahasa Melayu (${current.completedChunks}/${current.totalChunks})…"
                                }
                            is AiTranslationPopupState.Completed ->
                                if (current.fromCache) {
                                    "Bahasa Melayu sedia (Cache)"
                                } else {
                                    "Terjemahan Bahasa Melayu selesai (100%)"
                                }
                            is AiTranslationPopupState.Error ->
                                "Terjemahan AI gagal"
                        }

                        Text(
                            text = title,
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )

                        if (current is AiTranslationPopupState.Error) {
                            Text(
                                text = current.message,
                                color = ErrorRed,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else if (current is AiTranslationPopupState.Translating) {
                            Text(
                                text = if (current.livePreviewActive) {
                                    "Bahagian semasa sudah BM · menyambung baki hingga tamat"
                                } else {
                                    "Menyediakan babak semasa dahulu (${current.sourceLabel})"
                                },
                                color = Color(0xFFB4C2D6),
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = when (current) {
                            is AiTranslationPopupState.Completed -> SuccessGreen
                            is AiTranslationPopupState.Error -> ErrorRed
                            else -> AccentCyan
                        },
                        modifier = Modifier.size(16.dp),
                    )
                }

                if (current is AiTranslationPopupState.Translating && current.totalChunks > 0) {
                    val targetProgress = (current.completedChunks.toFloat() / current.totalChunks.toFloat())
                        .coerceIn(0.05f, 1f)
                    val animatedProgress by animateFloatAsState(
                        targetValue = targetProgress,
                        animationSpec = tween(durationMillis = 320),
                        label = "aiTranslateProgress",
                    )
                    LinearProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(999.dp)),
                        color = AccentCyan,
                        trackColor = Color(0x3394A3B8),
                    )
                }
            }
        }
    }
}
