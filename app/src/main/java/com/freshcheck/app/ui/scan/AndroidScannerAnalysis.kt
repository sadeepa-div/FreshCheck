package com.freshcheck.app.ui.scan

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import com.freshcheck.app.ai.FreshnessClassifier
import com.freshcheck.app.ai.ImagePreprocessor
import com.freshcheck.app.ai.PredictionResult
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

private val preprocessingWorker = Executors.newSingleThreadExecutor { task ->
    Thread(task, "FreshCheck-preprocessing").apply { isDaemon = true }
}

internal val LocalScannerAnalysisFactory = staticCompositionLocalOf<(Context) -> ScannerAnalysisBackend> {
    { AndroidScannerAnalysis(it.applicationContext) }
}

/** Explicit experimental STRETCH policy: training resize parity is not established. */
internal class AndroidScannerAnalysis(context: Context) : ScannerAnalysisBackend {
    private val classifier = FreshnessClassifier(context.applicationContext)
    override fun analyze(image: PreparedScanImage): CompletableFuture<PredictionResult> =
        CompletableFuture.supplyAsync({
            val pixels = (image as? PreparedBitmapImage)?.bitmapOrNull()
            ImagePreprocessor(ImagePreprocessor.ResizePolicy.STRETCH).preprocess(pixels)
        }, preprocessingWorker).thenComposeAsync({ tensor ->
            tensor.fold({ classifier.classify(it) }, {
                CompletableFuture.completedFuture(PredictionResult.Failure(PredictionResult.FailureReason.INVALID_INPUT, it))
            })
        }, preprocessingWorker)
    override fun close() { classifier.close() }
}
