package xyz.chenmilin.ankimcpbridge.server

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Test

class MutationConfirmationStoreTest {

    @Test
    fun `confirmation requires preview and token is one time`() {
        val store = MutationConfirmationStore(clock = { 1_000L }, tokenFactory = { "token-1" })
        val arguments = JsonObject(mapOf("deck" to JsonPrimitive("Target")))

        val preview = store.check("move", arguments, affectedCount = 2, target = "Target")
        assertTrue(preview is ConfirmationDecision.Preview)

        val confirmedArgs = JsonObject(
            mapOf(
                "deck" to JsonPrimitive("Target"),
                "confirmationToken" to JsonPrimitive("token-1")
            )
        )
        assertTrue(store.check("move", confirmedArgs, 2, "Target") is ConfirmationDecision.Confirmed)
        assertTrue(store.check("move", confirmedArgs, 2, "Target") is ConfirmationDecision.Invalid)
    }

    @Test
    fun `confirmation rejects changed count or state and consumes the mismatched token`() {
        val store = MutationConfirmationStore(clock = { 1_000L }, tokenFactory = { "token-2" })
        val arguments = JsonObject(mapOf("deck" to JsonPrimitive("A")))
        store.check("move", arguments, affectedCount = 2, target = "A")
        val confirmedArgs = JsonObject(
            mapOf(
                "confirmationToken" to JsonPrimitive("token-2"),
                "deck" to JsonPrimitive("A")
            )
        )

        assertTrue(store.check("move", confirmedArgs, 3, "A") is ConfirmationDecision.Invalid)
        assertTrue(store.check("move", confirmedArgs, 2, "A") is ConfirmationDecision.Invalid)

        val stateStore = MutationConfirmationStore(clock = { 1_000L }, tokenFactory = { "token-3" })
        stateStore.check("move", arguments, affectedCount = 2, target = "A", extraFingerprint = "deck-before")
        val stateArgs = JsonObject(
            mapOf(
                "confirmationToken" to JsonPrimitive("token-3"),
                "deck" to JsonPrimitive("A")
            )
        )
        assertTrue(
            stateStore.check("move", stateArgs, 2, "A", extraFingerprint = "deck-after") is ConfirmationDecision.Invalid
        )
    }

    @Test
    fun `confirmation token expires after ten minutes`() {
        var now = 1_000L
        val store = MutationConfirmationStore(clock = { now }, tokenFactory = { "token-expired" })
        val arguments = JsonObject(mapOf("deck" to JsonPrimitive("A")))
        store.check("move", arguments, affectedCount = 2, target = "A")
        now += 10 * 60 * 1000L
        val confirmedArgs = JsonObject(
            mapOf(
                "deck" to JsonPrimitive("A"),
                "confirmationToken" to JsonPrimitive("token-expired")
            )
        )

        assertTrue(store.check("move", confirmedArgs, 2, "A") is ConfirmationDecision.Invalid)
    }
}
