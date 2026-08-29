package xyz.chenmilin.ankimcpbridge.anki

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

/**
 * Safety layer for every mutation exposed by the bridge.
 *
 * The wrapped repository remains the low-level AnkiDroid adapter. This class serializes writes,
 * records undo data before mutation, implements a reversible recycle-bin delete, and exposes the
 * operation history used by MCP safety tools.
 */
class SafeAnkiRepository(
    private val delegate: AnkiRepository,
    private val operationStore: OperationStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idFactory: () -> String = { UUID.randomUUID().toString() }
) : AnkiRepository by delegate {

    private val mutationMutex = Mutex()
    private var lastTimestamp = Long.MIN_VALUE
    private var timestampInitialized = false

    companion object {
        const val TRASH_DECK_NAME = "MCP::Trash"
        private const val TRASH_TAG_PREFIX = "mcp-trash::"
    }

    suspend fun listOperations(limit: Int = 20): List<AnkiOperationRecord> =
        operationStore.list(limit.coerceIn(1, 100))

    suspend fun latestUndoableOperation(): AnkiOperationRecord? =
        operationStore.list(Int.MAX_VALUE).firstOrNull {
            it.status in setOf(AnkiOperationStatus.COMPLETED, AnkiOperationStatus.FAILED) && it.undoable
        }

    override suspend fun addBasicNote(request: AddBasicNoteRequest): AddNoteResult =
        mutationMutex.withLock {
            val pending = beginOperation(
                type = AnkiOperationType.ADD,
                source = "add_basic_note",
                affectedCount = 1,
                targetDeck = request.deck
            )
            try {
                val result = delegate.addBasicNote(request)
                val ids = result.noteId?.let(::listOf).orEmpty()
                completeAddOperation(pending, ids)
                result
            } catch (e: Exception) {
                failOperation(pending, e)
                throw e
            }
        }

    override suspend fun addBasicNotes(request: AddBasicNotesRequest): BatchAddResult =
        mutationMutex.withLock {
            val pending = beginOperation(
                type = AnkiOperationType.ADD,
                source = "add_basic_notes",
                affectedCount = request.notes.size,
                targetDeck = request.deck
            )
            try {
                val result = delegate.addBasicNotes(request)
                completeAddOperation(pending, result.createdNoteIds)
                result
            } catch (e: Exception) {
                failOperation(pending, e)
                throw e
            }
        }

    override suspend fun addNote(request: AddGenericNoteRequest): AddGenericNoteResult =
        mutationMutex.withLock {
            val pending = beginOperation(
                type = AnkiOperationType.ADD,
                source = "add_note",
                affectedCount = 1,
                targetDeck = request.deck
            )
            try {
                val result = delegate.addNote(request)
                val ids = result.noteId?.let(::listOf).orEmpty()
                completeAddOperation(pending, ids)
                result
            } catch (e: Exception) {
                failOperation(pending, e)
                throw e
            }
        }

    override suspend fun addNotes(request: AddGenericNotesRequest): BatchAddGenericResult =
        mutationMutex.withLock {
            val pending = beginOperation(
                type = AnkiOperationType.ADD,
                source = "add_notes",
                affectedCount = request.notes.size,
                targetDeck = request.deck
            )
            try {
                val result = delegate.addNotes(request)
                completeAddOperation(pending, result.createdNoteIds)
                result
            } catch (e: Exception) {
                failOperation(pending, e)
                throw e
            }
        }

    /** One atomic operation for the PC-compatible addNotes tool, even with mixed decks/models. */
    suspend fun addMultipleNotes(requests: List<AddGenericNoteRequest>): List<AddGenericNoteResult> =
        mutationMutex.withLock {
            val target = requests.map { it.deck }.distinct().joinToString(", ")
            val pending = beginOperation(
                type = AnkiOperationType.ADD,
                source = "addNotes",
                affectedCount = requests.size,
                targetDeck = target
            )
            val results = mutableListOf<AddGenericNoteResult>()
            val insertedIds = mutableListOf<Long>()
            try {
                requests.forEach { request ->
                    val result = delegate.addNote(request)
                    result.noteId?.let(insertedIds::add)
                    if (!result.success || result.noteId == null || !result.persisted) {
                        throw OperationSafetyException("A note in the confirmed batch was not persisted")
                    }
                    results.add(result)
                }
                completeAddOperation(pending, insertedIds)
                results
            } catch (e: Exception) {
                failAfterRollback(
                    record = pending.copy(
                        affectedCount = insertedIds.size,
                        noteIds = insertedIds,
                        undoable = insertedIds.isNotEmpty()
                    ),
                    error = e,
                    canRetryUndo = insertedIds.isNotEmpty()
                ) {
                    val existingIds = delegate.notesInfo(insertedIds).map { it.id }
                    val deleted = delegate.deleteNotes(existingIds)
                    if (deleted != existingIds.size || delegate.notesInfo(insertedIds).isNotEmpty()) {
                        throw OperationSafetyException("Batch rollback removed only $deleted/${existingIds.size} existing notes")
                    }
                }
            }
        }

    override suspend fun updateNoteFields(noteId: Long, fields: Map<String, String>): Boolean =
        mutationMutex.withLock {
            val before = delegate.notesInfo(listOf(noteId)).firstOrNull()
            val pending = beginOperation(
                type = AnkiOperationType.UPDATE_FIELDS,
                source = "updateNoteFields",
                affectedCount = if (before == null) 0 else 1,
                noteIds = before?.let { listOf(it.id) }.orEmpty(),
                noteSnapshots = before?.let {
                    listOf(NoteUndoSnapshot(it.id, fields = it.fields, tags = it.tags))
                }.orEmpty()
            )
            try {
                val updated = delegate.updateNoteFields(noteId, fields)
                val after = delegate.notesInfo(listOf(noteId)).firstOrNull()
                val changed = before != null && after != null && before.fields != after.fields
                completeOperation(
                    pending.copy(
                        status = AnkiOperationStatus.COMPLETED,
                        completedAt = nextTimestamp(),
                        affectedCount = if (changed) 1 else 0,
                        undoable = changed,
                        message = if (changed) "Fields updated" else "No fields changed"
                    )
                )
                updated
            } catch (e: Exception) {
                failAfterRollback(pending, e, before != null) {
                    restoreNoteFields(pending.noteSnapshots)
                    verifyUndo(pending)
                }
            }
        }

    override suspend fun addTags(noteIds: List<Long>, tags: List<String>): Int =
        mutateTags(noteIds, source = "addTags") { delegate.addTags(noteIds, tags) }

    override suspend fun removeTags(noteIds: List<Long>, tags: List<String>): Int =
        mutateTags(noteIds, source = "removeTags") { delegate.removeTags(noteIds, tags) }

    override suspend fun replaceTags(
        noteIds: List<Long>,
        tagToReplace: String,
        replaceWithTag: String
    ): Int = mutateTags(noteIds, source = "replaceTags") {
        delegate.replaceTags(noteIds, tagToReplace, replaceWithTag)
    }

    override suspend fun changeDeck(cardIds: List<Long>, deckName: String): Int =
        mutationMutex.withLock {
            val before = cardIds.distinct().take(100).mapNotNull { delegate.presentCard(it) }
            val snapshots = before.map(::cardSnapshot)
            val pending = beginOperation(
                type = AnkiOperationType.MOVE,
                source = "changeDeck",
                affectedCount = before.size,
                cardIds = before.map { it.id },
                cardSnapshots = snapshots,
                targetDeck = deckName
            )
            try {
                val updated = delegate.changeDeck(cardIds, deckName)
                val changedSnapshots = snapshots.filter { snapshot ->
                    delegate.presentCard(snapshot.cardId)?.deckName != snapshot.deckName
                }
                completeOperation(
                    pending.copy(
                        status = AnkiOperationStatus.COMPLETED,
                        completedAt = nextTimestamp(),
                        affectedCount = changedSnapshots.size,
                        cardIds = changedSnapshots.map { it.cardId },
                        cardSnapshots = changedSnapshots,
                        undoable = changedSnapshots.isNotEmpty(),
                        message = "Moved ${changedSnapshots.size} card(s) to $deckName"
                    )
                )
                updated
            } catch (e: Exception) {
                failAfterRollback(pending, e, snapshots.isNotEmpty()) {
                    restoreCardDecks(snapshots)
                    verifyUndo(pending)
                }
            }
        }

    /**
     * Safe delete: move all cards to the recycle deck and add an operation-specific marker tag.
     * Existing tags and suspension state are preserved and verified.
     */
    override suspend fun deleteNotes(noteIds: List<Long>): Int = mutationMutex.withLock {
        val requestedIds = noteIds.filter { it > 0 }.distinct().take(100)
        val notes = delegate.notesInfo(requestedIds)
        if (notes.isEmpty()) return@withLock 0
        val existingIds = notes.map { it.id }.toSet()
        val cards = cardsForNotes(existingIds)
        if (cards.any { it.deckName.isBlank() }) {
            throw OperationSafetyException("Cannot safely recycle a card whose source deck is unknown")
        }

        val operationId = idFactory()
        val markerTag = "$TRASH_TAG_PREFIX${operationId.replace("-", "")}"
        val noteSnapshots = notes.map { NoteUndoSnapshot(it.id, tags = it.tags) }
        val cardSnapshots = cards.map(::cardSnapshot)
        val pending = beginOperation(
            id = operationId,
            type = AnkiOperationType.TRASH,
            source = "delete_notes",
            affectedCount = notes.size,
            noteIds = notes.map { it.id },
            cardIds = cards.map { it.id },
            targetDeck = TRASH_DECK_NAME,
            markerTag = markerTag,
            noteSnapshots = noteSnapshots,
            cardSnapshots = cardSnapshots
        )

        try {
            delegate.ensureDeck(TRASH_DECK_NAME)
            if (cards.isNotEmpty()) {
                val moved = delegate.changeDeck(cards.map { it.id }, TRASH_DECK_NAME)
                if (moved < cards.size) throw OperationSafetyException("Only $moved/${cards.size} cards reached the recycle deck")
            }
            val tagged = delegate.addTags(notes.map { it.id }, listOf(markerTag))
            if (tagged < notes.size) throw OperationSafetyException("Only $tagged/${notes.size} notes received the recycle marker")
            verifyTrashed(noteSnapshots, cardSnapshots, markerTag)
            completeOperation(
                pending.copy(
                    status = AnkiOperationStatus.COMPLETED,
                    completedAt = nextTimestamp(),
                    undoable = true,
                    message = "Moved ${notes.size} note(s) to $TRASH_DECK_NAME"
                )
            )
            notes.size
        } catch (e: Exception) {
            failAfterRollback(pending, e, noteSnapshots.isNotEmpty() || cardSnapshots.isNotEmpty()) {
                restoreNoteTags(noteSnapshots)
                restoreCardDecks(cardSnapshots)
                verifyUndo(pending)
            }
        }
    }

    suspend fun permanentlyDeleteTrashedNotes(noteIds: List<Long>): Int = mutationMutex.withLock {
        val ids = noteIds.filter { it > 0 }.distinct().take(100)
        val notes = delegate.notesInfo(ids)
        if (notes.isEmpty()) return@withLock 0
        val cards = cardsForNotes(notes.map { it.id }.toSet())
        val cardsByNote = cards.groupBy { it.noteId }
        val completedTrashRecords = operationStore.list(Int.MAX_VALUE).filter {
            it.type == AnkiOperationType.TRASH &&
                it.status == AnkiOperationStatus.COMPLETED &&
                !it.markerTag.isNullOrBlank()
        }
        val notTrashed = notes.filter { note ->
            val hasRecordedMarker = completedTrashRecords.any { record ->
                note.id in record.noteIds && record.markerTag in note.tags
            }
            val noteCards = cardsByNote[note.id].orEmpty()
            !hasRecordedMarker || noteCards.isEmpty() || noteCards.any { it.deckName != TRASH_DECK_NAME }
        }
        if (notTrashed.isNotEmpty()) {
            throw OperationSafetyException(
                "Permanent deletion is allowed only after delete_notes moved every note to the recycle bin: ${notTrashed.map { it.id }}"
            )
        }

        val pending = beginOperation(
            type = AnkiOperationType.PERMANENT_DELETE,
            source = "permanently_delete_notes",
            affectedCount = notes.size,
            noteIds = notes.map { it.id },
            cardIds = cards.map { it.id },
            targetDeck = TRASH_DECK_NAME,
            undoable = false
        )
        try {
            val deleted = delegate.deleteNotes(notes.map { it.id })
            val remaining = delegate.notesInfo(notes.map { it.id })
            if (deleted != notes.size || remaining.isNotEmpty()) {
                throw OperationSafetyException("Permanent deletion verified only $deleted/${notes.size} notes")
            }
            completeOperation(
                pending.copy(
                    status = AnkiOperationStatus.COMPLETED,
                    completedAt = nextTimestamp(),
                    affectedCount = deleted,
                    undoable = false,
                    message = "Permanently deleted $deleted recycled note(s)"
                )
            )
            try {
                invalidateUndoForDeletedNotes(notes.map { it.id }.toSet())
            } catch (_: Exception) {
                // The permanent-delete record is already durable. Older undo attempts will safely fail verification.
            }
            deleted
        } catch (e: Exception) {
            failOperation(pending, e)
            throw e
        }
    }

    suspend fun undoOperation(operationId: String): UndoOperationResult = mutationMutex.withLock {
        val record = operationStore.list(Int.MAX_VALUE).firstOrNull { it.id == operationId }
            ?: return@withLock UndoOperationResult(false, operationId, null, 0, "Operation record not found")
        if (record.status !in setOf(AnkiOperationStatus.COMPLETED, AnkiOperationStatus.FAILED) || !record.undoable) {
            return@withLock UndoOperationResult(
                false, record.id, record.type, record.affectedCount, "Operation is not reversible"
            )
        }

        operationStore.upsert(record.copy(status = AnkiOperationStatus.UNDOING))
        try {
            when (record.type) {
                AnkiOperationType.ADD -> {
                    val existingIds = delegate.notesInfo(record.noteIds).map { it.id }
                    val deleted = delegate.deleteNotes(existingIds)
                    if (deleted != existingIds.size || delegate.notesInfo(record.noteIds).isNotEmpty()) {
                        throw OperationSafetyException("Undo add removed only $deleted/${existingIds.size} existing notes")
                    }
                }
                AnkiOperationType.UPDATE_FIELDS -> restoreNoteFields(record.noteSnapshots)
                AnkiOperationType.TAGS -> restoreNoteTags(record.noteSnapshots)
                AnkiOperationType.MOVE -> restoreCardDecks(record.cardSnapshots)
                AnkiOperationType.TRASH -> {
                    restoreNoteTags(record.noteSnapshots)
                    restoreCardDecks(record.cardSnapshots)
                }
                else -> throw OperationSafetyException("Operation type ${record.type} cannot be undone")
            }
            verifyUndo(record)
            val undoneAt = nextTimestamp()
            operationStore.upsert(
                record.copy(
                    status = AnkiOperationStatus.UNDONE,
                    undoneAt = undoneAt,
                    undoable = false,
                    message = "Undone"
                )
            )
            operationStore.upsert(
                AnkiOperationRecord(
                    id = idFactory(),
                    type = AnkiOperationType.UNDO,
                    source = "undo_last_operation",
                    status = AnkiOperationStatus.COMPLETED,
                    createdAt = undoneAt,
                    completedAt = undoneAt,
                    undoable = false,
                    affectedCount = record.affectedCount,
                    noteIds = record.noteIds,
                    cardIds = record.cardIds,
                    message = "Undid ${record.type.name.lowercase()} operation ${record.id}"
                )
            )
            UndoOperationResult(true, record.id, record.type, record.affectedCount, "Operation undone")
        } catch (e: Exception) {
            operationStore.upsert(
                record.copy(
                    status = record.status,
                    message = "Undo failed: ${e.message}"
                )
            )
            UndoOperationResult(false, record.id, record.type, record.affectedCount, e.message ?: "Undo failed")
        }
    }

    private suspend fun mutateTags(
        noteIds: List<Long>,
        source: String,
        mutation: suspend () -> Int
    ): Int = mutationMutex.withLock {
        val before = delegate.notesInfo(noteIds.distinct().take(100))
        val snapshots = before.map { NoteUndoSnapshot(it.id, tags = it.tags) }
        val pending = beginOperation(
            type = AnkiOperationType.TAGS,
            source = source,
            affectedCount = before.size,
            noteIds = before.map { it.id },
            noteSnapshots = snapshots
        )
        try {
            val updated = mutation()
            val after = delegate.notesInfo(before.map { it.id }).associateBy { it.id }
            val changed = snapshots.filter { snapshot -> after[snapshot.noteId]?.tags != snapshot.tags }
            completeOperation(
                pending.copy(
                    status = AnkiOperationStatus.COMPLETED,
                    completedAt = nextTimestamp(),
                    affectedCount = changed.size,
                    noteIds = changed.map { it.noteId },
                    noteSnapshots = changed,
                    undoable = changed.isNotEmpty(),
                    message = "$source changed ${changed.size} note(s)"
                )
            )
            updated
        } catch (e: Exception) {
            failAfterRollback(pending, e, snapshots.isNotEmpty()) {
                restoreNoteTags(snapshots)
                verifyUndo(pending)
            }
        }
    }

    private suspend fun completeAddOperation(pending: AnkiOperationRecord, noteIds: List<Long>) {
        try {
            completeOperation(
                pending.copy(
                    status = AnkiOperationStatus.COMPLETED,
                    completedAt = nextTimestamp(),
                    affectedCount = noteIds.size,
                    noteIds = noteIds,
                    undoable = noteIds.isNotEmpty(),
                    message = "Added ${noteIds.size} note(s)"
                )
            )
        } catch (e: Exception) {
            if (noteIds.isNotEmpty()) delegate.deleteNotes(noteIds)
            failOperation(pending, e)
            throw OperationSafetyException("Added notes were rolled back because the operation record could not be saved", e)
        }
    }

    private suspend fun beginOperation(
        id: String = idFactory(),
        type: AnkiOperationType,
        source: String,
        affectedCount: Int,
        noteIds: List<Long> = emptyList(),
        cardIds: List<Long> = emptyList(),
        targetDeck: String? = null,
        markerTag: String? = null,
        noteSnapshots: List<NoteUndoSnapshot> = emptyList(),
        cardSnapshots: List<CardUndoSnapshot> = emptyList(),
        undoable: Boolean = true
    ): AnkiOperationRecord {
        val record = AnkiOperationRecord(
            id = id,
            type = type,
            source = source,
            status = AnkiOperationStatus.PENDING,
            createdAt = nextTimestamp(),
            undoable = undoable,
            affectedCount = affectedCount,
            noteIds = noteIds,
            cardIds = cardIds,
            targetDeck = targetDeck,
            markerTag = markerTag,
            noteSnapshots = noteSnapshots,
            cardSnapshots = cardSnapshots
        )
        operationStore.upsert(record)
        return record
    }

    private suspend fun completeOperation(record: AnkiOperationRecord) {
        operationStore.upsert(record)
    }

    private suspend fun failOperation(
        record: AnkiOperationRecord,
        error: Exception,
        undoable: Boolean = false
    ) {
        try {
            operationStore.upsert(
                record.copy(
                    status = AnkiOperationStatus.FAILED,
                    completedAt = nextTimestamp(),
                    undoable = undoable,
                    message = error.message ?: error.javaClass.simpleName
                )
            )
        } catch (_: Exception) {
            // Preserve the original mutation error. A corrupt operation log already blocks beginOperation.
        }
    }

    private suspend fun failAfterRollback(
        record: AnkiOperationRecord,
        error: Exception,
        canRetryUndo: Boolean,
        rollback: suspend () -> Unit
    ): Nothing {
        val rollbackError = try {
            rollback()
            null
        } catch (e: Exception) {
            e
        }
        if (rollbackError == null) {
            failOperation(record, error)
            throw error
        }

        val combined = OperationSafetyException(
            "${error.message ?: "Mutation failed"}; automatic rollback also failed: ${rollbackError.message}",
            error
        )
        failOperation(record, combined, undoable = canRetryUndo)
        throw combined
    }

    private suspend fun cardsForNotes(noteIds: Set<Long>): List<AnkiCardInfo> {
        if (noteIds.isEmpty()) return emptyList()
        return delegate.getCards(limit = Int.MAX_VALUE).filter { it.noteId in noteIds }
    }

    private suspend fun nextTimestamp(): Long {
        if (!timestampInitialized) {
            lastTimestamp = operationStore.list(Int.MAX_VALUE).maxOfOrNull { it.createdAt } ?: Long.MIN_VALUE
            timestampInitialized = true
        }
        val candidate = clock()
        val next = if (candidate <= lastTimestamp) lastTimestamp + 1 else candidate
        lastTimestamp = next
        return next
    }

    private fun cardSnapshot(card: AnkiCardInfo): CardUndoSnapshot = CardUndoSnapshot(
        cardId = card.id,
        noteId = card.noteId,
        deckName = card.deckName,
        suspended = card.queue == -1
    )

    private suspend fun restoreNoteFields(snapshots: List<NoteUndoSnapshot>) {
        snapshots.forEach { snapshot ->
            if (snapshot.fields.isNotEmpty() && !delegate.updateNoteFields(snapshot.noteId, snapshot.fields)) {
                throw OperationSafetyException("Failed to restore fields for note ${snapshot.noteId}")
            }
        }
    }

    private suspend fun restoreNoteTags(snapshots: List<NoteUndoSnapshot>) {
        snapshots.forEach { snapshot ->
            val current = delegate.notesInfo(listOf(snapshot.noteId)).firstOrNull() ?: return@forEach
            if (current.tags.isNotEmpty()) delegate.removeTags(listOf(snapshot.noteId), current.tags)
            if (snapshot.tags.isNotEmpty()) delegate.addTags(listOf(snapshot.noteId), snapshot.tags)
        }
    }

    private suspend fun restoreCardDecks(snapshots: List<CardUndoSnapshot>) {
        snapshots.groupBy { it.deckName }.forEach { (deckName, cards) ->
            if (deckName.isBlank()) throw OperationSafetyException("Cannot restore an unknown source deck")
            val moved = delegate.changeDeck(cards.map { it.cardId }, deckName)
            if (moved < cards.size) {
                throw OperationSafetyException("Only $moved/${cards.size} cards returned to $deckName")
            }
        }
    }

    private suspend fun verifyTrashed(
        notes: List<NoteUndoSnapshot>,
        cards: List<CardUndoSnapshot>,
        markerTag: String
    ) {
        val currentNotes = delegate.notesInfo(notes.map { it.noteId }).associateBy { it.id }
        notes.forEach { snapshot ->
            val current = currentNotes[snapshot.noteId]
                ?: throw OperationSafetyException("Note ${snapshot.noteId} disappeared while moving to recycle bin")
            if (!current.tags.containsAll(snapshot.tags) || markerTag !in current.tags) {
                throw OperationSafetyException("Tags were not preserved for note ${snapshot.noteId}")
            }
        }
        cards.forEach { snapshot ->
            val current = delegate.presentCard(snapshot.cardId)
                ?: throw OperationSafetyException("Card ${snapshot.cardId} disappeared while moving to recycle bin")
            if (current.deckName != TRASH_DECK_NAME || (current.queue == -1) != snapshot.suspended) {
                throw OperationSafetyException("Deck or suspension state was not preserved for card ${snapshot.cardId}")
            }
        }
    }

    private suspend fun verifyUndo(record: AnkiOperationRecord) {
        when (record.type) {
            AnkiOperationType.ADD -> {
                if (delegate.notesInfo(record.noteIds).isNotEmpty()) {
                    throw OperationSafetyException("Added notes are still present after undo")
                }
            }
            AnkiOperationType.UPDATE_FIELDS -> {
                val current = delegate.notesInfo(record.noteIds).associateBy { it.id }
                if (record.noteSnapshots.any { current[it.noteId]?.fields != it.fields }) {
                    throw OperationSafetyException("Field restore verification failed")
                }
            }
            AnkiOperationType.TAGS, AnkiOperationType.TRASH -> {
                val current = delegate.notesInfo(record.noteIds).associateBy { it.id }
                if (record.noteSnapshots.any { current[it.noteId]?.tags != it.tags }) {
                    throw OperationSafetyException("Tag restore verification failed")
                }
                if (record.type == AnkiOperationType.TRASH) verifyCardRestore(record.cardSnapshots)
            }
            AnkiOperationType.MOVE -> verifyCardRestore(record.cardSnapshots)
            else -> Unit
        }
    }

    private suspend fun verifyCardRestore(snapshots: List<CardUndoSnapshot>) {
        snapshots.forEach { snapshot ->
            val current = delegate.presentCard(snapshot.cardId)
                ?: throw OperationSafetyException("Card ${snapshot.cardId} is missing after restore")
            if (current.deckName != snapshot.deckName || (current.queue == -1) != snapshot.suspended) {
                throw OperationSafetyException("Card ${snapshot.cardId} did not return to its original state")
            }
        }
    }

    private suspend fun invalidateUndoForDeletedNotes(noteIds: Set<Long>) {
        operationStore.list(Int.MAX_VALUE)
            .filter { it.undoable && it.noteIds.any(noteIds::contains) }
            .forEach { record ->
                operationStore.upsert(
                    record.copy(
                        undoable = false,
                        markerTag = if (record.type == AnkiOperationType.TRASH) null else record.markerTag,
                        message = "Cannot undo because affected notes were permanently deleted"
                    )
                )
            }
    }
}

class OperationSafetyException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** One process-wide instance keeps operation ordering consistent between the UI and MCP service. */
object AnkiRepositoryProvider {
    @Volatile
    private var instance: SafeAnkiRepository? = null

    fun get(context: Context): SafeAnkiRepository = instance ?: synchronized(this) {
        instance ?: SafeAnkiRepository(
            delegate = AnkiDroidRepository(context.applicationContext),
            operationStore = FileOperationStore(
                File(context.applicationContext.filesDir, "anki_operation_history.json")
            )
        ).also { instance = it }
    }
}
