package xyz.chenmilin.ankimcpbridge.server.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import xyz.chenmilin.ankimcpbridge.anki.OperationSafetyException
import xyz.chenmilin.ankimcpbridge.anki.SafeAnkiRepository
import xyz.chenmilin.ankimcpbridge.server.BusinessErrorCodes
import xyz.chenmilin.ankimcpbridge.server.ConfirmationDecision
import xyz.chenmilin.ankimcpbridge.server.McpTool
import xyz.chenmilin.ankimcpbridge.server.McpToolCallResult
import xyz.chenmilin.ankimcpbridge.server.McpToolContent
import xyz.chenmilin.ankimcpbridge.server.McpToolDef
import xyz.chenmilin.ankimcpbridge.server.MutationConfirmationStore
import xyz.chenmilin.ankimcpbridge.server.confirmationInvalidResult
import xyz.chenmilin.ankimcpbridge.server.confirmationPreviewResult
import xyz.chenmilin.ankimcpbridge.server.confirmationTokenSchema

class ListOperationsTool(private val safeRepository: SafeAnkiRepository) : McpTool {
    override val definition = McpToolDef(
        name = "list_operations",
        description = "List recent add, edit, move, tag, recycle, permanent-delete and undo records. Card contents are not returned.",
        inputSchema = JsonObject(
            mapOf(
                "type" to JsonPrimitive("object"),
                "properties" to JsonObject(
                    mapOf(
                        "limit" to JsonObject(
                            mapOf(
                                "type" to JsonPrimitive("integer"),
                                "minimum" to JsonPrimitive(1),
                                "maximum" to JsonPrimitive(100)
                            )
                        )
                    )
                ),
                "required" to JsonArray(emptyList())
            )
        )
    )

    override suspend fun call(arguments: JsonObject?): McpToolCallResult = try {
        val limit = arguments?.get("limit")?.jsonPrimitive?.intOrNull?.coerceIn(1, 100) ?: 20
        val records = safeRepository.listOperations(limit)
        val json = JsonObject(
            mapOf(
                "count" to JsonPrimitive(records.size),
                "operations" to JsonArray(records.map { record ->
                    JsonObject(
                        mapOf(
                            "operationId" to JsonPrimitive(record.id),
                            "type" to JsonPrimitive(record.type.name.lowercase()),
                            "source" to JsonPrimitive(record.source),
                            "status" to JsonPrimitive(record.status.name.lowercase()),
                            "createdAt" to JsonPrimitive(record.createdAt),
                            "completedAt" to (record.completedAt?.let(::JsonPrimitive) ?: JsonNull),
                            "undoable" to JsonPrimitive(record.undoable),
                            "affectedCount" to JsonPrimitive(record.affectedCount),
                            "noteIds" to JsonArray(record.noteIds.map(::JsonPrimitive)),
                            "cardIds" to JsonArray(record.cardIds.map(::JsonPrimitive)),
                            "targetDeck" to (record.targetDeck?.let(::JsonPrimitive) ?: JsonNull),
                            "message" to (record.message?.let(::JsonPrimitive) ?: JsonNull)
                        )
                    )
                })
            )
        )
        McpToolCallResult(listOf(McpToolContent(text = json.toString())))
    } catch (e: Exception) {
        businessError(BusinessErrorCodes.INTERNAL_ERROR, e.message ?: "Failed to read operation history")
    }
}

