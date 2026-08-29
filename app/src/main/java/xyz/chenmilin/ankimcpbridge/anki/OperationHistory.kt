package xyz.chenmilin.ankimcpbridge.anki

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

enum class AnkiOperationType {
    ADD,
    UPDATE_FIELDS,
    TAGS,
    MOVE,
    TRASH,
    PERMANENT_DELETE,
    UNDO
}

enum class AnkiOperationStatus {
    PENDING,
    COMPLETED,
    FAILED,
    UNDOING,
    UNDONE
}

data class NoteUndoSnapshot(
    val noteId: Long,
    val fields: Map<String, String> = emptyMap(),
    val tags: List<String> = emptyList()
)

data class CardUndoSnapshot(
    val cardId: Long,
    val noteId: Long,
    val deckName: String,
    val suspended: Boolean
)

data class AnkiOperationRecord(
    val id: String,
    val type: AnkiOperationType,
    val source: String,
    val status: AnkiOperationStatus,
    val createdAt: Long,
    val completedAt: Long? = null,
    val undoneAt: Long? = null,
    val undoable: Boolean,
    val affectedCount: Int,
    val noteIds: List<Long> = emptyList(),
    val cardIds: List<Long> = emptyList(),
    val targetDeck: String? = null,
    val markerTag: String? = null,
    val noteSnapshots: List<NoteUndoSnapshot> = emptyList(),
    val cardSnapshots: List<CardUndoSnapshot> = emptyList(),
    val message: String? = null
)

data class UndoOperationResult(
    val success: Boolean,
    val operationId: String?,
    val operationType: AnkiOperationType?,
    val affectedCount: Int,
    val message: String
)

interface OperationStore {
    suspend fun list(limit: Int = 100): List<AnkiOperationRecord>
    suspend fun upsert(record: AnkiOperationRecord)
}

class InMemoryOperationStore : OperationStore {
    private val mutex = Mutex()
    private val records = mutableListOf<AnkiOperationRecord>()

    override suspend fun list(limit: Int): List<AnkiOperationRecord> = mutex.withLock {
        records.sortedByDescending { it.createdAt }.take(limit.coerceAtLeast(1))
    }

    override suspend fun upsert(record: AnkiOperationRecord) = mutex.withLock {
        val index = records.indexOfFirst { it.id == record.id }
        if (index >= 0) records[index] = record else records.add(record)
        trimOldRecords(records)
    }
}

/**
 * Stores undo data in the app's private files directory. The file is never exported and is
 * replaced atomically, so a process restart does not lose the most recent reversible operation.
 */
class FileOperationStore(private val file: File) : OperationStore {
    private val mutex = Mutex()

    override suspend fun list(limit: Int): List<AnkiOperationRecord> = mutex.withLock {
        readRecords().sortedByDescending { it.createdAt }.take(limit.coerceAtLeast(1))
    }

    override suspend fun upsert(record: AnkiOperationRecord) = mutex.withLock {
        val records = readRecords().toMutableList()
        val index = records.indexOfFirst { it.id == record.id }
        if (index >= 0) records[index] = record else records.add(record)
        trimOldRecords(records)
        writeRecords(records)
    }

    private fun readRecords(): List<AnkiOperationRecord> {
        if (!file.exists()) return emptyList()
        val text = file.readText(Charsets.UTF_8)
        if (text.isBlank()) return emptyList()
        return try {
            Json.parseToJsonElement(text).jsonArray.map { it.toOperationRecord() }
        } catch (e: Exception) {
            throw IllegalStateException("Operation history is unreadable; refusing unsafe mutation", e)
        }
    }

