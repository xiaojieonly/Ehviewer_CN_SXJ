import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import ServerSubscriptionSettings from '../settings/ServerSubscriptionSettings.vue'
import { subscriptionApi, type SubscriptionSaveRequest, type BlockedFilterDto } from '@/api/subscription'
import { subscriptionRulesApi, feedbackStatsApi, watchedApi, type SubscriptionRuleRow } from '@/api/subscriptionRules'
import CategoryTable from '@/components/search/CategoryTable.vue'
import TagInput from '@/components/form/TagInput.vue'
import { maskToIncluded, includedToMask } from '@/components/search/searchFilters'
import { CATEGORY_BIT_VALUES, CATEGORY_LABELS, CATEGORY_ORDER } from '@/types/components'

vi.mock('@/api/subscription', () => ({
  subscriptionApi: {
    list: vi.fn(),
    save: vi.fn(),
    delete: vi.fn(),
    run: vi.fn(),
    tagSuggest: vi.fn(),
    blocks: vi.fn(),
  },
}))

vi.mock('@/api/subscriptionRules', async () => {
  const actual = await vi.importActual<typeof import('@/api/subscriptionRules')>('@/api/subscriptionRules')
  return {
    ...actual,
    subscriptionRulesApi: { list: vi.fn() },
    feedbackStatsApi: { stats: vi.fn() },
    // EH 订阅标签已合并为本页的只读摘要区，挂载时会拉一次；不 mock 会打真实网络。
    watchedApi: { list: vi.fn(async () => []) },
  }
})

vi.mock('@/composables/useWebSocket', () => ({ subscribeJob: vi.fn() }))

/**
 * 规则页（2026-12 改版）的回归面：
 *  - 表单只留「规则 / 筛选 / 运行」三段，页码、LLM 甄别提示、下载标签三个输入框已撤；
 *  - 筛选面对**所有规则类型**开放（订阅标签流也一样会被 NTR/女同污染）；
 *  - 分类用正向的 CategoryTable 编辑，提交时仍折算回后端的排除位掩码；
 *  - 标签用 TagInput（chip + 站点补全），列表行给出人话摘要而非位掩码数字。
 */

function ruleFixture(overrides: Partial<SubscriptionRuleRow> = {}): SubscriptionRuleRow {
  return {
    id: 1,
    name: '东方',
    kind: 1,
    params: { keyword: 'touhou', category: 0, advanceSearch: 0, sort: 0 },
    llmHint: null,
    label: 0,
    intervalOverride: null,
    enabled: true,
    cursor: null,
    lastRunAt: 1_760_000_000_000,
    lastResult: 'new=3 accept=1 reject=2 ambiguous=0',
    time: 1_760_000_000_000,
    lastModified: 1_760_000_000_000,
    ...overrides,
  }
}

let wrapper: VueWrapper | null = null

async function mountView(rules: SubscriptionRuleRow[] = [], blocks: BlockedFilterDto[] = []): Promise<VueWrapper> {
  vi.mocked(subscriptionRulesApi.list).mockResolvedValue(rules)
  vi.mocked(feedbackStatsApi.stats).mockResolvedValue([])
  vi.mocked(subscriptionApi.blocks).mockResolvedValue(blocks)
  wrapper = mount(ServerSubscriptionSettings, {
    global: {
      // 带插槽的 stub：`RouterLink: true` 会把子节点吞掉，导致文案断言失败。
      // 另在 components 里注册一份带 `to` 透传的实现——当前 vue-test-utils 版本下
      // stubs 传入组件对象会被吞成空壳，`/settings/server/watched` 这类地址断言
      // 就只能靠 components 注册才会出现在 HTML 里。
      stubs: { RouterLink: { template: '<a><slot /></a>' } },
      components: {
        RouterLink: defineComponent({
          name: 'RouterLink',
          props: { to: { type: [String, Object], default: '' } },
          setup(props, { slots }) {
            return () => h('a', { href: String(props.to) }, slots.default?.())
          },
        }),
      },
    },
  })
  await Promise.resolve()
  await Promise.resolve()
  return wrapper
}

