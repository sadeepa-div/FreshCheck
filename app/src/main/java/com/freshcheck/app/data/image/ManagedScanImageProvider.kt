package com.freshcheck.app.data.image

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/** Same-UID only, non-exported, no grants, no filesystem paths and no writable operations. */
class ManagedScanImageProvider : ContentProvider() {
    companion object {
        private val writers = Executors.newFixedThreadPool(2)
        private val streams = Semaphore(2)
    }
    override fun onCreate() = true // No startup filesystem access, migrations, import or recovery.
    private fun ownCaller() {
        if (Binder.getCallingUid() != Process.myUid()) throw SecurityException("Private image provider.")
    }
    private fun app() = checkNotNull(context).applicationContext
    private fun metadata(uri: Uri): ManagedScanImage {
        ownCaller()
        try {
            val resolved = runBlocking(Dispatchers.IO) {
                PersistentScanImagePublication.create(app()).resolve(uri.toString())
            }
            return (resolved as? ScanImageReferenceResolution.Managed)?.image
                ?: throw FileNotFoundException("No registered managed image.")
        } catch (failure: FileNotFoundException) { throw failure }
        catch (failure: Exception) { throw FileNotFoundException("Image identity unavailable.").apply { initCause(failure) } }
    }

    override fun getType(uri: Uri): String = metadata(uri).format.mimeType

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val image = metadata(uri)
        require(selection == null && selectionArgs == null && sortOrder == null) { "Query expressions are unsupported." }
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        require(columns.all { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }) { "Unsupported column." }
        return MatrixCursor(columns).apply {
            addRow(columns.map { if (it == OpenableColumns.SIZE) image.byteCount else "${image.id}.${image.format.extension}" })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = openFile(uri, mode, null)

    override fun openFile(uri: Uri, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        ownCaller()
        if (mode != "r") throw FileNotFoundException("Managed images are read-only.")
        signal?.throwIfCanceled()
        val image = try {
            runBlocking(Dispatchers.IO) {
                when (val checked = PersistentScanImagePublication.create(app()).readable(uri.toString())) {
                    is ScanImageResult.Success -> checked.value
                    is ScanImageResult.Failure -> throw FileNotFoundException("Managed image is unavailable or changed.")
                }
            }
        } catch (failure: Exception) {
            signal?.throwIfCanceled()
            throw FileNotFoundException("Managed image could not be opened.").apply { initCause(failure) }
        }
        signal?.throwIfCanceled()
        if (!streams.tryAcquire()) throw FileNotFoundException("Image reader capacity reached; retry later.")
        val pipe = try { ParcelFileDescriptor.createReliablePipe() }
        catch (failure: IOException) { streams.release(); throw failure }
        try {
            signal?.setOnCancelListener {
                runCatching { pipe[1].closeWithError("Managed image read canceled.") }
                runCatching { pipe[0].close() }
            }
            writers.execute {
                val output = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
                try {
                    runBlocking(Dispatchers.IO) {
                        val result = InternalScanImageStore.create(app()).read(image) { input ->
                            val buffer = ByteArray(8192)
                            while (true) {
                                signal?.throwIfCanceled()
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                            }
                        }
                        if (result is ScanImageResult.Failure) throw IOException("Managed image verification failed.")
                    }
                } catch (_: Exception) {
                    runCatching { pipe[1].closeWithError("Managed image read failed.") }
                } finally {
                    runCatching { output.close() }
                    signal?.setOnCancelListener(null)
                    streams.release()
                }
            }
        } catch (failure: Exception) {
            signal?.setOnCancelListener(null)
            pipe.forEach { runCatching { it.close() } }
            streams.release()
            throw FileNotFoundException("Image stream could not start.").apply { initCause(failure) }
        }
        return pipe[0]
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? { ownCaller(); throw UnsupportedOperationException("Read-only provider.") }
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        ownCaller(); throw UnsupportedOperationException("Read-only provider.")
    }
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        ownCaller(); throw UnsupportedOperationException("Read-only provider.")
    }
}
