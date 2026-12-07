/**
 * SearchView (S5) — Wave-1 1a wiring (task A5):
 * FilterPanel ↔ filter state ↔ search call, chip row add/remove,
 * quick-search POST (QuickSearchDto schema + offline fallback),
 * prefs-capped recent searches, and the `/` / `f` PC shortcuts.
 */
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import SearchView from '../SearchView.vue'
import SearchBar from '@/components/search/SearchBar.vue'
import FilterPanel from '@/components/search/FilterPanel.vue'
import FabLayout from '@/components/atoms/FabLayout.vue'
import ContentLayout from '@/components/layout/ContentLayout.vue'
import { galleryApi } from '@/api/gallery'
import { commentApi } from '@/api/comment'
import { preferencesApi } from '@/api/preferences'
import { subscriptionApi } from '@/api/subscription'
import type { SearchFilters } from '@/api/gallery'
import type { Preferences } from '@/api/preferences'
import type { GalleryDetail, GalleryInfo } from '@/types'
import { ADVANCE_SEARCH_BITS } from '@/types/components'
import { setPrivacyMaskEnabled } from '@/utils/privacyMask'
import { KeepAlive, defineComponent, h, shallowRef, type Component } from 'vue'

const HISTORY_KEY = 'anotherviewer-search-history'
const VIEW_MODE_KEY = 'anotherviewer-search-view-mode'

const { pushMock } = vi.hoisted(() => ({ pushMock: vi.fn() }))

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: pushMock }),
}))

vi.mock('@/api/gallery', () => ({
  galleryApi: {
    search: vi.fn(),
    getQuickSearches: vi.fn(),
    createQuickSearch: vi.fn(),
    deleteQuickSearch: vi.fn(),
    getDetail: vi.fn(),
  },
}))

vi.mock('@/api/comment', () => ({
  commentApi: { listComments: vi.fn(), postComment: vi.fn(), voteComment: vi.fn() },
}))

