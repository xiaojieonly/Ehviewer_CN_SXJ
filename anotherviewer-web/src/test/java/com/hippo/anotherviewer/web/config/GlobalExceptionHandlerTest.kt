package com.hippo.anotherviewer.web.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger as LogbackLogger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.jayway.jsonpath.JsonPath
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.async.AsyncRequestNotUsableException
import org.springframework.web.context.request.async.AsyncRequestTimeoutException
import org.springframework.web.servlet.NoHandlerFoundException
import org.springframework.web.servlet.resource.NoResourceFoundException

class ValidatedBody(
    @field:NotBlank(message = "name is required")
    val name: String,
)

/** Endpoints that trigger every failure mode [GlobalExceptionHandler] translates. */
@RestController
class FaultyController {

    @GetMapping("/boom")
    fun boom(): String = throw RuntimeException("kaboom")

    @PostMapping("/validated")
    fun validated(@Valid @RequestBody body: ValidatedBody): String = "ok"

    @PostMapping("/unreadable")
    fun unreadable(@RequestBody body: ValidatedBody): String = "ok"

    @GetMapping("/mismatch")
    fun mismatch(@RequestParam("page") page: Int): String = "ok"

    @GetMapping("/missing")
    fun missing(@RequestParam("name") name: String): String = "ok"

    @GetMapping("/no-resource")
    fun noResource(): String = throw NoResourceFoundException(HttpMethod.GET, "/api/v1/nope")

    @GetMapping("/no-handler")
    fun noHandler(): String = throw NoHandlerFoundException("GET", "/api/v1/nope", HttpHeaders())

    /** Browser hang-up mid-write: what Spring 6.2 wraps the dead response into. */
    @GetMapping("/async-disconnect")
    fun asyncDisconnect(): String = throw AsyncRequestNotUsableException(
        "ServletOutputStream failed to flush: java.io.IOException: Connection reset by peer",
        java.io.IOException("Connection reset by peer"),
    )

    /** Raw container-level abort reaching the advice un-wrapped. */
    @GetMapping("/client-abort")
    fun clientAbort(): String = throw java.net.SocketException("Broken pipe")

    /** NOT a client disconnect: async timeouts must keep the full ERROR treatment. */
    @GetMapping("/async-timeout")
    fun asyncTimeout(): String = throw AsyncRequestTimeoutException()
}

/**
 * Contract tests for the uniform error envelope: every failure path renders
 * as `{ "error": { code, message, traceId, status } }` with the right HTTP
 * status and error code, per audit M-6 (advice-first wave).
 *
 * The client-disconnect tests additionally pin the log-noise policy: browser
 * hang-ups are demoted to a single stackless DEBUG line (and render no
 * envelope, since the response is dead), while genuine exceptions — including
 * [AsyncRequestTimeoutException] — keep ERROR + full stack.
 */
class GlobalExceptionHandlerTest {

    private fun mvc(): MockMvc {
        val mockMvc = MockMvcBuilders.standaloneSetup(FaultyController())
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
        // Unmapped paths must surface as NoHandlerFoundException so the
        // advice's 404 translation is exercised through the real dispatch.
        mockMvc.dispatcherServlet.setThrowExceptionIfNoHandlerFound(true)
        return mockMvc
    }

    private fun perform(request: MockHttpServletRequestBuilder) = mvc().perform(request)

