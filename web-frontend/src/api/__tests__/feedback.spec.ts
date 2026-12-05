import { describe, expect, it, vi, beforeEach } from 'vitest'
import type { FeedbackStatsResponse, RuleFeedbackStatsDto } from '@/api/feedback'

vi.mock('@/api/client', () => ({
  default: { get: vi.fn(), post: vi.fn(), put: vi.fn(), delete: vi.fn() },
}))

import client from '@/api/client'
import { feedbackApi } from '@/api/feedback'

const mockedGet = vi.mocked(client.get)

function statsFixture(overrides: Partial<RuleFeedbackStatsDto> = {}): RuleFeedbackStatsDto {
  return {
    ruleId: 4,
    ruleName: 'coming soon',
    acceptCount: 9,
    actedOnCount: 3,
    ignoredCount: 6,
    conversionRate: 0.333,
    ...overrides,
  }
}

beforeEach(() => {
  mockedGet.mockReset()
})

describe('feedbackApi.stats — 规则转化统计（契约 §feedback/stats）', () => {
  it('unwraps the stats array from the envelope', async () => {
    const body: FeedbackStatsResponse = { stats: [statsFixture()] }
    mockedGet.mockResolvedValue({ data: body })

    await expect(feedbackApi.stats()).resolves.toEqual(body.stats)
    expect(mockedGet).toHaveBeenCalledWith('/feedback/stats')
  })

  it('answers an empty list when the envelope omits stats', async () => {
    mockedGet.mockResolvedValue({ data: {} })
    await expect(feedbackApi.stats()).resolves.toEqual([])
  })

  it('keeps conversionRate and the disjoint counts intact', async () => {
    mockedGet.mockResolvedValue({ data: { stats: [statsFixture({ ruleId: 8, conversionRate: 0 })] } })
    const [row] = await feedbackApi.stats()
    expect(row.ruleId).toBe(8)
    expect(row.conversionRate).toBe(0)
    expect(row.actedOnCount + row.ignoredCount).toBeLessThanOrEqual(row.acceptCount)
  })
})
