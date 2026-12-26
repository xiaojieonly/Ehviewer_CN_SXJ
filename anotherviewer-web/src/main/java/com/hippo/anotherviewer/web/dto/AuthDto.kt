package com.hippo.anotherviewer.web.dto

import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size

data class LoginRequest(
    @field:NotBlank
    @field:Size(max = 64)
    val username: String,
    @field:NotBlank
    @field:Size(max = 72)
    val password: String
)

data class RegisterRequest(
    @field:NotBlank
    @field:Size(max = 64)
    val username: String,
    @field:NotBlank
    @field:Size(max = 72)
    val password: String
)

data class AuthResponse(
    val success: Boolean,
    val message: String,
    val token: String? = null,
    val username: String? = null,
    /**
     * 机器可读结果码（P0-3）：eh-login 失败时为 EhLoginErrorCode 的 name
     * （CF_CHALLENGE / BAD_CREDENTIALS / LOGIN_FORM_ECHO / SESSION_NOT_ESTABLISHED /
     * RATE_LIMITED / UPSTREAM_ERROR / LOGIN_FAILED）。其余端点恒为 null——
     * 新增可选字段，不破坏既有响应形状。
     */
    val code: String? = null
)

/** POST /api/v1/auth/eh-cookies 请求：从已登录浏览器/App 会话粘贴的原始 cookie 文本。 */
data class EhCookieImportRequest(
    @field:NotBlank
    @field:Size(max = 16384)
    val cookies: String
)

/** POST /api/v1/auth/eh-cookies 响应。 */
data class EhCookieImportResponse(
    val success: Boolean,
    val message: String,
    val imported: Int = 0
)

data class ChangePasswordRequest(
    @field:NotBlank(message = "Old password is required")
    val oldPassword: String,
    @field:NotBlank(message = "New password is required")
    @field:Size(min = 6, message = "New password must be at least 6 characters")
    @field:Size(max = 72, message = "New password must be at most 72 characters")
    val newPassword: String,
)

data class AuthStatusResponse(
    val authenticated: Boolean,
    val username: String? = null,
    val authRequired: Boolean = false,
    // Gallery Site session state sourced from the unified cookie store shared with anotherviewer-core.
    val ehSessionValid: Boolean = false,
    val ehSessionExpired: Boolean = false
)

// --- Gallery Site (EH) session ---

data class EhSessionCookieDto(
    val name: String,
    val value: String,
    val domain: String,
    val expiresAt: Long,
)

data class EhSessionResponse(
    val signedIn: Boolean,
    val expired: Boolean,
    val cookies: List<EhSessionCookieDto>,
    // Selected Gallery Site: 0 = e-hentai, 1 = exhentai.
    val gallerySite: Int = 0,
)

data class EhSiteRequest(
    @field:NotNull
    @field:Min(0)
    @field:Max(1)
    val gallerySite: Int?,
)

// --- Device pairing ---

data class PairCodeResponse(
    val code: String,
    val expiresAt: Long,
)

data class PairCompleteRequest(
    @field:NotBlank val code: String,
    @field:NotBlank val deviceId: String,
    @field:NotBlank val deviceName: String,
    val platform: String = "android",
)

/** POST /api/v1/auth/register-device — auto-pairing without a code (contract §auth). */
data class RegisterDeviceRequest(
    @field:NotBlank val deviceId: String,
    @field:NotBlank val deviceName: String,
    val platform: String = "android",
    val setupKey: String? = null,
)

data class PairCompleteResponse(
    val success: Boolean,
    val message: String = "",
    val token: String = "",
    val username: String = "",
)
