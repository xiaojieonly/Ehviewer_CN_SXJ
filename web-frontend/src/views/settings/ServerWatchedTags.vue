<!--
  ServerWatchedTags.vue — 设置面板「EH 订阅标签」页（autoharvest 功能①，plan-2026-11-29 §2.4/§5）。

  EH watched tags = 服务器与 Android 端共用的同一 EH 账号订阅状态
  （经 eh_session 单例 LWW 同步；SiteEngine.getWatchedList/addTag/deleteWatchedTag）。
  服务器订阅规则（SUB_TAG/KEYWORD）把 EH 账号的 watched tags 作为拉取流，
  本页即该共享状态的 WebUI 管理面：

    ① 列表：GET /api/v1/subscription/watched → { tags: WatchedTagDto[] }
       （name/tagName/watched/hidden/color/tagWeight）。
    ② 添加：POST /subscription/watched/add { name, watch?, hidden? }。
    ③ 删除：POST /subscription/watched/delete { name }（确认对话框）。

  ⚠️ 共享语义横幅：本页改动直接影响 Android 订阅页看到的同一份状态
  （用户裁决 2026-12-05：服务器代管 watched tags 是预期行为，无独立开关）。
-->
<template>
  <div class="watched-tags">
    <div class="watched-tags__column">
      <header class="watched-tags__header">
        <h1 class="watched-tags__title">EH 订阅标签</h1>
        <span class="watched-tags__status" role="status">
          {{ tags.length ? `${tags.length} 个标签` : '暂无标签' }}
        </span>
      </header>

      <div class="watched-tags__banner" role="note">
        <AppIcon name="info-dark" size="20px" class="watched-tags__banner-icon" />
        <p class="watched-tags__banner-text">
          此状态与 Android 端共用同一 EH 账号：本页增删会同步影响手机端订阅页看到的 watched tags。
        </p>
      </div>

      <!-- ═══ 标签列表 ═════════════════════════════════════════════════ -->
      <section>
        <SectionHeader title="已订阅标签" />
        <PrefCard>
          <p v-if="tags.length === 0" class="watched-tags__empty">还没有 watched tags，在下方添加</p>
          <div v-for="tag in tags" :key="tag.name" class="tag-row">
            <div class="tag-row__info">
              <div class="tag-row__head">
                <span class="tag-row__name">{{ tag.tagName || tag.name }}</span>
                <span
                  class="tag-row__badge"
                  :class="tag.watched ? 'tag-row__badge--on' : 'tag-row__badge--off'"
                >
                  {{ tag.watched ? '已订阅' : '未订阅' }}
                </span>
                <span v-if="tag.hidden" class="tag-row__badge">隐藏</span>
                <span
                  v-if="tag.color"
                  class="tag-row__color"
                  :style="{ background: tag.color }"
                  :aria-label="`颜色 ${tag.color}`"
                />
              </div>
              <div v-if="tag.name && tag.tagName && tag.name !== tag.tagName" class="tag-row__meta">
                <span>内部名 {{ tag.name }}</span>
              </div>
            </div>
            <div class="tag-row__actions">
              <button
                type="button"
                class="tag-row__btn tag-row__btn--danger"
                :aria-label="`删除 ${tag.tagName || tag.name}`"
                @click="askDelete(tag)"
              >
                <AppIcon name="delete-dark" size="20px" />
              </button>
            </div>
          </div>
        </PrefCard>
      </section>

      <!-- ═══ 添加标签 ═════════════════════════════════════════════════ -->
      <section>
        <SectionHeader title="添加标签" />
        <PrefCard>
          <div class="add-form">
            <div class="add-form__fields">
              <div class="add-form__field">
                <AppTextField
                  v-model="nameDraft"
                  label="标签名"
                  placeholder="例如：fate Grand Order"
                  :maxlength="256"
                  :error-text="nameError"
                  @update:model-value="nameError = ''"
                />
              </div>
            </div>
            <div class="add-form__toggles">
              <label class="add-form__toggle">
                <AppSwitch
                  :model-value="watchDraft"
                  aria-label="加入订阅列表"
                  @update:model-value="(v) => (watchDraft = v)"
                />
                <span class="add-form__toggle-label">加入订阅列表</span>
              </label>
              <label class="add-form__toggle">
                <AppSwitch
                  :model-value="hiddenDraft"
                  aria-label="隐藏标签"
                  @update:model-value="(v) => (hiddenDraft = v)"
                />
                <span class="add-form__toggle-label">隐藏（不显示在订阅页）</span>
              </label>
            </div>
            <div class="add-form__actions">
              <button type="button" class="btn-primary" :disabled="adding" @click="addTag">
                {{ adding ? '添加中…' : '添加' }}
              </button>
            </div>
          </div>
        </PrefCard>
      </section>
    </div>

    <!-- ═══ 删除确认对话框 ════════════════════════════════════════════ -->
    <Transition name="dialog">
      <div v-if="deleteTarget" class="dialog-scrim" @click.self="deleteTarget = null">
        <div class="dialog" role="dialog" aria-modal="true" aria-label="删除确认">
          <h2 class="dialog__title">删除订阅标签</h2>
          <p class="dialog__body">
            确定从 EH 账号移除「{{ deleteTarget.tagName || deleteTarget.name }}」？Android 端同一账号也会立即失去该标签。
          </p>
          <div class="dialog__actions">
            <button type="button" class="btn-text" @click="deleteTarget = null">取消</button>
            <button
              type="button"
              class="btn-primary btn-primary--danger"
              :disabled="deleting"
              @click="confirmDelete"
            >
              {{ deleting ? '删除中…' : '删除' }}
            </button>
          </div>
        </div>
      </div>
    </Transition>

    <!-- Snackbar. -->
    <Transition name="snack">
      <div v-if="snack" class="watched-tags__snackbar" role="status">{{ snack }}</div>
    </Transition>
  </div>
