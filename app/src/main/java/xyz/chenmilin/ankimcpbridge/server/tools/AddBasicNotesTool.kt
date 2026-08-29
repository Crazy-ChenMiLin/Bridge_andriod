package xyz.chenmilin.ankimcpbridge.server.tools

import kotlinx.serialization.json.*
import xyz.chenmilin.ankimcpbridge.anki.*
import xyz.chenmilin.ankimcpbridge.server.*

class AddBasicNotesTool(
    private val ankiRepository: AnkiRepository,
    private val confirmations: MutationConfirmationStore
) : McpTool {

    override val definition = McpToolDef(
        name = "add_basic_notes",
        description = "批量向指定牌组添加 Basic 类型（正面/背面）卡片，一次最多 100 张。首次调用只返回影响数量和目标牌组的预览；必须先展示给用户并等待明确确认，再携带原参数和 confirmationToken 执行。目标牌组不存在时会自动创建。每次写入都必须显式给出 deck。",
        inputSchema = JsonObject(
            mapOf(
                "type" to JsonPrimitive("object"),
                "properties" to JsonObject(
                    mapOf(
                        "deck" to JsonObject(
                            mapOf(
                                "type" to JsonPrimitive("string"),
                                "minLength" to JsonPrimitive(1),
                                "description" to JsonPrimitive("目标牌组名称（必填，不可为空；不存在时自动创建）")
                            )
                        ),
                        "notes" to JsonObject(
                            mapOf(
                                "type" to JsonPrimitive("array"),
                                "description" to JsonPrimitive("卡片列表，每张包含 front、back 和可选的 tags"),
                                "items" to JsonObject(
                                    mapOf(
                                        "type" to JsonPrimitive("object"),
                                        "properties" to JsonObject(
                                            mapOf(
                                                "front" to JsonObject(mapOf("type" to JsonPrimitive("string"))),
                                                "back" to JsonObject(mapOf("type" to JsonPrimitive("string"))),
                                                "tags" to JsonObject(
                                                    mapOf(
                                                        "type" to JsonPrimitive("array"),
                                                        "items" to JsonObject(mapOf("type" to JsonPrimitive("string")))
                                                    )
                                                )
                                            )
                                        ),
                                        "required" to JsonArray(
                                            listOf(JsonPrimitive("front"), JsonPrimitive("back"))
                                        )
                                    )
                                )
                            )
                        ),
                        "confirmationToken" to confirmationTokenSchema()
                    )
                ),
                "required" to JsonArray(listOf(JsonPrimitive("deck"), JsonPrimitive("notes")))
            )
        )
    )

    override suspend fun call(arguments: JsonObject?): McpToolCallResult {
        val deck = arguments?.get("deck")?.jsonPrimitive?.content
            ?: throwToolError(BusinessErrorCodes.INVALID_ARGUMENT, "缺少参数: deck")
        if (deck.isBlank()) {
            return businessError(BusinessErrorCodes.DECK_NAME_EMPTY, "deck 不能为空，必须显式提供目标牌组名称（不存在将自动创建）")
        }
        val notesArray = arguments["notes"]?.jsonArray
            ?: throwToolError(BusinessErrorCodes.INVALID_ARGUMENT, "缺少参数: notes")

        if (notesArray.isEmpty()) {
            return businessError(BusinessErrorCodes.INVALID_ARGUMENT, "notes 不能为空")
        }
        if (notesArray.size > 100) {
            return businessError(BusinessErrorCodes.BATCH_TOO_LARGE, "一次最多添加 100 张卡片，当前: ${notesArray.size}")
        }

        // 解析全部卡片（保留原始顺序，错误索引由 AnkiRepository 按原始下标返回）
        val notes = notesArray.map { noteElement ->
            val noteObj = noteElement.jsonObject
            val front = noteObj["front"]?.jsonPrimitive?.content ?: ""
            val back = noteObj["back"]?.jsonPrimitive?.content ?: ""
            val tags = noteObj["tags"]?.jsonArray?.mapNotNull {
                val s = it.jsonPrimitive.content.trim()
                if (s.isNotBlank()) s else null
            }?.distinct() ?: emptyList()
            SingleNoteRequest(front = front, back = back, tags = tags)
        }

        when (
            val decision = confirmations.check(
                operation = "add_basic_notes",
                arguments = arguments,
                affectedCount = notes.size,
                target = deck.trim()
            )
        ) {
            is ConfirmationDecision.Preview -> return confirmationPreviewResult(decision)
            is ConfirmationDecision.Invalid -> return confirmationInvalidResult(decision)
            ConfirmationDecision.Confirmed -> Unit
        }

        return try {
            val request = AddBasicNotesRequest(deck = deck.trim(), notes = notes)
            val result = ankiRepository.addBasicNotes(request)

            val allErrors = result.errors
            val json = JsonObject(
                mapOf(
                    "requested" to JsonPrimitive(notesArray.size),
                    "submitted" to JsonPrimitive(result.submitted),
                    "succeeded" to JsonPrimitive(result.succeeded),
                    "failed" to JsonPrimitive(result.failed),
                    "noteIds" to JsonArray(result.noteIds.map { JsonPrimitive(it) }),
                    "unverifiedNoteIds" to JsonArray((result.createdNoteIds - result.noteIds.toSet()).map(::JsonPrimitive)),
                    "noteIdsAvailable" to JsonPrimitive(result.noteIdsAvailable),
                    "persisted" to JsonPrimitive(result.persisted),
                    "refreshNotified" to JsonPrimitive(result.refreshNotified),
                    "errors" to JsonArray(allErrors.map { err ->
                        JsonObject(
                            mapOf(
                                "index" to JsonPrimitive(err.index),
                                "code" to JsonPrimitive(err.code),
                                "message" to JsonPrimitive(err.message)
                            )
                        )
                    })
                )
            )
            // 存在失败（预校验未通过 / 批量部分或全部失败）时标记 isError=true
            McpToolCallResult(
                content = listOf(McpToolContent(text = json.toString())),
                isError = result.failed > 0 || (result.createdNoteIds.isNotEmpty() && !result.persisted)
            )
        } catch (e: AnkiDroidNotInstalledException) {
            businessError(BusinessErrorCodes.ANKIDROID_NOT_INSTALLED, e.message ?: "AnkiDroid 未安装")
        } catch (e: AnkiPermissionDeniedException) {
            businessError(BusinessErrorCodes.ANKI_PERMISSION_DENIED, e.message ?: "AnkiDroid 权限未授权")
        } catch (e: ModelNotFoundException) {
            businessError(BusinessErrorCodes.MODEL_NOT_FOUND, e.message ?: "笔记类型未找到")
        } catch (e: Exception) {
            businessError(BusinessErrorCodes.INTERNAL_ERROR, e.message ?: "内部错误")
        }
    }
}