vi.mock('@/api/preferences', () => ({
  preferencesApi: { get: vi.fn(), update: vi.fn() },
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

function prefsFixture(general: Record<string, unknown> = {}): Preferences {
  return {
    general: {
      theme: 'dark',
      themeAutoSwitch: false,
      launchPage: 'homepage',
      showReadProgress: true,
      detailSize: 'medium',
      thumbSize: 'medium',
      historyInfoSize: 2,
      showJpnTitle: false,
      showGalleryPages: false,
      showTagTranslations: false,
      showGalleryComment: false,
      showGalleryRating: false,
      showEhEvents: false,
      showEhLimits: false,
      ...general,
    },
    reader: {
      readingDirection: 'ltr',
      pageMode: 'single',
      firstPageCover: false,
      pageScaling: 'fit-width',
      startPosition: 'home',
      autoPlayIntervalSec: 3,
      showProgress: true,
      showPageInterval: true,
      fullscreen: false,
      brightness: 100,
    },
    privacy: { enableAnalytics: false },
  } as unknown as Preferences
}

/* ---------------------- 双栏断点桩（T3，平板对齐） ---------------------- */

type MqlListener = (event: MediaQueryListEvent) => void

/**
 * happy-dom 的 matchMedia 对 min-width 查询恒 true（默认视口 1024px），会把
 * 视图直接推进宽屏双栏。断点桩把判定钉死：默认窄屏（现状行为回归保护），
 * 双栏用例显式 stubMatchMedia(true)。
 */
let setWide: (matches: boolean) => void = () => {}

function stubMatchMedia(matches: boolean): void {
  const listeners = new Set<MqlListener>()
  vi.stubGlobal(
    'matchMedia',
    vi.fn().mockImplementation((query: string) => ({
      matches,
      media: query,
      addEventListener: (_type: string, cb: MqlListener) => {
        listeners.add(cb)
      },
      removeEventListener: (_type: string, cb: MqlListener) => {
        listeners.delete(cb)
      },
    })),
  )
  setWide = (next: boolean) => {
    for (const cb of [...listeners]) cb({ matches: next } as MediaQueryListEvent)
  }
}

describe('SearchView — Wave-1 1a search filter wiring (A5)', () => {
  let wrapper: VueWrapper

  beforeEach(() => {
    setActivePinia(createPinia())
    stubMatchMedia(false)
    localStorage.clear()
    pushMock.mockClear()
    vi.mocked(galleryApi.search).mockResolvedValue({ success: true, data: [], total: 0 })
    vi.mocked(galleryApi.getQuickSearches).mockResolvedValue({ success: true, data: [] })
    vi.mocked(galleryApi.createQuickSearch).mockResolvedValue({
      id: 7,
      name: 'x',
      mode: 0,
      category: 0,
      keyword: '',
      advanceSearch: 0,
      minRating: 0,
      pageFrom: 0,
      pageTo: 0,
    })
    vi.mocked(preferencesApi.get).mockResolvedValue(prefsFixture())
  })

  afterEach(() => {
    wrapper?.unmount()
    vi.unstubAllGlobals()
    vi.clearAllMocks()
    // clearAllMocks 只清调用记录、不清实现：显式恢复默认，避免本组用例里
    // 注入的清理清单泄漏到后续用例。
    vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([])
  })

  async function mountView() {
    wrapper = mount(SearchView)
    await flushPromises()
    return wrapper
  }

  /** Last `galleryApi.search` call's filters argument (5th). */
  function lastFilters(): SearchFilters | undefined {
    const calls = vi.mocked(galleryApi.search).mock.calls
    return calls[calls.length - 1][4]
  }

  function setFilters(filters: SearchFilters) {
    wrapper.findComponent(FilterPanel).vm.$emit('update:filters', filters)
  }

  describe('filter state → search call', () => {
    it('sends a (default) filters object as the 5th search argument on boot', async () => {
      await mountView()
      const call = vi.mocked(galleryApi.search).mock.calls[0]
      expect(call[3]).toBe(25)
      expect(call[4]).toBeDefined()
      expect(call[4]).toMatchObject({
        category: undefined,
        sort: undefined,
        pageMin: undefined,
        pageMax: undefined,
        minRating: undefined,
        searchName: false,
        searchTags: false,
        searchDesc: false,
        searchTorrents: false,
      })
    })

    it('applies FilterPanel edits and sends them with the next search', async () => {
      await mountView()
      setFilters({
        category: 0x4,
        sort: 2,
        pageMin: 5,
        pageMax: 50,
        minRating: 4,
        searchTags: true,
      })
      wrapper.findComponent(FilterPanel).vm.$emit('search')
      await flushPromises()
      expect(lastFilters()).toMatchObject({
        category: 0x4,
        sort: 2,
        pageMin: 5,
        pageMax: 50,
        minRating: 4,
        searchTags: true,
      })
    })

    it('round-trips scope bits through the canonical advance mask', async () => {
      await mountView()
      // Scope flags map onto the AdvanceSearchTable low bits and survive the
      // applyFilters → activeFilters round-trip.
      setFilters({ searchName: true, searchTorrents: true })
      wrapper.findComponent(FilterPanel).vm.$emit('search')
      await flushPromises()
      expect(lastFilters()).toMatchObject({ searchName: true, searchTorrents: true })
    })
  })

  describe('chip row (add / remove / clear)', () => {
    it('derives chips from the active filters and feeds them to the SearchBar', async () => {
      await mountView()
      expect(wrapper.findComponent(SearchBar).props('filterChips')).toEqual([])
      expect(wrapper.findComponent(SearchBar).props('filterActive')).toBe(false)

      setFilters({ minRating: 4, sort: 1, searchTags: true })
      await flushPromises()
      const chips = wrapper.findComponent(SearchBar).props('filterChips') as Array<{ id: string }>
      expect(chips.map((chip) => chip.id).sort()).toEqual(['minRating', 'searchTags', 'sort'])
      expect(wrapper.findComponent(SearchBar).props('filterActive')).toBe(true)
    })

    it('chip × removes only that filter and re-runs the search', async () => {
      await mountView()
      setFilters({ minRating: 4, sort: 2, searchTags: true })
      await flushPromises()
      const before = vi.mocked(galleryApi.search).mock.calls.length

      wrapper.findComponent(SearchBar).vm.$emit('remove-filter-chip', 'minRating')
      await flushPromises()

      expect(vi.mocked(galleryApi.search).mock.calls.length).toBe(before + 1)
      expect(lastFilters()).toMatchObject({ minRating: undefined, sort: 2, searchTags: true })
    })

    it('Clear resets every filter and re-runs the search', async () => {
      await mountView()
      setFilters({ minRating: 4, sort: 2, category: 0x2 })
      await flushPromises()

      wrapper.findComponent(SearchBar).vm.$emit('clear-filter-chips')
      await flushPromises()

      expect(lastFilters()).toMatchObject({
        category: undefined,
        sort: undefined,
        minRating: undefined,
        searchTags: false,
      })
      expect(wrapper.findComponent(SearchBar).props('filterChips')).toEqual([])
    })
  })

  describe('filter panel open/close', () => {
    it('SearchBar filter button toggles the FilterPanel', async () => {
      await mountView()
      expect(wrapper.findComponent(FilterPanel).props('open')).toBe(false)
      wrapper.findComponent(SearchBar).vm.$emit('click-filter')
      await flushPromises()
      expect(wrapper.findComponent(FilterPanel).props('open')).toBe(true)
      wrapper.findComponent(SearchBar).vm.$emit('click-filter')
      await flushPromises()
      expect(wrapper.findComponent(FilterPanel).props('open')).toBe(false)
    })
  })

  describe('W3 R4-10 — single filter surface convergence', () => {
    it('renders the FilterPanel as the only filter surface', async () => {
      await mountView()
      expect(wrapper.findComponent(FilterPanel).exists()).toBe(true)
    })

    it('primary FAB opens the FilterPanel', async () => {
      await mountView()
      wrapper.findComponent(FabLayout).vm.$emit('click-primary')
      await flushPromises()
      expect(wrapper.findComponent(FilterPanel).props('open')).toBe(true)
    })

    it('higher advance bits flow from the panel into the search call', async () => {
      await mountView()
      wrapper.findComponent(FilterPanel).vm.$emit('update:filters', {
        searchTorrentsOnly: true,
        searchExpunged: true,
        disableTagFilter: true,
      })
      wrapper.findComponent(FilterPanel).vm.$emit('search')
      await flushPromises()

      const calls = vi.mocked(galleryApi.search).mock.calls
      const filters = calls[calls.length - 1][4] as Record<string, unknown> | undefined
      expect(filters?.searchTorrentsOnly).toBe(true)
      expect(filters?.searchExpunged).toBe(true)
      expect(filters?.disableTagFilter).toBe(true)
      expect(filters?.searchName).toBe(false)
    })

    it('keyword mode from the panel drives the composed keyword (tag:/uploader:)', async () => {
      await mountView()
      wrapper.findComponent(FilterPanel).vm.$emit('update:keywordMode', 'tag')
      wrapper.findComponent(SearchBar).vm.$emit('search', 'naruto')
      await flushPromises()

      const calls = vi.mocked(galleryApi.search).mock.calls
      expect(calls[calls.length - 1][0]).toBe('tag:naruto')
    })
  })

  describe('save as quick search (QuickSearchDto schema)', () => {
    async function openSaveDialog() {
      wrapper.findComponent(FilterPanel).vm.$emit('save-quick-search')
      await flushPromises()
    }

    it('POSTs the exact DTO payload for the current filter state', async () => {
      await mountView()
      setFilters({ minRating: 4, searchTags: true, pageMin: 5, pageMax: 50, sort: 3 })
      await openSaveDialog()

      await wrapper.find('.dialog input').setValue('Rated tag classics')
      await wrapper.find('.dialog .btn-primary').trigger('click')
      await flushPromises()

      expect(galleryApi.createQuickSearch).toHaveBeenCalledTimes(1)
      expect(galleryApi.createQuickSearch).toHaveBeenCalledWith({
        name: 'Rated tag classics',
        mode: 0,
        category: 0,
        keyword: '',
        advanceSearch: ADVANCE_SEARCH_BITS.STAGS,
        minRating: 4,
        pageFrom: 5,
        pageTo: 50,
        sort: 3, // W3 R4-11: sort persists with the preset
      })
    })

    it('loading a preset restores its persisted sort (W3 R4-11)', async () => {
      const preset = {
        id: 51,
        name: 'sorted preset',
        mode: 0,
        category: 0,
        keyword: 'sorted kw',
        advanceSearch: 0,
        minRating: 0,
        pageFrom: 0,
        pageTo: 0,
        sort: 2,
      }
      localStorage.setItem('anotherviewer-quick-searches', JSON.stringify([preset]))
      await mountView()

      // The preset surfaces as a suggestion; selecting it loads the preset.
      const bar = wrapper.findComponent(SearchBar)
      const suggestions = bar.props('suggestions') as Array<{ text: string }>
      const index = suggestions.findIndex((s) => s.text === 'sorted kw')
      expect(index).toBeGreaterThanOrEqual(0)
      bar.vm.$emit('select-suggestion', suggestions[index], index)
      await flushPromises()

      const calls = vi.mocked(galleryApi.search).mock.calls
      const filters = calls[calls.length - 1][4] as Record<string, unknown> | undefined
      expect(filters?.sort).toBe(2)
    })

    it('loading a legacy preset without sort keeps the default order', async () => {
      const legacy = {
        id: 52,
        name: 'legacy preset',
        mode: 0,
        category: 0,
        keyword: 'legacy kw',
        advanceSearch: 0,
        minRating: 3,
        pageFrom: 0,
        pageTo: 0,
      }
      localStorage.setItem('anotherviewer-quick-searches', JSON.stringify([legacy]))
      await mountView()

      const bar = wrapper.findComponent(SearchBar)
      const suggestions = bar.props('suggestions') as Array<{ text: string }>
      const index = suggestions.findIndex((s) => s.text === 'legacy kw')
      bar.vm.$emit('select-suggestion', suggestions[index], index)
      await flushPromises()

      const calls = vi.mocked(galleryApi.search).mock.calls
      const filters = calls[calls.length - 1][4] as Record<string, unknown> | undefined
      expect(filters?.sort).toBeUndefined()
      expect(filters?.minRating).toBe(3)
    })

    it('falls back to a device-local preset when the POST fails', async () => {
      await mountView()
      vi.mocked(galleryApi.createQuickSearch).mockRejectedValue(new Error('offline'))
      await openSaveDialog()

      await wrapper.find('.dialog input').setValue('Offline preset')
      await wrapper.find('.dialog .btn-primary').trigger('click')
      await flushPromises()

      expect(wrapper.find('.snackbar').text()).toContain('on this device')
      const stored = JSON.parse(localStorage.getItem('anotherviewer-quick-searches') ?? '[]')
      expect(stored).toHaveLength(1)
      expect(stored[0].name).toBe('Offline preset')
      expect(typeof stored[0].id).toBe('number')
    })
  })

  describe('delete quick search — server call (W3 R4-12)', () => {
    const PRESET = {
      id: 61,
      name: 'to delete',
      mode: 0,
      category: 0,
      keyword: 'del kw',
      advanceSearch: 0,
      minRating: 0,
      pageFrom: 0,
      pageTo: 0,
    }

    async function openManageDialog() {
      wrapper.findComponent(FabLayout).vm.$emit(
        'click-secondary',
        { id: 'manage-quick', icon: 'book-open', label: 'Quick searches' },
        0,
      )
      await flushPromises()
    }

    it('sends DELETE to the server and removes the preset locally', async () => {
      vi.mocked(galleryApi.deleteQuickSearch).mockResolvedValue({ success: true })
      localStorage.setItem('anotherviewer-quick-searches', JSON.stringify([PRESET]))
      await mountView()
      await openManageDialog()

      await wrapper.find('.qs-item__delete').trigger('click')
      await flushPromises()

      expect(galleryApi.deleteQuickSearch).toHaveBeenCalledWith(61)
      expect(JSON.parse(localStorage.getItem('anotherviewer-quick-searches') ?? '[]')).toEqual([])
      expect(wrapper.findAll('.qs-item')).toHaveLength(0)
    })

    it('keeps the local removal and warns when the server is unreachable', async () => {
      vi.mocked(galleryApi.deleteQuickSearch).mockRejectedValue(new Error('offline'))
      localStorage.setItem('anotherviewer-quick-searches', JSON.stringify([PRESET]))
      await mountView()
      await openManageDialog()

      await wrapper.find('.qs-item__delete').trigger('click')
      await flushPromises()

      expect(galleryApi.deleteQuickSearch).toHaveBeenCalledWith(61)
      expect(JSON.parse(localStorage.getItem('anotherviewer-quick-searches') ?? '[]')).toEqual([])
      expect(wrapper.find('.snackbar').text()).toContain('on this device only')
    })
  })

  describe('recent searches — device-local, prefs.general.recentSearchMax', () => {
    async function commitSearches(terms: string[]) {
      const bar = wrapper.findComponent(SearchBar)
      for (const term of terms) {
        bar.vm.$emit('search', term)
        await flushPromises()
      }
    }

    function storedHistory(): string[] {
      return JSON.parse(localStorage.getItem(HISTORY_KEY) ?? '[]')
    }

    it('caps history at prefs.general.recentSearchMax (3)', async () => {
      vi.mocked(preferencesApi.get).mockResolvedValue(prefsFixture({ recentSearchMax: 3 }))
      await mountView()
      await commitSearches(['a', 'b', 'c', 'd', 'e'])
      expect(storedHistory()).toEqual(['e', 'd', 'c'])
    })

    it('records nothing when recentSearchMax is 0 (feature off)', async () => {
      vi.mocked(preferencesApi.get).mockResolvedValue(prefsFixture({ recentSearchMax: 0 }))
      await mountView()
      await commitSearches(['a', 'b'])
      expect(storedHistory()).toEqual([])
    })

    it('defaults to 10 when the preference key is missing', async () => {
      vi.mocked(preferencesApi.get).mockResolvedValue(prefsFixture()) // no recentSearchMax
      await mountView()
      const terms = Array.from({ length: 12 }, (_, i) => `term-${i + 1}`)
      await commitSearches(terms)
      const stored = storedHistory()
      expect(stored).toHaveLength(10)
      expect(stored[0]).toBe('term-12')
      expect(stored[9]).toBe('term-3')
    })
  })

  describe('PC keyboard shortcuts (no misfires)', () => {
    it('"/" enters the search state', async () => {
      await mountView()
      expect(wrapper.findComponent(SearchBar).props('state')).toBe('normal')
      window.dispatchEvent(new KeyboardEvent('keydown', { key: '/' }))
      await flushPromises()
      expect(wrapper.findComponent(SearchBar).props('state')).toBe('search-list')
    })

    it('"f" toggles the filter panel', async () => {
      await mountView()
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'f' }))
      await flushPromises()
      expect(wrapper.findComponent(FilterPanel).props('open')).toBe(true)
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'F' }))
      await flushPromises()
      expect(wrapper.findComponent(FilterPanel).props('open')).toBe(false)
    })

    it('does not fire while typing in an input', async () => {
      await mountView()
      const input = document.createElement('input')
      document.body.appendChild(input)
      input.focus()

      input.dispatchEvent(new KeyboardEvent('keydown', { key: '/', bubbles: true }))
      input.dispatchEvent(new KeyboardEvent('keydown', { key: 'f', bubbles: true }))
      await flushPromises()

      expect(wrapper.findComponent(SearchBar).props('state')).toBe('normal')
      expect(wrapper.findComponent(FilterPanel).props('open')).toBe(false)
      input.remove()
    })

    it('does not fire while typing in a textarea or with modifier keys', async () => {
      await mountView()
      const textarea = document.createElement('textarea')
      document.body.appendChild(textarea)
      textarea.focus()
      textarea.dispatchEvent(new KeyboardEvent('keydown', { key: 'f', bubbles: true }))
      await flushPromises()
      expect(wrapper.findComponent(FilterPanel).props('open')).toBe(false)

      // Modifier combos are browser/app-level actions, never our shortcuts.
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'f', ctrlKey: true }))
      window.dispatchEvent(new KeyboardEvent('keydown', { key: '/', metaKey: true }))
      await flushPromises()
      expect(wrapper.findComponent(FilterPanel).props('open')).toBe(false)
      expect(wrapper.findComponent(SearchBar).props('state')).toBe('normal')
      textarea.remove()
    })
  })

  describe('KeepAlive 全局键停用守卫 (audit P1-5)', () => {
    /** A stand-in for another route view (uncached side of the KeepAlive). */
    const OtherView = defineComponent({ name: 'OtherView', render: () => h('div') })

    /** Mount SearchView inside a real <KeepAlive> so activated/deactivated fire. */
    async function mountCachedView() {
      const current = shallowRef<Component>(SearchView)
      const Host = defineComponent({
        setup() {
          return () => h(KeepAlive, () => h(current.value))
        },
      })
      wrapper = mount(Host)
      await flushPromises()
      return current
    }

    /** Component wrappers must be captured while SearchView is still rendered. */
    function viewParts() {
      return {
        panel: wrapper.findComponent(FilterPanel),
        bar: wrapper.findComponent(SearchBar),
      }
    }

    it('deactivated instance ignores "/" and "f" — no toggle, no preventDefault', async () => {
      const current = await mountCachedView()
      const { panel, bar } = viewParts()

      // Sanity while active: "f" toggles the panel and is swallowed.
      const activeF = new KeyboardEvent('keydown', { key: 'f', cancelable: true })
      window.dispatchEvent(activeF)
      await flushPromises()
      expect(activeF.defaultPrevented).toBe(true)
      expect(panel.props('open')).toBe(true)

      // Leave the view → KeepAlive deactivates (instance stays cached).
      current.value = OtherView
      await flushPromises()

      const deactivatedF = new KeyboardEvent('keydown', { key: 'F', cancelable: true })
      window.dispatchEvent(deactivatedF)
      const deactivatedSlash = new KeyboardEvent('keydown', { key: '/', cancelable: true })
      window.dispatchEvent(deactivatedSlash)
      await flushPromises()

      expect(deactivatedF.defaultPrevented).toBe(false)
      expect(deactivatedSlash.defaultPrevented).toBe(false)
      expect(panel.props('open')).toBe(true)
      expect(bar.props('state')).toBe('normal')
    })

    it('re-activating the cached instance restores the shortcuts', async () => {
      const current = await mountCachedView()
      const { panel } = viewParts()

      current.value = OtherView
      await flushPromises()
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'f' }))
      await flushPromises()
      expect(panel.props('open')).toBe(false)

      current.value = SearchView
      await flushPromises()
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'f' }))
      await flushPromises()
      expect(panel.props('open')).toBe(true)
    })
  })

  describe('W3-F2 — 单列分页列表 (A4)', () => {
    /** Minimal GalleryInfo row for the results list. */
    function galleryFixture(overrides: Partial<GalleryInfo> = {}): GalleryInfo {
      return {
        gid: 1,
        token: 'tok',
        title: 'Test Gallery',
        titleJpn: 'テストギャラリー',
        thumb: 'https://example.com/t.jpg',
        category: 1,
        posted: '2026-01-01 00:00',
        uploader: 'someone',
        rating: 4.5,
        rated: false,
        simpleLanguage: 'Chinese',
        simpleTags: ['tag one'],
        thumbWidth: 250,
        thumbHeight: 354,
        pages: 20,
        favoriteSlot: -1,
        favoriteName: '',
        ...overrides,
      }
    }

    function mockResults(items: GalleryInfo[], total = items.length): void {
      vi.mocked(galleryApi.search).mockResolvedValue({ success: true, data: items, total })
    }

    it('renders one shared AppListRow per result (A4 — legacy card rows are gone)', async () => {
      mockResults([galleryFixture(), galleryFixture({ gid: 2 })])
      await mountView()

      expect(wrapper.findAll('.app-list-row')).toHaveLength(2)
      // 打码关闭 + showJpnTitle 默认 false → 标题原文，副题 = 日文标题。
      expect(wrapper.find('.app-list-row__title').text()).toBe('Test Gallery')
      expect(wrapper.find('.app-list-row__subtitle').text()).toBe('テストギャラリー')
      // meta 行：页数 + 评分星。
      expect(wrapper.find('.search-item__pages').text()).toBe('20P')
      expect(wrapper.find('.app-list-row__meta').exists()).toBe(true)
    })

    it('makes the jpn title the main title when showJpnTitle=true (subtitle flips to the original)', async () => {
      mockResults([galleryFixture()])
      vi.mocked(preferencesApi.get).mockResolvedValue(prefsFixture({ showJpnTitle: true }))
      await mountView()

      // 主标题切日文；副题让到原文一侧（两条标题都保留）。
      expect(wrapper.find('.app-list-row__title').text()).toBe('テストギャラリー')
      expect(wrapper.find('.app-list-row__subtitle').text()).toBe('Test Gallery')
    })

    it('keeps the jpn subtitle when loaded prefs keep showJpnTitle=false (T2 — protocol default)', async () => {
      mockResults([galleryFixture()])
      // beforeEach 默认 prefsFixture()：showJpnTitle: false → 主标题原文、副题日文。
      await mountView()

      expect(wrapper.find('.app-list-row__title').text()).toBe('Test Gallery')
      expect(wrapper.find('.app-list-row__subtitle').text()).toBe('テストギャラリー')
    })

    it('shows the jpn subtitle while prefs are still loading (anti-flash fallback, T2)', async () => {
      mockResults([galleryFixture()])
      vi.mocked(preferencesApi.get).mockReturnValue(new Promise(() => {})) // never settles
      await mountView()

      expect(wrapper.find('.app-list-row__subtitle').text()).toBe('テストギャラリー')
    })

    it('routes the row title through maskedTitle (mask on → #gid, no leaks)', async () => {
      mockResults([galleryFixture()])
      setPrivacyMaskEnabled(true)
      try {
        await mountView()

        expect(wrapper.find('.app-list-row__title').text()).toBe('#1')
        // 打码开启：日文副题与标签一律隐藏（与 GalleryCard 门控一致）。
        expect(wrapper.find('.app-list-row__subtitle').exists()).toBe(false)
        expect(wrapper.findAll('.search-item__tag')).toHaveLength(0)
      } finally {
        setPrivacyMaskEnabled(false)
      }
    })

    it('falls back to the original title when the jpn title is missing', async () => {
      mockResults([galleryFixture({ titleJpn: '' })])
      vi.mocked(preferencesApi.get).mockResolvedValue(prefsFixture({ showJpnTitle: true }))
      await mountView()

      expect(wrapper.find('.app-list-row__title').text()).toBe('Test Gallery')
    })

    it('right-clicking the uploader opens the block menu and blocks that uploader', async () => {
      mockResults([galleryFixture({ uploader: 'artist_x' })])
      vi.mocked(preferencesApi.get).mockResolvedValue(prefsFixture({ showUploader: true }))
      vi.mocked(subscriptionApi.addBlock).mockResolvedValue(true)
      await mountView()

      const uploader = wrapper.find('.search-item__uploader')
      expect(uploader.exists()).toBe(true)
      // 右键 → 菜单（不能让冒泡到整行触发多选/原生菜单）。
      await uploader.trigger('contextmenu')

      const menu = document.querySelector('.card-context-menu')
      expect(menu).toBeTruthy()
      expect(menu!.textContent).toContain('拉黑上传者「artist_x」')

      const item = menu!.querySelector('.card-context-menu__item') as HTMLButtonElement
      item.click()
      await flushPromises()

      // 上传者拉黑：type=1（Android SiteFilter.MODE_UPLOADER）。
      expect(vi.mocked(subscriptionApi.addBlock)).toHaveBeenCalledWith(1, 'artist_x')
    })

    it('right-clicking a tag blocks the tag with its namespace-qualified name', async () => {
      mockResults([galleryFixture()])
      vi.mocked(subscriptionApi.addBlock).mockResolvedValue(true)
      await mountView()

      const tag = wrapper.find('.search-item__tag')
      expect(tag.exists()).toBe(true)
      await tag.trigger('contextmenu')

      const menu = document.querySelector('.card-context-menu')
      expect(menu).toBeTruthy()
      const item = menu!.querySelector('.card-context-menu__item') as HTMLButtonElement
      item.click()
      await flushPromises()

      // 标签拉黑：type=2（Android SiteFilter.MODE_TAG）。
      expect(vi.mocked(subscriptionApi.addBlock)).toHaveBeenCalledWith(2, 'tag one')
    })

    it('does not query downloads when a tag is blocked', async () => {
      mockResults([galleryFixture()])
      vi.mocked(subscriptionApi.addBlock).mockResolvedValue(true)
      await mountView()

      await wrapper.find('.search-item__tag').trigger('contextmenu')
      const item = document
        .querySelector('.card-context-menu')
        ?.querySelector('.card-context-menu__item') as HTMLButtonElement
      item.click()
      await flushPromises()

      // 只有上传者能归属到下载行，标签拉黑不该触发清理检查。
      expect(vi.mocked(subscriptionApi.pendingCleanup)).not.toHaveBeenCalled()
    })

    it('offers to clean up downloads after blocking an uploader with saved works', async () => {
      mockResults([galleryFixture({ uploader: 'artist_x' })])
      vi.mocked(preferencesApi.get).mockResolvedValue(prefsFixture({ showUploader: true }))
      vi.mocked(subscriptionApi.addBlock).mockResolvedValue(true)
      // total(128) 与明细条数(2) 刻意不同：若实现误用 downloads.length，
      // 提示会显示 2 而不是 128。
      vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([
        {
          uploader: 'artist_x',
          total: 128,
          downloading: 0,
          finished: 128,
          downloads: [
            { id: 1, gid: 11, title: 'A', state: 3 },
            { id: 2, gid: 12, title: 'B', state: 3 },
          ],
        },
      ])
      await mountView()

      await wrapper.find('.search-item__uploader').trigger('contextmenu')
      const item = document
        .querySelector('.card-context-menu')
        ?.querySelector('.card-context-menu__item') as HTMLButtonElement
      item.click()
      await flushPromises()

      // 只提示，不在这里处置：破坏性操作要在管理页看到具体作品再确认。
      const hint = wrapper.find('.cleanup-hint')
      expect(hint.exists()).toBe(true)
      expect(hint.text()).toContain('128')
      expect(subscriptionApi.applyCleanup).not.toHaveBeenCalled()
    })

    it('navigates to the cleanup page from the hint', async () => {
      mockResults([galleryFixture({ uploader: 'artist_x' })])
      vi.mocked(preferencesApi.get).mockResolvedValue(prefsFixture({ showUploader: true }))
      vi.mocked(subscriptionApi.addBlock).mockResolvedValue(true)
      vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([
        { uploader: 'artist_x', total: 1, downloading: 0, finished: 1, downloads: [] },
      ])
      await mountView()

      await wrapper.find('.search-item__uploader').trigger('contextmenu')
      const item = document
        .querySelector('.card-context-menu')
        ?.querySelector('.card-context-menu__item') as HTMLButtonElement
      item.click()
      await flushPromises()

      await wrapper.find('.cleanup-hint__action').trigger('click')
      expect(pushMock).toHaveBeenCalledWith('/blocked-cleanup')
    })

    it('matches the blocked uploader despite surrounding whitespace', async () => {
      mockResults([galleryFixture({ uploader: 'artist_x' })])
      vi.mocked(preferencesApi.get).mockResolvedValue(prefsFixture({ showUploader: true }))
      vi.mocked(subscriptionApi.addBlock).mockResolvedValue(true)
      // 服务端存的是 trim 过的串；前端比较时也必须 trim，否则有空白就静默失灵。
      vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([
        { uploader: 'artist_x', total: 1, downloading: 0, finished: 1, downloads: [] },
      ])
      await mountView()

      await wrapper.find('.search-item__uploader').trigger('contextmenu')
      const item = document
        .querySelector('.card-context-menu')
        ?.querySelector('.card-context-menu__item') as HTMLButtonElement
      item.click()
      await flushPromises()

      expect(wrapper.find('.cleanup-hint').exists()).toBe(true)
    })

    it('stays quiet when the blocked uploader has no downloads', async () => {
      mockResults([galleryFixture({ uploader: 'artist_x' })])
      vi.mocked(preferencesApi.get).mockResolvedValue(prefsFixture({ showUploader: true }))
      vi.mocked(subscriptionApi.addBlock).mockResolvedValue(true)
      vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([])
      await mountView()

      await wrapper.find('.search-item__uploader').trigger('contextmenu')
      const item = document
        .querySelector('.card-context-menu')
        ?.querySelector('.card-context-menu__item') as HTMLButtonElement
      item.click()
      await flushPromises()

      // 无命中不该弹窗打扰。
      expect(document.querySelector('.dialog')).toBeNull()
    })

    it('left-clicking the uploader searches by uploader instead of opening the row', async () => {
      mockResults([galleryFixture({ uploader: 'artist_x' })])
      vi.mocked(preferencesApi.get).mockResolvedValue(prefsFixture({ showUploader: true }))
      await mountView()

      await wrapper.find('.search-item__uploader').trigger('click')

      // 左键 = 看更多（搜这个上传者），不是拉黑，也不是进详情。
      expect(vi.mocked(subscriptionApi.addBlock)).not.toHaveBeenCalled()
      const lastCall = vi.mocked(galleryApi.search).mock.calls.at(-1)
      expect(lastCall?.[0]).toBe('uploader:artist_x')
      expect(pushMock).not.toHaveBeenLastCalledWith('/gallery/1')
    })

    it('routes both click zones to the gallery detail（用户定案：主体直达阅读仅下载页）', async () => {
      mockResults([galleryFixture()])
      await mountView()

      await wrapper.find('.app-list-row__thumb').trigger('click')
      expect(pushMock).toHaveBeenLastCalledWith('/gallery/1')

      await wrapper.find('.app-list-row__body').trigger('click')
      expect(pushMock).toHaveBeenLastCalledWith('/gallery/1')
    })

    it('replaces infinite scroll with the DownloadView-style pagination bar', async () => {
      mockResults([galleryFixture()], 100) // 4 upstream pages × 25
      await mountView()

      const bar = wrapper.find('[data-testid="search-pagination"]')
      expect(bar.exists()).toBe(true)
      expect(bar.text()).toContain('第 1 / 4 页 · 100 条')

      // 直点第 2 页 → 上游 0 基页码 1、每页固定 25。
      await bar.find('button[aria-label="第 2 页"]').trigger('click')
      await flushPromises()
      const calls = vi.mocked(galleryApi.search).mock.calls
      expect(calls[calls.length - 1][2]).toBe(1)
      expect(calls[calls.length - 1][3]).toBe(25)

      // 无限滚动退役：ContentLayout 不再收到 hasMore，load-more 事件无消费者。
      const layout = wrapper.findComponent(ContentLayout)
      expect(layout.props('hasMore')).toBeFalsy()
      expect(layout.props('loadingMore')).toBeFalsy()
      const before = vi.mocked(galleryApi.search).mock.calls.length
      layout.vm.$emit('load-more')
      await flushPromises()
      expect(vi.mocked(galleryApi.search).mock.calls.length).toBe(before)
    })

    it('has no jump-to-page input（用户定案：跳页仅下载页）', async () => {
      mockResults([galleryFixture({ gid: 3 })], 100)
      await mountView()

      expect(wrapper.find('.pagination-bar__input').exists()).toBe(false)
      expect(wrapper.find('.pagination-bar__btn').exists()).toBe(false)
    })

    it('retires the view-mode toggle: stale localStorage key is ignored, UI gone', async () => {
      localStorage.setItem(VIEW_MODE_KEY, JSON.stringify('list'))
      await mountView()

      // 迁移 = 忽略旧值：键不被读取也不被改写。
      expect(localStorage.getItem(VIEW_MODE_KEY)).toBe(JSON.stringify('list'))
      expect(wrapper.find('.results-bar__modes').exists()).toBe(false)
      // FAB 不再有 list/grid 切换动作。
      const actions = wrapper.findComponent(FabLayout).props('actions') as Array<{ id: string }>
      expect(actions.map((action) => action.id)).toEqual(['save-quick', 'manage-quick'])
    })
  })
})

