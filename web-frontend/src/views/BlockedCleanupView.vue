<template>
  <div class="cleanup-view">
    <header class="cleanup-view__header">
      <h1 class="cleanup-view__title">拉黑清理</h1>
      <p class="cleanup-view__hint">
        这些是你已拉黑的上传者名下、<strong>在清理功能启用之后</strong>新增的下载。
        逐条确认后处置：进行中的会停止（文件留在磁盘），已完成/失败的会移入回收站，
        7 天内可恢复。
      </p>
    </header>

    <div v-if="loading" class="cleanup-view__state">加载中…</div>

    <div v-else-if="rows.length === 0" class="cleanup-view__state">
      没有需要清理的下载。拉黑上传者后，此后新增的作品才会出现在这里。
    </div>

    <template v-else>
      <!-- 操作条 -->
      <div class="cleanup-view__bar">
        <label class="cleanup-view__check-all">
          <input
            type="checkbox"
            :checked="allSelected"
            :indeterminate.prop="someSelected && !allSelected"
            @change="toggleAll"
          />
          全选
        </label>
        <span class="cleanup-view__summary">
          已选 {{ selected.size }} / {{ rows.length }} 项
          <template v-if="selectedIds.length">
            （停止 {{ selectedDownloading }}，删除 {{ selectedFinished }}）
          </template>
        </span>
        <button
          type="button"
          class="cleanup-view__apply"
          :disabled="selected.size === 0 || busy"
          @click="confirmOpen = true"
        >
          {{ busy ? '处理中…' : '处置所选' }}
        </button>
      </div>

      <!-- 逐条列表：展示作品本身（标题/页数/加入时间），不允许只凭上传者名处置 -->
      <ul class="cleanup-view__list">
        <li v-for="row in rows" :key="row.id" class="cleanup-row">
          <label class="cleanup-row__select">
            <input
              type="checkbox"
              :checked="selected.has(row.id)"
              :aria-label="`选择 ${row.title ?? row.gid}`"
              @change="toggle(row.id)"
            />
          </label>

          <div class="cleanup-row__body">
            <div class="cleanup-row__title" :title="row.title ?? ''">
              {{ row.title || `gid ${row.gid}` }}
            </div>
            <div class="cleanup-row__meta">
              <span class="cleanup-row__uploader">{{ row.uploader }}</span>
              <span class="cleanup-row__sep">·</span>
              <span :class="['cleanup-row__state', `cleanup-row__state--${stateKey(row.state)}`]">
                {{ stateLabel(row.state) }}
              </span>
              <template v-if="(row.total ?? 0) > 0">
                <span class="cleanup-row__sep">·</span>
                <span>{{ row.done ?? 0 }}/{{ row.total }} 页</span>
              </template>
              <template v-if="row.time">
                <span class="cleanup-row__sep">·</span>
                <span>{{ formatTime(row.time) }}</span>
              </template>
            </div>
          </div>

          <a
            class="cleanup-row__open"
            :href="`/gallery/${row.gid}`"
            target="_blank"
            rel="noopener"
            title="在新标签打开详情"
          >
            详情
          </a>
        </li>
      </ul>
    </template>

    <!-- 确认：给出精确条数，不用模糊的「全部」 -->
    <Teleport to="body">
      <div v-if="confirmOpen" class="dialog-scrim" @click.self="confirmOpen = false">
        <div
          class="dialog"
          role="alertdialog"
          aria-modal="true"
          aria-labelledby="cleanup-confirm-title"
        >
          <h3 id="cleanup-confirm-title" class="dialog__title">确认处置</h3>
          <p class="dialog__message">
            将处置已选中的 <strong>{{ selected.size }}</strong> 项：
            停止 {{ selectedDownloading }} 个进行中的任务，删除 {{ selectedFinished }} 个已完成的条目。
          </p>
          <p class="dialog__hint">
            删除会移入回收站（7 天内可恢复）；停止只中断下载，已下载的页保留在磁盘。
          </p>
          <div class="dialog__actions">
            <button type="button" class="dialog__btn" :disabled="busy" @click="confirmOpen = false">
              取消
            </button>
            <button
              type="button"
              class="dialog__btn dialog__btn--danger"
              :disabled="busy"
              @click="applySelected"
            >
              {{ busy ? '处理中…' : '确认处置' }}
            </button>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>

