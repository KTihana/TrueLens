package com.truelens.camera.ui

import android.content.Intent
import android.graphics.RectF
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.truelens.camera.modes.DetectedLiveText
import com.truelens.camera.modes.LiveTranslationEngine
import com.truelens.camera.modes.LiveTranslationState

/**
 * Automatic In-Viewfinder AR Live Translation Overlay:
 * 1) Floats EMA-smoothed translated text pills directly over foreign text bounding boxes on screen.
 * 2) Collapses the top HUD into a sleek 1-line control bar (`SRC → TARGET ▾`, Copy, Expand, Close)
 *    when AR pills are active (avoiding duplicate text clutter!), with an inline 1-tap language picker.
 *    Expands automatically when downloading a language pack, on errors, or when no AR boxes exist.
 */
@Composable
fun BoxScope.LiveTranslationViewfinderOverlay(
    translation: LiveTranslationState,
    targetLanguageCode: String,
    isFrozen: Boolean = false,
    frameWidthDp: Dp,
    frameHeightDp: Dp,
    onSelectTargetLanguage: (String) -> Unit,
    onToggleFreeze: () -> Unit = {},
    onCopyTranslation: (String) -> Unit,
    onOpenFullSheet: () -> Unit,
    onDismiss: () -> Unit
) {
    if (translation.isSameLanguage && !translation.isDownloadingModel && translation.errorMessage == null) {
        return
    }

    var showQuickLangStrip by remember { mutableStateOf(false) }
    val smoothedBoxes = remember { mutableStateMapOf<Int, RectF>() }
    val hasArPills = !translation.isDownloadingModel &&
        translation.errorMessage == null &&
        translation.blocks.isNotEmpty()

    // 1. EMA-Smoothed In-Place AR Translation Pills directly over detected foreign text blocks!
    if (hasArPills) {
        translation.blocks.take(6).forEachIndexed { idx, block ->
            val raw = block.normalizedBox
            val prev = smoothedBoxes[idx]
            val box = if (prev != null &&
                kotlin.math.abs(prev.left - raw.left) < 0.25f &&
                kotlin.math.abs(prev.top - raw.top) < 0.25f
            ) {
                val a = 0.42f
                RectF(
                    prev.left + (raw.left - prev.left) * a,
                    prev.top + (raw.top - prev.top) * a,
                    prev.right + (raw.right - prev.right) * a,
                    prev.bottom + (raw.bottom - prev.bottom) * a
                )
            } else {
                RectF(raw)
            }
            smoothedBoxes[idx] = box

            val xDp = (frameWidthDp * box.left.coerceIn(0.03f, 0.72f))
            val yDp = (frameHeightDp * box.top.coerceIn(0.15f, 0.78f))
            val boxWidthDp = (frameWidthDp * (box.width().coerceIn(0.22f, 0.88f)))
                .coerceAtMost(frameWidthDp - xDp - 10.dp)
                .coerceAtLeast(80.dp)

            Box(
                modifier = Modifier
                    .offset(x = xDp, y = yDp)
                    .widthIn(min = 64.dp, max = boxWidthDp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xE00B0D14))
                    .border(0.8.dp, TrueLensPalette.AccentViolet.copy(alpha = 0.8f), RoundedCornerShape(8.dp))
                    .clickable { onOpenFullSheet() }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    text = block.translatedText,
                    color = Color.White,
                    fontSize = 11.5.sp,
                    lineHeight = 14.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }

    // 2. Compact Non-Redundant Floating Live Translation Control Pill (expands only when needed!)
    Box(
        modifier = Modifier
            .align(Alignment.TopCenter)
            .padding(top = 52.dp, start = 14.dp, end = 14.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xE610121B))
            .border(1.dp, TrueLensPalette.AccentViolet.copy(alpha = 0.75f), RoundedCornerShape(18.dp))
            .clickable { onOpenFullSheet() }
            .padding(horizontal = 12.dp, vertical = if (hasArPills && !showQuickLangStrip) 7.dp else 10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { showQuickLangStrip = !showQuickLangStrip }
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Translate,
                        contentDescription = "Live Translation",
                        tint = TrueLensPalette.AccentViolet,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = "${translation.sourceLanguageLabel} → ${translation.targetLanguageLabel}",
                        color = TrueLensPalette.AccentViolet,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Icon(
                        imageVector = Icons.Default.ExpandMore,
                        contentDescription = "Change Target Language",
                        tint = TrueLensPalette.AccentViolet.copy(alpha = 0.85f),
                        modifier = Modifier.size(14.dp)
                    )
                    if (translation.isDownloadingModel) {
                        CircularProgressIndicator(
                            color = TrueLensPalette.AccentViolet,
                            strokeWidth = 1.6.dp,
                            modifier = Modifier.size(12.dp)
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (!translation.isDownloadingModel && translation.errorMessage == null) {
                        Text(
                            text = if (isFrozen) "Frozen" else "Freeze",
                            color = if (isFrozen) Color.Black else Color.White.copy(alpha = 0.9f),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (isFrozen) Color(0xFFFFD60A) else Color(0x22FFFFFF))
                                .clickable { onToggleFreeze() }
                                .padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                    if (hasArPills) {
                        Text(
                            text = "Full",
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0x22FFFFFF))
                                .clickable { onOpenFullSheet() }
                                .padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                    if (translation.fullTranslatedText.isNotBlank() && !translation.isDownloadingModel) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(Color(0x22FFFFFF))
                                .clickable { onCopyTranslation(translation.fullTranslatedText) },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentCopy,
                                contentDescription = "Copy Translation",
                                tint = Color.White,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(Color(0x22FFFFFF))
                            .clickable { onDismiss() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Dismiss Translation",
                            tint = Color.White.copy(alpha = 0.8f),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }

            // Inline 1-tap Target Language Quick Switcher right on the viewfinder!
            if (showQuickLangStrip) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    LiveTranslationEngine.TARGET_LANGUAGES.forEach { (code, name) ->
                        val selected = code == targetLanguageCode
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) TrueLensPalette.AccentViolet else Color(0x22FFFFFF))
                                .clickable {
                                    onSelectTargetLanguage(code)
                                    showQuickLangStrip = false
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = name,
                                color = if (selected) Color.Black else Color.White.copy(alpha = 0.9f),
                                fontSize = 10.5.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    }
                }
            }

            // Only show full summary text inside the top card when AR pills aren't already displaying it!
            when {
                translation.isDownloadingModel -> {
                    Text(
                        text = "Preparing offline ${translation.sourceLanguageLabel} → ${translation.targetLanguageLabel} translator…",
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 12.sp
                    )
                }
                translation.errorMessage != null -> {
                    Text(
                        text = translation.errorMessage,
                        color = Color(0xFFFFD60A),
                        fontSize = 12.sp
                    )
                }
                !hasArPills && translation.fullTranslatedText.isNotBlank() -> {
                    Text(
                        text = translation.fullTranslatedText,
                        color = Color.White,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * 100% In-App Live Text & Instant On-Device Translation Sheet (NO external browser redirects!).
 * Includes interactive target-language selector, side-by-side translation + original text,
 * copy translation/original, and smart Link / Call / Email actions.
 */
@Composable
fun LiveTextTranslationSheet(
    liveText: DetectedLiveText,
    translation: LiveTranslationState?,
    targetLanguageCode: String,
    autoOverlayEnabled: Boolean,
    onSelectTargetLanguage: (String) -> Unit,
    onToggleAutoOverlay: () -> Unit,
    onCopyText: (label: String, text: String) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xA6000000))
            .pointerInput(Unit) { detectTapGestures { onClose() } },
        contentAlignment = Alignment.BottomCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(16.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Color(0xF512131A))
                .border(0.75.dp, TrueLensPalette.GlassBorder, RoundedCornerShape(24.dp))
                .pointerInput(Unit) { detectTapGestures { } }
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Translate,
                        contentDescription = null,
                        tint = TrueLensPalette.AccentViolet,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (translation != null && !translation.isSameLanguage) {
                            "Live Translate (${translation.sourceLanguageLabel} → ${translation.targetLanguageLabel})"
                        } else {
                            "Live Text & Translate (${liveText.lineCount} lines)"
                        },
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Close",
                    tint = Color.White.copy(alpha = 0.75f),
                    modifier = Modifier
                        .size(22.dp)
                        .clickable { onClose() }
                )
            }

            // Target Language Selector Strip (instant in-app switching!)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "To:",
                    color = TrueLensPalette.MutedGray,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
                LiveTranslationEngine.TARGET_LANGUAGES.forEach { lang ->
                    val selected = lang.code == targetLanguageCode
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) TrueLensPalette.AccentViolet else Color(0x1EFFFFFF))
                            .clickable { onSelectTargetLanguage(lang.code) }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = "${lang.shortCode} · ${lang.displayName}",
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            // In-App Translated Output Box
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF171626))
                    .border(0.75.dp, TrueLensPalette.AccentViolet.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "TRANSLATION (${LiveTranslationEngine.languageDisplayName(targetLanguageCode).uppercase()})",
                        color = TrueLensPalette.AccentViolet,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                    if (translation?.isDownloadingModel == true) {
                        CircularProgressIndicator(
                            color = TrueLensPalette.AccentViolet,
                            strokeWidth = 1.6.dp,
                            modifier = Modifier.size(12.dp)
                        )
                    }
                }
                val trBody = when {
                    translation == null -> "Detecting language & translating…"
                    translation.isDownloadingModel ->
                        "Downloading on-device ${translation.sourceLanguageLabel} → ${translation.targetLanguageLabel} model…"
                    translation.errorMessage != null -> translation.errorMessage
                    translation.fullTranslatedText.isNotBlank() -> translation.fullTranslatedText
                    else -> liveText.fullText
                }
                SelectionContainer {
                    Text(
                        text = trBody,
                        color = Color.White,
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp, max = 120.dp)
                            .verticalScroll(rememberScrollState())
                    )
                }
            }

            // Original Detected Text Box
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF0A0B0F))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.TextFields,
                        contentDescription = null,
                        tint = Color(0xFFFFD60A),
                        modifier = Modifier.size(13.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = if (translation != null) {
                            "ORIGINAL (${LiveTranslationEngine.languageDisplayName(translation.sourceLanguageCode).uppercase()})"
                        } else {
                            "ORIGINAL TEXT"
                        },
                        color = Color(0xFFFFD60A),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                SelectionContainer {
                    Text(
                        text = liveText.fullText,
                        color = Color.White.copy(alpha = 0.82f),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 34.dp, max = 88.dp)
                            .verticalScroll(rememberScrollState())
                    )
                }
            }

            // Action Chips (100% In-App!)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val translatedText = translation?.takeIf {
                    !it.isDownloadingModel && it.fullTranslatedText.isNotBlank()
                }?.fullTranslatedText
                if (translatedText != null) {
                    GlassChip(
                        text = "Copy Translation",
                        accent = TrueLensPalette.AccentViolet,
                        active = true,
                        onClick = {
                            onCopyText("Translation", translatedText)
                            onClose()
                        }
                    )
                }
                GlassChip(
                    text = "Copy Original",
                    accent = Color(0xFFFFD60A),
                    active = translatedText == null,
                    onClick = {
                        onCopyText("Live Text", liveText.fullText)
                        onClose()
                    }
                )
                GlassChip(
                    text = if (autoOverlayEnabled) "Auto Overlay: ON" else "Auto Overlay: OFF",
                    accent = Color.White,
                    active = autoOverlayEnabled,
                    onClick = onToggleAutoOverlay
                )
                if (liveText.firstUrl != null) {
                    GlassChip(
                        text = "Open Link",
                        accent = TrueLensPalette.AccentViolet,
                        active = false,
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(liveText.firstUrl)))
                            }
                            onClose()
                        }
                    )
                }
                if (liveText.firstPhone != null) {
                    GlassChip(
                        text = "Call",
                        accent = Color(0xFF34D399),
                        active = false,
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${liveText.firstPhone}")))
                            }
                            onClose()
                        }
                    )
                }
                if (liveText.firstEmail != null) {
                    GlassChip(
                        text = "Email",
                        accent = Color.White,
                        active = false,
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${liveText.firstEmail}")))
                            }
                            onClose()
                        }
                    )
                }
            }
        }
    }
}