</template>

<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import AppIcon from '@/components/atoms/AppIcon.vue'
import { AppSwitch, AppTextField, PrefCard, SectionHeader } from '@/components/form'
import { watchedApi, type WatchedTagDto } from '@/api/subscriptionRules'

const tags = ref<WatchedTagDto[]>([])
const nameDraft = ref('')
const watchDraft = ref(true)
const hiddenDraft = ref(false)
const nameError = ref('')
const adding = ref(false)

const snack = ref('')
let snackTimer: number | undefined

const deleteTarget = ref<WatchedTagDto | null>(null)
const deleting = ref(false)

function showSnack(message: string): void {
  snack.value = message
  if (snackTimer) window.clearTimeout(snackTimer)
  snackTimer = window.setTimeout(() => {
    snack.value = ''
  }, 2600)
}

async function loadTags(): Promise<void> {
  try {
    tags.value = await watchedApi.list()
  } catch (error) {
    console.error('[ServerWatchedTags] failed to load watched tags', error)
    tags.value = []
  }
}

onMounted(() => {
  void loadTags()
})

onBeforeUnmount(() => {
  if (snackTimer) window.clearTimeout(snackTimer)
})

/* --------------------------------- add ----------------------------------- */

async function addTag(): Promise<void> {
  if (adding.value) return
  const name = nameDraft.value.trim()
  nameError.value = ''
  if (!name) {
    nameError.value = '标签名不能为空'
    return
  }
  if (tags.value.some((t) => t.name === name || t.tagName === name)) {
    nameError.value = '该标签已存在'
    return
  }
  adding.value = true
  try {
    await watchedApi.add(name, watchDraft.value, hiddenDraft.value)
    nameDraft.value = ''
    await loadTags()
    showSnack(`已添加「${name}」`)
  } catch (error) {
    console.error('[ServerWatchedTags] failed to add watched tag', error)
    showSnack('添加失败，请重试')
  } finally {
    adding.value = false
  }
}

/* -------------------------------- delete --------------------------------- */

function askDelete(tag: WatchedTagDto): void {
  deleteTarget.value = tag
}