<script setup lang="ts">
/**
 * BlockedUploaderCleanupView — 拉黑上传者后的清理管理页。
 *
 * 为什么是独立页面而不是确认弹窗：清理是破坏性操作，用户明确要求「不能只凭
 * 上传者名字就清理」，必须逐条看到作品（标题、页数、加入时间）再勾选。弹窗里
 * 只能塞下名字和计数，无法完成这个判断。
 *
 * 数据来自 `pendingCleanup()`：服务端已按**基线水位**过滤，只包含清理功能启用
 * 之后新增的下载——历史存量（功能上线前下的）永远不会出现在这里。
 */
import { computed, onMounted, ref } from 'vue'
import { subscriptionApi, type BlockedUploaderGroup } from '@/api/subscription'

interface CleanupRow {
  id: number
  gid: number
  title: string | null
  state: number
  time?: number
  done?: number
  total?: number
  uploader: string
}

const loading = ref(true)
const busy = ref(false)
const rows = ref<CleanupRow[]>([])
const selected = ref(new Set<number>())
const confirmOpen = ref(false)
const message = ref('')

/** 拉平分组：页面按「条目」呈现，上传者降为每行的次要信息。 */
function flatten(groups: BlockedUploaderGroup[]): CleanupRow[] {
  const out: CleanupRow[] = []
  for (const group of groups) {
    for (const d of group.downloads) {
      out.push({
        id: d.id,
        gid: d.gid,
        title: d.title,
        state: d.state,
        time: d.time,
        done: d.done,
        total: d.total,
        uploader: group.uploader,
      })
    }
  }
  // 新加入的排在前面：清理时通常先看最近下的。
  return out.sort((a, b) => (b.time ?? 0) - (a.time ?? 0))
}

async function load(): Promise<void> {
  loading.value = true
  try {
    rows.value = flatten(await subscriptionApi.pendingCleanup())
    // 清掉已经不存在的选中项（处置后重载）。
    const alive = new Set(rows.value.map((r) => r.id))
    selected.value = new Set([...selected.value].filter((id) => alive.has(id)))
  } finally {
    loading.value = false
  }
}

const allSelected = computed(
  () => rows.value.length > 0 && selected.value.size === rows.value.length,
)
const someSelected = computed(() => selected.value.size > 0)

const selectedIds = computed(() => [...selected.value])
const selectedDownloading = computed(
  () => rows.value.filter((r) => selected.value.has(r.id) && isInFlight(r.state)).length,
)
const selectedFinished = computed(
  () => rows.value.filter((r) => selected.value.has(r.id) && !isInFlight(r.state)).length,
)

function isInFlight(state: number): boolean {
  return state === 1 || state === 2
}

function toggle(id: number): void {
  const next = new Set(selected.value)
  if (next.has(id)) next.delete(id)
  else next.add(id)
  selected.value = next
}

function toggleAll(event: Event): void {
  const checked = (event.target as HTMLInputElement).checked
  selected.value = checked ? new Set(rows.value.map((r) => r.id)) : new Set()
}

function stateLabel(state: number): string {
  switch (state) {
    case 0:
      return '空闲'
    case 1:
      return '排队中'
    case 2:
      return '下载中'
    case 3:
      return '已完成'
    default:
      return '失败'
  }
}

function stateKey(state: number): string {
  switch (state) {
    case 1:
      return 'wait'
    case 2:
      return 'download'
    case 3:
      return 'finish'
    case 4:
      return 'failed'
    default:
      return 'idle'
  }
}