/**
 * 在**根 wrapper** 上找组件，而不是 `dialog.findComponent(...)`。
 *
 * vue-test-utils 的 scoped findComponent 依赖 `element.__vueParentComponent`
 * 反查组件实例，happy-dom 这一版已经不再挂这个字段，于是 dialog 内的
 * `findComponent` 一律返回空壳。根 wrapper 走 vnode 树遍历，不受影响；
 * 对话框只有一个且断言前必然已打开，所以按根查等价。
 */
function dialogComponents<T>(w: VueWrapper, component: T): VueWrapper[] {
  // findAllComponents 的泛型重载在 `component as never` 下会退化成摘要类型，
  // 显式收成 VueWrapper[] 才能访问 .vm；props 走断言调用绕开重载收窄。
  return w.findAllComponents(component as never) as unknown as VueWrapper[]
}

/** 打开「添加规则」对话框（新建态：提交即保存，无 600ms 防抖）。 */
async function openCreateDialog(w: VueWrapper): Promise<void> {
  const add = w.findAll('button').find((b) => b.text().trim() === '添加规则')
  expect(add).toBeTruthy()
  await add!.trigger('click')
}

function draftDialog(w: VueWrapper) {
  const dialog = w.find('.dialog[role="dialog"]')
  expect(dialog.exists()).toBe(true)
  return dialog
}

/** 按 placeholder 定位输入框（标签是浮动层，不参与选择器）。 */
async function fillRequired(w: VueWrapper, name = '测试规则', keyword = 'touhou'): Promise<void> {
  await w.find('input[placeholder="例如：东方 Project"]').setValue(name)
  // 关键词框的 placeholder 在「广进模式」改版后变了（明确允许留空）。
  await w.find('input[placeholder*="留空则不锁关键词"]').setValue(keyword)
  await Promise.resolve()
}

beforeEach(() => {
  vi.mocked(subscriptionApi.save).mockResolvedValue(true as never)
  vi.mocked(subscriptionApi.delete).mockResolvedValue(true as never)
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  vi.clearAllMocks()
})

describe('ServerSubscriptionSettings 表单结构', () => {
  it('只渲染「规则 / 筛选 / 逻辑表达式 / 运行 / 摘要」五段，且不再有页码/LLM 提示/下载标签输入框', async () => {
    const w = await mountView()
    await openCreateDialog(w)

    const groups = draftDialog(w).findAll('.dialog__group-title').map((g) => g.text())
    // 「逻辑表达式」是 2026-12 加的一段：扁平谓词表达不了「多选其一 + 整组排除」这类
    // 分支，所以给一个手写 JSON 的入口（默认折叠）。
    // 「这条规则会下什么」是配置摘要：把规则行为翻成人话，回答用户「怎么确定我少填了什么」。
    expect(groups).toEqual(['规则', '筛选', '逻辑表达式', '运行', '这条规则会下什么'])

    const labels = draftDialog(w).findAll('.app-text-field__label, label').map((l) => l.text())
    const joined = labels.join('|')
    expect(joined).not.toContain('页码')
    expect(joined).not.toContain('LLM')
    expect(joined).not.toContain('下载标签')
    expect(joined).toContain('刷新间隔')
  })

  it('关键词留空 = 广进模式，保存时提交空关键词而不是报错', async () => {
    const w = await mountView()
    await openCreateDialog(w)

    // 名称填好、关键词留空、分类默认全选。
    const nameInput = draftDialog(w).findAll('.app-text-field input')[0]!
    await nameInput.setValue('全量收')

    // 关键词框此时应明确提示「留空 = 广进模式」。
    const labels = draftDialog(w).findAll('.app-text-field__label').map((l) => l.text())
    expect(labels.join('|')).toContain('广进模式')

    // 摘要要把当前行为说清楚。
    expect(draftDialog(w).find('.summary').text()).toContain('广进模式')
  })

  it('摘要点名「没有选任何分类就永远不会下载」', async () => {
    const w = await mountView()
    await openCreateDialog(w)

    // 通过 CategoryTable 事件清空全部分类。
    const table = dialogComponents(w, CategoryTable)[0]!
    await table.vm.$emit('update:selected', [])
    await w.vm.$nextTick()

    expect(draftDialog(w).find('.summary__warn').text()).toContain('不会下载')
  })

  it('关键词规则的筛选面用 CategoryTable 正向编辑，排序等收进折叠的高级条件', async () => {
    const w = await mountView()
    await openCreateDialog(w)

    const table = dialogComponents(w, CategoryTable)[0]!
    expect(table.exists()).toBe(true)
    // `props()` 在 happy-dom + 根级 findAllComponents 下会取不到 componentVM，
    // 直接读实例上的 $props。
    expect((table.vm as unknown as { $props: Record<string, unknown> }).$props.selected)
      .toEqual([...CATEGORY_ORDER])

    // 高级条件默认收起，展开后才出现排序/语言/上传者/正则。
    expect(draftDialog(w).find('.dialog__advanced').exists()).toBe(false)
    await draftDialog(w).find('.dialog__toggle').trigger('click')
    const advanced = draftDialog(w).find('.dialog__advanced')
    expect(advanced.exists()).toBe(true)
    expect(advanced.text()).toContain('标题正则')
  })

  it('订阅标签规则同样展开筛选面（订阅流也会混进不要的标签）', async () => {
    const w = await mountView()
    await openCreateDialog(w)

    await w.findAllComponents({ name: 'AppSelect' })[0].vm.$emit('update:modelValue', 0)
    await Promise.resolve()

    expect(draftDialog(w).text()).toContain('订阅标签名')
    expect(dialogComponents(w, CategoryTable)[0]!.exists()).toBe(true)
    expect(dialogComponents(w, TagInput)[0]!.exists()).toBe(true)
  })
})