    private fun writeRecords(records: List<AnkiOperationRecord>) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(JsonArray(records.map { it.toJson() }).toString(), Charsets.UTF_8)
        try {
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: UnsupportedOperationException) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

private const val MAX_RECENT_OPERATION_RECORDS = 100

private fun trimOldRecords(records: MutableList<AnkiOperationRecord>) {
    if (records.size <= MAX_RECENT_OPERATION_RECORDS) return
    val sorted = records.sortedByDescending { it.createdAt }
    val protected = sorted.filter { record ->
        record.status == AnkiOperationStatus.PENDING ||
            record.status == AnkiOperationStatus.UNDOING ||
            (record.status == AnkiOperationStatus.FAILED && record.undoable) ||
            (record.type == AnkiOperationType.TRASH &&
                record.status == AnkiOperationStatus.COMPLETED &&
                !record.markerTag.isNullOrBlank())
    }
    val protectedIds = protected.mapTo(mutableSetOf()) { it.id }
    val recent = sorted.filterNot { it.id in protectedIds }.take(MAX_RECENT_OPERATION_RECORDS)
    records.clear()
    records.addAll((protected + recent).distinctBy { it.id }.sortedByDescending { it.createdAt })
}

private fun AnkiOperationRecord.toJson(): JsonObject = JsonObject(
    mapOf(
        "id" to JsonPrimitive(id),
        "type" to JsonPrimitive(type.name),
        "source" to JsonPrimitive(source),
        "status" to JsonPrimitive(status.name),
        "createdAt" to JsonPrimitive(createdAt),
        "completedAt" to completedAt.jsonOrNull(),
        "undoneAt" to undoneAt.jsonOrNull(),
        "undoable" to JsonPrimitive(undoable),
        "affectedCount" to JsonPrimitive(affectedCount),
        "noteIds" to JsonArray(noteIds.map(::JsonPrimitive)),
        "cardIds" to JsonArray(cardIds.map(::JsonPrimitive)),
        "targetDeck" to targetDeck.jsonOrNull(),
        "markerTag" to markerTag.jsonOrNull(),
        "noteSnapshots" to JsonArray(noteSnapshots.map { snapshot ->
            JsonObject(
                mapOf(
                    "noteId" to JsonPrimitive(snapshot.noteId),
                    "fields" to JsonObject(snapshot.fields.mapValues { JsonPrimitive(it.value) }),
                    "tags" to JsonArray(snapshot.tags.map(::JsonPrimitive))
                )
            )
        }),
        "cardSnapshots" to JsonArray(cardSnapshots.map { snapshot ->
            JsonObject(
                mapOf(
                    "cardId" to JsonPrimitive(snapshot.cardId),
                    "noteId" to JsonPrimitive(snapshot.noteId),
                    "deckName" to JsonPrimitive(snapshot.deckName),
                    "suspended" to JsonPrimitive(snapshot.suspended)
                )
            )
        }),
        "message" to message.jsonOrNull()
    )
)

private fun JsonElement.toOperationRecord(): AnkiOperationRecord {
    val obj = jsonObject
    return AnkiOperationRecord(
        id = obj.requiredString("id"),
        type = enumValueOf(obj.requiredString("type")),
        source = obj.requiredString("source"),
        status = enumValueOf(obj.requiredString("status")),
        createdAt = obj.requiredLong("createdAt"),
        completedAt = obj["completedAt"]?.jsonPrimitive?.longOrNull,
        undoneAt = obj["undoneAt"]?.jsonPrimitive?.longOrNull,
        undoable = obj["undoable"]?.jsonPrimitive?.booleanOrNull ?: false,
        affectedCount = obj["affectedCount"]?.jsonPrimitive?.intOrNull ?: 0,
        noteIds = obj.longList("noteIds"),
        cardIds = obj.longList("cardIds"),
        targetDeck = obj["targetDeck"]?.jsonPrimitive?.contentOrNull,
        markerTag = obj["markerTag"]?.jsonPrimitive?.contentOrNull,
        noteSnapshots = obj["noteSnapshots"]?.jsonArray?.map { item ->
            val snapshot = item.jsonObject
            NoteUndoSnapshot(
                noteId = snapshot.requiredLong("noteId"),
                fields = snapshot["fields"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content } ?: emptyMap(),
                tags = snapshot.stringList("tags")
            )
        } ?: emptyList(),
        cardSnapshots = obj["cardSnapshots"]?.jsonArray?.map { item ->
            val snapshot = item.jsonObject
            CardUndoSnapshot(
                cardId = snapshot.requiredLong("cardId"),
                noteId = snapshot.requiredLong("noteId"),
                deckName = snapshot.requiredString("deckName"),
                suspended = snapshot["suspended"]?.jsonPrimitive?.booleanOrNull ?: false
            )
        } ?: emptyList(),
        message = obj["message"]?.jsonPrimitive?.contentOrNull
    )
}

private fun JsonObject.requiredString(name: String): String =
    this[name]?.jsonPrimitive?.contentOrNull ?: error("Missing operation field: $name")

private fun JsonObject.requiredLong(name: String): Long =
    this[name]?.jsonPrimitive?.longOrNull ?: error("Missing operation field: $name")

private fun JsonObject.longList(name: String): List<Long> =
    this[name]?.jsonArray?.mapNotNull { it.jsonPrimitive.longOrNull } ?: emptyList()

private fun JsonObject.stringList(name: String): List<String> =
    this[name]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()

private fun Long?.jsonOrNull(): JsonElement = this?.let(::JsonPrimitive) ?: JsonNull
private fun String?.jsonOrNull(): JsonElement = this?.let(::JsonPrimitive) ?: JsonNull
