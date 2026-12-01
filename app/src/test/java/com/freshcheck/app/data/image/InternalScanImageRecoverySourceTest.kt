package com.freshcheck.app.data.image

import com.freshcheck.app.data.local.dao.ScanImageReferenceCount
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.io.*
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real isolated file boundaries, synthetic JPEG bytes and fake Android decode only. */
class InternalScanImageRecoverySourceTest {
    private lateinit var outer: File
    private lateinit var base: File
    private val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(), 1, 2, 0xff.toByte(), 0xd9.toByte())
    @Before fun open() {
        outer = Files.createTempDirectory("test-recovery-").toFile().canonicalFile
        base = File(outer, "files").apply { check(mkdir()) }
    }
    @After fun close() { outer.deleteRecursively() } // Unique generated test assets only.
    private fun imageRoot() = File(base, InternalScanImageStore.DIRECTORY)
    private fun journalRoot() = File(base, ScanImageLeaseJournal.DIRECTORY)
    private fun source(files: ScanImageRecoveryFiles = ScanImageRecoveryFiles(), limit: Int = 10_000) =
        InternalScanImageRecoverySource({ base }, files, maxEntries = limit)
    private fun <T> success(result: ScanImageResult<T>): T {
        assertTrue(result.toString(), result is ScanImageResult.Success)
        return (result as ScanImageResult.Success).value
    }
    private fun failure(result: ScanImageResult<*>, code: ScanImageError) {
        assertTrue(result.toString(), result is ScanImageResult.Failure)
        assertEquals(code, (result as ScanImageResult.Failure).error)
    }
    private suspend fun assets(): Pair<InternalScanImageStore, ManagedScanImage> {
        val original = File(outer, "original.jpg").apply { writeBytes(jpeg) }
        val store = InternalScanImageStore({ base }, ScanImageSource { FileInputStream(original) },
            ScanImageInspector { _, _, _ -> true })
        return store to success(store.importImage(ImageImportRequest(original.toURI().toString(), "request")))
    }
    private fun refs(image: ManagedScanImage? = null): ScanImageReferences {
        val rows = if (image == null) emptyList() else listOf(ScanImageReferenceCount("synthetic-reference", 1))
        return RoomScanImageReferences(object : ScanImageReferenceSource {
            override suspend fun count(reference: String) = if (reference == "synthetic-reference") rows.size.toLong() else 0
            override suspend fun snapshot() = rows
        }, ScanImageReferenceResolver {
            if (image == null) ScanImageReferenceResolution.Unresolved else ScanImageReferenceResolution.Managed(image)
        })
    }
    private fun bytes() = outer.walkTopDown().filter { it.isFile }.associate { it.relativeTo(outer).path to it.readBytes() }
    private fun unchanged(before: Map<String, ByteArray>) {
        val after = bytes()
        assertEquals(before.keys, after.keys)
        before.forEach { (path, bytes) -> assertArrayEquals(path, bytes, after[path]) }
    }

    @Test fun absentNamespacesAreReportedWithoutCreatingAnything() = runBlocking {
        val inventory = success(source().inspect())
        assertFalse(inventory.imageDirectoryPresent)
        assertFalse(inventory.journalDirectoryPresent)
        assertTrue(inventory.artifacts.isEmpty())
        assertTrue(base.listFiles().orEmpty().isEmpty())
    }

    @Test fun directStagingEvidenceIsListedWithoutReadingReplayingOrDeletingIt() = runBlocking {
        imageRoot().mkdir()
        journalRoot().mkdir()
        File(imageRoot(), ".import-empty.part").writeBytes(byteArrayOf())
        File(imageRoot(), "unknown.jpg").writeBytes(jpeg)
        File(journalRoot(), ScanImageLeaseJournal.SNAPSHOT).writeBytes(byteArrayOf(1, 2, 3))
        File(journalRoot(), ".write-stale.part").writeText("partial")
        val init = File(base, ".scan-image-leases-init-test").apply { mkdir() }
        File(init, "unpublished-evidence").writeText("preserve")
        val before = bytes()
        val inventory = success(source().inspect())
        assertEquals(setOf(ScanImageRecoveryArtifactKind.ImportTemporary, ScanImageRecoveryArtifactKind.ImageEntry,
            ScanImageRecoveryArtifactKind.JournalTemporary, ScanImageRecoveryArtifactKind.JournalInitialization),
            inventory.artifacts.map { it.kind }.toSet())
        assertEquals(0L, inventory.artifacts.single { it.kind == ScanImageRecoveryArtifactKind.ImportTemporary }.byteCount)
        unchanged(before)
    }

    @Test fun inventoryLimitFailsInsteadOfReturningATruncatedSafeLookingSnapshot() = runBlocking {
        imageRoot().mkdir()
        repeat(3) { File(imageRoot(), "entry-$it").writeText("evidence") }
        failure(source(limit = 2).inspect(), ScanImageError.TooLarge)
        assertEquals(3, imageRoot().listFiles()!!.size)
    }

    @Test fun accessAndIoErrorsNeverLookLikeAbsentNamespaces() = runBlocking {
        for ((error, code) in listOf(
            IOException("injected IO") to ScanImageError.ReadFailure,
            SecurityException("injected denial") to ScanImageError.PermissionDenied)) {
            val files = object : ScanImageRecoveryFiles() {
                override fun attributes(file: File): BasicFileAttributes {
                    if (file.name == InternalScanImageStore.DIRECTORY) throw error
                    return super.attributes(file)
                }
            }
            failure(source(files).inspect(), code)
        }
    }

    @Test fun symlinkAttributesInReservedRootsAreRejectedWithoutFollowingTargets() = runBlocking {
        imageRoot().mkdir()
        val files = object : ScanImageRecoveryFiles() {
            override fun attributes(file: File): BasicFileAttributes {
                val actual = super.attributes(file)
                return if (file == imageRoot()) object : BasicFileAttributes by actual {
                    override fun isSymbolicLink() = true
                } else actual
            }
        }
        failure(source(files).inspect(), ScanImageError.UnsafePath)
    }

    @Test fun aDirectoryPortCannotInjectAnEntryOutsideItsManagedRoot() = runBlocking {
        imageRoot().mkdir()
        val external = File(outer, "outside.jpg").apply { writeBytes(jpeg) }
        val files = object : ScanImageRecoveryFiles() {
            override fun entries(directory: File): DirectoryStream<Path> {
                if (directory != imageRoot()) return super.entries(directory)
                return object : DirectoryStream<Path> {
                    override fun iterator() = mutableListOf(external.toPath()).iterator()
                    override fun close() = Unit
                }
            }
        }
        failure(source(files).inspect(), ScanImageError.UnsafePath)
        assertArrayEquals(jpeg, external.readBytes())
    }

    @Test fun cancellationDuringDirectoryIoPropagatesAndPreservesEvidence() = runBlocking {
        imageRoot().mkdir()
        File(imageRoot(), ".import-active.part").writeBytes(jpeg)
        val before = bytes()
        val entered = CountDownLatch(1)
        val files = object : ScanImageRecoveryFiles() {
            override fun entries(directory: File): DirectoryStream<Path> {
                if (directory == imageRoot()) { entered.countDown(); CountDownLatch(1).await() }
                return super.entries(directory)
            }
        }
        val task = async(Dispatchers.Default) { source(files).inspect() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        task.cancelAndJoin()
        assertTrue(task.isCancelled)
        unchanged(before)
    }

    @Test fun inspectionRunsOffTheCallerThreadAndDoesNotInspectOtherAppContents() = runBlocking {
        val caller = Thread.currentThread()
        val unrelated = File(base, "unrelated-data").apply { mkdir() }
        File(unrelated, "secret").writeText("not an image")
        val files = object : ScanImageRecoveryFiles() {
            override fun attributes(file: File): BasicFileAttributes {
                assertNotSame(caller, Thread.currentThread())
                assertNotEquals(unrelated, file)
                return super.attributes(file)
            }
        }
        assertTrue(success(source(files).inspect()).artifacts.isEmpty())
    }

    @Test fun finalizedImageBeforeAnyLeaseIsPreservedAsAnUncertainImportToLeaseWindow() = runBlocking {
        val (store, image) = assets()
        val leases = ScanImageLeaseManager(store, ScanImageLeaseJournal({ base }))
        val before = bytes()
        val report = ScanImageRetentionCoordinator(store, refs(), leases, source()).recover(listOf(image))
        assertTrue(report.plan.leases is ScanImageResult.Failure)
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.PossibleImportToLeaseGap })
        assertFalse(report.plan.deletionAuthorized)
        unchanged(before)
        assertFalse(journalRoot().exists()) // Inspection did not initialize an empty journal.
    }

    @Test fun recreatedManagersRetainPendingOwnershipAndReportUncertainCommitState() = runBlocking {
        val (store, image) = assets()
        val first = ScanImageLeaseManager(store, ScanImageLeaseJournal({ base }))
        val lease = success(first.acquire("original-request", image))
        val restarted = ScanImageLeaseManager(store, ScanImageLeaseJournal({ base }))
        val before = bytes()
        val report = ScanImageRetentionCoordinator(store, refs(image), restarted, source()).recover()
        assertEquals(listOf(lease), report.plan.decisions.single().protectingLeases)
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.PossibleCommitBeforeLeaseRelease })
        assertEquals(listOf(lease), success(restarted.pending()))
        unchanged(before)
    }

    @Test fun corruptPublishedJournalIsNeverRepairedOrTreatedAsEmpty() = runBlocking {
        val (store, image) = assets()
        val leases = ScanImageLeaseManager(store, ScanImageLeaseJournal({ base }))
        success(leases.acquire("request", image))
        File(journalRoot(), ScanImageLeaseJournal.SNAPSHOT).writeText("corrupt")
        val before = bytes()
        val report = ScanImageRetentionCoordinator(store, refs(), leases, source()).recover(listOf(image))
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.LeaseCheckFailed })
        assertEquals(ScanImageRetentionClassification.Blocked, report.plan.decisions.single().classification)
        unchanged(before)
    }

    @Test fun publishedImageWithLeftoverImportHardLinkIsNotAssumedAbandoned() = runBlocking {
        val (store, image) = assets()
        val leases = ScanImageLeaseManager(store, ScanImageLeaseJournal({ base }))
        val lease = success(leases.acquire("request", image))
        success(leases.release(lease)) // Explicit test setup, never an inspector action.
        val finalized = File(imageRoot(), "${image.id}.${image.format.extension}")
        Files.createLink(File(imageRoot(), ".import-leftover.part").toPath(), finalized.toPath())
        val before = bytes()
        val report = ScanImageRetentionCoordinator(store, refs(), leases, source()).recover(listOf(image))
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.PossibleInterruptedImport })
        assertEquals(ScanImageRetentionClassification.Blocked, report.plan.decisions.single().classification)
        unchanged(before)
    }

    @Test fun cleanCandidateInspectionPreservesFinalizedImageSourceAndReleasedTombstone() = runBlocking {
        val (store, image) = assets()
        val leases = ScanImageLeaseManager(store, ScanImageLeaseJournal({ base }))
        val lease = success(leases.acquire("request", image))
        success(leases.release(lease))
        val before = bytes()
        val service = ScanImageRetentionCoordinator(store, refs(), leases, source())
        val report = service.recover(listOf(image))
        assertEquals(ScanImageRetentionClassification.VerifiedCandidateForReview, report.plan.decisions.single().classification)
        assertFalse(service.reinspect(report.plan).deletionAuthorized)
        assertEquals(ScanImageLeaseState.Released, success(leases.inspect(lease.token)).state)
        unchanged(before)
    }

    @Test fun missingManagedImageDoesNotRemoveSurvivingLeaseOrReferenceEvidence() = runBlocking {
        val (store, image) = assets()
        val leases = ScanImageLeaseManager(store, ScanImageLeaseJournal({ base }))
        val lease = success(leases.acquire("request", image))
        File(imageRoot(), "${image.id}.${image.format.extension}").delete() // Simulated loss of this test's synthetic image.
        val before = bytes()
        val report = ScanImageRetentionCoordinator(store, refs(image), leases, source()).recover()
        val kinds = report.findings.map { it.kind }
        assertTrue(ScanImageRecoveryFindingKind.PendingImageMissing in kinds)
        assertTrue(ScanImageRecoveryFindingKind.ReferencedImageMissing in kinds)
        assertEquals(listOf(lease), success(leases.pending()))
        unchanged(before)
    }
}
