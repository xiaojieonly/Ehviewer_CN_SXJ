import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import GalleryDetailView from '../GalleryDetailView.vue'
import { EhUnavailableError } from '@/api/client'
import { availability, markDown } from '@/stores/availability'
import { galleryApi } from '@/api/gallery'
import { commentApi } from '@/api/comment'
import { favoriteApi } from '@/api/favorite'
import { downloadApi } from '@/api/download'
import { preferencesApi } from '@/api/preferences'
import { subscriptionApi } from '@/api/subscription'
import { usePreferencesStore } from '@/stores/preferences'
import type { Preferences } from '@/api/preferences'
import { setPrivacyMaskEnabled } from '@/utils/privacyMask'
import type { CommentItem } from '@/api/comment'
import type { GalleryDetail } from '@/types'

const { pushMock, backMock, routeQuery } = vi.hoisted(() => ({
  pushMock: vi.fn(),
  backMock: vi.fn(),
  routeQuery: { token: undefined as string | undefined },
}))

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: pushMock, back: backMock }),
  useRoute: () => ({ query: routeQuery }),
}))

vi.mock('@/api/gallery', () => ({
  galleryApi: { getDetail: vi.fn(), search: vi.fn(), feed: vi.fn(), getQuickSearches: vi.fn() },
}))

vi.mock('@/api/comment', () => ({
  commentApi: { listComments: vi.fn(), postComment: vi.fn(), voteComment: vi.fn() },
}))

vi.mock('@/api/favorite', () => ({
  favoriteApi: { addFavorite: vi.fn(), removeFavorite: vi.fn() },
}))

vi.mock('@/api/download', () => ({
  downloadApi: { add: vi.fn() },
}))

vi.mock('@/api/preferences', () => ({
  preferencesApi: { get: vi.fn(), update: vi.fn() },
}))

vi.mock('@/api/site', () => ({
  siteApi: { getAvailability: vi.fn(), probeAvailability: vi.fn() },
}))

vi.mock('@/api/subscription', () => ({
  subscriptionApi: {
    addBlock: vi.fn(),
    removeBlock: vi.fn(),
    // 拉黑上传者后的清理清单：默认空 = 不弹窗。
    pendingCleanup: vi.fn(async () => []),
    applyCleanup: vi.fn(async () => ({ cancelled: 0, deleted: 0, uploaders: 0 })),
  },
}))

function makeDetail(overrides: Partial<GalleryDetail> = {}): GalleryDetail {
  return {
    gid: 42,
    token: 'tok42',
    title: 'Detail Gallery',
    titleJpn: '',
    thumb: '',
    category: 2,
    posted: '',
    uploader: 'someone',
    rating: 4,
    rated: false,
    simpleLanguage: '',
    simpleTags: [],
    thumbWidth: 0,
    thumbHeight: 0,
    pages: 10,
    favoriteSlot: -2,
    favoriteName: '',
    tags: [],
    imageUrl: '',
    ...overrides,
  }
}

function makeComment(id: number): CommentItem {
  return { id, uploader: `user${id}`, comment: `body ${id}`, time: '2026-08-01', score: 0 }
}

// T1/T2：视图消费 preferencesStore——文件内所有用例都要有活跃 Pinia；偏好
// 请求默认永不落定（等价「prefs 未加载」的防闪没兜底态），需要真实偏好值
// 的用例用 seedGeneral 直接注入（走 load 会引入时序竞争）。
beforeEach(() => {
  setActivePinia(createPinia())
  vi.mocked(preferencesApi.get).mockReturnValue(new Promise(() => {})) // never settles
})

/** Seed the preferences store directly (avoids the async preferences load). */
function seedGeneral(general: Record<string, unknown>): void {
  usePreferencesStore().prefs = { general } as unknown as Preferences
}

