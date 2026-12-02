package com.freshcheck.app.data.image

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*
import java.util.UUID

class PersistentScanImagePublicationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val authority = "com.freshcheck.test.scanimages"
    private val image = ManagedScanImage("12345678-1234-1234-1234-123456789abc", ScanImageFormat.Jpeg, 8, "a".repeat(64))
    private class Images : ScanImageStore {
        var verified = 0
        var result: ScanImageResult<Unit> = ScanImageResult.Success(Unit)
        var beforeVerify: suspend () -> Unit = {}
        override suspend fun verify(image: ManagedScanImage): ScanImageResult<Unit> {
            verified++; beforeVerify(); return result
        }
        override suspend fun importImage(request: ImageImportRequest): ScanImageResult<ManagedScanImage> = error("No import")
        override suspend fun <T> read(image: ManagedScanImage, block: (InputStream) -> T): ScanImageResult<T> = error("No read")
    }
    private fun registry(files: IdentityRegistryFiles = IdentityRegistryFiles()) =
        ScanImageIdentityRegistry({ temporary.root }, authority, files)
    private fun publisher(images: Images = Images(), records: ScanImageIdentityRegistry = registry()) =
        PersistentScanImagePublication(images, records)
    private fun uri() = "content://$authority/v1/${image.id}"
    private fun record() = File(temporary.root, "${ScanImageIdentityRegistry.DIRECTORY}/${image.id}.identity")
    private fun success(result: ScanImageResult<String>): String {
        assertTrue(result.toString(), result is ScanImageResult.Success)
        return (result as ScanImageResult.Success).value
    }
    private fun failure(result: ScanImageResult<*>, code: ScanImageError) {
        assertTrue(result.toString(), result is ScanImageResult.Failure)
        assertEquals(code, (result as ScanImageResult.Failure).error)
    }

    @Test fun publishesExactMetadataAndRecreatedInstancesResolveWithoutMemoryState() = runBlocking {
        assertEquals(uri(), success(publisher().publish(image)))
        val reopened = publisher().resolve(uri())
        assertEquals(ScanImageReferenceResolution.Managed(image), reopened)
        assertEquals(image, registry().lookup(uri()) {})
    }

    @Test fun duplicatePublicationIsIdempotentWithoutNewRecordsOrStaging() = runBlocking {
        val first = success(publisher().publish(image))
        val before = record().parentFile!!.listFiles()!!.map { it.name }.sorted()
        assertEquals(first, success(publisher().publish(image)))
        assertEquals(before, record().parentFile!!.listFiles()!!.map { it.name }.sorted())
    }

    @Test fun concurrentPublishersConfirmOneImmutableIdentity() = runBlocking {
        val results = List(8) { async(Dispatchers.Default) { publisher().publish(image) } }.awaitAll()
        assertTrue(results.all { success(it) == uri() })
        assertEquals(image, registry().lookup(uri()) {})
    }

    @Test fun conflictingMetadataNeverOverwritesTheCommittedRecord() = runBlocking {
        success(publisher().publish(image))
        val before = record().readBytes()
        failure(publisher().publish(image.copy(byteCount = 9)), ScanImageError.IdentityConflict)
        assertArrayEquals(before, record().readBytes())
        assertEquals(ScanImageReferenceResolution.Managed(image), publisher().resolve(uri()))
    }

    @Test fun unknownAndNonCanonicalReferencesRemainUnresolvedWithoutCreatingStorage() = runBlocking {
        val references = listOf(uri(), "", "file:///${image.id}.jpg", "content://elsewhere/v1/${image.id}",
            uri() + "?x=1", uri() + "#fragment", uri() + "/", uri().replace("/v1/", "/v1/%2e%2e/"),
            uri().replace("content:", "CONTENT:"), uri().replace(image.id, image.id.uppercase()),
            uri().replace("/v1/", "/v1/%31"))
        for (reference in references) assertEquals(reference, ScanImageReferenceResolution.Unresolved, publisher().resolve(reference))
        assertFalse(File(temporary.root, ScanImageIdentityRegistry.DIRECTORY).exists())
    }

    @Test fun guessedCanonicalUriWithoutRegistrationRemainsUnresolvedAfterAnotherPublication() = runBlocking {
        success(publisher().publish(image))
        assertEquals(ScanImageReferenceResolution.Unresolved, publisher().resolve(
            "content://$authority/v1/${UUID.randomUUID()}"))
    }

    @Test fun missingOrChangedBytesBlockPublicationButRetainRegisteredMetadata() = runBlocking {
        val images = Images()
        val owner = publisher(images)
        success(owner.publish(image))
        for (code in listOf(ScanImageError.MissingImage, ScanImageError.IntegrityMismatch)) {
            images.result = ScanImageResult.Failure(code, "Synthetic failure")
            failure(owner.publish(image), code)
            failure(owner.readable(uri()), code)
            assertEquals(ScanImageReferenceResolution.Managed(image), owner.resolve(uri()))
        }
    }

    @Test fun failedVerificationNeverRegistersIdentity() = runBlocking {
        val images = Images().apply { result = ScanImageResult.Failure(ScanImageError.UnsafePath, "Synthetic path failure") }
        failure(publisher(images).publish(image), ScanImageError.UnsafePath)
        assertFalse(record().exists())
    }

    @Test fun malformedIdentityIsRejectedBeforeStoreAccess() = runBlocking {
        val images = Images()
        failure(publisher(images).publish(image.copy(id = "../outside")), ScanImageError.InvalidReference)
        failure(publisher(images).publish(image.copy(sha256 = "unknown")), ScanImageError.InvalidReference)
        assertEquals(0, images.verified)
    }

    @Test fun corruptRecordIsPreservedAndRoomReportsMappingFailureInsteadOfZero() = runBlocking {
        success(publisher().publish(image))
        val damaged = record().readBytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        record().writeBytes(damaged)
        failure(publisher().publish(image), ScanImageError.CorruptIdentity)
        val source = object : ScanImageReferenceSource {
            override suspend fun count(reference: String) = 1L
            override suspend fun snapshot() = listOf(com.freshcheck.app.data.local.dao.ScanImageReferenceCount(uri(), 1))
        }
        val result = RoomScanImageReferences(source, publisher()).inspect(uri())
        assertTrue(result is ScanImageReferenceResult.Failure)
        assertEquals(ScanImageReferenceError.Mapping, (result as ScanImageReferenceResult.Failure).error)
        assertArrayEquals(damaged, record().readBytes())
    }

    @Test fun truncatedAndOversizedRecordsNeverDecodeAsManaged() = runBlocking {
        success(publisher().publish(image))
        for (damaged in listOf(byteArrayOf(1), ByteArray(2049))) {
            record().writeBytes(damaged)
            assertTrue(runCatching { publisher().resolve(uri()) }.exceptionOrNull() is ImageStoreFailure)
        }
    }

    @Test fun recordCopiedUnderAnotherUuidCannotAdoptThatIdentity() = runBlocking {
        success(publisher().publish(image))
        val other = UUID.randomUUID().toString()
        File(record().parentFile, "$other.identity").writeBytes(record().readBytes())
        assertTrue(runCatching { publisher().resolve("content://$authority/v1/$other") }.isFailure)
    }

    @Test fun registryRootRedirectionFailsClosedWithoutOpeningItsTarget() = runBlocking {
        val redirected = File(temporary.root, ScanImageIdentityRegistry.DIRECTORY)
        // A regular file is rejected on every platform, without depending on Windows symlink privileges.
        redirected.writeText("unrelated data")
        failure(publisher().publish(image), ScanImageError.UnsafePath)
        assertEquals("unrelated data", redirected.readText())
    }

    @Test fun permissionErrorsRemainExplicitAndNeverInitializeARecord() = runBlocking {
        val files = object : IdentityRegistryFiles() {
            override fun createPart(root: File): File = throw SecurityException("Synthetic denied access")
        }
        failure(publisher(records = registry(files)).publish(image), ScanImageError.PermissionDenied)
        assertFalse(record().exists())
    }

    @Test fun failedFinalizationPreservesStagingAndCanBeRetriedWithoutInventingRegistration() = runBlocking {
        val files = object : IdentityRegistryFiles() {
            override fun publish(part: File, destination: File, applicationFiles: File) { throw IOException("Synthetic link failure") }
        }
        failure(publisher(records = registry(files)).publish(image), ScanImageError.IdentityUnavailable)
        assertFalse(record().exists())
        assertEquals(ScanImageReferenceResolution.Unresolved, publisher().resolve(uri()))
        val staging = record().parentFile!!.listFiles()!!.associate { it.name to it.readBytes() }
        assertTrue(staging.isNotEmpty())
        success(publisher().publish(image))
        staging.forEach { (name, bytes) -> assertArrayEquals(bytes, File(record().parentFile, name).readBytes()) }
    }

    @Test fun canceledBeforeRegistrationPropagatesWithoutSuccessOrRecord() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val images = Images().apply { beforeVerify = { started.complete(Unit); awaitCancellation() } }
        val job = launch { publisher(images).publish(image); error("Canceled publication returned") }
        started.await()
        job.cancelAndJoin()
        assertFalse(record().exists())
    }

    @Test fun cancellationAfterCommitCanBeReconciledByExactIdempotentRetry() = runBlocking {
        val files = object : IdentityRegistryFiles() {
            override fun publish(part: File, destination: File, applicationFiles: File) {
                super.publish(part, destination, applicationFiles)
                throw CancellationException("Synthetic cancellation after commit")
            }
        }
        try { publisher(records = registry(files)).publish(image); fail("Expected cancellation") }
        catch (_: CancellationException) { }
        assertEquals(ScanImageReferenceResolution.Managed(image), publisher().resolve(uri()))
        assertEquals(uri(), success(publisher().publish(image)))
    }

    @Test fun storageFullIsReportedWithoutRemovingStagedEvidence() = runBlocking {
        val files = object : IdentityRegistryFiles() {
            override fun publish(part: File, destination: File, applicationFiles: File) { throw IOException("Synthetic quota failure") }
        }
        val owner = PersistentScanImagePublication(Images(), registry(files), storageFull = { true })
        failure(owner.publish(image), ScanImageError.InsufficientStorage)
        assertFalse(record().exists())
        assertTrue(record().parentFile!!.listFiles()!!.isNotEmpty())
    }

    @Test fun unreadableCommittedRecordNeverBecomesAnUnresolvedSuccess() = runBlocking {
        success(publisher().publish(image))
        val files = object : IdentityRegistryFiles() {
            override fun input(file: File): InputStream = throw IOException("Synthetic read failure")
        }
        assertTrue(runCatching { publisher(records = registry(files)).resolve(uri()) }.exceptionOrNull() is IOException)
        assertTrue(record().exists())
    }

    @Test fun unsupportedVersionAndTrailingBodyDataAreRejectedEvenWithValidChecksums() = runBlocking {
        success(publisher().publish(image))
        val original = record().readBytes()
        val body = original.copyOfRange(0, original.size - 32)
        val newer = body.copyOf().also { it[7] = 2 }
        for (invalid in listOf(newer, body + byteArrayOf(0))) {
            val encoded = invalid + java.security.MessageDigest.getInstance("SHA-256").digest(invalid)
            record().writeBytes(encoded)
            assertTrue(runCatching { publisher().resolve(uri()) }.isFailure)
            assertArrayEquals(encoded, record().readBytes())
        }
    }

    @Test fun cancellationWhileWritingPreservesPartialEvidenceAndRetryCanPublish() = runBlocking {
        val files = object : IdentityRegistryFiles() {
            override fun output(file: File): FileOutputStream = object : FileOutputStream(file) {
                override fun write(bytes: ByteArray) {
                    super.write(bytes, 0, 2)
                    throw CancellationException("Synthetic interrupted write")
                }
            }
        }
        try { publisher(records = registry(files)).publish(image); fail("Expected cancellation") }
        catch (_: CancellationException) { }
        assertEquals(ScanImageReferenceResolution.Unresolved, publisher().resolve(uri()))
        val part = record().parentFile!!.listFiles()!!.single()
        assertEquals(2L, part.length())
        success(publisher().publish(image))
        assertEquals(2L, part.length())
    }

    @Test fun canceledResolutionDoesNotReturnManagedOrRewriteRecords() = runBlocking {
        success(publisher().publish(image))
        val before = record().readBytes()
        val files = object : IdentityRegistryFiles() {
            override fun input(file: File): InputStream { throw CancellationException("Synthetic canceled read") }
        }
        try { publisher(records = registry(files)).resolve(uri()); fail("Expected cancellation") }
        catch (_: CancellationException) { }
        assertArrayEquals(before, record().readBytes())
    }

    @Test fun separateRegistryWritersAtomicallyConfirmDuplicateMetadataWithoutReplacingRecords() = runBlocking {
        val results = List(6) { async(Dispatchers.IO) { registry().register(image) {} } }.awaitAll()
        assertTrue(results.all { it == uri() })
        assertEquals(image, registry().lookup(uri()) {})
    }

    @Test fun readsAndPublicationResolveFilesDirectoryOnlyOffMainCallerThread() = runBlocking {
        val caller = Thread.currentThread()
        val registry = ScanImageIdentityRegistry({
            assertNotSame(caller, Thread.currentThread())
            temporary.root
        }, authority)
        val publisher = publisher(records = registry)
        success(publisher.publish(image))
        assertEquals(ScanImageReferenceResolution.Managed(image), publisher.resolve(uri()))
    }
}
