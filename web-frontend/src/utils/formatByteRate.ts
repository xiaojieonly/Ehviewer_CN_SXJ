/**
 * Byte-rate formatting for transfer speeds.
 *
 * The WebSocket contract fixes `DownloadProgress.speed` in **bytes/second**
 * (contracts/websocket-protocol.md §3.1), so the download row reports a real
 * throughput figure instead of pages per second — page size varies by an
 * order of magnitude, making pages/s meaningless as a speed.
 *
 * Uses binary units (KiB steps at 1024) but the conventional short labels
 * (KB/MB) users expect in a download manager.
 */

const UNITS = ['B', 'KB', 'MB', 'GB', 'TB'] as const

/**
 * Formats a bytes/second value as a human-readable rate.
 *
 * @param bytesPerSecond Rate in bytes/second; non-finite or <= 0 yields ''.
 * @returns e.g. `512 B/s`, `1.4 MB/s`; empty string when there is no rate.
 */
export function formatByteRate(bytesPerSecond: number): string {
  if (!Number.isFinite(bytesPerSecond) || bytesPerSecond <= 0) return ''

  let value = bytesPerSecond
  let unit = 0
  while (value >= 1024 && unit < UNITS.length - 1) {
    value /= 1024
    unit += 1
  }

  // Bytes are integral; scaled units read better with one decimal under 10
  // (1.4 MB/s) and no decimal above it (128 KB/s).
  const text = unit === 0 ? Math.round(value).toString() : value >= 10 ? value.toFixed(0) : value.toFixed(1)

  return `${text} ${UNITS[unit]}/s`
}
