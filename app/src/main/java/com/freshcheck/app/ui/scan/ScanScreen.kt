package com.freshcheck.app.ui.scan

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.freshcheck.app.ui.components.*
import com.freshcheck.app.ui.result.*

/** Stateless integration surface. Permission content is supplied by the scanner's state owner. */
@Composable
fun ScanScreen(
    mode: ScanMode, onMode: (ScanMode) -> Unit,
    state: ScannerUiState, actions: ScannerActions,
    demoCondition: FreshnessCondition, onDemoCondition: (FreshnessCondition) -> Unit,
    onDemo: () -> Unit,
    permissionContent: @Composable () -> Unit = {},
    preview: @Composable BoxScope.() -> Unit = {}
) {
    val previewUi = scannerPreviewUi(state.previewState)
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
        .safeDrawingPadding().verticalScroll(rememberScrollState())
        .padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Produce scanner", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(actions.onClose) { Text("Close") }
        }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            ScanMode.entries.forEachIndexed { index, item ->
                SegmentedButton(selected = mode == item, onClick = { onMode(item) },
                    enabled = !state.isAnalyzing && !state.capture.isCapturing,
                    shape = SegmentedButtonDefaults.itemShape(index, ScanMode.entries.size)) { Text(item.label) }
            }
        }
        AnimatedContent(mode, label = "Scan mode") { Text(it.explanation, style = MaterialTheme.typography.bodyMedium) }
        permissionContent()
        Box(Modifier.fillMaxWidth().heightIn(min = 300.dp).height(340.dp)
            .clip(RoundedCornerShape(28.dp)).testTag("scanner-preview-frame")
            .background(Color(0xFF10291E), RoundedCornerShape(28.dp)), contentAlignment = Alignment.Center) {
            preview()
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(previewUi.title, Modifier.padding(horizontal = 12.dp), textAlign = TextAlign.Center,
                    color = Color.White, style = MaterialTheme.typography.labelLarge)
                Box(Modifier.size(210.dp)) {
                    if (previewUi.showIllustration) ProduceArt(Modifier.fillMaxSize().padding(24.dp))
                    if (previewUi.loading) CircularProgressIndicator(Modifier.size(40.dp).align(Alignment.Center)
                        .semantics { contentDescription = "Loading camera preview" }, color = Color(0xFF99E2B0))
                    ScanningOverlay(Modifier.fillMaxSize(), animate = !state.isAnalyzing)
                }
                // The detailed feedback below the shutter can be outside a small viewport.
                Text(when {
                    state.capture.isCapturing -> "Capturing photo…"
                    state.capture.hasImage -> "Photo captured · Not analyzed"
                    state.capture.failure != null -> "Photo capture failed · See details below"
                    else -> previewUi.hint
                }, Modifier.padding(horizontal = 12.dp).testTag("scanner-camera-feedback")
                    .semantics { liveRegion = LiveRegionMode.Polite }, textAlign = TextAlign.Center,
                    color = Color(0xFFD9EEDC), style = MaterialTheme.typography.bodyMedium)
            }
        }
        previewUi.message?.let { Text(it, color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium) }
        previewUi.retryLabel?.let { label ->
            OutlinedButton(actions.onRetryPreview, enabled = !state.isAnalyzing) { Text(label) }
        }
        Text("Use even lighting, a plain background and one unobstructed item. Avoid glare and hold steady.",
            style = MaterialTheme.typography.bodyMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(actions.onSelectImage, enabled = !state.isAnalyzing) { Text("Gallery") }
            FilledIconButton(actions.onCapture,
                enabled = state.cameraReady && state.capture.ready && !state.capture.isCapturing && !state.isAnalyzing,
                modifier = Modifier.size(72.dp).testTag("scanner-capture").semantics {
                    contentDescription = if (state.capture.isCapturing) "Capturing photo" else "Capture produce image"
                }, shape = CircleShape) {
                if (state.capture.isCapturing) CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                else Text("●", style = MaterialTheme.typography.headlineLarge)
            }
            OutlinedButton({}, enabled = false) { Text("Flash off") }
        }
        if (state.capture.isCapturing) {
            Text("Capturing photo… Keep the camera steady.")
            TextButton(actions.onCancelCapture) { Text("Cancel capture") }
        }
        if (state.capture.hasImage) {
            Text("Photo captured. Image preparation and analysis are not connected yet.")
            TextButton(actions.onDiscardCapture) { Text("Discard photo") }
        }
        state.capture.failure?.let { Text(it.message, color = MaterialTheme.colorScheme.error) }
        if (state.capture.cleanupPending) Text("A temporary photo could not be removed. Close the scanner and check available storage.",
            color = MaterialTheme.colorScheme.error)
        Text("Gallery selection is not connected yet. Flash is unavailable.",
            style = MaterialTheme.typography.bodySmall)
        state.selectedImageLabel?.let { Text("Selected image: $it") }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Panel {
            Text("DEMO LAB · SAMPLE DATA", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            Text("Choose a presentation state. No image will be captured or analysed.")
            FreshnessCondition.entries.forEach {
                FilterChip(demoCondition == it, { onDemoCondition(it) }, enabled = !state.isAnalyzing,
                    label = { Text(it.label) })
            }
            if (state.isAnalyzing) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("Preparing sample analysis… No AI inference is running.")
            } else ActionButton("Run demo analysis", onDemo, Modifier.fillMaxWidth())
        }
        Text(VisualAssessmentNotice, style = MaterialTheme.typography.bodySmall)
    }
    }
}
