/*
 * Convert Android SDK — core/api tests
 * Copyright (c) 2026 Convert Insights, Inc.
 * License: Apache-2.0
 */
package com.convert.sdk.core.api

import com.convert.sdk.core.config.ConvertConfig
import com.convert.sdk.core.port.HttpClient
import com.convert.sdk.core.port.Logger
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

/**
 * CAP-11 — [ApiManager.fetchConfig] retries a failed config fetch.
 *
 * Every test drives `fetchConfig()` under a coroutine test scheduler. The
 * [StandardTestDispatcher] is injected as `ioDispatcher`, so the attempts and
 * the 100 ms / 300 ms waits run on virtual time. A test that passed on a real
 * `Dispatchers.IO` wait would leave [TestScope.testScheduler] at 0 ms.
 *
 * Each test uses its own `sdkKey`: the `fetchConfig(experienceId)` memo is
 * process-wide and keyed by sdkKey.
 */
internal class ApiManagerConfigRetryTest {

    private val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Test
    fun `status 0 then 500 then 200 returns the config after 3 calls and 400 ms`() = runTest {
        val http = SequencedHttpClient(
            Step.Respond(0, ""),
            Step.Respond(500, "upstream down"),
            Step.Respond(200, CONFIG_BODY),
        )
        val logger = RecordingLogger()
        val api = apiManager(http, logger, sdkKey = "sk-retry-recovers")

        val result = api.fetchConfig()

        assertNotNull(result, "the third attempt returns a config")
        assertEquals("acct-retry", result!!.accountId)
        assertEquals(3, http.calls.size, "exactly 3 calls")
        assertEquals(400L, testScheduler.currentTime, "100 ms then 300 ms on the injected dispatcher")
        assertEquals(2, logger.messages("WARN").size, "one warning per failed attempt: ${logger.entries}")
        assertEquals(0, logger.messages("ERROR").size, "no error line: ${logger.entries}")
    }

    @Test
    fun `500 on every call returns null after exactly 3 calls`() = runTest {
        val http = SequencedHttpClient(
            Step.Respond(500, "down"),
            Step.Respond(500, "down"),
            Step.Respond(500, "down"),
            // A 4th answer that must never be requested.
            Step.Respond(200, CONFIG_BODY),
        )
        val api = apiManager(http, RecordingLogger(), sdkKey = "sk-retry-exhausted")

        val result = api.fetchConfig()

        assertNull(result)
        assertEquals(3, http.calls.size, "exactly 3 calls, never a 4th")
    }

    @Test
    fun `404 is final and returns null after exactly 1 call`() = runTest {
        val http = SequencedHttpClient(
            Step.Respond(404, "not found"),
            Step.Respond(200, CONFIG_BODY),
        )
        val api = apiManager(http, RecordingLogger(), sdkKey = "sk-retry-404")

        val result = api.fetchConfig()

        assertNull(result)
        assertEquals(1, http.calls.size, "a 4xx is not retried")
        assertEquals(0L, testScheduler.currentTime, "no wait before returning")
    }

    @Test
    fun `200 with invalid JSON is final and returns null after exactly 1 call`() = runTest {
        val http = SequencedHttpClient(
            Step.Respond(200, "this is not json"),
            Step.Respond(200, CONFIG_BODY),
        )
        val api = apiManager(http, RecordingLogger(), sdkKey = "sk-retry-badjson")

        val result = api.fetchConfig()

        assertNull(result)
        assertEquals(1, http.calls.size, "a parse failure is not retried")
        assertEquals(0L, testScheduler.currentTime, "no wait before returning")
    }

    @Test
    fun `fetchConfig with experienceId makes exactly 1 call on a 500`() = runTest {
        val http = SequencedHttpClient(
            Step.Respond(500, "down"),
            Step.Respond(200, CONFIG_BODY),
        )
        val api = apiManager(http, RecordingLogger(), sdkKey = "sk-retry-preview")

        val result = api.fetchConfig("100123")

        assertNull(result)
        assertEquals(1, http.calls.size, "the preview overload is not retried")
        assertTrue(
            http.calls.single().url.contains("exp=100123"),
            "positive control: the call went through the preview overload: ${http.calls.single().url}",
        )
        assertEquals(0L, testScheduler.currentTime, "no wait before returning")
    }

    @Test
    fun `debug token never appears in a log line when two attempts fail and the third succeeds`() = runTest {
        val token = "dbgCanaryRetry7731"
        val http = SequencedHttpClient(
            Step.Throw(IOException("connection reset")),
            Step.Respond(503, "unavailable"),
            Step.Respond(200, CONFIG_BODY),
        )
        val logger = RecordingLogger()
        val api = apiManager(http, logger, sdkKey = "sk-retry-token", debugToken = token)

        val result = api.fetchConfig()

        assertNotNull(result, "the third attempt returns a config")
        assertEquals(3, http.calls.size, "exactly 3 calls")
        assertTrue(
            http.calls.all { it.url.contains("debug_token=$token") },
            "positive control: every request carried the token: ${http.calls.map { it.url }}",
        )
        assertTrue(
            logger.messages("WARN").size >= 2,
            "positive control: the failed attempts were logged: ${logger.entries}",
        )
        assertFalse(
            logger.entries.any { it.message.contains(token) },
            "no log line holds the debug token: ${logger.entries}",
        )
    }

    // --- Helpers -------------------------------------------------------------

    private fun TestScope.apiManager(
        http: HttpClient,
        logger: Logger,
        sdkKey: String,
        debugToken: String? = null,
    ): ApiManager = ApiManager(
        httpClient = http,
        logger = logger,
        config = ConvertConfig(sdkKey = sdkKey, debugToken = debugToken),
        json = json,
        ioDispatcher = StandardTestDispatcher(testScheduler),
    )

    private sealed interface Step {
        data class Respond(val statusCode: Int, val body: String) : Step
        data class Throw(val error: Throwable) : Step
    }

    /** Answers GETs from [steps] in order and records every call. A call past the end fails the test. */
    private class SequencedHttpClient(vararg steps: Step) : HttpClient {

        data class RecordedCall(val url: String, val headers: Map<String, String>)

        private val queue: ArrayDeque<Step> = ArrayDeque(steps.toList())
        val calls: MutableList<RecordedCall> = mutableListOf()

        override suspend fun get(url: String, headers: Map<String, String>): HttpClient.HttpResponse {
            calls += RecordedCall(url, headers)
            return when (val step = queue.removeFirstOrNull()) {
                is Step.Respond -> HttpClient.HttpResponse(step.statusCode, step.body, emptyMap())
                is Step.Throw -> throw step.error
                null -> throw AssertionError("unexpected call #${calls.size} to $url")
            }
        }

        override suspend fun post(
            url: String,
            body: String,
            headers: Map<String, String>,
        ): HttpClient.HttpResponse = throw AssertionError("config retry tests never POST")
    }

    private class RecordingLogger : Logger {
        data class Entry(val level: String, val message: String)

        val entries: MutableList<Entry> = mutableListOf()

        override fun error(message: String, throwable: Throwable?, tag: String?) {
            entries += Entry("ERROR", message)
        }

        override fun warn(message: String, throwable: Throwable?, tag: String?) {
            entries += Entry("WARN", message)
        }

        override fun info(message: String, tag: String?) {
            entries += Entry("INFO", message)
        }

        override fun debug(message: String, tag: String?) {
            entries += Entry("DEBUG", message)
        }

        fun messages(level: String): List<String> = entries.filter { it.level == level }.map { it.message }
    }

    private companion object {
        const val CONFIG_BODY: String = """{"account_id":"acct-retry"}"""
    }
}
