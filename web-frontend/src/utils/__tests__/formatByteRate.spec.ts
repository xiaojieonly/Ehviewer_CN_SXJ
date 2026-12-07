import { describe, expect, it } from 'vitest'
import { formatByteRate } from '../formatByteRate'

/**
 * 下载速率展示单位：契约固定为 bytes/second
 * (contracts/websocket-protocol.md §3.1)。页/秒不是速度单位——页大小
 * 在不同画廊间能差一个数量级。
 */
describe('formatByteRate', () => {
  it('formats sub-KB rates as whole bytes', () => {
    expect(formatByteRate(512)).toBe('512 B/s')
    expect(formatByteRate(1)).toBe('1 B/s')
  })

  it('scales to KB/MB/GB with one decimal under 10', () => {
    expect(formatByteRate(4096)).toBe('4.0 KB/s')
    expect(formatByteRate(1536)).toBe('1.5 KB/s')
    expect(formatByteRate(1_468_006)).toBe('1.4 MB/s')
    expect(formatByteRate(1024 ** 3)).toBe('1.0 GB/s')
  })

  it('drops the decimal at or above 10 units (no jitter)', () => {
    expect(formatByteRate(128 * 1024)).toBe('128 KB/s')
    expect(formatByteRate(20 * 1024 ** 2)).toBe('20 MB/s')
  })

  it('returns empty for missing or invalid rates', () => {
    expect(formatByteRate(0)).toBe('')
    expect(formatByteRate(-1)).toBe('')
    expect(formatByteRate(Number.NaN)).toBe('')
    expect(formatByteRate(Number.POSITIVE_INFINITY)).toBe('')
  })
})
