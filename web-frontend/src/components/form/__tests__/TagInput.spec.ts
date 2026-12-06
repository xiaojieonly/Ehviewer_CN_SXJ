import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import { nextTick } from 'vue'
import TagInput from '../TagInput.vue'
import { subscriptionApi } from '@/api/subscription'

vi.mock('@/api/subscription', () => ({
  subscriptionApi: { tagSuggest: vi.fn() },
}))

/**
 * TagInput 的回归面：补全、键盘流、chip 增删、失败降级。
 *
 * 补全请求走 250ms 去抖，测试用 `vi.useFakeTimers()` 推进；真实计时器在这里
 * 只会让用例互相拖慢。
 */

let wrapper: VueWrapper | null = null

function mountInput(props: Record<string, unknown> = {}) {
  wrapper = mount(TagInput, {
    props: { modelValue: [], ...props },
    attachTo: document.body,
  })
  return wrapper
}

async function type(w: VueWrapper, text: string): Promise<void> {
  await w.find('input').setValue(text)
}

/** 推进去抖并等 promise 链落定。 */
async function settle(): Promise<void> {
  await vi.advanceTimersByTimeAsync(300)
  await nextTick()
}

beforeEach(() => {
  vi.useFakeTimers()
  vi.mocked(subscriptionApi.tagSuggest).mockResolvedValue([])
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  vi.useRealTimers()
  vi.clearAllMocks()
})

describe('TagInput 补全', () => {
  it('输入后带去抖查站点，候选带命名空间展示', async () => {
    vi.mocked(subscriptionApi.tagSuggest).mockResolvedValue([
      { value: 'female:futanari', namespace: 'female', tag: 'futanari', translated: '', key: '1' },
    ])
    const w = mountInput()

    await type(w, 'futa')
    expect(subscriptionApi.tagSuggest).not.toHaveBeenCalled() // 防抖中

    await settle()
    expect(subscriptionApi.tagSuggest).toHaveBeenCalledWith('futa')
    expect(w.findAll('[role="option"]')).toHaveLength(1)
    expect(w.text()).toContain('female:')
    expect(w.text()).toContain('futanari')
  })

  it('点候选落成全称 chip 并清空输入', async () => {
    vi.mocked(subscriptionApi.tagSuggest).mockResolvedValue([
      { value: 'female:futanari', namespace: 'female', tag: 'futanari', translated: '', key: '1' },
    ])
    const w = mountInput()

    await type(w, 'futa')
    await settle()
    await w.find('[role="option"]').trigger('mousedown')

    expect(w.emitted('update:modelValue')?.at(-1)).toEqual([['female:futanari']])
    expect((w.find('input').element as HTMLInputElement).value).toBe('')
    expect(w.findAll('[role="option"]')).toHaveLength(0)
  })

  it('已在两框里选过的候选不再列出', async () => {
    vi.mocked(subscriptionApi.tagSuggest).mockResolvedValue([
      { value: 'netorare', namespace: 'misc', tag: 'netorare', translated: '', key: '1' },
      { value: 'guro', namespace: 'misc', tag: 'guro', translated: '', key: '2' },
    ])
    const w = mountInput({ modelValue: ['netorare'] })

    await type(w, 'n')
    await settle()

    const options = w.findAll('[role="option"]').map((o) => o.text())
    expect(options.some((o) => o.includes('netorare'))).toBe(false)
  })

  it('补全挂了仍可手打回车采纳裸名', async () => {
    vi.mocked(subscriptionApi.tagSuggest).mockResolvedValue([])
    const w = mountInput()

    await type(w, 'netorare')
    await settle()
    await w.find('input').trigger('keydown', { key: 'Enter' })

    expect(w.emitted('update:modelValue')?.at(-1)).toEqual([['netorare']])
  })
})

describe('TagInput 键盘与 chip', () => {
  it('↓ 高亮候选，Enter 选中高亮项', async () => {
    vi.mocked(subscriptionApi.tagSuggest).mockResolvedValue([
      { value: 'female:yuri', namespace: 'female', tag: 'yuri', translated: '', key: '1' },
      { value: 'female:yaoi', namespace: 'female', tag: 'yaoi', translated: '', key: '2' },
    ])
    const w = mountInput()

    await type(w, 'y')
    await settle()
    await w.find('input').trigger('keydown', { key: 'ArrowDown' })
    await w.find('input').trigger('keydown', { key: 'Enter' })

    expect(w.emitted('update:modelValue')?.at(-1)).toEqual([['female:yaoi']])
  })

  it('空输入按 Backspace 删掉最后一个 chip', async () => {
    const w = mountInput({ modelValue: ['a', 'b'] })

    await w.find('input').trigger('keydown', { key: 'Backspace' })

    expect(w.emitted('update:modelValue')?.at(-1)).toEqual([['a']])
  })

  it('点 chip 上的叉移除该 chip', async () => {
    const w = mountInput({ modelValue: ['a', 'b'] })

    await w.findAll('.tag-input__chip-remove')[0].trigger('click')

    expect(w.emitted('update:modelValue')?.at(-1)).toEqual([['b']])
  })

  it('失焦时采纳半截输入', async () => {
    const w = mountInput()

    await type(w, 'guro')
    await w.find('input').trigger('blur')

    expect(w.emitted('update:modelValue')?.at(-1)).toEqual([['guro']])
  })

  it('Esc 收起候选', async () => {
    vi.mocked(subscriptionApi.tagSuggest).mockResolvedValue([
      { value: 'misc:guro', namespace: 'misc', tag: 'guro', translated: '', key: '1' },
    ])
    const w = mountInput()

    await type(w, 'g')
    await settle()
    expect(w.findAll('[role="option"]')).toHaveLength(1)

    await w.find('input').trigger('keydown', { key: 'Escape' })
    expect(w.findAll('[role="option"]')).toHaveLength(0)
  })

  it('重复添加同名 chip 时不重复落值', async () => {
    const w = mountInput({ modelValue: ['guro'] })

    await type(w, 'guro')
    await w.find('input').trigger('keydown', { key: 'Enter' })

    // 已存在 → 不 emit，或 emit 同样的数组。
    const last = w.emitted('update:modelValue')?.at(-1) as [string[]] | undefined
    expect(last ? last[0] : ['guro']).toEqual(['guro'])
  })

  it('候选带中文译名时显示译名', async () => {
    vi.mocked(subscriptionApi.tagSuggest).mockResolvedValue([
      { value: 'female:yuri', namespace: 'female', tag: 'yuri', translated: '百合', key: '1' },
    ])
    const w = mountInput()

    await type(w, '百合')
    await settle()

    expect(w.find('[role="option"]').text()).toContain('百合')
  })

  it('无译名的候选不渲染译名节点', async () => {
    vi.mocked(subscriptionApi.tagSuggest).mockResolvedValue([
      { value: 'female:yuri', namespace: 'female', tag: 'yuri', translated: '', key: '1' },
    ])
    const w = mountInput()

    await type(w, 'yur')
    await settle()

    expect(w.find('.tag-input__option-name').exists()).toBe(false)
  })

  it('中文输入照样发补全请求', async () => {
    // 中文反查是本地词库的能力，前端只需保证不被过滤掉。
    const w = mountInput()

    await type(w, '百合')
    await settle()

    expect(subscriptionApi.tagSuggest).toHaveBeenCalledWith('百合')
  })
})