describe('SearchView — 宽屏双栏（T3 平板对齐，2026-09-20 定案）', () => {
  let wrapper: VueWrapper

  /** Minimal GalleryInfo row（同上 W3-F2 describe 的 fixture 形状）。 */
  function galleryFixture(overrides: Partial<GalleryInfo> = {}): GalleryInfo {
    return {
      gid: 1,
      token: 'tok',
      title: 'Test Gallery',
      titleJpn: 'テストギャラリー',
      thumb: 'https://example.com/t.jpg',
      category: 1,
      posted: '2026-01-01 00:00',
      uploader: 'someone',
      rating: 4.5,
      rated: false,
      simpleLanguage: 'Chinese',
      simpleTags: ['tag one'],
      thumbWidth: 250,
      thumbHeight: 354,
      pages: 20,
      favoriteSlot: -1,
      favoriteName: '',
      ...overrides,
    }
  }

  function detailFixture(overrides: Partial<GalleryDetail> = {}): GalleryDetail {
    return {
      gid: 1,
      token: 'tok',
      title: 'Detail Gallery',
      titleJpn: '',
      thumb: '',
      category: 1,
      posted: '',
      uploader: '',
      rating: 4.5,
      rated: false,
      simpleLanguage: '',
      simpleTags: [],
      thumbWidth: 0,
      thumbHeight: 0,
      pages: 20,
      favoriteSlot: -2,
      favoriteName: '',
      tags: [],
      imageUrl: '',
      ...overrides,
    }
  }

  beforeEach(() => {
    setActivePinia(createPinia())
    stubMatchMedia(true)
    localStorage.clear()
    pushMock.mockClear()
    vi.mocked(galleryApi.search).mockResolvedValue({
      success: true,
      data: [galleryFixture()],
      total: 1,
    })
    vi.mocked(galleryApi.getQuickSearches).mockResolvedValue({ success: true, data: [] })
    vi.mocked(preferencesApi.get).mockResolvedValue(prefsFixture())
    vi.mocked(galleryApi.getDetail).mockResolvedValue(detailFixture())
    vi.mocked(commentApi.listComments).mockResolvedValue({ comments: [] })
  })

  afterEach(() => {
    wrapper?.unmount()
    setPrivacyMaskEnabled(false)
    vi.unstubAllGlobals()
    vi.clearAllMocks()
  })

  async function mountWide() {
    wrapper = mount(SearchView)
    await flushPromises()
    await flushPromises()
    return wrapper
  }

  it('宽屏：无选中 → 占位符；点选列表项 → 右栏原位加载详情、路由不变', async () => {
    await mountWide()

    expect(wrapper.find('.two-pane--wide').exists()).toBe(true)
    expect(wrapper.find('[data-testid="two-pane-placeholder"]').exists()).toBe(true)

    await wrapper.find('.app-list-row__thumb').trigger('click')
    await flushPromises()

    expect(pushMock).not.toHaveBeenCalled()
    expect(wrapper.find('.detail-header__title').text()).toBe('Detail Gallery')
    expect(galleryApi.getDetail).toHaveBeenCalledWith(1, 'tok')
  })

  it('宽屏：Esc 先清除选中回到占位符', async () => {
    await mountWide()
    await wrapper.find('.app-list-row__thumb').trigger('click')
    await flushPromises()
    expect(wrapper.find('.detail-header__title').exists()).toBe(true)

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await flushPromises()

    expect(wrapper.find('[data-testid="two-pane-placeholder"]').exists()).toBe(true)
    expect(pushMock).not.toHaveBeenCalled()
  })

  it('跨 960px 阈值来回：选中态保留（变窄后回宽，详情不重载）', async () => {
    await mountWide()
    await wrapper.find('.app-list-row__thumb').trigger('click')
    await flushPromises()
    expect(galleryApi.getDetail).toHaveBeenCalledTimes(1)

    setWide(false)
    await flushPromises()
    expect(wrapper.find('.two-pane--wide').exists()).toBe(false)
    expect(wrapper.find('[data-testid="gallery-detail-pane"]').exists()).toBe(true)

    setWide(true)
    await flushPromises()
    expect(wrapper.find('.two-pane--wide').exists()).toBe(true)
    expect(wrapper.find('.detail-header__title').text()).toBe('Detail Gallery')
    expect(galleryApi.getDetail).toHaveBeenCalledTimes(1)
  })
})
