import { describe, expect, it, vi, beforeEach } from 'vitest'
import type { CandidateDto, CandidateListResponse } from '@/api/subscription'

vi.mock('@/api/client', () => ({
  default: { get: vi.fn(), post: vi.fn(), put: vi.fn(), delete: vi.fn() },
}))

import client from '@/api/client'
import { triageApi } from '@/api/triage'

const mockedGet = vi.mocked(client.get)
const mockedPost = vi.mocked(client.post)

function candidateFixture(overrides: Partial<CandidateDto> = {}): CandidateDto {
  return {
    gid: 123,
    token: 'tok-1',
    title: 'Some Title',
    titleJpn: null,
    thumb: 'https://eh/assets/123/cover.jpg',
    simpleTags: ['full color'],
    category: 1,
    rating: 4.5,
    pages: 24,
    source: 'llm',
    verdict: 'PENDING',
    confidence: 0.72,
    rationale: 'matches tags',
    model: 'gpt-x',
    costTokens: 640,
    createdAt: 1_000,
    actedOn: null,
    ...overrides,
  }
}

beforeEach(() => {
  mockedGet.mockReset()
  mockedPost.mockReset()
})

describe('triageApi.inbox — state 与分页参数（契约 §triage/inbox）', () => {
  it('defaults to state=all with offset 0 / limit 100', async () => {
    const page: CandidateListResponse = { success: true, data: [], total: 0 }
    mockedGet.mockResolvedValue({ data: page })

    await expect(triageApi.inbox()).resolves.toEqual(page)
    expect(mockedGet).toHaveBeenCalledWith('/triage/inbox', {
      params: { state: 'all', offset: 0, limit: 100 },
    })
  })

  it('passes the skip verdict lane through verbatim', async () => {
    mockedGet.mockResolvedValue({ data: { success: true, data: [], total: 0 } })
    await triageApi.inbox('skip', 40, 20)
    expect(mockedGet).toHaveBeenCalledWith('/triage/inbox', {
      params: { state: 'skip', offset: 40, limit: 20 },
    })
  })

  it('returns the envelope untouched so callers can read total', async () => {
    const page: CandidateListResponse = { success: true, data: [candidateFixture()], total: 7 }
    mockedGet.mockResolvedValue({ data: page })
    const res = await triageApi.inbox('accepted')
    expect(res.total).toBe(7)
    expect(res.data).toHaveLength(1)
  })
})

describe('triageApi.decide — 人工改判（契约 §triage/decide/{gid}）', () => {
  it('posts the gid path and accepts/returns the re-judged row', async () => {
    const updated = candidateFixture({ source: 'manual', verdict: 'ACCEPT', confidence: 1, actedOn: null })
    mockedPost.mockResolvedValue({ data: updated })

    await expect(triageApi.decide(123, { verdict: 'accept' })).resolves.toBe(updated)
    expect(mockedPost).toHaveBeenCalledWith('/triage/decide/123', { verdict: 'accept' })
  })

  it('carries an optional reason inside the body', async () => {
    mockedPost.mockResolvedValue({ data: candidateFixture({ source: 'manual', verdict: 'REJECT' }) })
    await triageApi.decide(123, { verdict: 'reject', reason: 'wrong artist' })
    expect(mockedPost).toHaveBeenCalledWith('/triage/decide/123', {
      verdict: 'reject',
      reason: 'wrong artist',
    })
  })
})

describe('triageApi.run / test', () => {
  it('run posts to /triage/run and returns the 202 job id', async () => {
    mockedPost.mockResolvedValue({ data: { jobId: 'job-9' } })
    await expect(triageApi.run()).resolves.toEqual({ jobId: 'job-9' })
    expect(mockedPost).toHaveBeenCalledWith('/triage/run')
  })

  it('test posts to /triage/test and resolves the probe body', async () => {
    mockedPost.mockResolvedValue({ data: { success: false, latencyMs: 12, error: '401' } })
    await expect(triageApi.test()).resolves.toEqual({ success: false, latencyMs: 12, error: '401' })
    expect(mockedPost).toHaveBeenCalledWith('/triage/test')
  })
})
