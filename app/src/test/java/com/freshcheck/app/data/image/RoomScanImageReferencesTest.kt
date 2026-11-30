package com.freshcheck.app.data.image

import com.freshcheck.app.data.local.dao.ScanImageReferenceCount
import kotlinx.coroutines.*
import org.junit.Test
import org.junit.Assert.*
import java.io.IOException
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files

/** Read-only database source fakes; synthetic, isolated files only for the preservation check. */
class RoomScanImageReferencesTest {
    private val a = "content://synthetic/one"
    private val b = "file:///synthetic/two"
    private val image = ManagedScanImage("12345678-1234-1234-1234-123456789abc",
        ScanImageFormat.Jpeg, 8, "a".repeat(64))
    private val other = image.copy(id = "22345678-1234-1234-1234-123456789abc")
    private class Source(var rows: List<ScanImageReferenceCount> = emptyList()) : ScanImageReferenceSource {
        var counts = 0
        var snapshots = 0
        var error: Exception? = null
        override suspend fun count(reference: String): Long {
            counts++
            error?.let { throw it }
            return rows.firstOrNull { it.imageUri == reference }?.referenceCount ?: 0
        }
        override suspend fun snapshot(): List<ScanImageReferenceCount> {
            snapshots++
            error?.let { throw it }
            return rows.toList()
        }
    }
    private fun rows(vararg values: Pair<String?, Long>) = values.map { ScanImageReferenceCount(it.first, it.second) }
    private fun mapper(vararg pairs: Pair<String, ScanImageReferenceResolution>) = ScanImageReferenceResolver {
        pairs.toMap()[it] ?: ScanImageReferenceResolution.Unresolved
    }
    private fun <T> success(result: ScanImageReferenceResult<T>): T {
        assertTrue(result.toString(), result is ScanImageReferenceResult.Success)
        return (result as ScanImageReferenceResult.Success).value
    }
    private fun failure(result: ScanImageReferenceResult<*>, error: ScanImageReferenceError) {
        assertTrue(result.toString(), result is ScanImageReferenceResult.Failure)
        assertEquals(error, (result as ScanImageReferenceResult.Failure).error)
    }

    @Test fun emptyDatabaseHasNoRawMatchesAndAnEmptyConsistentSnapshot() = runBlocking {
        val refs = RoomScanImageReferences(Source())
        assertEquals(0L, success(refs.count(a)))
        assertFalse(success(refs.inspect(a)).isReferenced)
        val state = success(refs.snapshot())
        assertEquals(0L, state.totalScanCount)
        assertTrue(state.references.isEmpty())
        assertEquals(ManagedImageReferenceStatus.NotReferenced, success(refs.inspectManaged(image)).status)
    }

    @Test fun oneReferenceIsCountedAndInspectedWithoutRewritingItsText() = runBlocking {
        val source = Source(rows(a to 1L))
        val refs = RoomScanImageReferences(source)
        assertEquals(1L, success(refs.count(a)))
        val result = success(refs.inspect(a))
        assertEquals(a, result.reference)
        assertEquals(1L, result.referenceCount)
        assertTrue(result.isReferenced)
        assertEquals(ScanImageReferenceResolution.Unresolved, result.resolution)
    }

    @Test fun multipleReferencesCountRecordsRatherThanDistinctImages() = runBlocking {
        val refs = RoomScanImageReferences(Source(rows(a to 7L, b to 3L)))
        assertEquals(7L, success(refs.count(a)))
        assertEquals(3L, success(refs.count(b)))
        assertEquals(10L, success(refs.snapshot()).totalScanCount)
    }

    @Test fun exactCountsNeverNormalizeCaseSpacesEscapingOrUriAliases() = runBlocking {
        val values = listOf(a, a.uppercase(), " $a ", "$a?x=1", "content://synthetic/%6fne")
        val refs = RoomScanImageReferences(Source(values.mapIndexed { n, value ->
            ScanImageReferenceCount(value, n.toLong() + 1)
        }))
        values.forEachIndexed { n, value -> assertEquals(n.toLong() + 1, success(refs.count(value))) }
        assertEquals(0L, success(refs.count("$a/")))
    }

    @Test fun nullEmptyAndWhitespaceLookupInputsFailWithoutQuerying() = runBlocking {
        val source = Source()
        val refs = RoomScanImageReferences(source)
        listOf(null, "", " ", "\t\n").forEach {
            failure(refs.count(it), ScanImageReferenceError.InvalidReference)
            failure(refs.inspect(it), ScanImageReferenceError.InvalidReference)
        }
        assertEquals(0, source.counts)
    }