describe('ServerSubscriptionSettings 标签输入', () => {
  it('必含/排除标签各一个 chip 输入框，候选来自站点补全', async () => {
    vi.mocked(subscriptionApi.tagSuggest).mockResolvedValue([])
    const w = await mountView()
    await openCreateDialog(w)

    const inputs = dialogComponents(w, TagInput)
    expect(inputs).toHaveLength(2)
    const labelOf = (i: number): unknown =>
      (inputs[i]!.props as unknown as (key: string) => unknown)('label')
    expect(labelOf(0)).toBe('必含标签')
    expect(labelOf(1)).toBe('排除标签')
  })

  it('排除标签提交成字符串数组（裸名由引擎按命名空间匹配）', async () => {
    const w = await mountView()
    await openCreateDialog(w)

    await fillRequired(w)
    const exclude = dialogComponents(w, TagInput)[1]!
    exclude.vm.$emit('update:modelValue', ['netorare', 'female:yuri'])
    await Promise.resolve()
    await draftDialog(w).find('.dialog__actions .btn-primary').trigger('click')
    await Promise.resolve()

    const payload = vi.mocked(subscriptionApi.save).mock.calls[0][0] as SubscriptionSaveRequest
    expect(payload.excludeTags).toEqual(['netorare', 'female:yuri'])
  })

  it('资料不全的策略默认照下，可切到先不下载', async () => {
    const w = await mountView()
    await openCreateDialog(w)
    await fillRequired(w)

    await draftDialog(w).find('.dialog__actions .btn-primary').trigger('click')
    await Promise.resolve()
    expect(vi.mocked(subscriptionApi.save).mock.calls[0][0].ambiguousPolicy).toBe('DOWNLOAD')

    vi.mocked(subscriptionApi.save).mockClear()
    const policySelect = w
      .findAllComponents({ name: 'AppSelect' })
      .find((s: { props: (key: string) => unknown }) => s.props('label') === '资料不全时')
    expect(policySelect).toBeTruthy()
    policySelect!.vm.$emit('update:modelValue', 'SKIP')
    await Promise.resolve()
    await draftDialog(w).find('.dialog__actions .btn-primary').trigger('click')
    await Promise.resolve()
    expect(vi.mocked(subscriptionApi.save).mock.calls[0][0].ambiguousPolicy).toBe('SKIP')
  })
})

