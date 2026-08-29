package xyz.chenmilin.ankimcpbridge.server

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.util.UUID

sealed class ConfirmationDecision {
    data class Preview(
        val token: String,
        val operation: String,
        val affectedCount: Int,
        val target: String?,
        val expiresAt: Long
    ) : ConfirmationDecision()

    data object Confirmed : ConfirmationDecision()

    data class Invalid(val message: String) : ConfirmationDecision()
}

/** One-time, short-lived confirmations prevent a model from skipping the preview step. */
class MutationConfirmationStore(
    private val clock: () -> Long = System::currentTimeMillis,
    private val tokenFactory: () -> String = { UUID.randomUUID().toString() }
) {
    private data class Entry(
        val token: String,
        val operation: String,
        val fingerprint: String,
        val affectedCount: Int,
        val target: String?,
        val expiresAt: Long
    )

    private val entries = mutableMapOf<String, Entry>()

    @Synchronized
    fun check(
        operation: String,
        arguments: JsonObject?,
        affectedCount: Int,
        target: String? = null,
        extraFingerprint: String = ""
    ): ConfirmationDecision {
        val now = clock()
        entries.values.removeAll { it.expiresAt <= now }
        val providedToken = arguments?.get("confirmationToken")?.jsonPrimitive?.contentOrNull
            ?: arguments?.get("confirmation_token")?.jsonPrimitive?.contentOrNull
        val fingerprint = fingerprint(
            operation = operation,
            arguments = arguments,
            affectedCount = affectedCount,
            target = target,
            extra = extraFingerprint
        )

        if (providedToken != null) {
            val entry = entries[providedToken]
                ?: return ConfirmationDecision.Invalid("Confirmation token is missing, expired, or already used")
            entries.remove(providedToken)
            if (entry.operation != operation || entry.fingerprint != fingerprint) {
                return ConfirmationDecision.Invalid("The confirmed operation no longer matches this request; preview it again")
            }
            return ConfirmationDecision.Confirmed
        }

        val token = tokenFactory()
        val expiresAt = now + CONFIRMATION_TTL_MS
        entries[token] = Entry(token, operation, fingerprint, affectedCount, target, expiresAt)
        return ConfirmationDecision.Preview(token, operation, affectedCount, target, expiresAt)
    }

    private fun fingerprint(
        operation: String,
        arguments: JsonObject?,
        affectedCount: Int,
        target: String?,
        extra: String
    ): String {
        val canonical = canonicalJson(arguments.withoutConfirmationToken())
        val value = "$operation\n$affectedCount\n${target.orEmpty()}\n$extra\n$canonical"
        return MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val CONFIRMATION_TTL_MS = 10 * 60 * 1000L
    }
}

fun confirmationPreviewResult(
    preview: ConfirmationDecision.Preview,
    details: Map<String, JsonElement> = emptyMap()
): McpToolCallResult {
    val json = JsonObject(
        mapOf(
            "status" to JsonPrimitive("preview"),
            "requiresConfirmation" to JsonPrimitive(true),
            "requiresUserConfirmation" to JsonPrimitive(true),
            "operation" to JsonPrimitive(preview.operation),
            "affectedCount" to JsonPrimitive(preview.affectedCount),
            "target" to (preview.target?.let(::JsonPrimitive) ?: JsonNull),
            "confirmationToken" to JsonPrimitive(preview.token),
            "expiresAt" to JsonPrimitive(preview.expiresAt),
            "nextStep" to JsonPrimitive(
                "Show this preview to the user and wait for explicit confirmation. Only then call the same tool with unchanged arguments and this confirmationToken"
            )
        ) + details
    )
    return McpToolCallResult(listOf(McpToolContent(text = json.toString())))
}

fun confirmationInvalidResult(invalid: ConfirmationDecision.Invalid): McpToolCallResult {
    val json = JsonObject(
        mapOf(
            "code" to JsonPrimitive(BusinessErrorCodes.CONFIRMATION_INVALID),
            "message" to JsonPrimitive(invalid.message),
            "requiresNewPreview" to JsonPrimitive(true)
        )
    )
    return McpToolCallResult(listOf(McpToolContent(text = json.toString())), isError = true)
}

fun confirmationTokenSchema(): JsonObject = JsonObject(
    mapOf(
        "type" to JsonPrimitive("string"),
        "description" to JsonPrimitive("One-time token returned by this tool's preview response")
    )
)

private fun JsonObject?.withoutConfirmationToken(): JsonObject {
    if (this == null) return JsonObject(emptyMap())
    return JsonObject(filterKeys { it != "confirmationToken" && it != "confirmation_token" })
}

private fun canonicalJson(element: JsonElement): String = when (element) {
    is JsonObject -> element.entries.sortedBy { it.key }.joinToString(prefix = "{", postfix = "}") {
        "${JsonPrimitive(it.key)}:${canonicalJson(it.value)}"
    }
    is JsonArray -> element.joinToString(prefix = "[", postfix = "]") { canonicalJson(it) }
    else -> element.toString()
}
