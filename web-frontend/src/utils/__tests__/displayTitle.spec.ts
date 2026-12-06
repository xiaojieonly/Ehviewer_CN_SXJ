import { describe, it, expect, afterEach } from 'vitest'
import { suitableTitle, displayTitle, otherTitle } from '../displayTitle'
import { setPrivacyMaskEnabled } from '../privacyMask'
import type { GeneralPreferences } from '@/api/preferences'

/** 偏好片段（只有 showJpnTitle 有意义，其余按键可选）。 */
function prefs(general: Record<string, unknown>): GeneralPreferences {
  return general as unknown as GeneralPreferences
}

describe('suitableTitle / displayTitle（Android SiteUtils.getSuitableTitle 对齐）', () => {
  afterEach(() => setPrivacyMaskEnabled(false))

  const pair = { title: 'English Title', titleJpn: '日本語タイトル' }

  it('prefers the original title when showJpnTitle is off', () => {
    expect(suitableTitle(pair, prefs({ showJpnTitle: false }))).toBe('English Title')
  })

  it('prefers the japanese title when showJpnTitle is on', () => {
    expect(suitableTitle(pair, prefs({ showJpnTitle: true }))).toBe('日本語タイトル')
  })

  it('falls back to the original when the japanese title is empty (showJpnTitle on)', () => {
    expect(suitableTitle({ title: 'Only English', titleJpn: '' }, prefs({ showJpnTitle: true }))).toBe(
      'Only English',
    )
    expect(suitableTitle({ title: 'Only English', titleJpn: null }, prefs({ showJpnTitle: true }))).toBe(
      'Only English',
    )
  })

  it('falls back to the japanese title when the original is empty (showJpnTitle off)', () => {
    expect(suitableTitle({ title: '', titleJpn: '日本語だけ' }, prefs({ showJpnTitle: false }))).toBe(
      '日本語だけ',
    )
  })

  it('uses the caller fallback when both titles are empty', () => {
    expect(suitableTitle({ title: '', titleJpn: '' }, prefs({ showJpnTitle: true }), '#7')).toBe('#7')
    expect(suitableTitle({}, undefined, 'Untitled')).toBe('Untitled')
  })

  it('treats missing prefs (not loaded) like showJpnTitle=false — no title flip after load', () => {
    expect(suitableTitle(pair, undefined)).toBe('English Title')
    expect(suitableTitle(pair, prefs({}))).toBe('English Title')
  })

  it('masks before anything else (privacy red line wins over the preference)', () => {
    setPrivacyMaskEnabled(true)
    expect(displayTitle(pair, 42, prefs({ showJpnTitle: true }))).toBe('#42')
    expect(displayTitle(pair, 42, prefs({ showJpnTitle: false }))).toBe('#42')
  })

  it('displayTitle applies the preference when masking is off', () => {
    expect(displayTitle(pair, 42, prefs({ showJpnTitle: true }))).toBe('日本語タイトル')
    expect(displayTitle(pair, 42, prefs({ showJpnTitle: false }))).toBe('English Title')
  })
})

describe('otherTitle（副题 = 主标题之外的另一条标题）', () => {
  afterEach(() => setPrivacyMaskEnabled(false))

  it('gives the japanese title as subtitle while the main title is the original', () => {
    expect(otherTitle({ title: 'English', titleJpn: '日本語' }, prefs({ showJpnTitle: false }))).toBe(
      '日本語',
    )
  })

  it('gives the original title as subtitle once the main title switched to japanese', () => {
    // 副题不隐藏而是换边——两条标题都保留，且不与主标题重复。
    expect(otherTitle({ title: 'English', titleJpn: '日本語' }, prefs({ showJpnTitle: true }))).toBe(
      'English',
    )
  })

  it('gives the japanese title as subtitle while prefs are still loading', () => {
    expect(otherTitle({ title: 'English', titleJpn: '日本語' }, undefined)).toBe('日本語')
  })

  it('hides the subtitle when either title is missing (nothing to complement)', () => {
    expect(otherTitle({ title: '', titleJpn: '日本語' }, prefs({ showJpnTitle: false }))).toBe(null)
    expect(otherTitle({ title: 'English', titleJpn: '' }, prefs({ showJpnTitle: true }))).toBe(null)
    expect(otherTitle({}, undefined)).toBe(null)
  })

  it('hides the subtitle under privacy masking', () => {
    setPrivacyMaskEnabled(true)
    expect(otherTitle({ title: 'English', titleJpn: '日本語' }, prefs({ showJpnTitle: false }))).toBe(null)
  })
})
