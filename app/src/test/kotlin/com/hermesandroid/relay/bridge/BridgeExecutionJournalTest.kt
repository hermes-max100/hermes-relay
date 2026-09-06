package com.hermesandroid.relay.bridge

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BridgeExecutionJournalTest {

    private lateinit var journal: BridgeExecutionJournal

    @Before
    fun setUp() {
        journal = BridgeExecutionJournal(
            dataStore = InMemoryPreferencesDataStore(),
            retentionMs = 30L * 24L * 60L * 60L * 1000L,
        )
    }

    @Test
    fun `first claim persists executing state before allowing dispatch`() = runBlocking {
        val result = journal.claim(
            requestId = "req-1",
            fingerprint = "fp-1",
            path = "/send_sms",
            nowMs = 1_000L,
        )

        assertTrue(result is BridgeExecutionJournal.ClaimResult.Proceed)
        assertEquals(
            BridgeExecutionJournal.ExecutionState.EXECUTING,
            journal.record("req-1")?.state,
        )
    }

    @Test
    fun `duplicate nonterminal request fails closed instead of dispatching again`() = runBlocking {
        journal.claim("req-1", "fp-1", "/send_sms", 1_000L)

        val duplicate = journal.claim("req-1", "fp-1", "/send_sms", 1_100L)

        assertTrue(duplicate is BridgeExecutionJournal.ClaimResult.Ambiguous)
    }

    @Test
    fun `same request id with different payload is an idempotency conflict`() = runBlocking {
        journal.claim("req-1", "fp-original", "/tap", 1_000L)

        val conflict = journal.claim("req-1", "fp-changed", "/tap", 1_100L)

        assertTrue(conflict is BridgeExecutionJournal.ClaimResult.Conflict)
    }

    @Test
    fun `terminal response is replayed without reexecution`() = runBlocking {
        val result = buildJsonObject {
            put("ok", true)
            put("message", "sent")
        }
        journal.claim("req-1", "fp-1", "/send_sms", 1_000L)
        journal.complete(
            requestId = "req-1",
            fingerprint = "fp-1",
            status = 200,
            result = result,
            nowMs = 1_200L,
        )

        val duplicate = journal.claim("req-1", "fp-1", "/send_sms", 1_300L)

        assertTrue(duplicate is BridgeExecutionJournal.ClaimResult.ReplayCompleted)
        duplicate as BridgeExecutionJournal.ClaimResult.ReplayCompleted
        assertEquals(200, duplicate.status)
        assertEquals(result, duplicate.result)
    }

    @Test
    fun `mark unknown keeps duplicate from replaying the actuator`() = runBlocking {
        journal.claim("req-1", "fp-1", "/call", 1_000L)
        journal.markUnknown("req-1", "fp-1", "process_recovery", 1_200L)

        val duplicate = journal.claim("req-1", "fp-1", "/call", 1_300L)

        assertTrue(duplicate is BridgeExecutionJournal.ClaimResult.Ambiguous)
        assertEquals(
            BridgeExecutionJournal.ExecutionState.UNKNOWN,
            journal.record("req-1")?.state,
        )
    }

    @Test
    fun `fingerprint is stable across json object key ordering`() {
        val first = buildJsonObject {
            put("to", "+15555550123")
            put("body", "hello")
            put("metadata", buildJsonObject {
                put("b", 2)
                put("a", 1)
            })
        }
        val second = buildJsonObject {
            put("metadata", buildJsonObject {
                put("a", 1)
                put("b", 2)
            })
            put("body", "hello")
            put("to", "+15555550123")
        }

        assertEquals(
            BridgeRequestFingerprint.canonical("POST", "/send_sms", first),
            BridgeRequestFingerprint.canonical("post", "/send_sms", second),
        )
    }

    private class InMemoryPreferencesDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences {
            val next = transform(state.value)
            state.value = next
            return next
        }
    }
}
