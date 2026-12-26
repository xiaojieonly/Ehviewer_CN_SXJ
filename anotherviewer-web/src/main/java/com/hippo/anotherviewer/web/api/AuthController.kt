package com.hippo.anotherviewer.web.api

import com.hippo.anotherviewer.web.dto.*
import com.hippo.anotherviewer.web.service.EhImportService
import com.hippo.anotherviewer.web.service.EhLoginErrorCode
import com.hippo.anotherviewer.web.service.LoginRateLimiter
import com.hippo.anotherviewer.web.service.SiteAuthService
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.core.Authentication
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/api/v1/auth")
class AuthController(
    private val authService: SiteAuthService,
    private val loginRateLimiter: LoginRateLimiter,
    private val ehImportService: EhImportService,
) {

    @PostMapping("/register")
    fun register(@Valid @RequestBody request: RegisterRequest): ResponseEntity<AuthResponse> {
        if (!authService.isRegistrationAllowed()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(AuthResponse(false, "Registration is disabled on this server"))
        }
        val response = authService.register(request)
        return if (response.success) ResponseEntity.ok(response) else ResponseEntity.badRequest().body(response)
    }

    @PostMapping("/login")
    fun login(
        httpRequest: HttpServletRequest,
        @Valid @RequestBody request: LoginRequest,
    ): ResponseEntity<AuthResponse> {
        val ip = httpRequest.remoteAddr ?: UNKNOWN_IP
        if (loginRateLimiter.isLocked(request.username, ip)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .body(AuthResponse(false, LOCKED_MESSAGE))
        }
        val response = authService.login(request)
        return if (response.success) {
            loginRateLimiter.recordSuccess(request.username, ip)
            ResponseEntity.ok(response)
        } else {
            loginRateLimiter.recordFailure(request.username, ip)
            ResponseEntity.badRequest().body(response)
        }
    }

    @PostMapping("/change-password")
    fun changePassword(
        authentication: Authentication,
        @Valid @RequestBody request: ChangePasswordRequest,
    ): ResponseEntity<AuthResponse> {
        val response = authService.changePassword(authentication.name, request)
        return if (response.success) ResponseEntity.ok(response) else ResponseEntity.badRequest().body(response)
    }

    /** Bean-validation failures must keep the `{success, message}` contract shape. */
    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun handleValidation(ex: MethodArgumentNotValidException): ResponseEntity<AuthResponse> {
        val message = ex.bindingResult.fieldErrors.firstOrNull()?.defaultMessage ?: "Invalid request"
        return ResponseEntity.badRequest().body(AuthResponse(false, message))
    }

    /** Missing/undeserializable fields (e.g. omitted required keys) keep the contract shape too. */
    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun handleUnreadableBody(): ResponseEntity<AuthResponse> =
        ResponseEntity.badRequest().body(AuthResponse(false, "Malformed request body: required fields are missing or invalid"))

    @GetMapping("/status")
    fun status(@RequestHeader("Authorization", required = false) authHeader: String?): ResponseEntity<AuthStatusResponse> {
        val token = authHeader?.removePrefix("Bearer ")
        return ResponseEntity.ok(authService.getStatus(token))
    }

    @PostMapping("/logout")
    fun logout(@RequestHeader("Authorization", required = false) authHeader: String?): ResponseEntity<AuthResponse> {
        val token = authHeader?.removePrefix("Bearer ")
        authService.logout(token)
        return ResponseEntity.ok(AuthResponse(true, "Logged out"))
    }

    @PostMapping("/eh-login")
    fun ehLogin(
        httpRequest: HttpServletRequest,
        @Valid @RequestBody request: LoginRequest,
    ): ResponseEntity<AuthResponse> {
        // P0-2：与 /login 同一套限流机器，按 username+IP 键控防暴力破解。
        // 只有「凭据形态」失败才计入锁定——站点侧故障（CF 挑战、上游 5xx）
        // 不得把用户锁在门外。
        val ip = httpRequest.remoteAddr ?: UNKNOWN_IP
        if (loginRateLimiter.isLocked(request.username, ip)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .body(AuthResponse(false, LOCKED_MESSAGE, code = EhLoginErrorCode.RATE_LIMITED.name))
        }
        val response = authService.loginEh(request.username, request.password)
        if (response.success) {
            loginRateLimiter.recordSuccess(request.username, ip)
            return ResponseEntity.ok(response)
        }
        if (response.code == EhLoginErrorCode.BAD_CREDENTIALS.name ||
            response.code == EhLoginErrorCode.LOGIN_FORM_ECHO.name
        ) {
            loginRateLimiter.recordFailure(request.username, ip)
        }
        // P0-3：可区分状态——CF 挑战/上游故障 502，其余（含限流回显）400。
        return ResponseEntity.status(ehLoginHttpStatus(response.code)).body(response)
    }

    private fun ehLoginHttpStatus(code: String?): HttpStatus = when (code) {
        EhLoginErrorCode.CF_CHALLENGE.name, EhLoginErrorCode.UPSTREAM_ERROR.name -> HttpStatus.BAD_GATEWAY
        EhLoginErrorCode.RATE_LIMITED.name -> HttpStatus.TOO_MANY_REQUESTS
        else -> HttpStatus.BAD_REQUEST
    }

    /**
     * EH 登录备选路径（P1）：粘贴从已登录浏览器/App 会话导出的 cookie 文本。
     * 默认受 /api 前缀认证保护；用共享限流器以专用键做轻量滥用防护。
     */
    @PostMapping("/eh-cookies")
    fun importEhCookies(
        httpRequest: HttpServletRequest,
        @Valid @RequestBody request: EhCookieImportRequest,
    ): ResponseEntity<EhCookieImportResponse> {
        val ip = httpRequest.remoteAddr ?: UNKNOWN_IP
        if (loginRateLimiter.isLocked(EH_COOKIE_IMPORT_KEY, ip)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .body(EhCookieImportResponse(false, LOCKED_MESSAGE, imported = 0))
        }
        val result = ehImportService.importPastedCookies(request.cookies)
        return if (result.imported > 0) {
            loginRateLimiter.recordSuccess(EH_COOKIE_IMPORT_KEY, ip)
            ResponseEntity.ok(EhCookieImportResponse(true, "Imported ${result.imported} cookie(s)", result.imported))
        } else {
            loginRateLimiter.recordFailure(EH_COOKIE_IMPORT_KEY, ip)
            ResponseEntity.badRequest()
                .body(EhCookieImportResponse(false, "No usable site cookies found in the pasted text", imported = 0))
        }
    }

    @PostMapping("/eh-logout")
    fun ehLogout(): ResponseEntity<AuthResponse> {
        authService.logoutEh()
        return ResponseEntity.ok(AuthResponse(true, "Logged out"))
    }

    @GetMapping("/eh-session")
    fun ehSession(): ResponseEntity<EhSessionResponse> = ResponseEntity.ok(authService.ehSession())

    /** Switch the Gallery Site (0 = e-hentai, 1 = exhentai); invalid values fail validation or return 400. */
    @PutMapping("/eh-site")
    fun setEhSite(@Valid @RequestBody request: EhSiteRequest): ResponseEntity<AuthResponse> {
        val site = request.gallerySite
            ?: return ResponseEntity.badRequest().body(AuthResponse(false, "Invalid gallery site value"))
        return if (authService.setGallerySite(site)) {
            ResponseEntity.ok(AuthResponse(true, "Gallery site updated"))
        } else {
            ResponseEntity.badRequest().body(AuthResponse(false, "Invalid gallery site value"))
        }
    }

    @PostMapping("/pair")
    fun generatePairCode(authentication: Authentication): ResponseEntity<PairCodeResponse> {
        return ResponseEntity.ok(authService.generatePairCode(authentication.name))
    }

    /** Alias for POST /pair (openapi client compatibility). */
    @PostMapping("/pair/start")
    fun generatePairCodeStart(authentication: Authentication): ResponseEntity<PairCodeResponse> =
        generatePairCode(authentication)

    @PostMapping("/pair/complete")
    fun completePairing(
        httpRequest: HttpServletRequest,
        @Valid @RequestBody request: PairCompleteRequest,
    ): ResponseEntity<PairCompleteResponse> {
        // MASTER-2026-08-22 S1：配对码是暴力猜解目标（6 位一次性码），与登录同强度
        // 限流。复用 LoginRateLimiter 的 (key, ip) 分桶——key 用端点伪用户名。
        val ip = httpRequest.remoteAddr ?: UNKNOWN_IP
        if (loginRateLimiter.isLocked(PAIR_COMPLETE_KEY, ip)) {
            return tooManyPairAttempts()
        }
        val response = authService.completePairing(request)
        return if (response.success) {
            loginRateLimiter.recordSuccess(PAIR_COMPLETE_KEY, ip)
            ResponseEntity.ok(response)
        } else {
            loginRateLimiter.recordFailure(PAIR_COMPLETE_KEY, ip)
            ResponseEntity.badRequest().body(response)
        }
    }

    /**
     * Auto-pairing without a code. permitAll (security: [] in the contract);
     * with auth off the filter stamps the anonymous "default" principal, so
     * the device registers under that single-user identity.
     */
    @PostMapping("/register-device")
    fun registerDevice(
        httpRequest: HttpServletRequest,
        authentication: Authentication?,
        @Valid @RequestBody request: RegisterDeviceRequest,
    ): ResponseEntity<PairCompleteResponse> {
        // MASTER-2026-08-22 S1：setup key 是共享密钥，同样可被穷举 → 同强度限流
        // （auth-on 且配置了 setup key 的场景）。任何失败响应都计入失败桶；
        // 成功配对立即清零。
        val ip = httpRequest.remoteAddr ?: UNKNOWN_IP
        if (loginRateLimiter.isLocked(REGISTER_DEVICE_KEY, ip)) {
            return tooManyPairAttempts()
        }
        val response = authService.registerDevice(authentication?.name ?: ANONYMOUS_USERNAME, request)
        if (!response.success) {
            loginRateLimiter.recordFailure(REGISTER_DEVICE_KEY, ip)
        } else {
            loginRateLimiter.recordSuccess(REGISTER_DEVICE_KEY, ip)
        }
        val status = when {
            response.success -> HttpStatus.OK
            response.message == SiteAuthService.MSG_SETUP_KEY_REQUIRED -> HttpStatus.CONFLICT
            else -> HttpStatus.BAD_REQUEST
        }
        return ResponseEntity.status(status).body(response)
    }

    private fun tooManyPairAttempts(): ResponseEntity<PairCompleteResponse> =
        ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .body(PairCompleteResponse(false, PAIR_LOCKED_MESSAGE))

    companion object {
        private const val UNKNOWN_IP = "unknown"
        // 登录锁定文案是既有契约行为（api-test/auth-on 断言），不得改动；
        // 配对端点使用独立文案。
        private const val LOCKED_MESSAGE = "Too many login attempts. Try again later."
        private const val PAIR_LOCKED_MESSAGE = "Too many pairing attempts. Try again later."
        private const val ANONYMOUS_USERNAME = "default"
        private const val PAIR_COMPLETE_KEY = "pair-complete"
        private const val REGISTER_DEVICE_KEY = "register-device"
        private const val EH_COOKIE_IMPORT_KEY = "eh-cookie-import"
    }
}