    @Test fun malformedNonblankTextIsStillCountedAndRemainsUnresolved() = runBlocking {
        val raw = "not a URI: %broken"
        val refs = RoomScanImageReferences(Source(rows(raw to 2L)))
        assertEquals(2L, success(refs.count(raw)))
        assertEquals(ScanImageReferenceResolution.Unresolved, success(refs.inspect(raw)).resolution)
        assertEquals(ManagedImageReferenceStatus.Unresolved, success(refs.inspectManaged(image)).status)
    }

    @Test fun defaultMappingNeverInfersOwnershipFromSchemeFilenameOrUuid() = runBlocking {
        val values = listOf(a, b, "content://claimed.scanimages/${image.id}.jpg",
            "file:///scan_images_v1/${image.id}.jpg", image.id, "demo-image")
        val refs = RoomScanImageReferences(Source(values.map { ScanImageReferenceCount(it, 1) }))
        assertTrue(success(refs.snapshot()).references.all { it.resolution == ScanImageReferenceResolution.Unresolved })
        val check = success(refs.inspectManaged(image))
        assertEquals(0L, check.matchingReferenceCount)
        assertEquals(values.size.toLong(), check.unresolvedReferenceCount)
        assertEquals(ManagedImageReferenceStatus.Unresolved, check.status)
    }

    @Test fun rawZeroWithOtherUnknownReferencesIsNotProofOfManagedAbsence() = runBlocking {
        val refs = RoomScanImageReferences(Source(rows(b to 1L)))
        assertEquals(0L, success(refs.count(a)))
        assertEquals(ManagedImageReferenceStatus.Unresolved, success(refs.inspectManaged(image)).status)
    }

    @Test fun externalClassificationRequiresTheExplicitResolverPolicy() = runBlocking {
        val refs = RoomScanImageReferences(Source(rows(a to 2L)), mapper(a to ScanImageReferenceResolution.External))
        assertEquals(ScanImageReferenceResolution.External, success(refs.inspect(a)).resolution)
        val check = success(refs.inspectManaged(image))
        assertEquals(ManagedImageReferenceStatus.NotReferenced, check.status)
        assertEquals(0L, check.unresolvedReferenceCount)
    }

    @Test fun snapshotRetainsSqlNullEmptyWhitespaceAndMalformedGroups() = runBlocking {
        val source = Source(rows(null to 2L, "" to 3L, " " to 1L, "%" to 4L))
        val refs = RoomScanImageReferences(source, ScanImageReferenceResolver {
            if (it.isBlank()) fail("Blank references must not be classified as external")
            ScanImageReferenceResolution.Unresolved
        })
        val state = success(refs.snapshot())
        assertEquals(10L, state.totalScanCount)
        assertEquals(listOf(null, "", " ", "%"), state.references.map { it.reference })
        assertNull(state.references.first().resolution)
        assertFalse(state.references.first().isReferenced)
        assertTrue(state.references.drop(1).all { it.resolution == ScanImageReferenceResolution.Unresolved })
        val check = success(refs.inspectManaged(image))
        assertEquals(8L, check.unresolvedReferenceCount)
        assertEquals(ManagedImageReferenceStatus.Unresolved, check.status)
    }

    @Test fun nullOnlySnapshotDoesNotInventAnImageReference() = runBlocking {
        val check = success(RoomScanImageReferences(Source(rows(null to 3L))).inspectManaged(image))
        assertEquals(ManagedImageReferenceStatus.NotReferenced, check.status)
        assertEquals(0L, check.unresolvedReferenceCount)
    }

    @Test fun aliasesMappedToTheExactManagedIdentityAreAddedTogether() = runBlocking {
        val refs = RoomScanImageReferences(Source(rows(a to 2L, b to 3L)),
            mapper(a to ScanImageReferenceResolution.Managed(image), b to ScanImageReferenceResolution.Managed(image)))
        val check = success(refs.inspectManaged(image))
        assertEquals(image, check.image)
        assertEquals(5L, check.matchingReferenceCount)
        assertEquals(0L, check.unresolvedReferenceCount)
        assertEquals(ManagedImageReferenceStatus.Referenced, check.status)
    }

    @Test fun differentManagedImageDoesNotMatchTheRequestedIdentity() = runBlocking {
        val refs = RoomScanImageReferences(Source(rows(a to 2L)), mapper(a to ScanImageReferenceResolution.Managed(other)))
        assertEquals(ManagedImageReferenceStatus.NotReferenced, success(refs.inspectManaged(image)).status)
    }

    @Test fun sameUuidWithConflictingMetadataIsAmbiguousRatherThanUnused() = runBlocking {
        listOf(image.copy(byteCount = 9), image.copy(sha256 = "b".repeat(64)),
            image.copy(format = ScanImageFormat.Png)).forEach { conflict ->
            val refs = RoomScanImageReferences(Source(rows(a to 2L)),
                mapper(a to ScanImageReferenceResolution.Managed(conflict)))
            val check = success(refs.inspectManaged(image))
            assertEquals(0L, check.matchingReferenceCount)
            assertEquals(2L, check.unresolvedReferenceCount)
            assertEquals(ManagedImageReferenceStatus.Unresolved, check.status)
        }
    }

