/**
 * 行/详情标题的「日文优先」选择（对齐 Android `SiteUtils.getSuitableTitle`，
 * 2026-12-06 用户报告修复）。
 *
 * 语义（照搬 App 基准 app/src/main/java/com/hippo/anotherviewer/client/SiteUtils.kt:143-151）：
 * - 打码开启 → `#<gid>`（隐私红线先于一切偏好）；
 * - `general.showJpnTitle === true` → 日文标题（空则退回原名，含全空的情形）；
 * - 否则 → 原名（空则退回日文）。
 *
 * 与 `isJpnSubtitleVisible` 的分工：那个函数只决定「副题是否显示」，本函数
 * 决定「主标题用哪个」——两者同为 showJpnTitle 的两面，缺任何一面都会出现
 * 「开关打开但主标题仍是英文」（用户报告的症状）。
 *
 * prefs 未加载（undefined）时按 false 处理（同 `isJpnSubtitleVisible` 的严格
 * `=== true`）：主标题的兜底是原名，未加载就切日文会让整列标题在加载后跳变。
 */
import type { GeneralPreferences } from '@/api/preferences'
import { privacyMaskEnabled, maskedTitle } from '@/utils/privacyMask'

/** 标题候选（两列都可空；顺序无关，全空时返回 fallback）。 */
export interface TitlePair {
  title?: string | null
  titleJpn?: string | null
}

/**
 * 选标题本体（不做打码，供需要自行拼装 `#gid` 形态的调用方复用）。
 * 全空 → `fallback`（调用方给的占位：`#gid` / `Untitled` / ``）。
 */
export function suitableTitle(
  target: TitlePair,
  general: GeneralPreferences | undefined,
  fallback = '',
): string {
  const title = target.title ?? ''
  const titleJpn = target.titleJpn ?? ''
  if (general?.showJpnTitle === true) return titleJpn || title || fallback
  return title || titleJpn || fallback
}

/**
 * 展示用标题：先按偏好选标题，再过 `maskedTitle`（打码 → `#<gid>`）。
 * 调用方不再自己拼 `title || titleJpn || fallback`。
 */
export function displayTitle(
  target: TitlePair,
  gid: number,
  general: GeneralPreferences | undefined,
  fallback = '',
): string {
  return maskedTitle(suitableTitle(target, general, fallback), gid)
}

/**
 * 副题：承载「另一条标题」（主标题之外的互补标题；无则 null）。
 *
 * 主标题随 `showJpnTitle` 换边，副题就换到另一边——日文优先时副题给原文，
 * 否则给日文。这样两条标题都还在，且不与主标题重复。
 *
 * 打码开启时关掉（副题也算隐私内容）；prefs 未加载时主标题按原文走，副题
 * 即日文，与加载完成后的 off 态一致，无闪失。
 */
export function otherTitle(target: TitlePair, general: GeneralPreferences | undefined): string | null {
  if (privacyMaskEnabled.value) return null
  const title = target.title ?? ''
  const titleJpn = target.titleJpn ?? ''
  if (!title || !titleJpn) return null
  return suitableTitle(target, general) === titleJpn ? title : titleJpn
}
