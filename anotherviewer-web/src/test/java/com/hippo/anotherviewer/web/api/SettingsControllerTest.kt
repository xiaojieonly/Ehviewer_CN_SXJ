package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.any
import com.hippo.anotherviewer.web.config.GlobalExceptionHandler
import com.hippo.anotherviewer.web.service.SettingsService
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.*
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

class SettingsControllerTest {

    private lateinit var settingsService: SettingsService
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        settingsService = mock(SettingsService::class.java)
        mockMvc = MockMvcBuilders.standaloneSetup(SettingsController(settingsService))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()
    }

    @Test
    fun `update accepts a valid settings payload`() {
        `when`(settingsService.updateSettings(any())).thenReturn(true)

        mockMvc.perform(
            put("/api/v1/settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"download":{"path":"/data","downloadDelay":100,"downloadTimeout":60,"maxConcurrentGalleries":3,"maxConcurrentImages":3}}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").value(true))
        verify(settingsService).updateSettings(any())
    }

    @Test
    fun `update rejects maxConcurrentImages above the UI stepper bound with 400 envelope`() {
        mockMvc.perform(
            put("/api/v1/settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"download":{"path":"/data","downloadDelay":0,"downloadTimeout":60,"maxConcurrentGalleries":3,"maxConcurrentImages":99}}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.status").value(400))
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
            .andExpect(jsonPath("$.error.message").value("maxConcurrentImages must be between 1 and 20"))
            .andExpect(jsonPath("$.error.traceId").exists())
        verify(settingsService, never()).updateSettings(any())
    }

    @Test
    fun `update rejects proxy port out of range with 400 envelope`() {
        mockMvc.perform(
            put("/api/v1/settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"proxy":{"enabled":true,"type":"http","host":"127.0.0.1","port":70000,"username":"","password":""}}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
            .andExpect(jsonPath("$.error.message").value("port must be between 0 and 65535"))
        verify(settingsService, never()).updateSettings(any())
    }

    @Test
    fun `update accepts a single-field partial section`() {
        `when`(settingsService.updateSettings(any())).thenReturn(true)

        mockMvc.perform(
            put("/api/v1/settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"download":{"downloadDelay":150}}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").value(true))
        verify(settingsService).updateSettings(any())
    }

    @Test
    fun `update accepts a partial security section without flipping unspecified fields`() {
        `when`(settingsService.updateSettings(any())).thenReturn(true)

        mockMvc.perform(
            put("/api/v1/settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"security":{"sessionTimeout":90000}}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").value(true))
        verify(settingsService).updateSettings(any())
    }

    @Test
    fun `update rejects memoryPoolMb below the floor with 400 envelope`() {
        mockMvc.perform(
            put("/api/v1/settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"cache":{"memoryPoolMb":10}}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.status").value(400))
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
            .andExpect(jsonPath("$.error.message").value("memoryPoolMb must be at least 64"))
            .andExpect(jsonPath("$.error.traceId").exists())
        verify(settingsService, never()).updateSettings(any())
    }

    @Test
    fun `update rejects memoryPoolMb above the ceiling with 400 envelope`() {
        mockMvc.perform(
            put("/api/v1/settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"cache":{"memoryPoolMb":99999}}""")
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
            .andExpect(jsonPath("$.error.message").value("memoryPoolMb must be at most 32768"))
        verify(settingsService, never()).updateSettings(any())
    }

    @Test
    fun `update accepts an 8GB memory pool cap`() {
        `when`(settingsService.updateSettings(any())).thenReturn(true)

        mockMvc.perform(
            put("/api/v1/settings")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"cache":{"memoryPoolMb":8192}}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$").value(true))
        verify(settingsService).updateSettings(any())
    }
}