    @Test fun aKnownMatchRemainsReferencedWhileUnknownMappingsRemainVisible() = runBlocking {
        val refs = RoomScanImageReferences(Source(rows(a to 2L, b to 5L)),
            mapper(a to ScanImageReferenceResolution.Managed(image)))
        val check = success(refs.inspectManaged(image))
        assertEquals(ManagedImageReferenceStatus.Referenced, check.status)
        assertEquals(2L, check.matchingReferenceCount)
        assertEquals(5L, check.unresolvedReferenceCount)
    }

    @Test fun invalidAndDemoManagedIdentitiesAreRejectedWithoutQuerying() = runBlocking {
        val source = Source()
        val refs = RoomScanImageReferences(source)
        listOf(image.copy(id = "demo-image"), image.copy(id = "../image"), image.copy(id = image.id.uppercase()),
            image.copy(byteCount = 0), image.copy(sha256 = "not-a-hash")).forEach {
            failure(refs.inspectManaged(it), ScanImageReferenceError.InvalidManagedIdentity)
        }
        assertEquals(0, source.snapshots)
    }

    @Test fun invalidIdentityReturnedByMapperIsAnExplicitFailure() = runBlocking {
        val refs = RoomScanImageReferences(Source(rows(a to 1L)),
            mapper(a to ScanImageReferenceResolution.Managed(image.copy(id = "demo-image"))))
        failure(refs.inspect(a), ScanImageReferenceError.Mapping)
        failure(refs.snapshot(), ScanImageReferenceError.Mapping)
        failure(refs.inspectManaged(image), ScanImageReferenceError.Mapping)
    }

    @Test fun countAndInspectionDatabaseFailuresNeverReturnZero() = runBlocking {
        val source = Source().apply { error = IOException("injected database failure") }
        val refs = RoomScanImageReferences(source)
        failure(refs.count(a), ScanImageReferenceError.Database)
        failure(refs.inspect(a), ScanImageReferenceError.Database)
    }

    @Test fun snapshotAndManagedInspectionDatabaseFailuresNeverReportAbsence() = runBlocking {
        val source = Source().apply { error = IllegalStateException("database closed") }
        val refs = RoomScanImageReferences(source)
        failure(refs.snapshot(), ScanImageReferenceError.Database)
        failure(refs.inspectManaged(image), ScanImageReferenceError.Database)
    }

    @Test fun resolverFailureIsExplicitAndDoesNotAffectIndependentRawCounts() = runBlocking {
        val refs = RoomScanImageReferences(Source(rows(a to 1L)), ScanImageReferenceResolver { throw IOException("mapper failed") })
        assertEquals(1L, success(refs.count(a)))
        failure(refs.inspect(a), ScanImageReferenceError.Mapping)
        failure(refs.snapshot(), ScanImageReferenceError.Mapping)
    }

    @Test fun impossibleNegativeRawCountFailsConservatively() = runBlocking {
        failure(RoomScanImageReferences(Source(rows(a to -1L))).count(a), ScanImageReferenceError.InvalidSnapshot)
    }

    @Test fun malformedGroupedCountsDuplicatesAndOverflowCannotLookLikeAValidSnapshot() = runBlocking {
        val invalid = listOf(rows(a to 0L), rows(a to -1L), rows(a to 1L, a to 2L),
            rows(null to 1L, null to 1L), rows(a to Long.MAX_VALUE, b to 1L))
        invalid.forEach {
            val refs = RoomScanImageReferences(Source(it))
            failure(refs.snapshot(), ScanImageReferenceError.InvalidSnapshot)
            failure(refs.inspectManaged(image), ScanImageReferenceError.InvalidSnapshot)
        }
    }

    @Test fun aSnapshotRemainsDetachedFromLaterSourceChangesAndCannotBeMutated() = runBlocking {
        val source = Source(rows(a to 2L))
        val refs = RoomScanImageReferences(source)
        val old = success(refs.snapshot())
        source.rows = rows(b to 3L)
        val fresh = success(refs.snapshot())
        assertEquals(a, old.references.single().reference)
        assertEquals(2L, old.totalScanCount)
        assertEquals(b, fresh.references.single().reference)
        try {
            (old.references as MutableList).clear()
            fail("Snapshots must not be mutable")
        } catch (_: UnsupportedOperationException) { }
    }

    @Test fun managedInspectionUsesOneGroupedQueryNotSeparatePerImageCounts() = runBlocking {
        val source = Source(rows(a to 2L, b to 3L))
        val calls = mutableListOf<String>()
        val refs = RoomScanImageReferences(source, ScanImageReferenceResolver {
            calls += it
            ScanImageReferenceResolution.Managed(image)
        })
        assertEquals(5L, success(refs.inspectManaged(image)).matchingReferenceCount)
        assertEquals(listOf(a, b), calls)
        assertEquals(1, source.snapshots)
        assertEquals(0, source.counts)
    }

