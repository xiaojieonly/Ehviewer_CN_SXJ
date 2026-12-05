import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ServerMetadataSettings from '../settings/ServerMetadataSettings.vue'
import { settingsApi, type Settings } from '@/api/settings'
import { metadataApi, type MetadataRepairStats, type MetadataStatus } from '@/api/metadata'
import { jobsApi, type Job } from '@/api/jobs'
import { AppSelect, AppSwitch, PrefRow, SectionHeader } from '@/components/form'

vi.mock('@/api/settings', () => ({
  settingsApi: { get: vi.fn(), update: vi.fn() },
}))

vi.mock('@/api/metadata', () => ({
  metadataApi: { getStatus: vi.fn(), preview: vi.fn(), repair: vi.fn() },
}))

vi.mock('@/api/jobs', () => ({
  jobsApi: { getJob: vi.fn() },
}))

function settingsWithMetadata(overrides: Partial<NonNullable<Settings['metadata']>> = {}): Settings {
  return {
    download: {
      path: '/data',
      downloadDelay: 1000,
      downloadTimeout: 30000,
      maxConcurrentGalleries: 2,
      maxConcurrentImages: 8,
    },
    cache: { path: '/cache', sizeMb: 5120 },
    smb: { enabled: false },
    security: { requireAuth: false, sessionTimeout: 86400 },
    processing: {
      enabled: false,
      defaultType: 'UPSCALE_2X',
      outputFormat: 'png',
      outputQuality: 90,
      entrypointUrl: 'http://<server-host>:9800',
      entrypointTokenSet: false,
      automationEnabled: false,
      periodicEnabled: false,
      periodicIntervalMinutes: 60,
    },
    proxy: { enabled: false, type: 'http', host: '', port: 0, username: '', password: '' },
    metadata: { enabled: false, intervalMinutes: 10080, lookbackDays: 7, commentRefreshDays: 7, ...overrides },
  }
}

function statusFixture(overrides: Partial<MetadataStatus> = {}): MetadataStatus {
  return {
    enabled: false,
    intervalMinutes: 10080,
    lookbackDays: 7,
    lastScan: null,
    lastResult: '',
    downloadCandidates: 0,
    historyCandidates: 0,
    commentRefreshDays: 7,
    commentCandidates: 0,
    ...overrides,
  }
}

function statsFixture(overrides: Partial<MetadataRepairStats> = {}): MetadataRepairStats {
  return {
    rowsExamined: 20,
    rowsChanged: 9,
    fields: { titleJpn: 9 },
    missingToken: 1,
    notFound: 0,
    keyRejected: 0,
    requests: 1,
    blocked: false,
    dryRun: true,
    ...overrides,
  }
}

function jobFixture(overrides: Partial<Job> = {}): Job {
  return {
    jobId: 'job-metadata1',
    type: 'METADATA_REPAIR',
    state: 'RUNNING',
    stage: '下载库',
    percent: 42,
    processed: 42,
    total: 100,
    startedAt: Date.now(),
    completedAt: null,
    error: null,
    result: null,
    ...overrides,
  }
}