describe('GalleryDetailView (F6 评论加载失败态)', () => {
  let wrapper: VueWrapper

  beforeEach(() => {
    pushMock.mockClear()
    vi.mocked(galleryApi.getDetail).mockResolvedValue(makeDetail())
  })

  afterEach(() => {
    wrapper?.unmount()
    vi.clearAllMocks()
  })

  /** Mount with the comment fetch failing once, then settle both loads. */
  async function mountWithFailingComments(): Promise<VueWrapper> {
    vi.mocked(commentApi.listComments).mockRejectedValueOnce(new Error('boom'))
    wrapper = mount(GalleryDetailView, { props: { gid: '42' } })
    await flushPromises()
    await flushPromises()
    return wrapper
  }

  it('shows an error placeholder with retry instead of faking "No comments" (F6)', async () => {
    await mountWithFailingComments()

    // 失败占位可见，且不再伪装「No comments」。
    expect(wrapper.find('[data-testid="comments-retry"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('评论加载失败')
    expect(wrapper.text()).not.toContain('No comments')
    // 状态行（计数）在失败期间隐藏。
    expect(wrapper.find('.detail-comments__status').exists()).toBe(false)
  })

  it('recovers to the comment list after a successful retry', async () => {
    await mountWithFailingComments()

    // 重试成功 → 占位消失、评论渲染、状态行恢复计数。
    vi.mocked(commentApi.listComments).mockResolvedValue({ comments: [makeComment(1)] })
    await wrapper.find('[data-testid="comments-retry"]').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(wrapper.find('[data-testid="comments-retry"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('评论加载失败')
    expect(wrapper.find('.detail-comments__status').text()).toBe('1 comment')
  })

  it('keeps the count status line when comments load fine (对照)', async () => {
    vi.mocked(galleryApi.getDetail).mockResolvedValue(
      makeDetail({ comments: undefined }),
    )
    vi.mocked(commentApi.listComments).mockResolvedValue({
      comments: [makeComment(1), makeComment(2)],
    })
    wrapper = mount(GalleryDetailView, { props: { gid: '42' } })
    await flushPromises()
    await flushPromises()

    expect(wrapper.find('[data-testid="comments-retry"]').exists()).toBe(false)
    expect(wrapper.find('.detail-comments__status').text()).toBe('2 comments')
  })
})

/** Shared mount target for the T-F2 describe blocks below. */
let wrapper: VueWrapper | undefined

/** Resolve + reject handles for hand-driven API promises. */
interface Deferred<T> {
  promise: Promise<T>
  resolve: (value: T) => void
  reject: (reason?: unknown) => void
}

function deferred<T>(): Deferred<T> {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

async function mountDetail(overrides: Partial<GalleryDetail> = {}): Promise<VueWrapper> {
  vi.mocked(galleryApi.getDetail).mockResolvedValue(makeDetail(overrides))
  vi.mocked(commentApi.listComments).mockResolvedValue({ comments: [] })
  wrapper = mount(GalleryDetailView, { props: { gid: '42' } })
  await flushPromises()
  await flushPromises()
  return wrapper
}

describe('GalleryDetailView (隐私打码 plan-2026-09-04)', () => {
  afterEach(() => {
    wrapper?.unmount()
    vi.clearAllMocks()
    // 打码是模块级状态——复位，避免泄漏到后续 describe。
    setPrivacyMaskEnabled(false)
  })

  it('打码开启：上传者/标签/评论一概不渲染，回退空态占位', async () => {
    setPrivacyMaskEnabled(true)
    const w = await mountDetail({
      uploader: 'someone',
      tags: [
        { namespace: 'artist', tag: 'someone' },
        { namespace: 'female', tag: 'big' },
      ],
      simpleTags: ['someone'],
    })

    expect(w.find('.detail-header__uploader').exists()).toBe(false)
    expect(w.find('.tag-row').exists()).toBe(false)
    expect(w.text()).toContain('No tags')
    expect(w.find('.detail-comments').text()).toContain('No comments')
    // 真实内容关键词/上传者名绝不出现在页面文本中。
    expect(w.text()).not.toContain('someone')
    expect(w.text()).not.toContain('artist')
  })
})

describe('GalleryDetailView (T-F2) — download button state machine', () => {
  let d: Deferred<boolean>

  beforeEach(() => {
    pushMock.mockClear()
    d = deferred<boolean>()
    vi.mocked(downloadApi.add).mockReturnValue(d.promise)
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
    vi.clearAllMocks()
  })

  it('flips to busy immediately and lands on done with a toast on success', async () => {
    wrapper = await mountDetail()
    const btn = wrapper.find('.detail-actions__btn--download')
    expect(btn.text()).toBe('Download')

    await btn.trigger('click')
    // Optimistic flip before the request settles: disabled + "Adding…".
    expect(btn.attributes('disabled')).toBeDefined()
    expect(wrapper.find('.detail-actions__btn--download').text()).toBe('Adding…')

    d.resolve(true)
    await flushPromises()

    const settled = wrapper.find('.detail-actions__btn--download')
    expect(settled.text()).toBe('Downloaded')
    expect(settled.attributes('disabled')).toBeDefined() // terminal 'done' stays non-idle
    expect(wrapper.find('.gallery-detail__toast').text()).toBe('Added to downloads')
    expect(downloadApi.add).toHaveBeenCalledWith(42, 'tok42', 'Detail Gallery', '')
  })

  it('falls back to idle with an error toast when the add fails', async () => {
    wrapper = await mountDetail()

    await wrapper.find('.detail-actions__btn--download').trigger('click')
    d.reject(new Error('disk full'))
    await flushPromises()

    const btn = wrapper.find('.detail-actions__btn--download')
    expect(btn.text()).toBe('Download')
    expect(btn.attributes('disabled')).toBeUndefined()
    expect(wrapper.find('.gallery-detail__toast').text()).toBe('Download failed')
  })

  it('ignores clicks while a request is already in flight', async () => {
    wrapper = await mountDetail()

    await wrapper.find('.detail-actions__btn--download').trigger('click')
    await wrapper.find('.detail-actions__btn--download').trigger('click')
    d.resolve(true)
    await flushPromises()

    expect(downloadApi.add).toHaveBeenCalledTimes(1)
  })
})

describe('GalleryDetailView (T-F2) — optimistic favorite toggle', () => {
  beforeEach(() => {
    pushMock.mockClear()
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
    vi.clearAllMocks()
  })

  function favButton(w: VueWrapper) {
    return w.find('.detail-actions__btn--favorite')
  }

  it('flips the heart optimistically while the request is pending, then confirms', async () => {
    const d = deferred<{ success: boolean }>()
    vi.mocked(favoriteApi.addFavorite).mockReturnValue(d.promise)
    wrapper = await mountDetail({ favoriteSlot: -2 })

    expect(favButton(wrapper).attributes('aria-pressed')).toBe('false')
    await favButton(wrapper).trigger('click')

    // Optimistic flip happens BEFORE the API resolves.
    const btn = favButton(wrapper)
    expect(btn.attributes('aria-pressed')).toBe('true')
    expect(btn.classes()).toContain('is-active')
    expect(btn.text()).toContain('Favorited')
    expect(btn.attributes('disabled')).toBeDefined() // favoritePending guard

    d.resolve({ success: true })
    await flushPromises()

    expect(favButton(wrapper).attributes('aria-pressed')).toBe('true')
    expect(favButton(wrapper).attributes('disabled')).toBeUndefined()
    expect(wrapper.find('.gallery-detail__toast').text()).toBe('Favorited')
    expect(favoriteApi.addFavorite).toHaveBeenCalledWith(42, 'tok42')
  })

  it('rolls back the optimistic flip when the API reports success:false', async () => {
    vi.mocked(favoriteApi.addFavorite).mockResolvedValue({ success: false })
    wrapper = await mountDetail({ favoriteSlot: -2 })

    await favButton(wrapper).trigger('click')
    await flushPromises()

    expect(favButton(wrapper).attributes('aria-pressed')).toBe('false')
    expect(favButton(wrapper).classes()).not.toContain('is-active')
    expect(wrapper.find('.gallery-detail__toast').text()).toBe('Favorite update failed')
  })

  it('rolls back when the API rejects outright', async () => {
    vi.mocked(favoriteApi.addFavorite).mockRejectedValue(new Error('network'))
    wrapper = await mountDetail({ favoriteSlot: -2 })

    await favButton(wrapper).trigger('click')
    await flushPromises()

    expect(favButton(wrapper).attributes('aria-pressed')).toBe('false')
    expect(wrapper.find('.gallery-detail__toast').text()).toBe('Favorite update failed')
  })

  it('treats favoriteSlot -1 (默认收藏夹) as already favorited', async () => {
    // Android 契约：-2=未收藏，-1=默认收藏夹（GalleryCard 同款 `>= -1` 判定）
    wrapper = await mountDetail({ favoriteSlot: -1 })

    expect(favButton(wrapper).attributes('aria-pressed')).toBe('true')
    expect(favButton(wrapper).classes()).toContain('is-active')
  })

  it('calls removeFavorite and flips off for an already-favorited gallery', async () => {
    vi.mocked(favoriteApi.removeFavorite).mockResolvedValue({ success: true })
    wrapper = await mountDetail({ favoriteSlot: 3 }) // slot ≥ 0 → starts favorited

    expect(favButton(wrapper).attributes('aria-pressed')).toBe('true')
    await favButton(wrapper).trigger('click')
    await flushPromises()

    expect(favoriteApi.removeFavorite).toHaveBeenCalledWith(42, 'tok42')
    expect(favButton(wrapper).attributes('aria-pressed')).toBe('false')
    expect(wrapper.find('.gallery-detail__toast').text()).toBe('Removed from favorites')
  })
})

describe('GalleryDetailView (T-F2) — comment posting success flow', () => {
  beforeEach(() => {
    pushMock.mockClear()
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
    vi.clearAllMocks()
  })

  it('posts the trimmed draft, refreshes the list and toasts on success', async () => {
    vi.mocked(commentApi.postComment).mockResolvedValue({ success: true })
    // Detail carries site comments → the initial load never hits listComments.
    wrapper = await mountDetail({ comments: [makeComment(1)] })
    expect(commentApi.listComments).toHaveBeenCalledTimes(0)

    await wrapper.find('#comment-list-input').setValue('  hello world  ')
    await wrapper.find('.comment-list__submit').trigger('submit')
    await flushPromises()
    await flushPromises()

    expect(commentApi.postComment).toHaveBeenCalledWith(42, 'hello world')
    // Success path reloads the comment list from the source of truth.
    expect(commentApi.listComments).toHaveBeenCalledTimes(1)
    expect(wrapper.find('.gallery-detail__toast').text()).toBe('Comment posted')
  })

  it('shows the failure toast without reloading when the post is rejected', async () => {
    vi.mocked(commentApi.postComment).mockResolvedValue({ success: false })
    wrapper = await mountDetail()

    await wrapper.find('#comment-list-input').setValue('nope')
    await wrapper.find('.comment-list__submit').trigger('submit')
    await flushPromises()

    expect(wrapper.find('.gallery-detail__toast').text()).toBe('Failed to post comment')
    expect(commentApi.listComments).toHaveBeenCalledTimes(1) // no refresh on failure
  })

  it('surfaces the same failure toast when the request throws', async () => {
    vi.mocked(commentApi.postComment).mockRejectedValue(new Error('boom'))
    wrapper = await mountDetail()

    await wrapper.find('#comment-list-input').setValue('nope')
    await wrapper.find('.comment-list__submit').trigger('submit')
    await flushPromises()

    expect(wrapper.find('.gallery-detail__toast').text()).toBe('Failed to post comment')
  })

  it('re-enables the form after posting completes', async () => {
    const d = deferred<{ success: boolean }>()
    vi.mocked(commentApi.postComment).mockReturnValue(d.promise)
    wrapper = await mountDetail()

    await wrapper.find('#comment-list-input').setValue('in flight')
    await wrapper.find('.comment-list__submit').trigger('submit')
    expect(wrapper.find('.comment-list__input').attributes('disabled')).toBeDefined()

    d.resolve({ success: true })
    await flushPromises()
    await flushPromises()

    expect(wrapper.find('.comment-list__input').attributes('disabled')).toBeUndefined()
  })
})

describe('GalleryDetailView (T-F2) — share with clipboard fallback', () => {
  beforeEach(() => {
    pushMock.mockClear()
    // happy-dom has no Web Share API — pin it explicitly per test.
    Object.defineProperty(navigator, 'share', { configurable: true, value: undefined, writable: true })
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
    Object.defineProperty(navigator, 'share', { configurable: true, value: undefined })
    delete (navigator as { share?: unknown }).share
    vi.clearAllMocks()
  })

  it('copies the canonical gallery URL to the clipboard when Web Share is unavailable', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } })
    wrapper = await mountDetail({ galleryUrl: undefined })

    await wrapper.find('.detail-actions__btn--share').trigger('click')
    await flushPromises()

    // No galleryUrl in the detail → built from gid/token.
    expect(writeText).toHaveBeenCalledWith('https://e-hentai.org/g/42/tok42/')
    expect(wrapper.find('.gallery-detail__toast').text()).toBe('Link copied to clipboard')
  })

  it('prefers the server-provided galleryUrl over the constructed one', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } })
    wrapper = await mountDetail({ galleryUrl: 'https://exhentai.org/g/42/tok42/' })

    await wrapper.find('.detail-actions__btn--share').trigger('click')
    await flushPromises()

    expect(writeText).toHaveBeenCalledWith('https://exhentai.org/g/42/tok42/')
  })

  it('falls back to legacy copy when the clipboard API rejects', async () => {
    const writeText = vi.fn().mockRejectedValue(new Error('denied'))
    const execCommand = vi.fn().mockReturnValue(true)
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } })
    Object.defineProperty(document, 'execCommand', { configurable: true, value: execCommand, writable: true })
    wrapper = await mountDetail()

    await wrapper.find('.detail-actions__btn--share').trigger('click')
    await flushPromises()

    expect(execCommand).toHaveBeenCalledWith('copy')
    expect(wrapper.find('.gallery-detail__toast').text()).toBe('Link copied to clipboard')
  })

  it('prompts for manual copy when all copy methods fail', async () => {
    const writeText = vi.fn().mockRejectedValue(new Error('denied'))
    const execCommand = vi.fn().mockReturnValue(false)
    const prompt = vi.fn().mockReturnValue(null)
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } })
    Object.defineProperty(document, 'execCommand', { configurable: true, value: execCommand, writable: true })
    vi.stubGlobal('prompt', prompt)
    wrapper = await mountDetail({ galleryUrl: 'https://exhentai.org/g/42/tok42/' })

    await wrapper.find('.detail-actions__btn--share').trigger('click')
    await flushPromises()

    expect(prompt).toHaveBeenCalledWith('Copy this link', 'https://exhentai.org/g/42/tok42/')
    vi.unstubAllGlobals()
  })

  it('uses navigator.share when available and never touches the clipboard', async () => {
    const shareFn = vi.fn().mockResolvedValue(undefined)
    const writeText = vi.fn()
    Object.defineProperty(navigator, 'share', { configurable: true, value: shareFn, writable: true })
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } })
    wrapper = await mountDetail({ galleryUrl: 'https://exhentai.org/g/42/tok42/' })

    await wrapper.find('.detail-actions__btn--share').trigger('click')
    await flushPromises()

    expect(shareFn).toHaveBeenCalledWith({
      title: 'Detail Gallery',
      url: 'https://exhentai.org/g/42/tok42/',
    })
    expect(writeText).not.toHaveBeenCalled()
  })
})