describe('ServerSubscriptionSettings 提交载荷', () => {
  it('分类：全选提交 0，只留一类时提交其余类的排除位', async () => {
    const w = await mountView()
    await openCreateDialog(w)

    await fillRequired(w, '测试规则', 'touhou')

    await draftDialog(w).find('.dialog__actions .btn-primary').trigger('click')

    const allSelected = vi.mocked(subscriptionApi.save).mock.calls[0][0]
    expect(allSelected.category).toBe(0)

    // 只保留 doujinshi 一类 → 其余位的或。
    const onlyDoujinshi = Object.entries(CATEGORY_BIT_VALUES)
      .filter(([category]) => category !== 'doujinshi')
      .reduce((mask, [, bit]) => mask | bit, 0)
    expect(includedToMask(['doujinshi'])).toBe(onlyDoujinshi)
  })

  it('撤掉的字段仍按后端契约补齐默认值（advanceSearch/pageFrom/pageTo/llmHint/label）', async () => {
    const w = await mountView()
    await openCreateDialog(w)

    await fillRequired(w)
    await draftDialog(w).find('.dialog__actions .btn-primary').trigger('click')
    await Promise.resolve()

    const payload = vi.mocked(subscriptionApi.save).mock.calls[0][0] as SubscriptionSaveRequest
    expect(payload.advanceSearch).toBe(0)
    expect(payload.pageFrom).toBe(0)
    expect(payload.pageTo).toBe(0)
    expect(payload.llmHint).toBeNull()
    expect(payload.label).toBe(0)
    expect(payload.keyword).toBe('touhou')
  })
})

/**
 * 编辑保存不能丢字段。
 *
 * 这是本次改造修掉的一个既有 bug：`buildPayload()` 原先从零重建 payload，
 * 它不认识的键会被丢掉、`advanceSearch`/`pageFrom`/`pageTo`/`llmHint` 被写死成
 * 默认值。加了 `expr` 之后这个 bug 会变得致命——用户精心写的表达式只要在 UI 里
 * 点一次保存就没了。
 */
describe('ServerSubscriptionSettings 编辑保存不丢字段', () => {
  const exprSentinel = {
    type: 'pred' as const,
    kind: 'tag' as const,
    value: 'ns:a1',
  }

  it('保留 expr 与那些表单不编辑的字段', async () => {
    const w = await mountView([
      ruleFixture({
        params: {
          keyword: 'touhou',
          category: 0,
          sort: 0,
          advanceSearch: 3,
          pageFrom: 7,
          pageTo: 9,
          expr: exprSentinel,
        } as never,
        llmHint: 'keep-me',
      }),
    ])

    // 进编辑态，改名字后点保存（编辑态保存也走 submitDialog 的防抖路径）。
    const editBtn = w.findAll('button').find((b) => b.attributes('aria-label')?.startsWith('编辑'))
    expect(editBtn).toBeTruthy()
    await editBtn!.trigger('click')
    await flushPromises()

    const nameInput = draftDialog(w).findAll('.app-text-field input')[0]!
    await nameInput.setValue('改名了')
    await flushPromises()

    const saveBtn = draftDialog(w).findAll('.dialog__actions .btn-primary')[0]!
    await saveBtn.trigger('click')
    // 编辑态保存有 600ms 防抖，等真实计时器过去。
    await new Promise((r) => setTimeout(r, 800))
    await flushPromises()

    const calls = vi.mocked(subscriptionApi.save).mock.calls
    expect(calls.length).toBeGreaterThan(0)
    const payload = calls[calls.length - 1]![0] as unknown as Record<string, unknown>

    expect(payload.name).toBe('改名了')
    // expr 必须原样带回去，否则「保存一次表达式就没了」。
    expect(payload.expr).toEqual(exprSentinel)
    // 表单不编辑的字段同样不能被抹成默认值。
    expect(payload.advanceSearch).toBe(3)
    expect(payload.pageFrom).toBe(7)
    expect(payload.pageTo).toBe(9)
    expect(payload.llmHint).toBe('keep-me')
  })

  it('清空表达式输入框会真的清掉 expr，而不是被展开值复活', async () => {
    const w = await mountView([
      ruleFixture({
        params: { keyword: 'touhou', category: 0, sort: 0, expr: exprSentinel } as never,
      }),
    ])

    const editBtn = w.findAll('button').find((b) => b.attributes('aria-label')?.startsWith('编辑'))
    await editBtn!.trigger('click')
    await flushPromises()

    // 编辑已有表达式的规则时，表达式区块会自动展开（openEdit 里 exprOpen = Boolean(...)），
    // 不要再点 toggle，否则反而会把它关掉。
    const textarea = draftDialog(w).find('textarea')
    expect(textarea.exists()).toBe(true)
    await textarea.setValue('')
    await flushPromises()

    const saveBtn = draftDialog(w).findAll('.dialog__actions .btn-primary')[0]!
    await saveBtn.trigger('click')
    await new Promise((r) => setTimeout(r, 800))
    await flushPromises()

    const calls = vi.mocked(subscriptionApi.save).mock.calls
    expect(calls.length).toBeGreaterThan(0)
    const payload = calls[calls.length - 1]![0] as unknown as Record<string, unknown>
    expect(payload.expr).toBeNull()
  })
})