    @Test fun cancellationDuringDatabaseReadPropagates() = runBlocking {
        for (snapshot in listOf(false, true)) {
            val entered = CompletableDeferred<Unit>()
            val source = object : ScanImageReferenceSource {
                override suspend fun count(reference: String): Long { entered.complete(Unit); awaitCancellation() }
                override suspend fun snapshot(): List<ScanImageReferenceCount> { entered.complete(Unit); awaitCancellation() }
            }
            var returned = false
            val task = async {
                val refs = RoomScanImageReferences(source)
                if (snapshot) refs.snapshot() else refs.count(a)
                returned = true
            }
            entered.await()
            task.cancelAndJoin()
            assertFalse(returned)
            assertTrue(task.isCancelled)
        }
    }

    @Test fun cancellationDuringMappingPropagatesRatherThanBecomingMappingFailure() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val refs = RoomScanImageReferences(Source(rows(a to 1L)), ScanImageReferenceResolver {
            entered.complete(Unit)
            awaitCancellation()
        })
        var returned = false
        val task = async { refs.inspectManaged(image); returned = true }
        entered.await()
        task.cancelAndJoin()
        assertFalse(returned)
        assertTrue(task.isCancelled)
    }

    @Test fun aCancelledCallerCannotReceiveFailureOrSuccessFromANoncooperativeSource() = runBlocking {
        for (throws in listOf(false, true)) {
            val source = object : ScanImageReferenceSource {
                override suspend fun count(reference: String): Long {
                    currentCoroutineContext().cancel()
                    if (throws) throw IOException("late error after cancellation")
                    return 0
                }
                override suspend fun snapshot() = emptyList<ScanImageReferenceCount>()
            }
            val task = async { RoomScanImageReferences(source).count(a) }
            try { task.await(); fail("Cancellation must propagate") } catch (_: CancellationException) { }
            assertTrue(task.isCancelled)
        }
    }

    @Test fun sourceQueriesAndResolutionRunOffTheCallingThread() = runBlocking {
        val caller = Thread.currentThread()
        val source = object : ScanImageReferenceSource {
            override suspend fun count(reference: String): Long { assertNotSame(caller, Thread.currentThread()); return 1 }
            override suspend fun snapshot(): List<ScanImageReferenceCount> {
                assertNotSame(caller, Thread.currentThread())
                return rows(a to 1L)
            }
        }
        val refs = RoomScanImageReferences(source, ScanImageReferenceResolver {
            assertNotSame(caller, Thread.currentThread())
            ScanImageReferenceResolution.Unresolved
        })
        success(refs.count(a))
        success(refs.inspect(a))
        success(refs.snapshot())
        Unit
    }

    @Test fun referenceReadsPreserveImageSourceAndPendingLeaseBytes() = runBlocking {
        val base = Files.createTempDirectory("test-reference-preservation-").toFile().canonicalFile
        try {
            val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(),
                1, 2, 0xff.toByte(), 0xd9.toByte())
            val original = File(base, "original.jpg").apply { writeBytes(jpeg) }
            val images = InternalScanImageStore({ base }, ScanImageSource { FileInputStream(original) },
                ScanImageInspector { _, _, _ -> true })
            val imported = images.importImage(ImageImportRequest(original.toURI().toString(), "request"))
                as ScanImageResult.Success
            val leases = ScanImageLeaseManager(images, ScanImageLeaseJournal({ base }))
            val lease = (leases.acquire("request", imported.value) as ScanImageResult.Success).value
            val before = base.walkTopDown().filter { it.isFile }.associate { it.relativeTo(base).path to it.readBytes() }
            val source = Source(rows(a to 1L))
            val refs = RoomScanImageReferences(source, mapper(a to ScanImageReferenceResolution.Managed(imported.value)))
            success(refs.count(a))
            success(refs.inspect(a))
            success(refs.snapshot())
            assertEquals(ManagedImageReferenceStatus.Referenced, success(refs.inspectManaged(imported.value)).status)
            source.rows = emptyList()
            assertEquals(ManagedImageReferenceStatus.NotReferenced, success(refs.inspectManaged(imported.value)).status)
            assertEquals(listOf(lease), (leases.pending() as ScanImageResult.Success).value)
            val after = base.walkTopDown().filter { it.isFile }.associate { it.relativeTo(base).path to it.readBytes() }
            assertEquals(before.keys, after.keys)
            before.forEach { (path, bytes) -> assertArrayEquals(path, bytes, after[path]) }
        } finally { base.deleteRecursively() } // Unique generated test assets only.
    }
}
