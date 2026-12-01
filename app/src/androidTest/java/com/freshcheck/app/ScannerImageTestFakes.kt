package com.freshcheck.app

import android.net.Uri
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import com.freshcheck.app.ui.scan.*
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/** Deterministic picker results; never opens system UI or obtains an actual URI grant. */
internal class TestGalleryRegistry : ActivityResultRegistry() {
    var launches = 0
    var requestCode = 0
    var input: PickVisualMediaRequest? = null
    var failToLaunch = false
    override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
        options: ActivityOptionsCompat?) {
        launches++; this.requestCode = requestCode
        this.input = input as PickVisualMediaRequest
        if (failToLaunch) throw IllegalStateException("Synthetic picker launch failure")
    }
    fun respond(uri: Uri?) { dispatchResult<Uri?>(requestCode, uri) }
}

/** Real scanner controller with a synthetic decoder/ownership port. No image file is read. */
internal class SyntheticImageBackend(var automatic: Boolean = true) : ImagePreparationBackend {
    data class Work(val input: ImagePreparationInput, val cancelled: AtomicBoolean,
        val completion: (Result<PreparedScanImage>) -> Unit)
    val work = mutableListOf<Work>()
    val outputs = mutableListOf<SyntheticPreparedImage>()
    override fun prepare(input: ImagePreparationInput, cancelled: AtomicBoolean,
        completion: (Result<PreparedScanImage>) -> Unit) {
        work += Work(input, cancelled, completion)
        if (automatic) succeed(work.lastIndex)
    }
    fun succeed(index: Int = work.lastIndex): SyntheticPreparedImage {
        val operation = work[index]
        return SyntheticPreparedImage(operation.input).also {
            outputs += it; operation.completion(Result.success(it))
        }
    }
    fun fail(reason: ImagePreparationError, index: Int = work.lastIndex) {
        work[index].completion(Result.failure(ImagePreparationException(reason)))
    }
}

internal class SyntheticPreparedImage(private val input: ImagePreparationInput) : PreparedScanImage {
    override val info = PreparedImageInfo(input.acquisition, PreparedImageFormat.Png, 80,
        "synthetic-test-digest", 32, 24, 32, 24, 1)
    override val originalFile = (input as? ImagePreparationInput.Camera)?.image?.file ?: File("synthetic-gallery")
    var discarded = false
    override fun discard(): CompletableFuture<Unit> {
        discarded = true
        return (input as? ImagePreparationInput.Camera)?.image?.discard() ?: CompletableFuture.completedFuture(Unit)
    }
}