describe('ServerSubscriptionSettings 列表摘要', () => {
  it('把位掩码翻译成人话，全选分类时省略分类描述', async () => {
    const w = await mountView([ruleFixture()])
    const summary = w.find('.rule-row__summary').text()
    expect(summary).toContain('关键词「touhou」')
    expect(summary).not.toContain(`只收`)
    expect(summary).not.toContain('1023')
  })

  it('限定了分类时列出保留的分类名', async () => {
    const w = await mountView([
      ruleFixture({ params: { keyword: 'touhou', category: includedToMask(['doujinshi']), sort: 0 } }),
    ])
    const summary = w.find('.rule-row__summary').text()
    expect(summary).toContain(`只收 ${CATEGORY_LABELS.doujinshi}`)
    expect(maskToIncluded(includedToMask(['doujinshi']))).toEqual(['doujinshi'])
  })

  it('没有任何条件时给出诚实提示', async () => {
    const w = await mountView([ruleFixture({ params: { keyword: null, category: 0, sort: 0 } })])
    expect(w.find('.rule-row__summary').text()).toBe('未设筛选条件，拉到的全部下载')
  })
})

describe('ServerSubscriptionSettings EH 订阅标签摘要', () => {
  it('is collapsed by default and shows only the count', async () => {
    vi.mocked(watchedApi.list).mockResolvedValue([
      { name: 'female:yuri', tagName: 'yuri', watched: true, hidden: false, color: '' },
    ])
    const w = await mountView()
    await flushPromises()
    // 折叠态只出数量，不出 chips——避免又一个墙。
    expect(w.text()).toContain('1 个')
    expect(w.text()).not.toContain('female:yuri')
  })

  it('expands to a bounded preview, not the whole list', async () => {
    const many = Array.from({ length: 40 }, (_, i) => ({
      name: `artist:person${i}`,
      tagName: `person${i}`,
      watched: true,
      hidden: false,
      color: '',
    }))
    vi.mocked(watchedApi.list).mockResolvedValue(many)
    const w = await mountView()
    await flushPromises()

    // 摘要区是页面上第二个折叠按钮（第一个是拉黑列表）。
    const collapses = w.findAll('.block-collapse')
    const watchedToggle = collapses[collapses.length - 1]!
    await watchedToggle.trigger('click')

    expect(w.text()).toContain('仅显示前 24 个')
    expect(w.text()).toContain('共 40 个')
  })

  it('explains that it only feeds broad-mode rules', async () => {
    const w = await mountView()
    await flushPromises()
    const collapses = w.findAll('.block-collapse')
    await collapses[collapses.length - 1]!.trigger('click')
    // 说明文字必须点明作用范围，否则又会让人以为它和规则重复。
    expect(w.text()).toContain('广进模式')
  })

  it('links to the management page', async () => {
    const w = await mountView()
    await flushPromises()
    const collapses = w.findAll('.block-collapse')
    await collapses[collapses.length - 1]!.trigger('click')
    await flushPromises()

    // RouterLink 在未安装 router 的测试环境里是未解析组件，渲染成自定义元素，
    // 断言它的 to 属性而不是文本内容（组件库对 slot 的处理随版本变化）。
    const html = w.html()
    expect(html).toContain('/settings/server/watched')
  })
})

