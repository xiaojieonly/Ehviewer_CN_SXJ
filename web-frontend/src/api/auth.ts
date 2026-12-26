import client from './client'
import type { AuthResponse, AuthStatusResponse } from '@/types'

export interface AuthStatusResult extends AuthStatusResponse {
  authRequired: boolean
  /** E-Hentai session state from the unified cookie store (backend defaults false). */
  ehSessionValid?: boolean
  ehSessionExpired?: boolean
}

/** POST /auth/eh-logout — tear down the stored E-Hentai session. */
export interface EhLogoutResponse {
  success: boolean
  message: string
}

/** One E-Hentai identity cookie stored server-side (ipb_* / igneous / sk). */
export interface EhSessionCookie {
  name: string
  value: string
  domain: string
  expiresAt: number
}

/** PUT /auth/eh-site — switch gallery site. 400 carries the same shape with success=false. */
export interface EhSiteResponse {
  success: boolean
  message: string
}

/** GET /auth/eh-session — current E-Hentai session state. */
export interface EhSessionResponse {
  signedIn: boolean
  expired: boolean
  /** 0 = e-hentai, 1 = exhentai. */
  gallerySite: number
  cookies: EhSessionCookie[]
}

/** POST /auth/eh-cookies — pasted-cookie import outcome (P1 备选路径). */
export interface EhCookieImportResult {
  success: boolean
  message: string
  /** Number of identity cookies actually imported (0 when rejected/rate-limited). */
  imported: number
}

export const authApi = {
  async login(username: string, password: string): Promise<AuthResponse> {
    const { data } = await client.post('/auth/login', { username, password })
    return data
  },

  async register(username: string, password: string): Promise<AuthResponse> {
    const { data } = await client.post('/auth/register', { username, password })
    return data
  },

  async changePassword(oldPassword: string, newPassword: string): Promise<AuthResponse> {
    try {
      const { data } = await client.post('/auth/change-password', { oldPassword, newPassword })
      return data
    } catch (error) {
      // 401 is handled by the client interceptor (redirects to /login). The
      // backend answers 400 with `{success: false, message}` for wrong old
      // password / invalid length / auth disabled — surface that body instead
      // of throwing so the view can show the exact message.
      const body = (error as { response?: { data?: AuthResponse } }).response?.data
      if (body) return body
      throw error
    }
  },

  async status(): Promise<AuthStatusResult> {
    const { data } = await client.get('/auth/status')
    return data
  },

  async logout(): Promise<void> {
    await client.post('/auth/logout')
  },

  async ehLogout(): Promise<EhLogoutResponse> {
    const { data } = await client.post('/auth/eh-logout')
    return data
  },

  async ehSession(): Promise<EhSessionResponse> {
    const { data } = await client.get('/auth/eh-session')
    return data
  },

  /**
   * POST /auth/eh-login — submit EH credentials, logged in server-side (P0-1).
   * Non-2xx answers (400/429/502) carry the same envelope with a machine-readable
   * `code` (CF_CHALLENGE / BAD_CREDENTIALS / LOGIN_FORM_ECHO /
   * SESSION_NOT_ESTABLISHED / RATE_LIMITED / UPSTREAM_ERROR / LOGIN_FAILED);
   * surface the body instead of throwing so the view can map code → 引导文案.
   */
  async ehLogin(username: string, password: string): Promise<AuthResponse> {
    try {
      const { data } = await client.post('/auth/eh-login', { username, password })
      return data
    } catch (error) {
      const body = (error as { response?: { data?: AuthResponse } }).response?.data
      if (body && typeof body.message === 'string') return body
      throw error
    }
  },

  /** POST /auth/eh-cookies — import cookies pasted from a logged-in browser session. */
  async importEhCookies(cookies: string): Promise<EhCookieImportResult> {
    try {
      const { data } = await client.post('/auth/eh-cookies', { cookies })
      return data
    } catch (error) {
      // 400 (no usable cookies) / 429 (rate limited) carry the same shape —
      // surface the body so the view can show the exact message.
      const body = (error as { response?: { data?: EhCookieImportResult } }).response?.data
      if (body && typeof body.imported === 'number') return body
      throw error
    }
  },

  /** Switch the gallery site between e-hentai (0) and exhentai (1). */
  async setEhSite(gallerySite: number): Promise<EhSiteResponse> {
    try {
      const { data } = await client.put('/auth/eh-site', { gallerySite })
      return data
    } catch (error) {
      // Rejected site switches answer 400 with the same shape — surface the
      // body so the view can show the exact message instead of throwing.
      const body = (error as { response?: { data?: EhSiteResponse } }).response?.data
      if (body) return body
      throw error
    }
  },
}
