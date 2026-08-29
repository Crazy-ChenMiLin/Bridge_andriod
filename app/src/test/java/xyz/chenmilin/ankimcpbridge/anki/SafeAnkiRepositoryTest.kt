package xyz.chenmilin.ankimcpbridge.anki

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SafeAnkiRepositoryTest {

    @Test
    fun `every requested mutation type creates an operation record`() = runTest {
        val raw = FakeAnkiRepository()
        val safe = SafeAnkiRepository(raw, InMemoryOperationStore())
        val basic = safe.listNoteTypes().first { it.name == "Basic" }
        val added = safe.addNote(
            AddGenericNoteRequest(
                deck = "Original",
                noteTypeId = basic.id,
                fields = mapOf("Front" to "Q", "Back" to "A"),
                tags = listOf("original")
            )
        )
        val noteId = added.noteId!!
        val cardId = safe.getCards(limit = 10).single().id

        assertTrue(safe.updateNoteFields(noteId, mapOf("Back" to "A2")))
        assertEquals(1, safe.addTags(listOf(noteId), listOf("new-tag")))
        assertEquals(1, safe.changeDeck(listOf(cardId), "Moved"))
        assertEquals(1, safe.deleteNotes(listOf(noteId)))

        val types = safe.listOperations(20).map { it.type }.toSet()
        assertTrue(types.contains(AnkiOperationType.ADD))
        assertTrue(types.contains(AnkiOperationType.UPDATE_FIELDS))
        assertTrue(types.contains(AnkiOperationType.TAGS))
        assertTrue(types.contains(AnkiOperationType.MOVE))
        assertTrue(types.contains(AnkiOperationType.TRASH))
    }

    @Test
    fun `undo add removes the notes created by that operation`() = runTest {
        val raw = FakeAnkiRepository()
        val safe = SafeAnkiRepository(raw, InMemoryOperationStore())
        val basic = safe.listNoteTypes().first { it.name == "Basic" }
        val added = safe.addNotes(
            AddGenericNotesRequest(
                deck = "Batch",
                notes = listOf(
                    GenericNoteItem(basic.id, mapOf("Front" to "Q1", "Back" to "A1")),
                    GenericNoteItem(basic.id, mapOf("Front" to "Q2", "Back" to "A2"))
                )
            )
        )
        assertEquals(2, added.noteIds.size)

        val operation = safe.latestUndoableOperation()
        assertNotNull(operation)
        assertEquals(AnkiOperationType.ADD, operation!!.type)
        val undo = safe.undoOperation(operation.id)

        assertTrue(undo.success)
        assertTrue(raw.notesInfo(added.noteIds).isEmpty())
        assertEquals(AnkiOperationStatus.UNDONE, safe.listOperations(10).first { it.id == operation.id }.status)
    }

    @Test
    fun `unverified batch rows are still recorded and removable`() = runTest {
        val raw = FakeAnkiRepository()
        val basic = raw.listNoteTypes().first { it.name == "Basic" }
        val delegate = object : AnkiRepository by raw {
            override suspend fun addNotes(request: AddGenericNotesRequest): BatchAddGenericResult {
                val created = raw.addNote(
                    AddGenericNoteRequest(
                        deck = request.deck,
                        noteTypeId = basic.id,
                        fields = mapOf("Front" to "uncertain", "Back" to "row")
                    )
                ).noteId!!
                return BatchAddGenericResult(
                    requested = 1,
                    submitted = 1,
                    succeeded = 0,
                    failed = 1,
                    noteIds = emptyList(),
                    createdNoteIds = listOf(created),
                    noteIdsAvailable = true,
                    errors = listOf(BatchError(0, AnkiErrors.PERSISTENCE_CHECK_FAILED, "unverified")),
                    persisted = false
                )
            }
        }
        val safe = SafeAnkiRepository(delegate, InMemoryOperationStore())

        val result = safe.addNotes(
            AddGenericNotesRequest(
                deck = "Unverified",
                notes = listOf(GenericNoteItem(basic.id, mapOf("Front" to "Q", "Back" to "A")))
            )
        )

        assertEquals(0, result.succeeded)
        val operation = safe.latestUndoableOperation()!!
        assertEquals(result.createdNoteIds, operation.noteIds)
        assertTrue(safe.undoOperation(operation.id).success)
        assertTrue(raw.notesInfo(result.createdNoteIds).isEmpty())
    }

    @Test
    fun `undo field edit restores the exact previous fields`() = runTest {
        val raw = FakeAnkiRepository()
        val safe = SafeAnkiRepository(raw, InMemoryOperationStore())
        val basic = safe.listNoteTypes().first { it.name == "Basic" }
        val noteId = safe.addNote(
            AddGenericNoteRequest("Edit", basic.id, mapOf("Front" to "Q", "Back" to "before"))
        ).noteId!!

        assertTrue(safe.updateNoteFields(noteId, mapOf("Back" to "after")))
        assertEquals("after", raw.notesInfo(listOf(noteId)).single().fields["Back"])
        val edit = safe.latestUndoableOperation()!!
        assertEquals(AnkiOperationType.UPDATE_FIELDS, edit.type)

        assertTrue(safe.undoOperation(edit.id).success)
        assertEquals("before", raw.notesInfo(listOf(noteId)).single().fields["Back"])
    }

    @Test
    fun `undo tag and move restore their exact previous state`() = runTest {
        val raw = FakeAnkiRepository()
        val safe = SafeAnkiRepository(raw, InMemoryOperationStore())
        val basic = safe.listNoteTypes().first { it.name == "Basic" }
        val noteId = safe.addNote(
            AddGenericNoteRequest(
                "Original",
                basic.id,
                mapOf("Front" to "Q", "Back" to "A"),
                tags = listOf("before")
            )
        ).noteId!!
        val cardId = safe.getCards(limit = 10).single().id

        safe.addTags(listOf(noteId), listOf("after"))
        val tagOperation = safe.latestUndoableOperation()!!
        assertEquals(AnkiOperationType.TAGS, tagOperation.type)
        assertTrue(safe.undoOperation(tagOperation.id).success)
        assertEquals(listOf("before"), raw.notesInfo(listOf(noteId)).single().tags)

        safe.changeDeck(listOf(cardId), "Moved")
        val moveOperation = safe.latestUndoableOperation()!!
        assertEquals(AnkiOperationType.MOVE, moveOperation.type)
        assertTrue(safe.undoOperation(moveOperation.id).success)
        assertEquals("Original", raw.presentCard(cardId)!!.deckName)
    }

    @Test
    fun `partial mutation with failed automatic rollback remains undoable`() = runTest {
        val raw = FakeAnkiRepository()
        val basic = raw.listNoteTypes().first { it.name == "Basic" }
        val noteId = raw.addNote(
            AddGenericNoteRequest(
                "Rollback",
                basic.id,
                mapOf("Front" to "Q", "Back" to "A"),
                tags = listOf("original")
            )
        ).noteId!!
        var addTagCalls = 0
        val delegate = object : AnkiRepository by raw {
            override suspend fun addTags(noteIds: List<Long>, tags: List<String>): Int {
                addTagCalls++
                if (addTagCalls == 1) {
                    raw.addTags(noteIds, tags)
                    throw IllegalStateException("mutation failed after a partial write")
                }
                if (addTagCalls == 2) throw IllegalStateException("automatic rollback failed")
                return raw.addTags(noteIds, tags)
            }
        }
        val safe = SafeAnkiRepository(delegate, InMemoryOperationStore())

        try {
            safe.addTags(listOf(noteId), listOf("new"))
            throw AssertionError("Expected the simulated partial mutation to fail")
        } catch (_: OperationSafetyException) {
            // expected
        }

        val failed = safe.latestUndoableOperation()!!
        assertEquals(AnkiOperationStatus.FAILED, failed.status)
        assertTrue(failed.undoable)
        assertTrue(safe.undoOperation(failed.id).success)
        assertEquals(listOf("original"), raw.notesInfo(listOf(noteId)).single().tags)
    }

    @Test
    fun `recycle and undo preserve tags deck and suspension state`() = runTest {
        val raw = FakeAnkiRepository()
        val safe = SafeAnkiRepository(raw, InMemoryOperationStore())
        val basic = safe.listNoteTypes().first { it.name == "Basic" }
        val noteId = safe.addNote(
            AddGenericNoteRequest(
                "Original",
                basic.id,
                mapOf("Front" to "keep", "Back" to "state"),
                tags = listOf("alpha", "beta")
            )
        ).noteId!!
        val cardId = raw.getCards(limit = 10).single().id
        raw.suspendCards(listOf(cardId))

        assertEquals(1, safe.deleteNotes(listOf(noteId)))
        assertEquals(1, raw.notesInfo(listOf(noteId)).size)
        val inTrash = raw.presentCard(cardId)!!
        assertEquals(SafeAnkiRepository.TRASH_DECK_NAME, inTrash.deckName)
        assertTrue(raw.areSuspended(listOf(cardId)).single())
        val trashedTags = raw.notesInfo(listOf(noteId)).single().tags
        assertTrue(trashedTags.containsAll(listOf("alpha", "beta")))
        assertTrue(trashedTags.any { it.startsWith("mcp-trash::") })

        val trashOperation = safe.latestUndoableOperation()!!
        assertEquals(AnkiOperationType.TRASH, trashOperation.type)
        assertTrue(safe.undoOperation(trashOperation.id).success)

        assertEquals("Original", raw.presentCard(cardId)!!.deckName)
        assertEquals(listOf("alpha", "beta"), raw.notesInfo(listOf(noteId)).single().tags)
        assertTrue(raw.areSuspended(listOf(cardId)).single())
    }

    @Test
    fun `permanent deletion accepts only recycled notes and cannot be undone`() = runTest {
        val raw = FakeAnkiRepository()
        val safe = SafeAnkiRepository(raw, InMemoryOperationStore())
        val basic = safe.listNoteTypes().first { it.name == "Basic" }
        val noteId = safe.addNote(
            AddGenericNoteRequest("Delete", basic.id, mapOf("Front" to "Q", "Back" to "A"))
        ).noteId!!

        try {
            safe.permanentlyDeleteTrashedNotes(listOf(noteId))
            throw AssertionError("Expected permanent delete to reject a non-recycled note")
        } catch (_: OperationSafetyException) {
            // expected
        }

        val cardId = raw.getCards(limit = 10).single().id
        raw.changeDeck(listOf(cardId), SafeAnkiRepository.TRASH_DECK_NAME)
        raw.addTags(listOf(noteId), listOf("mcp-trash::forged"))
        try {
            safe.permanentlyDeleteTrashedNotes(listOf(noteId))
            throw AssertionError("Expected permanent delete to reject a forged recycle marker")
        } catch (_: OperationSafetyException) {
            // expected
        }
        raw.changeDeck(listOf(cardId), "Delete")
        raw.removeTags(listOf(noteId), listOf("mcp-trash::forged"))

        assertEquals(1, safe.deleteNotes(listOf(noteId)))
        assertEquals(1, safe.permanentlyDeleteTrashedNotes(listOf(noteId)))
        assertTrue(raw.notesInfo(listOf(noteId)).isEmpty())
        val permanent = safe.listOperations(10).first { it.type == AnkiOperationType.PERMANENT_DELETE }
        assertFalse(permanent.undoable)
        assertEquals(AnkiOperationStatus.COMPLETED, permanent.status)
    }

    @Test
    fun `operation timestamps stay newer than persisted history after restart or clock rollback`() = runTest {
        val store = InMemoryOperationStore()
        store.upsert(
            AnkiOperationRecord(
                id = "old",
                type = AnkiOperationType.TAGS,
                source = "test",
                status = AnkiOperationStatus.COMPLETED,
                createdAt = 100L,
                undoable = false,
                affectedCount = 0
            )
        )
        val safe = SafeAnkiRepository(FakeAnkiRepository(), store, clock = { 50L })
        val basic = safe.listNoteTypes().first { it.name == "Basic" }

        safe.addNote(AddGenericNoteRequest("Clock", basic.id, mapOf("Front" to "Q", "Back" to "A")))

        assertTrue(store.list(10).first().createdAt > 100L)
    }

    @Test
    fun `active recycle records survive normal history trimming`() = runTest {
        val store = InMemoryOperationStore()
        store.upsert(
            AnkiOperationRecord(
                id = "active-trash",
                type = AnkiOperationType.TRASH,
                source = "delete_notes",
                status = AnkiOperationStatus.COMPLETED,
                createdAt = 1L,
                undoable = true,
                affectedCount = 1,
                noteIds = listOf(42L),
                markerTag = "mcp-trash::active"
            )
        )
        repeat(150) { index ->
            store.upsert(
                AnkiOperationRecord(
                    id = "regular-$index",
                    type = AnkiOperationType.UNDO,
                    source = "test",
                    status = AnkiOperationStatus.COMPLETED,
                    createdAt = index + 2L,
                    undoable = false,
                    affectedCount = 0
                )
            )
        }

        val all = store.list(Int.MAX_VALUE)
        assertTrue(all.any { it.id == "active-trash" })
        assertEquals(101, all.size)
    }

    @Test
    fun `file operation store survives a new instance`() = runTest {
        val directory = Files.createTempDirectory("anki-operation-store-").toFile()
        try {
            val file = File(directory, "history.json")
            val record = AnkiOperationRecord(
                id = "op-1",
                type = AnkiOperationType.TAGS,
                source = "test",
                status = AnkiOperationStatus.COMPLETED,
                createdAt = 123L,
                completedAt = 124L,
                undoable = true,
                affectedCount = 1,
                noteIds = listOf(42L),
                noteSnapshots = listOf(
                    NoteUndoSnapshot(42L, fields = mapOf("Front" to "text"), tags = listOf("tag"))
                )
            )
            FileOperationStore(file).upsert(record)

            val loaded = FileOperationStore(file).list(10).single()
            assertEquals(record, loaded)
        } finally {
            directory.deleteRecursively()
        }
    }
}