class UndoLastOperationTool(
    private val safeRepository: SafeAnkiRepository,
    private val confirmations: MutationConfirmationStore
) : McpTool {
    override val definition = McpToolDef(
        name = "undo_last_operation",
        description = "Preview and then undo the most recent reversible add, field edit, tag change, card move or recycle operation.",
        inputSchema = JsonObject(
            mapOf(
                "type" to JsonPrimitive("object"),
                "properties" to JsonObject(mapOf("confirmationToken" to confirmationTokenSchema())),
                "required" to JsonArray(emptyList())
            )
        )
    )

    override suspend fun call(arguments: JsonObject?): McpToolCallResult {
        val operation = try {
            safeRepository.latestUndoableOperation()
        } catch (e: Exception) {
            return businessError(BusinessErrorCodes.INTERNAL_ERROR, e.message ?: "Failed to read operation history")
        } ?: return businessError(BusinessErrorCodes.NOTHING_TO_UNDO, "No reversible operation is available")

        return when (
            val decision = confirmations.check(
                operation = "undo_last_operation",
                arguments = arguments,
                affectedCount = operation.affectedCount,
                target = operation.targetDeck,
                extraFingerprint = operation.id
            )
        ) {
            is ConfirmationDecision.Preview -> confirmationPreviewResult(
                decision,
                mapOf(
                    "undoOperationId" to JsonPrimitive(operation.id),
                    "undoOperationType" to JsonPrimitive(operation.type.name.lowercase()),
                    "source" to JsonPrimitive(operation.source)
                )
            )
            is ConfirmationDecision.Invalid -> confirmationInvalidResult(decision)
            ConfirmationDecision.Confirmed -> {
                val result = safeRepository.undoOperation(operation.id)
                val json = JsonObject(
                    mapOf(
                        "success" to JsonPrimitive(result.success),
                        "operationId" to (result.operationId?.let(::JsonPrimitive) ?: JsonNull),
                        "operationType" to (result.operationType?.name?.lowercase()?.let(::JsonPrimitive) ?: JsonNull),
                        "affectedCount" to JsonPrimitive(result.affectedCount),
                        "message" to JsonPrimitive(result.message)
                    )
                )
                McpToolCallResult(listOf(McpToolContent(text = json.toString())), isError = !result.success)
            }
        }
    }
}

class PermanentlyDeleteNotesTool(
    private val safeRepository: SafeAnkiRepository,
    private val confirmations: MutationConfirmationStore
) : McpTool {
    override val definition = McpToolDef(
        name = "permanently_delete_notes",
        description = "Permanently delete notes that are already in MCP::Trash. Always returns a preview first and cannot be undone.",
        inputSchema = JsonObject(
            mapOf(
                "type" to JsonPrimitive("object"),
                "properties" to JsonObject(
                    mapOf(
                        "noteIds" to JsonObject(mapOf("type" to JsonPrimitive("array"))),
                        "notes" to JsonObject(mapOf("type" to JsonPrimitive("array"))),
                        "confirmationToken" to confirmationTokenSchema()
                    )
                ),
                "required" to JsonArray(emptyList())
            )
        )
    )

    override suspend fun call(arguments: JsonObject?): McpToolCallResult {
        val raw = arguments?.get("noteIds")?.jsonArray ?: arguments?.get("notes")?.jsonArray
            ?: throwToolError(BusinessErrorCodes.INVALID_ARGUMENT, "missing parameter: noteIds")
        val ids = raw.mapNotNull { it.jsonPrimitive.content.toLongOrNull() }.filter { it > 0 }.distinct()
        if (ids.isEmpty()) return businessError(BusinessErrorCodes.INVALID_ARGUMENT, "noteIds must not be empty")
        if (ids.size > 100) return businessError(BusinessErrorCodes.BATCH_TOO_LARGE, "At most 100 notes can be permanently deleted")
        val existingIds = try {
            safeRepository.notesInfo(ids).map { it.id }.sorted()
        } catch (e: Exception) {
            return businessError(BusinessErrorCodes.INTERNAL_ERROR, e.message ?: "Failed to preview notes")
        }

        return when (
            val decision = confirmations.check(
                operation = "permanently_delete_notes",
                arguments = arguments,
                affectedCount = existingIds.size,
                target = SafeAnkiRepository.TRASH_DECK_NAME,
                extraFingerprint = existingIds.joinToString(",")
            )
        ) {
            is ConfirmationDecision.Preview -> confirmationPreviewResult(decision)
            is ConfirmationDecision.Invalid -> confirmationInvalidResult(decision)
            ConfirmationDecision.Confirmed -> try {
                val deleted = safeRepository.permanentlyDeleteTrashedNotes(ids)
                val json = JsonObject(
                    mapOf(
                        "requested" to JsonPrimitive(ids.size),
                        "permanentlyDeleted" to JsonPrimitive(deleted),
                        "missing" to JsonPrimitive((ids.size - deleted).coerceAtLeast(0)),
                        "undoable" to JsonPrimitive(false),
                        "noteIds" to JsonArray(ids.map(::JsonPrimitive))
                    )
                )
                McpToolCallResult(listOf(McpToolContent(text = json.toString())), isError = deleted != ids.size)
            } catch (e: OperationSafetyException) {
                businessError(BusinessErrorCodes.OPERATION_NOT_REVERSIBLE, e.message ?: "Permanent deletion rejected")
            } catch (e: Exception) {
                businessError(BusinessErrorCodes.INTERNAL_ERROR, e.message ?: "Permanent deletion failed")
            }
        }
    }
}
