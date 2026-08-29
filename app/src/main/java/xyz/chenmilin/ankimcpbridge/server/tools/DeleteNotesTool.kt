package xyz.chenmilin.ankimcpbridge.server.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import xyz.chenmilin.ankimcpbridge.anki.AnkiDroidNotInstalledException
import xyz.chenmilin.ankimcpbridge.anki.AnkiPermissionDeniedException
import xyz.chenmilin.ankimcpbridge.anki.AnkiRepository
import xyz.chenmilin.ankimcpbridge.anki.SafeAnkiRepository
import xyz.chenmilin.ankimcpbridge.server.*

class DeleteNotesTool(
    private val ankiRepository: AnkiRepository,
    private val confirmations: MutationConfirmationStore
) : McpTool {
    override val definition = McpToolDef(
        name = "delete_notes",
        description = "Safely recycle notes by explicit note IDs. Cards move to MCP::Trash while original tags and suspension state are preserved. The first call only previews; repeat it with confirmationToken to execute. Use undo_last_operation to restore. This does not permanently delete data.",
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
        if (raw.isEmpty()) {
            return businessError(BusinessErrorCodes.INVALID_ARGUMENT, "noteIds must not be empty")
        }
        if (raw.size > 100) {
            return businessError(BusinessErrorCodes.BATCH_TOO_LARGE, "delete_notes supports at most 100 note IDs per call")
        }
        val ids = raw.mapNotNull { it.jsonPrimitive.content.toLongOrNull() }
            .filter { it > 0 }
            .distinct()
        if (ids.isEmpty()) {
            return businessError(BusinessErrorCodes.INVALID_ARGUMENT, "noteIds must contain positive integers")
        }
        val existingIds = try {
            ankiRepository.notesInfo(ids).map { it.id }.sorted()
        } catch (e: AnkiDroidNotInstalledException) {
            return businessError(BusinessErrorCodes.ANKIDROID_NOT_INSTALLED, e.message ?: "AnkiDroid not installed")
        } catch (e: AnkiPermissionDeniedException) {
            return businessError(BusinessErrorCodes.ANKI_PERMISSION_DENIED, e.message ?: "AnkiDroid permission denied")
        } catch (e: Exception) {
            return businessError(BusinessErrorCodes.INTERNAL_ERROR, e.message ?: "failed to preview notes")
        }

        when (
            val decision = confirmations.check(
                operation = "delete_notes",
                arguments = arguments,
                affectedCount = existingIds.size,
                target = SafeAnkiRepository.TRASH_DECK_NAME,
                extraFingerprint = existingIds.joinToString(",")
            )
        ) {
            is ConfirmationDecision.Preview -> return confirmationPreviewResult(decision)
            is ConfirmationDecision.Invalid -> return confirmationInvalidResult(decision)
            ConfirmationDecision.Confirmed -> Unit
        }

        return try {
            val trashed = ankiRepository.deleteNotes(ids)
            val json = JsonObject(
                mapOf(
                    "requested" to JsonPrimitive(ids.size),
                    "trashed" to JsonPrimitive(trashed),
                    "permanentlyDeleted" to JsonPrimitive(0),
                    "missing" to JsonPrimitive((ids.size - trashed).coerceAtLeast(0)),
                    "trashDeck" to JsonPrimitive(SafeAnkiRepository.TRASH_DECK_NAME),
                    "undoAvailable" to JsonPrimitive(trashed > 0),
                    "noteIds" to JsonArray(ids.map { JsonPrimitive(it) })
                )
            )
            McpToolCallResult(
                content = listOf(McpToolContent(text = json.toString())),
                isError = trashed != ids.size
            )
        } catch (e: AnkiDroidNotInstalledException) {
            businessError(BusinessErrorCodes.ANKIDROID_NOT_INSTALLED, e.message ?: "AnkiDroid not installed")
        } catch (e: AnkiPermissionDeniedException) {
            businessError(BusinessErrorCodes.ANKI_PERMISSION_DENIED, e.message ?: "AnkiDroid permission denied")
        } catch (e: Exception) {
            businessError(BusinessErrorCodes.INTERNAL_ERROR, e.message ?: "internal error")
        }
    }
}