describe('GalleryDetailView (T-F2) — tag tap navigation', () => {
  beforeEach(() => {
    pushMock.mockClear()
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
    vi.clearAllMocks()
  })

  async function mountWithTags(): Promise<VueWrapper> {
    return mountDetail({
      tags: [
        { namespace: 'female', tag: 'big breasts' },
        { namespace: 'artist', tag: 'someone' },
      ],
    })
  }

  it('navigates to the namespaced keyword search when a tag chip is tapped', async () => {
    wrapper = await mountWithTags()
    const chips = wrapper.findAll('.tag-chip--clickable')

    expect(chips.length).toBe(2)
    await chips[0].trigger('click')
    expect(pushMock).toHaveBeenCalledWith({ path: '/', query: { keyword: 'female:big breasts' } })

    await chips[1].trigger('click')
    expect(pushMock).toHaveBeenCalledWith({ path: '/', query: { keyword: 'artist:someone' } })
  })
})

describe('GalleryDetailView — 右键拉黑（与搜索结果页同一入口）', () => {
  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
    vi.clearAllMocks()
    document.querySelectorAll('.card-context-menu').forEach((n) => n.remove())
  })

  it('right-clicking the uploader blocks that uploader with MODE_UPLOADER', async () => {
    vi.mocked(subscriptionApi.addBlock).mockResolvedValue(true)
    wrapper = await mountDetail({ uploader: 'someone' })

    await wrapper.find('.detail-header__uploader').trigger('contextmenu')

    const menu = document.querySelector('.card-context-menu')
    expect(menu).toBeTruthy()
    expect(menu!.textContent).toContain('拉黑上传者「someone」')
    ;(menu!.querySelector('.card-context-menu__item') as HTMLButtonElement).click()
    await flushPromises()

    expect(vi.mocked(subscriptionApi.addBlock)).toHaveBeenCalledWith(1, 'someone')
    // 右键不该顺带触发左键的上传者搜索。
    expect(pushMock).not.toHaveBeenCalled()
  })

  it('right-clicking a tag chip blocks the namespace-qualified tag', async () => {
    vi.mocked(subscriptionApi.addBlock).mockResolvedValue(true)
    wrapper = await mountDetail({
      tags: [{ namespace: 'female', tag: 'big breasts' }],
    })

    await wrapper.find('.tag-chip--clickable').trigger('contextmenu')

    const menu = document.querySelector('.card-context-menu')
    expect(menu).toBeTruthy()
    expect(menu!.textContent).toContain('拉黑标签「female:big breasts」')
    ;(menu!.querySelector('.card-context-menu__item') as HTMLButtonElement).click()
    await flushPromises()

    expect(vi.mocked(subscriptionApi.addBlock)).toHaveBeenCalledWith(2, 'female:big breasts')
  })

  it('does not block anything when the menu is dismissed', async () => {
    wrapper = await mountDetail({ uploader: 'someone' })
    await wrapper.find('.detail-header__uploader').trigger('contextmenu')
    expect(document.querySelector('.card-context-menu')).toBeTruthy()

    // Escape 关闭：不写任何拉黑。
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await flushPromises()

    expect(vi.mocked(subscriptionApi.addBlock)).not.toHaveBeenCalled()
  })
})

