import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import BlockedCleanupView from '../BlockedCleanupView.vue'
import { subscriptionApi } from '@/api/subscription'

const { pushMock } = vi.hoisted(() => ({ pushMock: vi.fn() }))

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: pushMock }),
}))

vi.mock('@/api/subscription', () => ({
  subscriptionApi: {
    pendingCleanup: vi.fn(async () => []),
    applyCleanup: vi.fn(async () => ({ cancelled: 0, deleted: 0, uploaders: 0 })),
  },
}))

/**
 * 拉黑清理管理页。
 *
 * 存在理由：清理是破坏性操作，必须逐条看到作品再勾选——不能只凭上传者名字
 * 就处置。所以这个页面的核心断言是「每个条目都可见」，而不是计数聚合。
 */
function group(overrides: Record<string, unknown> = {}) {
  return {
    uploader: 'bad-artist',
    total: 2,
    downloading: 1,
    finished: 1,
    downloads: [
      { id: 1, gid: 1001, title: 'Gallery A', state: 2, time: 2_000, done: 3, total: 10 },
      { id: 2, gid: 1002, title: 'Gallery B', state: 3, time: 1_000, done: 5, total: 5 },
    ],
    ...overrides,
  }
}

let wrapper: VueWrapper | undefined

async function mountView(): Promise<VueWrapper> {
  setActivePinia(createPinia())
  wrapper = mount(BlockedCleanupView, { attachTo: document.body })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([])
  vi.mocked(subscriptionApi.applyCleanup).mockResolvedValue({
    cancelled: 0,
    deleted: 0,
    uploaders: 0,
  })
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
  document.body.innerHTML = ''
  vi.clearAllMocks()
})

describe('BlockedCleanupView', () => {
  it('shows an empty state when nothing needs cleaning', async () => {
    const w = await mountView()
    expect(w.text()).toContain('没有需要清理的下载')
    expect(w.findAll('.cleanup-row')).toHaveLength(0)
  })

  it('lists every download as its own row, not just the uploader name', async () => {
    vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([group()])
    const w = await mountView()

    const rows = w.findAll('.cleanup-row')
    expect(rows).toHaveLength(2)
    // 逐条可见：标题 + 页数 + 状态，用户据此判断要不要留。
    expect(rows[0]!.text()).toContain('Gallery A')
    expect(rows[1]!.text()).toContain('Gallery B')
    expect(w.text()).toContain('3/10 页')
    expect(w.text()).toContain('已完成')
    expect(w.text()).toContain('下载中')
  })

  it('sorts newest first', async () => {
    vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([group()])
    const w = await mountView()
    const rows = w.findAll('.cleanup-row')
    // time 2000 的 A 应排在 1000 的 B 前面。
    expect(rows[0]!.text()).toContain('Gallery A')
  })

  it('starts with nothing selected so no accidental destructive action is possible', async () => {
    vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([group()])
    const w = await mountView()

    const apply = w.find('.cleanup-view__apply')
    expect(apply.attributes('disabled')).toBeDefined()
    expect(w.find('.cleanup-view__summary').text()).toContain('已选 0')
  })

  it('selects rows individually and reports the exact split', async () => {
    vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([group()])
    const w = await mountView()

    const boxes = w.findAll('.cleanup-row__select input')
    await boxes[1]!.setValue(true) // Gallery B（已完成）
    expect(w.find('.cleanup-view__summary').text()).toContain('已选 1')
    expect(w.find('.cleanup-view__summary').text()).toContain('删除 1')

    await boxes[0]!.setValue(true) // Gallery A（下载中）
    expect(w.find('.cleanup-view__summary').text()).toContain('已选 2')
    expect(w.find('.cleanup-view__summary').text()).toContain('停止 1')
    expect(w.find('.cleanup-view__summary').text()).toContain('删除 1')
  })

  it('select-all toggles every row', async () => {
    vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([group()])
    const w = await mountView()

    await w.find('.cleanup-view__check-all input').setValue(true)
    expect(w.find('.cleanup-view__summary').text()).toContain('已选 2')

    await w.find('.cleanup-view__check-all input').setValue(false)
    expect(w.find('.cleanup-view__summary').text()).toContain('已选 0')
  })

  it('asks for confirmation and submits only the selected ids', async () => {
    vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([group()])
    vi.mocked(subscriptionApi.applyCleanup).mockResolvedValue({
      cancelled: 0,
      deleted: 1,
      uploaders: 1,
    })
    const w = await mountView()

    // 只勾选 Gallery B。
    await w.findAll('.cleanup-row__select input')[1]!.setValue(true)
    await w.find('.cleanup-view__apply').trigger('click')
    await flushPromises()

    // 确认框给出精确条数，而不是模糊的「全部」。
    const dialog = document.querySelector('.dialog')
    expect(dialog).not.toBeNull()
    expect(dialog!.textContent).toContain('1')

    const confirm = document.querySelector('.dialog__btn--danger') as HTMLButtonElement
    confirm.click()
    await flushPromises()

    // 只提交被勾选的那一条，绝不按上传者整组处置。
    expect(subscriptionApi.applyCleanup).toHaveBeenCalledWith({ downloadIds: [2] })
  })

  it('keeps the selection and the dialog open when the request fails', async () => {
    vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([group()])
    vi.mocked(subscriptionApi.applyCleanup).mockResolvedValue(null)
    const w = await mountView()

    await w.find('.cleanup-view__check-all input').setValue(true)
    await w.find('.cleanup-view__apply').trigger('click')
    await flushPromises()

    const confirm = document.querySelector('.dialog__btn--danger') as HTMLButtonElement
    confirm.click()
    await flushPromises()

    // 失败：不能清空选择、不能假装成功。
    expect(document.querySelector('.dialog')).not.toBeNull()
    expect(w.find('.cleanup-view__summary').text()).toContain('已选 2')
  })

  it('reloads the list after a successful cleanup', async () => {
    vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([group()])
    vi.mocked(subscriptionApi.applyCleanup).mockResolvedValue({
      cancelled: 1,
      deleted: 1,
      uploaders: 1,
    })
    const w = await mountView()
    expect(w.findAll('.cleanup-row')).toHaveLength(2)

    vi.mocked(subscriptionApi.pendingCleanup).mockResolvedValue([])
    await w.find('.cleanup-view__check-all input').setValue(true)
    await w.find('.cleanup-view__apply').trigger('click')
    await flushPromises()

    const confirm = document.querySelector('.dialog__btn--danger') as HTMLButtonElement
    confirm.click()
    await flushPromises()

    expect(w.findAll('.cleanup-row')).toHaveLength(0)
    expect(w.text()).toContain('没有需要清理的下载')
  })

  it('explains that only post-baseline downloads appear', async () => {
    const w = await mountView()
    // 用户明确要求「历史数据不管」，页面必须把这条讲清楚。
    expect(w.text()).toContain('在清理功能启用之后')
  })
})