describe('ServerMetadataSettings (元数据巡检)', () => {
  let wrapper: VueWrapper

  beforeEach(() => {
    vi.mocked(settingsApi.get).mockResolvedValue(settingsWithMetadata())
    vi.mocked(settingsApi.update).mockResolvedValue(true)
    vi.mocked(metadataApi.getStatus).mockResolvedValue(
      statusFixture({ downloadCandidates: 12, historyCandidates: 3 }),
    )
    vi.mocked(metadataApi.preview).mockResolvedValue(statsFixture())
    vi.mocked(metadataApi.repair).mockResolvedValue({
      jobId: 'job-metadata1',
      state: 'PENDING',
    })
    vi.mocked(jobsApi.getJob).mockResolvedValue(jobFixture())
  })

  afterEach(() => {
    wrapper?.unmount()
    vi.useRealTimers()
    vi.clearAllMocks()
  })

  /** 全部用例在 fake timers 下挂载：600ms 防抖与 1200ms 轮询都由假时钟驱动。 */
  async function mountView() {
    vi.useFakeTimers()
    wrapper = mount(ServerMetadataSettings)
    await vi.advanceTimersByTimeAsync(0)
    return wrapper
  }

  it('renders three sections, live counters and MD selects', async () => {
    const w = await mountView()

    expect(w.findAllComponents(SectionHeader).map((h) => h.props('title'))).toEqual([
      '巡检',
      '现状',
      '立即巡检',
    ])
    expect(w.findAllComponents(PrefRow).map((r) => r.props('title'))).toEqual([
      '定期巡检',
      '间隔',
      '回看窗口',
      '评论重抓窗口',
      '待补条目',
      '待重抓评论',
      '上一轮',
      '第一段：抽样预览',
    ])
    expect(w.find('select').exists()).toBe(false)
    expect(w.find('.switch').exists()).toBe(false)

    // 候选量来自 getStatus，而不是本地推算。
    expect(w.text()).toContain('12 / 3')
    expect(w.text()).toContain('从未执行')

    const select = w.findComponent(AppSelect)
    expect(select.props('options').map((o) => o.value)).toContain('1440')
    expect(select.text()).toContain('7 天')
  })

  it('toggles the periodic switch and persists the metadata段', async () => {
    const w = await mountView()
    const sw = w.findComponent(AppSwitch)
    expect(sw.attributes('aria-checked')).toBe('false')

    await sw.trigger('click')
    expect(sw.attributes('aria-checked')).toBe('true')
    await vi.advanceTimersByTimeAsync(700)

    expect(settingsApi.update).toHaveBeenCalledWith({
      metadata: { enabled: true, intervalMinutes: 10080, lookbackDays: 7, commentRefreshDays: 7 },
    })
  })

  it('persists a changed interval in minutes', async () => {
    const w = await mountView()
    w.findComponent(AppSelect).vm.$emit('update:modelValue', String(24 * 60))
    await vi.advanceTimersByTimeAsync(700)

    expect(settingsApi.update).toHaveBeenCalledWith(
      expect.objectContaining({ metadata: expect.objectContaining({ intervalMinutes: 1440 }) }),
    )
  })

  it('clamps the lookback window to 0..365 and persists it', async () => {
    const w = await mountView()

    await w.find('input[aria-label="回看窗口（天）"]').setValue('999')
    await w.find('input[aria-label="回看窗口（天）"]').trigger('change')
    await vi.advanceTimersByTimeAsync(700)

    expect(settingsApi.update).toHaveBeenCalledWith(
      expect.objectContaining({ metadata: expect.objectContaining({ lookbackDays: 365 }) }),
    )
    expect(w.find<HTMLInputElement>('input[aria-label="回看窗口（天）"]').element.value).toBe('365')
  })

  it('persists a changed comment re-capture window', async () => {
    const w = await mountView()

    await w.find('input[aria-label="评论重抓窗口（天）"]').setValue('3')
    await w.find('input[aria-label="评论重抓窗口（天）"]').trigger('change')
    await vi.advanceTimersByTimeAsync(700)

    expect(settingsApi.update).toHaveBeenCalledWith(
      expect.objectContaining({ metadata: expect.objectContaining({ commentRefreshDays: 3 }) }),
    )
  })

  it('clamps the comment window to 1..365', async () => {
    const w = await mountView()

    await w.find('input[aria-label="评论重抓窗口（天）"]').setValue('9999')
    await w.find('input[aria-label="评论重抓窗口（天）"]').trigger('change')
    await vi.advanceTimersByTimeAsync(700)

    expect(settingsApi.update).toHaveBeenCalledWith(
      expect.objectContaining({ metadata: expect.objectContaining({ commentRefreshDays: 365 }) }),
    )
    expect(w.find<HTMLInputElement>('input[aria-label="评论重抓窗口（天）"]').element.value).toBe('365')
  })

  it('previews dry-run first, then submits and polls the real repair job', async () => {
    const w = await mountView()

    // 所有按钮里第一个是「预演（dry-run）」。
    const previewButton = w.findAll('button').find((b) => b.text().includes('预演'))!
    await previewButton.trigger('click')
    await vi.advanceTimersByTimeAsync(0)

    expect(metadataApi.preview).toHaveBeenCalledWith('all', 7)
    expect(w.text()).toContain('可补 9 条')
    expect(w.text()).toContain('titleJpn 9')

    // 预览出现后才有确认按钮（两段式）。
    expect(w.text()).toContain('确认应用')
    expect(metadataApi.repair).not.toHaveBeenCalled()

    vi.mocked(jobsApi.getJob)
      .mockResolvedValueOnce(jobFixture({ percent: 88, stage: '历史库' }))
      .mockResolvedValueOnce(
        jobFixture({
          state: 'COMPLETED',
          percent: 100,
          result: statsFixture({ dryRun: false, rowsChanged: 41, requests: 3 }),
        }),
      )

    const applyButton = w.findAll('button').find((b) => b.text().includes('确认应用'))!
    await applyButton.trigger('click')
    await vi.advanceTimersByTimeAsync(0)

    expect(metadataApi.repair).toHaveBeenCalledWith({ scope: 'all', sinceDays: 7 })

    // 首次轮询立即发生：进度按任务 stage/percent 呈现。
    expect(w.text()).toContain('历史库 · 88%')

    await vi.advanceTimersByTimeAsync(1300)
    expect(w.text()).toContain('完成：查 20 条，补 41 条，请求 3 次')
    // 完成后再拉一次状态刷新计数。
    expect(metadataApi.getStatus).toHaveBeenCalledTimes(2)
  })

  it('reports a preview failure through the snackbar without clearing the form', async () => {
    const w = await mountView()
    vi.mocked(metadataApi.preview).mockRejectedValue(new Error('boom'))

    const previewButton = w.findAll('button').find((b) => b.text().includes('预演'))!
    await previewButton.trigger('click')
    await vi.advanceTimersByTimeAsync(0)

    expect(w.text()).toContain('预演失败')
    expect(w.text()).not.toContain('确认应用')
  })

  it('surfaces the 409 when another repair job is already running', async () => {
    const w = await mountView()
    vi.mocked(metadataApi.preview).mockResolvedValue(statsFixture())
    vi.mocked(metadataApi.repair).mockRejectedValue(new Error('409'))

    const previewButton = w.findAll('button').find((b) => b.text().includes('预演'))!
    await previewButton.trigger('click')
    await vi.advanceTimersByTimeAsync(0)

    await w.findAll('button').find((b) => b.text().includes('确认应用'))!.trigger('click')
    await vi.advanceTimersByTimeAsync(0)

    expect(w.text()).toContain('已有一个巡检任务在跑')
    expect(jobsApi.getJob).not.toHaveBeenCalled()
  })
})