describe('GalleryDetailView (T-F2) — route param change reuses the component', () => {
  beforeEach(() => {
    pushMock.mockClear()
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
    vi.clearAllMocks()
  })

  it('resets state and reloads without remounting when gid changes', async () => {
    wrapper = await mountDetail({ title: 'First Gallery' })
    expect(wrapper.find('.detail-header__title').text()).toBe('First Gallery')
    expect(galleryApi.getDetail).toHaveBeenCalledTimes(1)

    vi.mocked(galleryApi.getDetail).mockResolvedValue(makeDetail({ gid: 77, title: 'Second Gallery' }))
    await wrapper.setProps({ gid: '77' })

    // reset(): back into the loading scene, old content dropped.
    expect(wrapper.find('.gallery-detail__state').exists()).toBe(true)
    expect(wrapper.find('.detail-header__title').exists()).toBe(false)

    await flushPromises()
    await flushPromises()

    expect(wrapper.find('.detail-header__title').text()).toBe('Second Gallery')
    expect(galleryApi.getDetail).toHaveBeenCalledTimes(2)
    expect(galleryApi.getDetail).toHaveBeenLastCalledWith(77, undefined)
    // Comments follow the new gallery too.
    expect(commentApi.listComments).toHaveBeenLastCalledWith(77)
  })

  it('carries the favorited state reset across navigations', async () => {
    wrapper = await mountDetail({ favoriteSlot: 2 })
    expect(wrapper.find('.detail-actions__btn--favorite').attributes('aria-pressed')).toBe('true')

    vi.mocked(galleryApi.getDetail).mockResolvedValue(makeDetail({ gid: 9 }))
    await wrapper.setProps({ gid: '9' })
    await flushPromises()
    await flushPromises()

    expect(wrapper.find('.detail-actions__btn--favorite').attributes('aria-pressed')).toBe('false')
    expect(wrapper.find('.detail-actions__btn--download').text()).toBe('Download')
  })
})