async function confirmDelete(): Promise<void> {
  const target = deleteTarget.value
  if (!target || deleting.value) return
  deleting.value = true
  try {
    await watchedApi.delete(target.name || target.tagName)
    await loadTags()
    showSnack(`已移除「${target.tagName || target.name}」`)
    deleteTarget.value = null
  } catch (error) {
    console.error('[ServerWatchedTags] failed to delete watched tag', error)
    showSnack('删除失败，请重试')
  } finally {
    deleting.value = false
  }
}
</script>

<style scoped>
/* Scene shell — content column lives inside SettingsLayout. */
.watched-tags {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  background: var(--color-bg);
}

.watched-tags__column {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
}

.watched-tags__header {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 20px var(--keyline-margin) 0;
}

.watched-tags__title {
  margin: 0;
  font-size: clamp(17px, 20px, 24px);
  font-weight: 600;
  letter-spacing: 0.01em;
  color: var(--text-color-primary);
}

.watched-tags__status {
  font-size: var(--text-super-small, 12px);
  color: var(--text-color-secondary);
}

/* Shared-account banner. */
.watched-tags__banner {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  margin: 12px var(--keyline-margin) 0;
  padding: 12px 14px;
  border-radius: var(--card-radius);
  background: color-mix(in srgb, var(--color-accent) 10%, transparent);
  color: var(--text-color-primary);
}

.watched-tags__banner-icon {
  flex: 0 0 auto;
  margin-top: 1px;
  color: var(--color-accent);
}

.watched-tags__banner-text {
  margin: 0;
  font-size: var(--text-small);
  line-height: 1.5;
}

.watched-tags__empty {
  margin: 0;
  padding: 28px var(--keyline-margin, 16px);
  text-align: center;
  font-size: var(--text-small);
  color: var(--text-color-secondary);
}

/* --------------------------------- tag row -------------------------------- */

.tag-row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px var(--keyline-margin, 16px);
  border-bottom: 1px solid var(--color-divider);
}

.tag-row:last-child {
  border-bottom: none;
}

.tag-row__info {
  flex: 1 1 auto;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.tag-row__head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.tag-row__name {
  font-size: clamp(13px, 14px, 16px);
  font-weight: 700;
  color: var(--text-color-primary);
}

.tag-row__badge {
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  border-radius: var(--card-radius);
  font-size: var(--text-super-small, 12px);
  background: var(--color-surface);
  color: var(--text-color-secondary);
}

.tag-row__badge--on {
  background: color-mix(in srgb, var(--color-primary) 14%, transparent);
  color: var(--color-primary-dark);
}

.tag-row__badge--off {
  opacity: 0.6;
}

.tag-row__color {
  width: 12px;
  height: 12px;
  border-radius: 50%;
  border: 1px solid var(--color-divider);
}

.tag-row__meta {
  font-size: var(--text-super-small, 12px);
  color: var(--text-color-secondary);
}

.tag-row__actions {
  flex: 0 0 auto;
  display: flex;
  gap: 2px;
}

.tag-row__btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 36px;
  height: 36px;
  padding: 0;
  border: none;
  border-radius: 50%;
  background: transparent;
  color: var(--drawable-color-secondary);
  cursor: pointer;
  transition: background-color 150ms var(--ease-decelerate-quart);
}

.tag-row__btn:hover {
  background: var(--color-surface);
}

.tag-row__btn--danger {
  color: var(--color-error);
}

/* --------------------------------- add form ------------------------------- */

.add-form {
  display: flex;
  flex-direction: column;
  gap: 14px;
  padding: 16px var(--keyline-margin, 16px);
}

.add-form__fields {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
}

.add-form__field {
  flex: 1 1 220px;
  min-width: 0;
}

.add-form__toggles {
  display: flex;
  flex-wrap: wrap;
  gap: 12px 24px;
}

.add-form__toggle {
  display: flex;
  align-items: center;
  gap: 8px;
  cursor: pointer;
}

.add-form__toggle-label {
  font-size: clamp(13px, 14px, 16px);
  color: var(--text-color-primary);
}

.add-form__actions {
  display: flex;
  justify-content: flex-end;
}

/* --------------------------------- dialog --------------------------------- */