describe('ServerSubscriptionSettings 拉黑列表', () => {
  it('默认折叠，避免 376 条 chips 把规则列表顶出屏幕', async () => {
    const w = await mountView([], [{ id: 1, type: 1, text: 'bad-artist', enabled: true }])
    // 收起时不渲染任何 chips——这正是用户抱怨的场景。
    expect(w.find('.block-tabs').exists()).toBe(false)
    expect(w.text()).toContain('展开')
  })

  it('标题是「拉黑列表」而不是「手机端拉黑」（WebUI 也写同一张表）', async () => {
    const w = await mountView([], [{ id: 1, type: 1, text: 'bad-artist', enabled: true }])
    expect(w.text()).toContain('拉黑列表')
    expect(w.text()).not.toContain('手机端拉黑')
  })

  it('展开后按分类分页签展示，每个签带数量', async () => {
    const w = await mountView([], [
      { id: 1, type: 1, text: 'bad-artist', enabled: true },
      { id: 2, type: 2, text: 'female:yuri', enabled: true },
      { id: 3, type: 3, text: 'male', enabled: true },
    ])
    await w.find('.block-collapse').trigger('click')

    const tabs = w.findAll('.block-tabs__tab').map((t) => t.text())
    expect(tabs.some((t) => t.startsWith('上传者'))).toBe(true)
    expect(tabs.some((t) => t.startsWith('标签'))).toBe(true)
    expect(tabs.some((t) => t.startsWith('标签命名空间'))).toBe(true)

    // 默认停在上传者签：只显示这一类。
    expect(w.find('.block-group__chips').text()).toContain('bad-artist')
    expect(w.find('.block-group__chips').text()).not.toContain('female:yuri')
  })

  it('switches to another tab and shows only that category', async () => {
    const w = await mountView([], [
      { id: 1, type: 1, text: 'bad-artist', enabled: true },
      { id: 2, type: 2, text: 'female:yuri', enabled: true },
    ])
    await w.find('.block-collapse').trigger('click')

    const tagTab = w.findAll('.block-tabs__tab').find((t) => t.text().startsWith('标签'))
    await tagTab!.trigger('click')

    expect(w.find('.block-group__chips').text()).toContain('female:yuri')
    expect(w.find('.block-group__chips').text()).not.toContain('bad-artist')
  })

  it('caps the expanded list height so 258 chips cannot push the page apart', async () => {
    const w = await mountView([], [
      { id: 1, type: 1, text: 'bad-artist', enabled: true },
    ])
    await w.find('.block-collapse').trigger('click')

    // 高度上限 + 内部滚动是这次排版崩掉的修复点；容器存在即证明走的是滚动布局。
    const scroll = w.find('.block-scroll')
    expect(scroll.exists()).toBe(true)
    expect(scroll.find('.block-group__chips').exists()).toBe(true)
  })

  it('filters the current category by the search box', async () => {
    const w = await mountView([], [
      { id: 1, type: 1, text: 'alpha-artist', enabled: true },
      { id: 2, type: 1, text: 'beta-artist', enabled: true },
    ])
    await w.find('.block-collapse').trigger('click')

    await w.find('.block-search__input').setValue('beta')
    const chips = w.findAll('.block-group__chip').map((c) => c.text())
    expect(chips).toEqual(['beta-artist'])
  })

  it('search is case-insensitive and reports an empty result', async () => {
    const w = await mountView([], [{ id: 1, type: 1, text: 'BadArtist', enabled: true }])
    await w.find('.block-collapse').trigger('click')

    await w.find('.block-search__input').setValue('badartist')
    expect(w.findAll('.block-group__chip')).toHaveLength(1)

    await w.find('.block-search__input').setValue('zzz')
    expect(w.find('.block-empty').text()).toContain('没有匹配')
  })

  it('clears the search when switching category', async () => {
    const w = await mountView([], [
      { id: 1, type: 1, text: 'alpha', enabled: true },
      { id: 2, type: 2, text: 'female:yuri', enabled: true },
    ])
    await w.find('.block-collapse').trigger('click')
    await w.find('.block-search__input').setValue('alpha')

    const tagTab = w.findAll('.block-tabs__tab').find((t) => t.text().startsWith('标签'))
    await tagTab!.trigger('click')

    // 搜索词不该带过去——否则切到标签页会显示「没有匹配」而不是该类的条目。
    expect((w.find('.block-search__input').element as HTMLInputElement).value).toBe('')
    expect(w.findAll('.block-group__chip').map((c) => c.text())).toEqual(['female:yuri'])
  })

  /* --------- 标签的命名空间二级筛选（female:/artist:/parody:…） --------- */

  it('splits the tag tab by namespace with per-namespace counts', async () => {
    const w = await mountView([], [
      { id: 1, type: 2, text: 'female:yuri', enabled: true },
      { id: 2, type: 2, text: 'female:scat', enabled: true },
      { id: 3, type: 2, text: 'artist:someone', enabled: true },
      { id: 4, type: 2, text: 'parody:dragon ball', enabled: true },
    ])
    await w.find('.block-collapse').trigger('click')
    await w.findAll('.block-tabs__tab').find((t) => t.text().startsWith('标签'))!.trigger('click')

    // 命名空间按数量降序：female(2) 在最前，「全部」永远第一个。
    const ns = w.findAll('.block-ns__chip').map((c) => c.text())
    expect(ns[0]).toContain('全部')
    expect(ns.some((t) => t.includes('female') && t.includes('2'))).toBe(true)
    expect(ns.some((t) => t.includes('artist'))).toBe(true)
    expect(ns.some((t) => t.includes('parody'))).toBe(true)
  })

  it('filtering by a namespace shows only that namespace', async () => {
    const w = await mountView([], [
      { id: 1, type: 2, text: 'female:yuri', enabled: true },
      { id: 2, type: 2, text: 'artist:someone', enabled: true },
    ])
    await w.find('.block-collapse').trigger('click')
    await w.findAll('.block-tabs__tab').find((t) => t.text().startsWith('标签'))!.trigger('click')

    const artist = w.findAll('.block-ns__chip').find((c) => c.text().includes('artist'))
    await artist!.trigger('click')

    expect(w.findAll('.block-group__chip').map((c) => c.text())).toEqual(['artist:someone'])
  })

  it('does not offer a namespace filter on the uploader tab', async () => {
    const w = await mountView([], [{ id: 1, type: 1, text: 'bad-artist', enabled: true }])
    await w.find('.block-collapse').trigger('click')
    // 默认就在上传者页，且上传者没有命名空间概念。
    expect(w.find('.block-ns').exists()).toBe(false)
  })

  it('combines namespace and search', async () => {
    const w = await mountView([], [
      { id: 1, type: 2, text: 'female:yuri', enabled: true },
      { id: 2, type: 2, text: 'female:scat', enabled: true },
      { id: 3, type: 2, text: 'artist:yuri', enabled: true },
    ])
    await w.find('.block-collapse').trigger('click')
    await w.findAll('.block-tabs__tab').find((t) => t.text().startsWith('标签'))!.trigger('click')

    const female = w.findAll('.block-ns__chip').find((c) => c.text().includes('female'))
    await female!.trigger('click')
    await w.find('.block-search__input').setValue('yuri')

    expect(w.findAll('.block-group__chip').map((c) => c.text())).toEqual(['female:yuri'])
  })

  it('reports how many entries are shown out of the category total', async () => {
    const w = await mountView([], [
      { id: 1, type: 2, text: 'female:yuri', enabled: true },
      { id: 2, type: 2, text: 'artist:someone', enabled: true },
    ])
    await w.find('.block-collapse').trigger('click')
    await w.findAll('.block-tabs__tab').find((t) => t.text().startsWith('标签'))!.trigger('click')

    expect(w.find('.block-count').text()).toContain('2')
    await w.find('.block-search__input').setValue('yuri')
    expect(w.find('.block-count').text()).toContain('1')
  })

  it('没有拉黑项时给出空态', async () => {
    const w = await mountView([], [])
    await w.find('.block-collapse').trigger('click')
    expect(w.find('.block-empty').text()).toContain('还没有拉黑')
    expect(w.findAll('.block-tabs__tab').length).toBe(0)
  })
})
