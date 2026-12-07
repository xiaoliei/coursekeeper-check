package com.coursekeeper.ai

import org.junit.Assert.*
import org.junit.Test

class AiEndpointNormalizationTest {
    @Test fun `https endpoint is normalized without duplicating completion path`() {
        val cases = mapOf(
            "https://API.Example.com/v1" to "https://api.example.com/v1/chat/completions",
            "https://api.example.com/v1/chat/completions" to "https://api.example.com/v1/chat/completions",
            "  https://API.Example.com/v1///  " to "https://api.example.com/v1/chat/completions",
            "https://api.example.com/v1/chat/completions/" to "https://api.example.com/v1/chat/completions",
            "https://api.example.com:8443/v1" to "https://api.example.com:8443/v1/chat/completions",
            "https://api.example.com:443/v1" to "https://api.example.com/v1/chat/completions",
            "https://api.example.com" to "https://api.example.com/chat/completions",
        )
        cases.forEach { (raw, expected) ->
            assertEquals(raw, expected, normalizeAiBaseUrl(raw).getOrThrow().normalizedEndpoint)
        }
        assertEquals("api.example.com", normalizeAiBaseUrl("https://API.Example.com/v1").getOrThrow().targetHost)
    }

    @Test fun `unsafe or malformed endpoints are rejected`() {
        listOf(
            "http://jw.stu.edu.cn", "http://api.example.com", "", "https://", "https:///v1",
            "https://:443/v1", "https://api.ex ample.com", "https://api.example.com/v 1",
            "https://api.example.com/v\t1", "https://user:pass@api.example.com/v1",
            "https://api.example.com/v1?key=secret", "https://api.example.com/v1#fragment",
            "https://api.example.com:0", "https://api.example.com:65536",
            "https://api.example.com:abc", "https://api.example.com:-1", "https://api.example.com:",
        ).forEach { assertTrue(it, normalizeAiBaseUrl(it).isFailure) }
    }

    @Test fun `mask never exposes short keys and exposes only last four of long keys`() {
        listOf("", "a", "12345678").forEach { assertEquals("••••", maskApiKey(it)) }
        assertEquals("••••6789", maskApiKey("123456789"))
        assertEquals("••••ABCD", maskApiKey("  sk-private-ABCD  "))
    }
}