.dialog-scrim {
  position: fixed;
  inset: 0;
  z-index: 200;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: var(--black-overlay);
}

.dialog {
  width: min(480px, 100%);
  padding: 20px 20px 12px;
  border-radius: var(--card-radius);
  background: var(--color-background-floating);
  box-shadow: 0 8px 24px var(--shadow-color);
}

.dialog__title {
  margin: 0 0 12px;
  font-size: clamp(16px, 18px, 22px);
  font-weight: 700;
  color: var(--text-color-primary);
}

.dialog__body {
  margin: 0 0 16px;
  font-size: clamp(13px, 14px, 16px);
  color: var(--text-color-secondary);
  line-height: 1.5;
}

.dialog__actions {
  display: flex;
  justify-content: flex-end;
  gap: 4px;
  margin-top: 16px;
  padding-top: 8px;
  border-top: 1px solid var(--color-divider);
}

/* --------------------------------- buttons -------------------------------- */

.btn-primary {
  padding: 9px 22px;
  border: none;
  border-radius: var(--card-radius);
  background: var(--color-primary);
  color: var(--color-white);
  font-size: clamp(13px, 14px, 16px);
  font-weight: 700;
  letter-spacing: 0.02em;
  cursor: pointer;
  box-shadow: 0 1px 3px var(--shadow-color);
  transition:
    background-color 150ms var(--ease-decelerate-quart),
    transform 120ms var(--ease-decelerate-quart);
}

.btn-primary:hover:not(:disabled) {
  background: var(--color-primary-dark);
}

.btn-primary:active:not(:disabled) {
  transform: scale(0.97);
}

.btn-primary:disabled {
  opacity: 0.5;
  cursor: default;
}

.btn-primary--danger {
  background: var(--color-error);
}

.btn-primary--danger:hover:not(:disabled) {
  background: color-mix(in srgb, var(--color-error) 85%, black);
}

.btn-text {
  padding: 9px 16px;
  border: none;
  border-radius: var(--card-radius);
  background: transparent;
  color: var(--text-color-secondary);
  font-size: clamp(13px, 14px, 16px);
  font-weight: 700;
  cursor: pointer;
  transition: background-color 150ms var(--ease-decelerate-quart);
}

.btn-text:hover {
  background: var(--color-surface);
}

/* --------------------------------- snackbar -------------------------------- */

.watched-tags__snackbar {
  position: fixed;
  left: 50%;
  bottom: calc(24px + var(--safe-area-bottom));
  translate: -50% 0;
  z-index: 300;
  max-width: min(480px, calc(100vw - 32px));
  padding: 12px 20px;
  border-radius: var(--card-radius);
  background: var(--gallery-slider-background);
  color: var(--color-white);
  font-size: clamp(13px, 14px, 16px);
  box-shadow: 0 4px 12px var(--shadow-color);
}

/* --------------------------------- transitions ---------------------------- */

.dialog-enter-active,
.dialog-leave-active {
  transition: opacity var(--duration-scene-opacity) var(--ease-decelerate-quart);
}

.dialog-enter-active .dialog,
.dialog-leave-active .dialog {
  transition:
    transform var(--duration-scene-translate) var(--ease-decelerate-quint),
    opacity var(--duration-scene-opacity) var(--ease-decelerate-quart);
}

.dialog-enter-from,
.dialog-leave-to {
  opacity: 0;
}

.dialog-enter-from .dialog,
.dialog-leave-to .dialog {
  transform: translateY(12px) scale(0.98);
  opacity: 0;
}

.snack-enter-active,
.snack-leave-active {
  transition:
    opacity var(--duration-scene-opacity) var(--ease-decelerate-quart),
    translate var(--duration-scene-translate) var(--ease-decelerate-quint);
}

.snack-enter-from,
.snack-leave-to {
  opacity: 0;
  translate: -50% 12px;
}

@media (prefers-reduced-motion: reduce) {
  .dialog-enter-active,
  .dialog-leave-active,
  .dialog-enter-active .dialog,
  .dialog-leave-active .dialog,
  .snack-enter-active,
  .snack-leave-active {
    transition: none;
  }
}
</style>