function formatTime(ms: number): string {
  const d = new Date(ms)
  if (Number.isNaN(d.getTime())) return ''
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`
}

/** 逐条提交：服务端会再校验每一行（仍被拉黑、仍在基线后、仍可处置）。 */
async function applySelected(): Promise<void> {
  if (busy.value || selected.value.size === 0) return
  busy.value = true
  const targets = selectedIds.value
  try {
    const result = await subscriptionApi.applyCleanup({ downloadIds: targets })
    if (!result) {
      // 失败不关弹窗、不清选择：用户需要知道没成功并能重试。
      message.value = '处置失败，请重试'
      return
    }
    message.value = `已处理 ${result.cancelled + result.deleted} 项（停止 ${result.cancelled}，删除 ${result.deleted}）`
    confirmOpen.value = false
    selected.value = new Set()
    await load()
  } finally {
    busy.value = false
  }
}

onMounted(() => void load())
</script>

<style scoped>
.cleanup-view {
  padding: var(--safe-area-top) var(--keyline-margin) var(--spacing);
  background: var(--color-bg);
  min-height: 100vh;
}

.cleanup-view__header {
  padding: var(--spacing) 0;
}

.cleanup-view__title {
  margin: 0 0 8px;
  font-size: var(--text-large);
  font-weight: 500;
  color: var(--text-color-primary);
}

.cleanup-view__hint {
  margin: 0;
  font-size: var(--text-super-small);
  line-height: 1.6;
  color: var(--text-color-secondary);
}

.cleanup-view__state {
  padding: 32px 0;
  text-align: center;
  font-size: var(--text-small);
  color: var(--text-color-secondary);
}

.cleanup-view__bar {
  position: sticky;
  top: 0;
  z-index: 2;
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 8px 0;
  background: var(--color-bg);
  border-bottom: 1px solid var(--color-divider);
}

.cleanup-view__check-all {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: var(--text-super-small);
  color: var(--text-color-primary);
  cursor: pointer;
}

.cleanup-view__summary {
  flex: 1;
  min-width: 0;
  font-size: var(--text-super-small);
  color: var(--text-color-secondary);
  font-variant-numeric: tabular-nums;
}

.cleanup-view__apply {
  flex-shrink: 0;
  padding: 6px 14px;
  border: none;
  border-radius: 16px;
  background: var(--color-red-500);
  color: #fff;
  font-size: var(--text-super-small);
  font-weight: 500;
  cursor: pointer;
}

.cleanup-view__apply:disabled {
  opacity: 0.4;
  cursor: default;
}

.cleanup-view__list {
  margin: 0;
  padding: 0;
  list-style: none;
}

.cleanup-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 0;
  border-bottom: 1px solid var(--color-divider);
}

.cleanup-row__select {
  display: flex;
  align-items: center;
  flex-shrink: 0;
}

.cleanup-row__body {
  flex: 1;
  min-width: 0;
}

.cleanup-row__title {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--text-small);
  color: var(--text-color-primary);
}

.cleanup-row__meta {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px;
  margin-top: 2px;
  font-size: var(--text-super-small);
  color: var(--text-color-secondary);
}

.cleanup-row__uploader {
  font-weight: 500;
}

.cleanup-row__sep {
  opacity: 0.5;
}

.cleanup-row__state--wait {
  color: var(--grey-500);
}

.cleanup-row__state--download {
  color: var(--color-accent);
}

.cleanup-row__state--finish {
  color: var(--color-cat-game-cg);
}

.cleanup-row__state--failed {
  color: var(--color-red-500);
}

.cleanup-row__open {
  flex-shrink: 0;
  font-size: var(--text-super-small);
  color: var(--color-accent);
  text-decoration: none;
}

.dialog-scrim {
  position: fixed;
  inset: 0;
  z-index: 1200;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: var(--keyline-margin);
  background: var(--black-overlay);
}

.dialog {
  width: 100%;
  max-width: 380px;
  padding: 20px var(--keyline-margin) var(--spacing);
  border-radius: var(--card-radius);
  background: var(--color-background-floating);
  box-shadow: 0 6px 24px var(--shadow-color);
}

.dialog__title {
  margin: 0 0 var(--spacing);
  font-size: var(--text-medium);
  font-weight: 600;
  color: var(--text-color-primary);
}

.dialog__message {
  margin: 0 0 12px;
  font-size: var(--text-small);
  line-height: 1.5;
  color: var(--text-color-secondary);
}

.dialog__hint {
  margin: 0 0 16px;
  font-size: var(--text-super-small);
  line-height: 1.5;
  color: var(--text-color-secondary);
}

.dialog__actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.dialog__btn {
  padding: 8px 16px;
  border: none;
  border-radius: 8px;
  background: transparent;
  color: var(--color-accent);
  font-size: var(--text-small);
  font-weight: 500;
  cursor: pointer;
}

.dialog__btn:disabled {
  opacity: 0.5;
  cursor: default;
}

.dialog__btn--danger {
  color: var(--color-red-500);
}
</style>