describe('GalleryDetailView — back button (C5 deep-link fallback)', () => {
  beforeEach(() => {
    pushMock.mockClear()
    backMock.mockClear()
    history.replaceState({}, '', '/')
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
    vi.clearAllMocks()
  })

  it('falls back to pushing / when there is no history to go back to (deep link)', async () => {
    // history.state.back 为空（深链直达 / 新标签打开）。
    wrapper = await mountDetail()
    await wrapper.find('.detail-header__back').trigger('click')
    expect(backMock).not.toHaveBeenCalled()
    expect(pushMock).toHaveBeenCalledWith('/')
  })

  it('uses router.back() when a previous entry exists', async () => {
    // Vue Router 的 history.state 携带 back（上一条路由）。
    history.replaceState({ back: '/' }, '', '/gallery/42')
    wrapper = await mountDetail()
    await wrapper.find('.detail-header__back').trigger('click')
    expect(backMock).toHaveBeenCalledTimes(1)
    expect(pushMock).not.toHaveBeenCalled()
  })
})

describe('GalleryDetailView — token 透传与 EH 熔断提示（plan-2026-08-30 P-B/§0）', () => {
  beforeEach(() => {
    pushMock.mockClear()
    routeQuery.token = undefined
    // 模块级熔断单例在 spec 间持久——每例重置初始未知态。
    availability.state = null
    availability.downAt = null
    availability.lastReason = null
    availability.lastLoadedAt = null
    vi.mocked(commentApi.listComments).mockResolvedValue({ comments: [] })
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
    routeQuery.token = undefined
    availability.state = null
    availability.downAt = null
    availability.lastReason = null
    availability.lastLoadedAt = null
    vi.clearAllMocks()
  })

  it('read() routes to the reader carrying the detail token (P-B)', async () => {
    vi.mocked(galleryApi.getDetail).mockResolvedValue(makeDetail({ token: 'tok42' }))
    wrapper = mount(GalleryDetailView, { props: { gid: '42' } })
    await flushPromises()
    await flushPromises()

    await wrapper.find('.detail-actions__btn--read').trigger('click')
    expect(pushMock).toHaveBeenCalledWith({ path: '/reader/42', query: { token: 'tok42' } })
  })

  it('read() omits the token query when the detail carries none', async () => {
    vi.mocked(galleryApi.getDetail).mockResolvedValue(makeDetail({ token: '' }))
    wrapper = mount(GalleryDetailView, { props: { gid: '42' } })
    await flushPromises()
    await flushPromises()

    await wrapper.find('.detail-actions__btn--read').trigger('click')
    expect(pushMock).toHaveBeenCalledWith({ path: '/reader/42', query: {} })
  })

  it('forwards the entry ?token= into getDetail (P-D)', async () => {
    routeQuery.token = 'tokEntry'
    vi.mocked(galleryApi.getDetail).mockResolvedValue(makeDetail())
    wrapper = mount(GalleryDetailView, { props: { gid: '42' } })
    await flushPromises()

    expect(galleryApi.getDetail).toHaveBeenCalledWith(42, 'tokEntry')
  })

  it('names EH unavailability in the tip when the detail fetch is short-circuited', async () => {
    vi.mocked(galleryApi.getDetail).mockRejectedValue(new EhUnavailableError())
    wrapper = mount(GalleryDetailView, { props: { gid: '42' } })
    await flushPromises()
    await flushPromises()

    expect(wrapper.find('.gallery-detail__tip').text()).toBe(
      'EH 平台当前不可达，仅显示本地内容',
    )
    // 重试按钮保留（手动语义）。
    expect(wrapper.find('.gallery-detail__retry').exists()).toBe(true)
  })

  it('treats a 200-null detail during DOWN as the EH tip (not a null-crash)', async () => {
    // 后端阻塞语义：无本地行 + EH DOWN → HTTP 200 null。
    vi.mocked(galleryApi.getDetail).mockResolvedValue(null as unknown as GalleryDetail)
    markDown('probe failed')
    wrapper = mount(GalleryDetailView, { props: { gid: '42' } })
    await flushPromises()
    await flushPromises()

    expect(wrapper.find('.gallery-detail__tip').text()).toBe(
      'EH 平台当前不可达，仅显示本地内容',
    )
    // 对照：可达性未知/UP 时保留常规「Gallery not found」语义。
  })

  it('keeps the plain "Gallery not found" tip for a 200-null detail when not down', async () => {
    vi.mocked(galleryApi.getDetail).mockResolvedValue(null as unknown as GalleryDetail)
    wrapper = mount(GalleryDetailView, { props: { gid: '42' } })
    await flushPromises()
    await flushPromises()

    expect(wrapper.find('.gallery-detail__tip').text()).toBe('Gallery not found')
  })

  it('is silent on EH-unavailable comment failures (no placeholder, no fake "No comments")', async () => {
    vi.mocked(commentApi.listComments).mockRejectedValue({
      response: { data: { error: { code: 'EH_UNAVAILABLE' } } },
    })
    wrapper = mount(GalleryDetailView, { props: { gid: '42' } })
    await flushPromises()
    await flushPromises()

    expect(wrapper.find('[data-testid="comments-retry"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('评论加载失败')
    expect(wrapper.text()).not.toContain('No comments')
  })
})

describe('GalleryDetailView — 详情页偏好开关（T1/T2）', () => {
  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
    vi.clearAllMocks()
    setPrivacyMaskEnabled(false)
  })

  it('prefs 未加载时页数/评分/评论区/日文副题全渲染（防闪没兜底），且自发预热偏好', async () => {
    const w = await mountDetail({ titleJpn: '日本語のタイトル' })

    const metaText = w.findAll('.detail-header__meta-item').map((i) => i.text()).join()
    expect(metaText).toContain('Pages')
    expect(w.find('.detail-header__rating').exists()).toBe(true)
    expect(w.find('.detail-comments').exists()).toBe(true)
    expect(w.find('.detail-header__title-jpn').text()).toBe('日本語のタイトル')
    // 深链直达详情页时没有其他视图代为加载——视图要自发预热（HomeView 同款）。
    expect(preferencesApi.get).toHaveBeenCalled()
  })

  it('showGalleryPages/showGalleryRating/showGalleryComment=false 时对应块隐藏（T1）', async () => {
    seedGeneral({ showGalleryPages: false, showGalleryRating: false, showGalleryComment: false })
    const w = await mountDetail()

    const metaText = w.findAll('.detail-header__meta-item').map((i) => i.text()).join()
    expect(metaText).not.toContain('Pages')
    expect(w.find('.detail-header__rating').exists()).toBe(false)
    expect(w.find('.detail-comments').exists()).toBe(false)
    // 无开关的区块（Posted 元信息、标签）不受影响。
    expect(metaText).toContain('Posted')
    expect(w.find('.detail-tags').exists()).toBe(true)
  })

  it('showJpnTitle=true 时主标题切日文，副题让到原文一侧（用户报告修复）', async () => {
    seedGeneral({ showJpnTitle: true })
    const w = await mountDetail({ title: 'English Title', titleJpn: '日本語のタイトル' })
    expect(w.find('.detail-header__title').text()).toBe('日本語のタイトル')
    expect(w.find('.detail-header__title-jpn').text()).toBe('English Title')
  })

  it('showJpnTitle=true 但无日文标题时主标题退回原文', async () => {
    seedGeneral({ showJpnTitle: true })
    const w = await mountDetail({ title: 'Only English', titleJpn: '' })
    expect(w.find('.detail-header__title').text()).toBe('Only English')
  })

  it('showJpnTitle=false 时主标题原文、副题日文；true 时两者换边（T2）', async () => {
    seedGeneral({ showJpnTitle: false })
    const off = await mountDetail({ title: 'English Title', titleJpn: '日本語のタイトル' })
    expect(off.find('.detail-header__title').text()).toBe('English Title')
    expect(off.find('.detail-header__title-jpn').text()).toBe('日本語のタイトル')

    // 打开后主标题即日文，副题承载原文——两条标题都保留且互不重复。
    seedGeneral({ showJpnTitle: true })
    const on = await mountDetail({ title: 'English Title', titleJpn: '日本語のタイトル' })
    expect(on.find('.detail-header__title').text()).toBe('日本語のタイトル')
    expect(on.find('.detail-header__title-jpn').text()).toBe('English Title')
  })

  it('打码开启时日文副题无论偏好如何都隐藏（T2）', async () => {
    setPrivacyMaskEnabled(true)
    seedGeneral({ showJpnTitle: true })
    const w = await mountDetail({ titleJpn: '日本語のタイトル' })
    expect(w.find('.detail-header__title').text()).toBe('#42')
    expect(w.find('.detail-header__title-jpn').exists()).toBe(false)
  })

  it('prefs 未加载时日文标题仍作为副题渲染（防闪失）', async () => {
    const w = await mountDetail({ title: 'English Title', titleJpn: '日本語のタイトル' })
    expect(w.find('.detail-header__title').text()).toBe('English Title')
    expect(w.find('.detail-header__title-jpn').text()).toBe('日本語のタイトル')
  })
})
