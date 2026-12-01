package com.freshcheck.app.data.image

import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.io.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real isolated image/journal files, synthetic container bytes, fake Android decode only. */
class ScanImageLeaseManagerTest {
    private lateinit var base: File
    private lateinit var images: InternalScanImageStore
    private val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(), 1, 2, 0xff.toByte(), 0xd9.toByte())
    @Before fun directory() {
        base = Files.createTempDirectory("freshcheck-lease-test-").toFile().canonicalFile
        images = InternalScanImageStore({ base }, ScanImageSource { ByteArrayInputStream(jpeg) },
            ScanImageInspector { _, _, _ -> true })
    }
    @After fun cleanup() { base.deleteRecursively() } // Unique test-owned files only.
    private fun journal(files: LeaseJournalFiles = LeaseJournalFiles()) = ScanImageLeaseJournal({ base }, files)
    private fun manager(files: LeaseJournalFiles = LeaseJournalFiles(), store: ScanImageStore = images,
        token: () -> String = { UUID.randomUUID().toString() }) =
        ScanImageLeaseManager(store, journal(files), newToken = token)
    private suspend fun image() = success(images.importImage(ImageImportRequest("content://isolated/image", "request")))
    private fun snapshot() = File(File(base, ScanImageLeaseJournal.DIRECTORY), ScanImageLeaseJournal.SNAPSHOT)
    private fun root() = snapshot().parentFile!!
    private fun <T> success(result: ScanImageResult<T>): T {
        assertTrue(result.toString(), result is ScanImageResult.Success)
        return (result as ScanImageResult.Success).value
    }
    private fun failure(result: ScanImageResult<*>, code: ScanImageError) {
        assertTrue(result.toString(), result is ScanImageResult.Failure)
        assertEquals(code, (result as ScanImageResult.Failure).error)
    }
    private fun assertNoParts() = assertTrue(root().listFiles().orEmpty().none { it.name.endsWith(".part") })
    private fun owned(image: ManagedScanImage) =
        File(File(base, InternalScanImageStore.DIRECTORY), "${image.id}.${image.format.extension}")

    @Test fun acquirePersistsRequestImageAndUniqueTokenAndInspectionState() = runBlocking {
        val image = image()
        val leases = manager()
        val lease = success(leases.acquire("capture-request", image))
        assertEquals(lease.token, UUID.fromString(lease.token).toString())
        assertEquals("capture-request", lease.requestId)
        assertEquals(image, lease.image)
        assertEquals(ScanImageLeaseRecord(lease, ScanImageLeaseState.Pending), success(leases.inspect(lease.token)))
        assertEquals(listOf(lease), success(leases.pending()))
        assertTrue(snapshot().isFile)
        assertNoParts()
    }

    @Test fun repeatedAcquisitionOfTheSamePairReturnsTheSamePendingLease() = runBlocking {
        val image = image()
        val first = success(manager().acquire("request", image))
        val bytes = snapshot().readBytes()
        assertEquals(first, success(manager().acquire("request", image)))
        assertArrayEquals(bytes, snapshot().readBytes())
        assertEquals(1, success(manager().pending()).size)
    }

    @Test fun multipleRequestsCanOwnTheSameImageWithoutReleasingEachOther() = runBlocking {
        val image = image()
        val first = success(manager().acquire("first", image))
        val second = success(manager().acquire("second", image))
        assertNotEquals(first.token, second.token)
        success(manager().release(first))
        assertEquals(listOf(second), success(manager().pending()))
        success(images.verify(image))
    }

    @Test fun oneRequestCanHaveDistinctImageLeasesForDifferentInputs() = runBlocking {
        val first = success(manager().acquire("request", image()))
        val second = success(manager().acquire("request", image()))
        assertNotEquals(first.token, second.token)
        assertNotEquals(first.image.id, second.image.id)
        assertEquals(2, success(manager().pending()).size)
    }

    @Test fun releaseAndRepeatedReleasePreserveManagedAndOriginalSourceBytes() = runBlocking {
        val source = File(base, "borrowed.jpg").apply { writeBytes(jpeg) }
        val local = InternalScanImageStore({ base }, ScanImageSource { FileInputStream(source) },
            ScanImageInspector { _, _, _ -> true })
        val image = success(local.importImage(ImageImportRequest(source.toURI().toString(), "request")))
        val lease = success(manager(store = local).acquire("request", image))
        success(manager().release(lease))
        val after = snapshot().readBytes()
        success(manager().release(lease))
        assertArrayEquals(after, snapshot().readBytes())
        assertEquals(ScanImageLeaseState.Released, success(manager().inspect(lease.token)).state)
        assertTrue(success(manager().pending()).isEmpty())
        assertArrayEquals(jpeg, success(local.read(image) { it.readBytes() }))
        assertArrayEquals(jpeg, source.readBytes())
    }

    @Test fun completeIdentityMustMatchBeforeAnyRelease() = runBlocking {
        val lease = success(manager().acquire("request", image()))
        val altered = listOf(lease.copy(requestId = "other"),
            lease.copy(image = lease.image.copy(id = UUID.randomUUID().toString())),
            lease.copy(image = lease.image.copy(format = ScanImageFormat.Png)),
            lease.copy(image = lease.image.copy(byteCount = lease.image.byteCount + 1)),
            lease.copy(image = lease.image.copy(sha256 = "0".repeat(64))))
        val before = snapshot().readBytes()
        altered.forEach { failure(manager().release(it), ScanImageError.InvalidLease) }
        failure(manager().release(lease.copy(token = UUID.randomUUID().toString())), ScanImageError.LeaseNotFound)
        assertArrayEquals(before, snapshot().readBytes())
        assertEquals(listOf(lease), success(manager().pending()))
    }

    @Test fun anOldReleasedTokenCannotReleaseANewAcquisitionOfTheSamePair() = runBlocking {
        val image = image()
        val first = success(manager().acquire("request", image))
        success(manager().release(first))
        val next = success(manager().acquire("request", image))
        assertNotEquals(first.token, next.token)
        success(manager().release(first))
        assertEquals(listOf(next), success(manager().pending()))
    }

    @Test fun invalidAndDemoRequestsAreRejectedWithoutCreatingAJournal() = runBlocking {
        val image = image()
        for (request in listOf("", "demo-request", "DEMO-request", "../request", "a".repeat(129))) {
            failure(manager().acquire(request, image), ScanImageError.InvalidRequest)
        }
        assertFalse(root().exists())
    }

    @Test fun invalidAndDemoReferencesAreRejectedEvenByAnAlternateVerificationPort() = runBlocking {
        val image = image()
        val invalid = listOf(image.copy(id = "demo-image"), image.copy(id = "../outside"),
            image.copy(sha256 = "bad"), image.copy(byteCount = 0))
        var verified = false
        val alternate = object : ScanImageStore by images {
            override suspend fun verify(image: ManagedScanImage): ScanImageResult<Unit> {
                verified = true
                return ScanImageResult.Success(Unit)
            }
        }
        invalid.forEach { failure(manager(store = alternate).acquire("request", it), ScanImageError.InvalidReference) }
        assertFalse(verified)
        assertFalse(root().exists())
    }

    @Test fun invalidReleaseAndInspectionTokensNeverBecomeFilesystemPaths() = runBlocking {
        val lease = success(manager().acquire("request", image()))
        val before = snapshot().readBytes()
        for (token in listOf("../outside", "%2e%2e", "demo-lease", "", lease.token + "/x")) {
            failure(manager().inspect(token), ScanImageError.InvalidLease)
            failure(manager().release(lease.copy(token = token)), ScanImageError.InvalidLease)
        }
        assertArrayEquals(before, snapshot().readBytes())
    }

    @Test fun anUninitializedJournalIsUnavailableRatherThanAnEmptyOwnershipList() = runBlocking {
        failure(manager().pending(), ScanImageError.JournalUnavailable)
        failure(manager().inspect(UUID.randomUUID().toString()), ScanImageError.JournalUnavailable)
        assertFalse(root().exists())
    }

    @Test fun validUnknownTokenIsNotReportedAsReleased() = runBlocking {
        val lease = success(manager().acquire("request", image()))
        val token = UUID.randomUUID().toString()
        failure(manager().inspect(token), ScanImageError.LeaseNotFound)
        failure(manager().release(lease.copy(token = token)), ScanImageError.LeaseNotFound)
        assertEquals(listOf(lease), success(manager().pending()))
    }

    @Test fun acquisitionRejectsMissingCorruptAndForeignImagesBeforePersistingOwnership() = runBlocking {
        val image = image()
        val file = owned(image)
        val original = file.readBytes()
        file.writeBytes(original.copyOf().apply { this[4] = 42 })
        failure(manager().acquire("corrupt", image), ScanImageError.IntegrityMismatch)
        file.delete()
        failure(manager().acquire("missing", image), ScanImageError.MissingImage)
        failure(manager().acquire("foreign", image.copy(id = UUID.randomUUID().toString())), ScanImageError.MissingImage)
        assertFalse(root().exists())
    }

    @Test fun releaseFailsConservativelyForAMissingImageAndInspectionDoesNotHideOwnership() = runBlocking {
        val image = image()
        val lease = success(manager().acquire("request", image))
        owned(image).delete() // Only this test's generated file.
        failure(manager().release(lease), ScanImageError.MissingImage)
        assertEquals(listOf(lease), success(manager().pending()))
        assertEquals(ScanImageLeaseState.Pending, success(manager().inspect(lease.token)).state)
        owned(image).writeBytes(jpeg)
        success(manager().release(lease))
        owned(image).delete()
        success(manager().release(lease)) // Exact persisted tombstone is sufficient for retry acknowledgement.
    }

    @Test fun newManagerInstancesReloadPendingAndReleasedIdentities() = runBlocking {
        val image = image()
        val first = success(manager().acquire("first", image))
        val second = success(manager().acquire("second", image))
        success(manager().release(first))
        val restarted = manager()
        assertEquals(listOf(second), success(restarted.pending()))
        assertEquals(ScanImageLeaseState.Released, success(restarted.inspect(first.token)).state)
        assertEquals(second, success(restarted.acquire("second", image)))
    }

    @Test fun concurrentManagersDeduplicateTheSamePair() = runBlocking {
        val image = image()
        val leases = List(24) { async(Dispatchers.Default) { success(manager().acquire("request", image)) } }.awaitAll()
        assertEquals(1, leases.map { it.token }.distinct().size)
        assertEquals(1, success(manager().pending()).size)
    }

    @Test fun concurrentManagersDoNotLoseDifferentAcquisitions() = runBlocking {
        val image = image()
        val leases = List(24) { index ->
            async(Dispatchers.Default) { success(manager().acquire("request-$index", image)) }
        }.awaitAll()
        assertEquals(24, leases.map { it.token }.distinct().size)
        assertEquals(leases.toSet(), success(manager().pending()).toSet())
    }

    @Test fun concurrentRepeatedReleaseIsIdempotentAcrossManagers() = runBlocking {
        val lease = success(manager().acquire("request", image()))
        List(16) { async(Dispatchers.Default) { success(manager().release(lease)) } }.awaitAll()
        assertTrue(success(manager().pending()).isEmpty())
        success(images.verify(lease.image))
    }

    @Test fun concurrentAcquireAndReleaseHaveALinearizableResult() = runBlocking {
        val image = image()
        val old = success(manager().acquire("request", image))
        val acquire = async(Dispatchers.Default) { success(manager().acquire("request", image)) }
        val release = async(Dispatchers.Default) { success(manager().release(old)) }
        val result = acquire.await()
        release.await()
        val pending = success(manager().pending())
        assertEquals(if (result.token == old.token) emptyList<PendingScanImageLease>() else listOf(result), pending)
    }

    @Test fun partialWriteFailureRetainsThePreviousSnapshotAndAllowsRetry() = runBlocking {
        val image = image()
        val first = success(manager().acquire("first", image))
        val before = snapshot().readBytes()
        val fault = object : LeaseJournalFiles() {
            override fun output(file: File): FileOutputStream = object : FileOutputStream(file) {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    super.write(b, off, minOf(10, len))
                    throw IOException("injected interrupted journal write")
                }
            }
        }
        failure(manager(fault).acquire("second", image), ScanImageError.JournalUnavailable)
        assertArrayEquals(before, snapshot().readBytes())
        assertEquals(listOf(first), success(manager().pending()))
        assertNoParts()
        success(manager().acquire("second", image))
        Unit
    }

    @Test fun failedAtomicReplacementNeverFallsBackToOverwritingTheOldSnapshot() = runBlocking {
        val image = image()
        success(manager().acquire("first", image))
        val before = snapshot().readBytes()
        val fault = object : LeaseJournalFiles() {
            override fun replaceSnapshot(part: File, destination: File) { throw IOException("no atomic move") }
        }
        failure(manager(fault).acquire("second", image), ScanImageError.JournalUnavailable)
        assertArrayEquals(before, snapshot().readBytes())
        assertNoParts()
    }

    @Test fun interruptedInitializationDoesNotPublishAPartialJournal() = runBlocking {
        val image = image()
        val fault = object : LeaseJournalFiles() {
            override fun publishDirectory(stage: File, root: File) { throw IOException("init publish failure") }
        }
        failure(manager(fault).acquire("request", image), ScanImageError.JournalUnavailable)
        assertFalse(root().exists())
        assertTrue(base.listFiles().orEmpty().none { it.name.startsWith(".scan-image-leases-init-") })
        success(manager().acquire("request", image))
        Unit
    }

    @Test fun cancellationDuringAWritePropagatesAndPreservesPriorOwnership() = runBlocking {
        val image = image()
        val first = success(manager().acquire("first", image))
        val before = snapshot().readBytes()
        val started = CountDownLatch(1)
        val fault = object : LeaseJournalFiles() {
            override fun output(file: File): FileOutputStream = object : FileOutputStream(file) {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    super.write(b, off, minOf(10, len))
                    started.countDown()
                    try { CountDownLatch(1).await() } catch (_: InterruptedException) { throw InterruptedIOException("cancelled") }
                }
            }
        }
        val task = async(Dispatchers.Default) { manager(fault).acquire("second", image) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        task.cancel()
        try { task.await(); fail("Cancellation must propagate") } catch (_: CancellationException) { }
        task.join()
        assertArrayEquals(before, snapshot().readBytes())
        assertEquals(listOf(first), success(manager().pending()))
        assertNoParts()
    }

    @Test fun cancellationWhileWaitingForTheSharedMutexCannotWriteALease() = runBlocking {
        val image = image()
        val entered = CompletableDeferred<Unit>()
        val unblock = CompletableDeferred<Unit>()
        val slow = object : ScanImageStore by images {
            override suspend fun verify(image: ManagedScanImage): ScanImageResult<Unit> {
                entered.complete(Unit)
                unblock.await()
                return images.verify(image)
            }
        }
        val first = async(Dispatchers.Default) { manager(store = slow).acquire("first", image) }
        entered.await()
        val waiting = async(Dispatchers.Default) { manager().acquire("second", image) }
        waiting.cancelAndJoin()
        unblock.complete(Unit)
        val lease = success(first.await())
        assertEquals(listOf(lease), success(manager().pending()))
    }

    @Test fun corruptedTruncatedAndEmptySnapshotsAreNeverReturnedAsEmptyOrOverwritten() = runBlocking {
        val image = image()
        success(manager().acquire("request", image))
        val valid = snapshot().readBytes()
        for (bad in listOf(byteArrayOf(), valid.copyOf(10), valid.copyOf().apply { this[20] = (this[20].toInt() xor 1).toByte() })) {
            snapshot().writeBytes(bad)
            failure(manager().pending(), ScanImageError.CorruptJournal)
            failure(manager().acquire("other", image), ScanImageError.CorruptJournal)
            assertArrayEquals(bad, snapshot().readBytes())
        }
    }

    @Test fun unsupportedFutureVersionFailsWithoutRewritingIt() = runBlocking {
        success(manager().acquire("request", image()))
        val payload = snapshot().readBytes().dropLast(32).toByteArray().apply { this[7] = 2 }
        val future = payload + MessageDigest.getInstance("SHA-256").digest(payload)
        snapshot().writeBytes(future)
        failure(manager().pending(), ScanImageError.UnsupportedJournalVersion)
        assertArrayEquals(future, snapshot().readBytes())
    }

    @Test fun invalidFieldsDuplicateTokensAndDuplicateActivePairsFailDespiteValidChecksums() = runBlocking {
        val lease = success(manager().acquire("request", image()))
        val invalid = listOf(
            encoded(listOf(lease.copy(requestId = "demo-request")), listOf(0)),
            encoded(listOf(lease.copy(image = lease.image.copy(id = "../outside"))), listOf(0)),
            encoded(listOf(lease.copy(image = lease.image.copy(sha256 = "bad"))), listOf(0)),
            encoded(listOf(lease), listOf(5)),
            encoded(listOf(lease, lease), listOf(0, 1)),
            encoded(listOf(lease, lease.copy(token = UUID.randomUUID().toString())), listOf(0, 0)))
        invalid.forEach { snapshot().writeBytes(it); failure(manager().pending(), ScanImageError.CorruptJournal) }
    }

    @Test fun missingPublishedSnapshotAndUnexpectedEntriesAreNotSilentlyReinitialized() = runBlocking {
        val image = image()
        success(manager().acquire("request", image))
        val valid = snapshot().readBytes()
        snapshot().delete()
        failure(manager().pending(), ScanImageError.CorruptJournal)
        failure(manager().acquire("other", image), ScanImageError.CorruptJournal)
        snapshot().writeBytes(valid)
        val unknown = File(root(), "unrecognized").apply { writeText("unknown") }
        failure(manager().pending(), ScanImageError.CorruptJournal)
        unknown.delete()
        File(root(), "directory").mkdir()
        failure(manager().pending(), ScanImageError.CorruptJournal)
    }

    @Test fun unreadableJournalIsAnExplicitFailureRatherThanAnEmptyList() = runBlocking {
        success(manager().acquire("request", image()))
        val fault = object : LeaseJournalFiles() {
            override fun input(file: File): InputStream = throw IOException("injected read error")
        }
        failure(manager(fault).pending(), ScanImageError.JournalUnavailable)
    }

    @Test fun unsafeTemporaryPathCannotModifyOrDeleteAnExternalSource() = runBlocking {
        val image = image()
        success(manager().acquire("first", image))
        val original = File(base, "external-original.jpg").apply { writeBytes(jpeg) }
        val fault = object : LeaseJournalFiles() { override fun createPart(root: File) = original }
        failure(manager(fault).acquire("other", image), ScanImageError.UnsafePath)
        assertArrayEquals(jpeg, original.readBytes())
    }

    @Test fun storageAndPermissionFailuresPreserveThePreviousSnapshot() = runBlocking {
        val image = image()
        success(manager().acquire("first", image))
        val before = snapshot().readBytes()
        for ((exception, code) in listOf(
                ImageStoreFailure(ScanImageError.InsufficientStorage, "injected full storage") to ScanImageError.InsufficientStorage,
                SecurityException("injected denial") to ScanImageError.PermissionDenied,
                IOException("injected IO error") to ScanImageError.JournalUnavailable)) {
            val fault = object : LeaseJournalFiles() { override fun output(file: File): FileOutputStream = throw exception }
            failure(manager(fault).acquire("other", image), code)
            assertArrayEquals(before, snapshot().readBytes())
        }
    }

    @Test fun uncommittedPartsAreWarnedAboutButNotReplayedOrAutomaticallySwept() = runBlocking {
        val lease = success(manager().acquire("request", image()))
        val part = File(root(), ".write-stale.part").apply { writeText("uncommitted") }
        val result = manager().pending() as ScanImageResult.Success
        assertEquals(listOf(lease), result.value)
        assertEquals(setOf(ScanImageWarning.TemporaryCleanupPending), result.warnings)
        assertTrue(part.exists())
    }

    @Test fun releasedTokensRemainReservedAndCannotBeReusedOnACollision() = runBlocking {
        val image = image()
        val token = UUID.randomUUID().toString()
        val leases = manager(token = { token })
        val first = success(leases.acquire("first", image))
        success(leases.release(first))
        failure(leases.acquire("other", image), ScanImageError.NameCollision)
        assertTrue(success(manager().pending()).isEmpty())
    }

    @Test fun journalCapacityFailsWithoutPruningPendingOrReleasedOwnership() = runBlocking {
        val image = image()
        val first = success(manager().acquire("first", image))
        val records = listOf(ScanImageLeaseRecord(first, ScanImageLeaseState.Pending)) +
            List(ScanImageLeaseCodec.MAX_RECORDS - 1) { n ->
                ScanImageLeaseRecord(PendingScanImageLease(UUID.randomUUID().toString(), "released-$n", image),
                    ScanImageLeaseState.Released)
            }
        journal().write(records) {}
        failure(manager().acquire("new", image), ScanImageError.JournalFull)
        assertEquals(listOf(first), success(manager().pending()))
        success(manager().release(first))
        assertEquals(ScanImageLeaseCodec.MAX_RECORDS, ScanImageLeaseCodec.decode(snapshot().readBytes()).size)
    }

    @Test fun cleanupFailuresAreReportedWithoutErasingCommittedState() = runBlocking {
        val image = image()
        success(manager().acquire("first", image))
        val fault = object : LeaseJournalFiles() {
            override fun removePart(file: File) { throw IOException("cleanup failure") }
        }
        val result = manager(fault).acquire("second", image) as ScanImageResult.Success
        assertEquals(setOf(ScanImageWarning.TemporaryCleanupPending), result.warnings)
        assertEquals(2, success(manager().pending()).size)
    }

    @Test fun cancellationAfterAcquisitionCommitCanBeRecoveredByInspectionAndDuplicateRetry() = runBlocking {
        val image = image()
        val first = success(manager().acquire("first", image))
        val committed = CountDownLatch(1)
        val fault = object : LeaseJournalFiles() {
            override fun replaceSnapshot(part: File, destination: File) {
                super.replaceSnapshot(part, destination)
                committed.countDown()
                try { CountDownLatch(1).await() } catch (_: InterruptedException) { }
            }
        }
        var returned = false
        val task = async(Dispatchers.IO) {
            val result = manager(fault).acquire("second", image)
            returned = true
            result
        }
        assertTrue(committed.await(5, TimeUnit.SECONDS))
        task.cancel()
        try { task.await(); fail("Cancellation must propagate") } catch (_: CancellationException) { }
        task.join()
        assertFalse("A cancelled operation must not acknowledge success", returned)
        val state = success(manager().pending())
        assertTrue(first in state)
        val second = state.single { it.requestId == "second" }
        assertEquals(second, success(manager().acquire("second", image)))
        assertEquals(2, state.size)
        assertNoParts()
    }

    @Test fun cancellationAfterReleaseCommitIsAcknowledgedByAnExactRetry() = runBlocking {
        val lease = success(manager().acquire("request", image()))
        val committed = CountDownLatch(1)
        val fault = object : LeaseJournalFiles() {
            override fun replaceSnapshot(part: File, destination: File) {
                super.replaceSnapshot(part, destination)
                committed.countDown()
                try { CountDownLatch(1).await() } catch (_: InterruptedException) { }
            }
        }
        val task = async(Dispatchers.Default) { manager(fault).release(lease) }
        assertTrue(committed.await(5, TimeUnit.SECONDS))
        task.cancel()
        try { task.await(); fail("Cancellation must propagate") } catch (_: CancellationException) { }
        task.join()
        assertEquals(ScanImageLeaseState.Released, success(manager().inspect(lease.token)).state)
        success(manager().release(lease))
        assertTrue(success(manager().pending()).isEmpty())
        success(images.verify(lease.image))
    }

    @Test fun failedWriteWithFailedCleanupReportsItsUncommittedPartConservatively() = runBlocking {
        val image = image()
        val lease = success(manager().acquire("first", image))
        val before = snapshot().readBytes()
        val fault = object : LeaseJournalFiles() {
            override fun output(file: File): FileOutputStream = object : FileOutputStream(file) {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    super.write(b, off, minOf(10, len))
                    throw IOException("injected partial write")
                }
            }
            override fun removePart(file: File) { throw IOException("injected cleanup failure") }
        }
        val result = manager(fault).acquire("second", image) as ScanImageResult.Failure
        assertEquals(ScanImageError.JournalUnavailable, result.error)
        assertTrue(result.temporaryCleanupPending)
        assertArrayEquals(before, snapshot().readBytes())
        val inspection = manager().pending() as ScanImageResult.Success
        assertEquals(listOf(lease), inspection.value)
        assertEquals(setOf(ScanImageWarning.TemporaryCleanupPending), inspection.warnings)
        assertTrue(root().listFiles().orEmpty().any { it.name.endsWith(".part") })
    }

    private fun encoded(leases: List<PendingScanImageLease>, states: List<Int>): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(0x46434c53)
            output.writeInt(1)
            output.writeInt(leases.size)
            leases.forEachIndexed { index, lease ->
                output.writeUTF(lease.token); output.writeUTF(lease.requestId)
                output.writeUTF(lease.image.id); output.writeUTF(lease.image.format.name)
                output.writeLong(lease.image.byteCount); output.writeUTF(lease.image.sha256)
                output.writeByte(states[index])
            }
        }
        val payload = bytes.toByteArray()
        return payload + MessageDigest.getInstance("SHA-256").digest(payload)
    }
}