    /** Capture log events emitted by GlobalExceptionHandler's logger while [block] runs. */
    private fun withCapturedLogs(block: (ListAppender<ILoggingEvent>) -> Unit) {
        val logger = LoggerFactory.getLogger(GlobalExceptionHandler::class.java) as LogbackLogger
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            block(appender)
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
            appender.stop()
        }
    }

    @Test
    fun `uncaught exception returns 500 with the uniform envelope and a traceId`() {
        val body = perform(get("/boom"))
            .andExpect(status().isInternalServerError)
            .andExpect(jsonPath("$.error.status").value(500))
            .andExpect(jsonPath("$.error.code").value("INTERNAL_ERROR"))
            .andExpect(jsonPath("$.error.message").value("Internal server error"))
            .andExpect(jsonPath("$.error.traceId").exists())
            .andReturn().response.contentAsString

        val traceId: String = JsonPath.read(body, "$.error.traceId")
        assertTrue(traceId.isNotBlank(), "traceId must be non-empty")
    }

    @Test
    fun `bean validation failure returns 400 VALIDATION_ERROR with the first field error`() {
        perform(post("/validated")
            .contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":""}"""))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.status").value(400))
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
            .andExpect(jsonPath("$.error.message").value("name is required"))
            .andExpect(jsonPath("$.error.traceId").exists())
    }

    @Test
    fun `unreadable request body returns 400 BAD_REQUEST`() {
        perform(post("/unreadable")
            .contentType(MediaType.APPLICATION_JSON)
            .content("""{"name":"""))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.status").value(400))
            .andExpect(jsonPath("$.error.code").value("BAD_REQUEST"))
            .andExpect(jsonPath("$.error.message").value("Malformed request body"))
            .andExpect(jsonPath("$.error.traceId").exists())
    }

    @Test
    fun `unmapped path returns 404 NOT_FOUND`() {
        perform(get("/api/v1/does-not-exist"))
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.error.status").value(404))
            .andExpect(jsonPath("$.error.code").value("NOT_FOUND"))
            .andExpect(jsonPath("$.error.message").value("Resource not found"))
            .andExpect(jsonPath("$.error.traceId").exists())
    }

    @Test
    fun `NoResourceFoundException returns 404 NOT_FOUND`() {
        perform(get("/no-resource"))
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.error.code").value("NOT_FOUND"))
            .andExpect(jsonPath("$.error.traceId").exists())
    }

    @Test
    fun `NoHandlerFoundException returns 404 NOT_FOUND`() {
        perform(get("/no-handler"))
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.error.code").value("NOT_FOUND"))
            .andExpect(jsonPath("$.error.traceId").exists())
    }

    @Test
    fun `wrong http method returns 405 METHOD_NOT_ALLOWED`() {
        perform(post("/boom"))
            .andExpect(status().isMethodNotAllowed)
            .andExpect(jsonPath("$.error.status").value(405))
            .andExpect(jsonPath("$.error.code").value("METHOD_NOT_ALLOWED"))
            .andExpect(jsonPath("$.error.traceId").exists())
    }

    @Test
    fun `type mismatch on a request parameter returns 400 BAD_REQUEST`() {
        perform(get("/mismatch").param("page", "abc"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("BAD_REQUEST"))
            .andExpect(jsonPath("$.error.traceId").exists())
    }

    @Test
    fun `missing required request parameter returns 400 BAD_REQUEST`() {
        perform(get("/missing"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("BAD_REQUEST"))
            .andExpect(jsonPath("$.error.traceId").exists())
    }

    @Test
    fun `async client disconnect is demoted to a single stackless DEBUG line and renders no envelope`() {
        withCapturedLogs { events ->
            val result = perform(get("/async-disconnect")).andReturn()
            val list = events.list
            assertTrue(
                list.none { it.level == Level.ERROR },
                "client disconnect must not log ERROR, got: ${list.map { it.level.toString() }}",
            )
            val debugs = list.filter { it.level == Level.DEBUG }
            assertEquals(1, debugs.size, "expected exactly one DEBUG line, got: ${debugs.map { it.formattedMessage }}")
            assertNull(debugs.single().throwableProxy, "the DEBUG line must carry no stack trace")
            // The dead response cannot render an envelope — crucially NOT a 500 INTERNAL_ERROR.
            assertNotEquals(500, result.response.status, "a dead response must not answer with the 500 envelope")
            assertFalse(result.response.contentAsString.contains("INTERNAL_ERROR"))
        }
    }

    @Test
    fun `raw broken-pipe IOException is demoted in the log but still answers the 500 envelope`() {
        withCapturedLogs { events ->
            perform(get("/client-abort"))
                .andExpect(status().isInternalServerError)
                .andExpect(jsonPath("$.error.code").value("INTERNAL_ERROR"))
            val list = events.list
            assertTrue(list.none { it.level == Level.ERROR }, "client abort must not log ERROR, got: ${list.map { it.level.toString() }}")
            val debugs = list.filter { it.level == Level.DEBUG }
            assertEquals(1, debugs.size, "expected exactly one DEBUG line, got: ${debugs.map { it.formattedMessage }}")
            assertNull(debugs.single().throwableProxy, "the DEBUG line must carry no stack trace")
        }
    }

    @Test
    fun `async timeout keeps the ERROR log with stack (not demoted as client disconnect)`() {
        withCapturedLogs { events ->
            perform(get("/async-timeout"))
                .andExpect(status().isInternalServerError)
                .andExpect(jsonPath("$.error.code").value("INTERNAL_ERROR"))
            val errors = events.list.filter { it.level == Level.ERROR }
            assertEquals(1, errors.size, "AsyncRequestTimeoutException is not a client disconnect")
            assertNotNull(errors.single().throwableProxy, "non-disconnect exceptions keep the full stack")
        }
    }

    @Test
    fun `genuine uncaught exception keeps the ERROR log with stack`() {
        withCapturedLogs { events ->
            perform(get("/boom"))
                .andExpect(status().isInternalServerError)
            val errors = events.list.filter { it.level == Level.ERROR }
            assertEquals(1, errors.size)
            assertNotNull(errors.single().throwableProxy, "genuine exceptions keep the full stack")
        }
    }
}
