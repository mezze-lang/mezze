package com.mezze.interpreter.stdlib

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach

/**
 * Comprehensive tests for HTTP MockHttpClient implementation.
 * Migrated from V1 to V2 with unboxed values.
 */
class HttpMockTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
        com.mezze.language.typechecker.TypeChecker.clearCache()
    }

    private fun eval(source: String): Any = MezzeTestHelper.run(source)

    // =========================================================================
    // BASIC MOCK SETUP
    // =========================================================================

    /** A rule written as a full URL names its scheme and host: it matches that origin's path, and no other origin.
     *  It was split as a path, so `mock_get { url = "http://h/a" }` matched nothing (2026-12-24). */
    @Test
    fun `a full-URL rule matches its origin and path only`() {
        val result = eval("""
            use std::effects::http::{ Response, HttpClient, MockHttpClient, mock_get, mock_otherwise, mocks, request }
            use std::collections::bytes

            let rules = mocks { of = [mock_get { url = "http://h/a", body = "abc" }, mock_otherwise { status = 404, body = "" }] }
            let size = { url } -> match request { url = url }.send {} is
              Ok { val } -> bytes::size { b = val.body } * 1000 + val.status
              Err { ... } -> 0 - 1

            perform MockHttpClient { rules = rules } in
              size { url = "http://h/a" } * 1000000 + size { url = "http://other/a" } + size { url = "http://h/a?q=1" } * 0
        """.trimIndent())
        assertEquals(3200L * 1000000 + 404L, result)
    }

    @Test
    fun `mock returns configured response for exact match`() {
        val result = eval("""
            use std::effects::http::{ Response, HttpError, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }
            use std::collections::map
            use std::collections::bytes

            let mock_response: Response = {
                status = 200,
                headers = map::empty {},
                body = bytes::from_str { s = "hello" },
                url = "",
                chunks = None,
              }

            let rules = mock_rules { of = [
                { methods = [Get], url = Glob { pattern = "/test" }, response = Ok { val = mock_response } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/test" }.send {}
                match resp is
                    Ok { val } -> val.status
                    Err { error } -> -1
        """)
        assertEquals(200L, result)
    }

    @Test
    fun `mock returns error response`() {
        val result = eval("""
            use std::effects::http::{ HttpError, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }

            let rules = mock_rules { of = [
                { methods = [Get], url = Glob { pattern = "/error" }, response = Err { error = HttpConnectionFailed { url = "/error", reason = "mock error" } } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/error" }.send {}
                match resp is
                    Ok { val } -> "success"
                    Err { error } -> match error is
                        HttpConnectionFailed { url, reason } -> reason
                        _ -> "other error"
        """)
        assertEquals("mock error", result)
    }

    // =========================================================================
    // METHOD MATCHING
    // =========================================================================

    @Test
    fun `mock matches specific GET method`() {
        val result = eval("""
            use std::effects::http::{ Response, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }
            use std::collections::map
            use std::collections::bytes

            let get_response: Response = { status = 200, headers = map::empty {}, body = bytes::from_str { s = "get" }, url = "",
 chunks = None,
}
            let post_response: Response = { status = 201, headers = map::empty {}, body = bytes::from_str { s = "post" }, url = "",
 chunks = None,
}

            let rules = mock_rules { of = [
                { methods = [Get], url = Glob { pattern = "/resource" }, response = Ok { val = get_response } },
                { methods = [Post], url = Glob { pattern = "/resource" }, response = Ok { val = post_response } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/resource" }.send {}
                match resp is
                    Ok { val } -> val.status
                    Err { error } -> -1
        """)
        assertEquals(200L, result)
    }

    @Test
    fun `mock matches specific POST method`() {
        val result = eval("""
            use std::effects::http::{ Response, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }
            use std::collections::map
            use std::collections::bytes

            let get_response: Response = { status = 200, headers = map::empty {}, body = bytes::from_str { s = "get" }, url = "",
 chunks = None,
}
            let post_response: Response = { status = 201, headers = map::empty {}, body = bytes::from_str { s = "post" }, url = "",
 chunks = None,
}

            let rules = mock_rules { of = [
                { methods = [Get], url = Glob { pattern = "/resource" }, response = Ok { val = get_response } },
                { methods = [Post], url = Glob { pattern = "/resource" }, response = Ok { val = post_response } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/resource" }
                    .with_method { val = Post }
                    .with_body { val = bytes::from_str { s = "" } }
                    .send {}
                match resp is
                    Ok { val } -> val.status
                    Err { error } -> -1
        """)
        assertEquals(201L, result)
    }

    @Test
    fun `mock with empty methods array matches any method`() {
        val result = eval("""
            use std::effects::http::{ Response, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }
            use std::collections::map
            use std::collections::bytes

            let response: Response = { status = 200, headers = map::empty {}, body = bytes::from_str { s = "" }, url = "",
 chunks = None,
}

            let rules = mock_rules { of = [
                { methods = [], url = Glob { pattern = "/any-method" }, response = Ok { val = response } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let r1 = request { url = "http://example.com/any-method" }.send {}
                let r2 = request { url = "http://example.com/any-method" }
                    .with_method { val = Post }
                    .with_body { val = bytes::from_str { s = "" } }
                    .send {}
                let r3 = request { url = "http://example.com/any-method" }
                    .with_method { val = Delete }
                    .send {}
                let c1 = match r1 is
                    Ok { val } -> 1
                    Err { error } -> 0
                let c2 = match r2 is
                    Ok { val } -> 1
                    Err { error } -> 0
                let c3 = match r3 is
                    Ok { val } -> 1
                    Err { error } -> 0
                c1 + c2 + c3
        """)
        assertEquals(3L, result)
    }

    // =========================================================================
    // URL PATTERN MATCHING - STAR (*)
    // =========================================================================

    @Test
    fun `mock matches star pattern for single segment`() {
        val result = eval("""
            use std::effects::http::{ Response, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }
            use std::collections::map
            use std::collections::bytes

            let response: Response = { status = 200, headers = map::empty {}, body = bytes::from_str { s = "" }, url = "",
 chunks = None,
}

            let rules = mock_rules { of = [
                { methods = [], url = Glob { pattern = "/users/*" }, response = Ok { val = response } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/users/123" }.send {}
                match resp is
                    Ok { val } -> val.status
                    Err { error } -> -1
        """)
        assertEquals(200L, result)
    }

    @Test
    fun `mock star pattern does not match nested paths`() {
        val result = eval("""
            use std::effects::http::{ Response, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }
            use std::collections::map
            use std::collections::bytes

            let response: Response = { status = 200, headers = map::empty {}, body = bytes::from_str { s = "" }, url = "",
 chunks = None,
}

            let rules = mock_rules { of = [
                { methods = [], url = Glob { pattern = "/users/*" }, response = Ok { val = response } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/users/123/posts" }.send {}
                match resp is
                    Ok { val } -> "matched"
                    Err { error } -> "no match"
        """)
        assertEquals("no match", result)
    }

    // =========================================================================
    // URL PATTERN MATCHING - DOUBLE STAR (**)
    // =========================================================================

    @Test
    fun `mock matches doublestar for nested paths`() {
        val result = eval("""
            use std::effects::http::{ Response, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }
            use std::collections::map
            use std::collections::bytes

            let response: Response = { status = 200, headers = map::empty {}, body = bytes::from_str { s = "" }, url = "",
 chunks = None,
}

            let rules = mock_rules { of = [
                { methods = [], url = Glob { pattern = "/api/**/health" }, response = Ok { val = response } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/api/v1/internal/health" }.send {}
                match resp is
                    Ok { val } -> val.status
                    Err { error } -> -1
        """)
        assertEquals(200L, result)
    }

    @Test
    fun `mock doublestar catch-all`() {
        val result = eval("""
            use std::effects::http::{ Response, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }
            use std::collections::map
            use std::collections::bytes

            let response: Response = { status = 200, headers = map::empty {}, body = bytes::from_str { s = "" }, url = "",
 chunks = None,
}

            let rules = mock_rules { of = [
                { methods = [], url = Glob { pattern = "**" }, response = Ok { val = response } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/any/path/at/all" }.send {}
                match resp is
                    Ok { val } -> val.status
                    Err { error } -> -1
        """)
        assertEquals(200L, result)
    }

    // =========================================================================
    // RULE ORDERING (FIRST MATCH WINS)
    // =========================================================================

    @Test
    fun `mock uses first matching rule`() {
        val result = eval("""
            use std::effects::http::{ Response, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }
            use std::collections::map
            use std::collections::bytes

            let first: Response = { status = 200, headers = map::empty {}, body = bytes::from_str { s = "" }, url = "",
 chunks = None,
}
            let second: Response = { status = 201, headers = map::empty {}, body = bytes::from_str { s = "" }, url = "",
 chunks = None,
}

            let rules = mock_rules { of = [
                { methods = [], url = Glob { pattern = "/users/*" }, response = Ok { val = first } },
                { methods = [], url = Glob { pattern = "/users/123" }, response = Ok { val = second } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/users/123" }.send {}
                match resp is
                    Ok { val } -> val.status
                    Err { error } -> -1
        """)
        assertEquals(200L, result)
    }

    // =========================================================================
    // RESPONSE BODY
    // =========================================================================

    @Test
    fun `mock response body is preserved`() {
        val result = eval("""
            use std::effects::http::{ Response, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }
            use std::collections::map
            use std::collections::bytes

            let response: Response = {
                status = 200,
                headers = map::empty {},
                body = bytes::from_str { s = "hello world" },
                url = "",
                chunks = None,
              }

            let rules = mock_rules { of = [
                { methods = [], url = Glob { pattern = "**" }, response = Ok { val = response } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/test" }.send {}
                match resp is
                    Ok { val } -> match val.text {} is
                        Ok { val = s } -> s
                        Err { error } -> "decode error"
                    Err { error } -> "request error"
        """)
        assertEquals("hello world", result)
    }

    // =========================================================================
    // RESPONSE HEADERS
    // =========================================================================

    @Test
    fun `mock response headers are preserved`() {
        val result = eval("""
            use std::effects::http::{ Response, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }
            use std::collections::map
            use std::collections::bytes

            let headers = map::insert { m = map::empty {}, k = "content-type", v = "application/json" }
            let response: Response = {
                status = 200,
                headers = headers,
                body = bytes::from_str { s = "" },
                url = "",
                chunks = None,
              }

            let rules = mock_rules { of = [
                { methods = [], url = Glob { pattern = "**" }, response = Ok { val = response } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/test" }.send {}
                match resp is
                    Ok { val } -> match val.header { name = "content-type" } is
                        Some { val = h } -> h
                        None -> "not found"
                    Err { error } -> "request error"
        """)
        assertEquals("application/json", result)
    }

    // =========================================================================
    // ERROR RESPONSES
    // =========================================================================

    @Test
    fun `mock Timeout error`() {
        val result = eval("""
            use std::effects::http::{ HttpError, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }

            let rules = mock_rules { of = [
                { methods = [], url = Glob { pattern = "**" }, response = Err { error = HttpTimeout { url = "/slow", ms = 5000 } } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/slow" }.send {}
                match resp is
                    Ok { val } -> -1
                    Err { error } -> match error is
                        HttpTimeout { url, ms } -> ms
                        _ -> -1
        """)
        assertEquals(5000L, result)
    }

    @Test
    fun `mock Cancelled error`() {
        val result = eval("""
            use std::effects::http::{ HttpError, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }

            let rules = mock_rules { of = [
                { methods = [], url = Glob { pattern = "**" }, response = Err { error = HttpCancelled } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/test" }.send {}
                match resp is
                    Ok { val } -> "success"
                    Err { error } -> match error is
                        HttpCancelled -> "cancelled"
                        _ -> "other"
        """)
        assertEquals("cancelled", result)
    }

    // =========================================================================
    // NO MATCHING RULE
    // =========================================================================

    @Test
    fun `mock returns error when no rule matches`() {
        val result = eval("""
            use std::effects::http::{ Response, Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }
            use std::collections::map
            use std::collections::bytes

            let response: Response = { status = 200, headers = map::empty {}, body = bytes::from_str { s = "" }, url = "",
 chunks = None,
}

            let rules = mock_rules { of = [
                { methods = [Post], url = Glob { pattern = "/users" }, response = Ok { val = response } }
            ] }

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/users" }.send {}
                match resp is
                    Ok { val } -> "matched"
                    Err { error } -> "no match"
        """)
        assertEquals("no match", result)
    }

    @Test
    fun `mock with empty rules returns error`() {
        val result = eval("""
            use std::effects::http::{ Method, request, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_http_rules }

            let rules = mock_http_rules {}

            perform MockHttpClient { rules = rules } in do
                let resp = request { url = "http://example.com/test" }.send {}
                match resp is
                    Ok { val } -> "matched"
                    Err { error } -> "no match"
        """)
        assertEquals("no match", result)
    }

    /**
     * Guards the `Response.body -> body_str -> bytes::to_str` contract:
     * `body_str` calls `bytes::to_str { b = resp.body }`, and the bytes natives
     * only accept the canonical `BytesNatives.MezzeBytes` runtime type. Every
     * existing mock test reads only `.status` (a plain Long), so a body-type
     * mismatch went uncaught — this reads the body.
     *
     * NOTE ON COVERAGE: the real bug was in `IONatives.responseToMezze` (the
     * LIVE-network builder), which stored the body as the wrong `values.MezzeBytes`
     * wrapper and threw `Expected MezzeBytes for field 'b'`. That builder needs a
     * Helidon `HttpClientResponse` and can only be exercised by an actual HTTP
     * call (verified manually against api.ipify.org / github.com/zen / wttr.in).
     * This mock test does NOT reach `responseToMezze` — the mock body comes from
     * the user's `bytes::from_str` (already the right type). It DOES guard the
     * mock-default-body path and the stdlib contract. See the invariant comment
     * at the fix site in IONatives.responseToMezze.
     */
    @Test
    fun `body_str on a mock response decodes the body`() {
        val result = eval("""
            use std::effects::http::{ Response, Method, request, body_str, HttpClient, MockHttpClient, MockRule, UrlPattern, mock_rules }
            use std::result::{ get_or }
            use std::collections::map
            use std::collections::bytes

            let response: Response = {
                status = 200,
                headers = map::empty {},
                body = bytes::from_str { s = "hello body" },
                url = "",
                chunks = None,
              }

            let rules = mock_rules { of = [
                { methods = [], url = Glob { pattern = "**" }, response = Ok { val = response } }
            ] }

            perform MockHttpClient { rules = rules } in
                match request { url = "http://example.com/x" }.send {} is
                    Ok { val } -> get_or { result = body_str { resp = val }, def = "?" }
                    Err { ... } -> "err"
        """)
        assertEquals("hello body", result)
    }
}
