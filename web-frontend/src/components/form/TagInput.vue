<!--
  TagInput.vue — 命名空间感知的标签 chip 输入（订阅规则的必含/排除标签用）。

  为什么要专门做一个组件而不是「逗号分隔的文本框」：站点标签是带命名空间的
  （`female:yuri`、`misc:netorare`），用户只知道裸名。裸文本框于是变成两条
  死路——写 `yuri` 不确定能不能匹配上，写全称又记不住命名空间。这里把补全
  接上后端（本地标签词库里查，查不到再走站点 tagsuggest），候选直接带命名
  空间色点展示，选中即落成 chip。

  本地词库还带中文译名，所以**打中文也能找**（`百合` → `female:yuri`），候选
  行右侧把译名淡出显示供确认——用户脑子里多数是中文，这是站点 API 给不了的。

  提交形态仍是字符串数组（后端 SubscriptionRuleParams.includeTags/excludeTags
  就是 `List<String>`），chip 的值对带命名空间的候选取全称 `female:yuri`；用户
  手打的裸名原样保留——规则引擎两种写法都认（`matchesTag`），裸名按「任一命名
  空间命中即算」。所以补全挂了、站点挂了，手打依然可用。

  键盘：↑/↓ 在候选里移动，Enter 选中高亮项（无高亮则采纳当前输入），
  Backspace 在空输入时删掉最后一个 chip，Esc 收起候选。
-->
<template>
  <div class="tag-input">
    <span v-if="label" class="tag-input__label">{{ label }}</span>

    <div class="tag-input__box" :class="{ 'tag-input__box--focus': focused }">
      <span v-for="(chip, index) in modelValue" :key="`${chip}:${index}`" class="tag-input__chip">
        <span v-if="namespaceOf(chip)" class="tag-input__chip-dot" :style="dotStyle(namespaceOf(chip)!)" aria-hidden="true" />
        <span class="tag-input__chip-text">{{ chip }}</span>
        <button
          type="button"
          class="tag-input__chip-remove"
          :aria-label="`移除 ${chip}`"
          @click="removeAt(index)"
        >
          <AppIcon name="close-dark" size="12px" />
        </button>
      </span>

      <input
        ref="inputRef"
        v-model="text"
        type="text"
        class="tag-input__field"
        :placeholder="modelValue.length === 0 ? placeholder : ''"
        :aria-label="label || placeholder"
        role="combobox"
        aria-autocomplete="list"
        :aria-expanded="open && suggestions.length > 0"
        :aria-controls="listId"
        @input="onInput"
        @keydown="onKeydown"
        @focus="onFocus"
        @blur="onBlur"
      />
    </div>

    <!-- 候选列表。 -->
    <ul v-if="open && suggestions.length > 0" :id="listId" class="tag-input__list" role="listbox">
      <li v-for="(suggestion, index) in suggestions" :key="suggestion.key" role="none">
        <button
          type="button"
          role="option"
          :aria-selected="index === highlighted"
          class="tag-input__option"
          :class="{ 'tag-input__option--active': index === highlighted }"
          @mousedown.prevent="pick(suggestion)"
          @mouseenter="highlighted = index"
        >
          <span class="tag-input__option-dot" :style="dotStyle(suggestion.namespace)" aria-hidden="true" />
          <span class="tag-input__option-ns">{{ suggestion.namespace }}:</span>
          <span class="tag-input__option-tag">{{ suggestion.tag }}</span>
          <span v-if="suggestion.translated" class="tag-input__option-name">{{ suggestion.translated }}</span>
        </button>
      </li>
    </ul>

    <p v-if="hint" class="tag-input__hint">{{ hint }}</p>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import AppIcon from '@/components/atoms/AppIcon.vue'
import { subscriptionApi, type TagSuggestion } from '@/api/subscription'

const props = withDefaults(
  defineProps<{
    /** 已选标签（裸名或 `namespace:tag`）。 */
    modelValue: string[]
    /** 输入框上方标签文字。 */
    label?: string
    placeholder?: string
    /** 输入框下方说明文字。 */
    hint?: string
    /** 已存在的其它标签（含另一个输入框的），候选里会打标不重复添加。 */
    takenTags?: string[]
  }>(),
  { label: '', placeholder: '输入英文标签名或中文，如 yuri / 百合', hint: '', takenTags: () => [] },
)

const emit = defineEmits<{
  'update:modelValue': [value: string[]]
}>()

const text = ref('')
const open = ref(false)
const focused = ref(false)
const highlighted = ref(0)
const suggestions = ref<TagSuggestion[]>([])
const inputRef = ref<HTMLInputElement | null>(null)

/** 同一页面会放两个 TagInput（必含/排除），列表 id 必须各不相同。 */
const listId = `tag-input-list-${Math.random().toString(36).slice(2, 8)}`

/** 去抖句柄与「最后一次请求」序号（慢响应不覆盖新结果）。 */
let debounceTimer: number | undefined
let requestSeq = 0

/**
 * 输入变化 → 带防抖查补全。
 *
 * 空输入不发请求（后端也回空）。250ms 与站点自己给搜索框用的节奏一致：
 * 再短会在快速连打时打出请求风暴，再长会有黏滞感。
 */
function onInput(): void {
  highlighted.value = 0
  if (debounceTimer) window.clearTimeout(debounceTimer)
  const needle = text.value.trim()
  if (!needle) {
    suggestions.value = []
    open.value = false
    return
  }
  debounceTimer = window.setTimeout(() => {
    void fetchSuggestions(needle)
  }, 250)
}

async function fetchSuggestions(needle: string): Promise<void> {
  const seq = ++requestSeq
  const found = await subscriptionApi.tagSuggest(needle)
  if (seq !== requestSeq) return // 已有更新的请求在飞
  // 已在两个框里选过的标签不再出现：重复选中通常是无意的。
  const taken = new Set([...props.modelValue, ...props.takenTags])
  suggestions.value = found.filter((s) => !taken.has(s.value))
  open.value = suggestions.value.length > 0
}

function pick(suggestion: TagSuggestion): void {
  addValue(suggestion.value)
  text.value = ''
  suggestions.value = []
  open.value = false
  requestSeq++ // 让在飞的响应作废
  inputRef.value?.focus()
}

/** 手打回车 / 失焦：采纳当前输入（裸名或全称都原样收）。 */
function commitText(): void {
  const value = text.value.trim()
  if (!value) return
  addValue(value)
  text.value = ''
  suggestions.value = []
  open.value = false
}

function addValue(value: string): void {
  if (!value || props.modelValue.includes(value)) return
  emit('update:modelValue', [...props.modelValue, value])
}

function removeAt(index: number): void {
  emit('update:modelValue', props.modelValue.filter((_, i) => i !== index))
}

function onKeydown(event: KeyboardEvent): void {
  if (event.key === 'ArrowDown' && suggestions.value.length > 0) {
    event.preventDefault()
    open.value = true
    highlighted.value = (highlighted.value + 1) % suggestions.value.length
    return
  }
  if (event.key === 'ArrowUp' && suggestions.value.length > 0) {
    event.preventDefault()
    highlighted.value = (highlighted.value - 1 + suggestions.value.length) % suggestions.value.length
    return
  }
  if (event.key === 'Enter') {
    event.preventDefault()
    const target = suggestions.value[highlighted.value]
    if (open.value && target) pick(target)
    else commitText()
    return
  }
  if (event.key === 'Backspace' && !text.value && props.modelValue.length > 0) {
    event.preventDefault()
    removeAt(props.modelValue.length - 1)
    return
  }
  if (event.key === 'Escape') {
    open.value = false
  }
}

function onFocus(): void {
  focused.value = true
  if (suggestions.value.length > 0) open.value = true
}

/** 失焦即采纳半截输入——用户点保存时不该丢掉刚打的字。 */
function onBlur(): void {
  focused.value = false
  open.value = false
  commitText()
}

function namespaceOf(value: string): string | null {
  const colon = value.indexOf(':')
  return colon > 0 ? value.slice(0, colon) : null
}

/** 命名空间色点（与 TagChip 同一套 `--color-cat-*` 冻结调色板）。 */
function dotStyle(namespace: string): Record<string, string> {
  return { background: NAMESPACE_COLORS[namespace] ?? 'var(--text-color-secondary)' }
}

const NAMESPACE_COLORS: Record<string, string> = {
  female: 'var(--color-cat-female, #e91e63)',
  male: 'var(--color-cat-male, #3f51b5)',
  mixed: 'var(--color-cat-mixed, #9c27b0)',
  artist: 'var(--color-cat-artist, #ff9800)',
  group: 'var(--color-cat-group, #795548)',
  parody: 'var(--color-cat-parody, #4caf50)',
  character: 'var(--color-cat-character, #00bcd4)',
  language: 'var(--color-cat-language, #607d8b)',
  misc: 'var(--color-text-secondary, #9e9e9e)',
}

// 外部清空（打开新建对话框）时把半截输入也清掉，避免串味。
watch(
  () => props.modelValue,
  (next) => {
    if (next.length === 0) {
      suggestions.value = []
      open.value = false
    }
  },
)

const isOpen = computed(() => open.value && suggestions.value.length > 0)
defineExpose({ isOpen })
</script>

<style scoped>
.tag-input {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
}

.tag-input__label {
  font-size: var(--text-small, 13px);
  font-weight: 600;
  color: var(--text-color-secondary);
}

.tag-input__box {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  min-height: 40px;
  padding: 6px 8px;
  border: 1px solid var(--divider-color);
  border-radius: var(--card-radius);
  background: var(--color-surface);
}

.tag-input__box--focus {
  border-color: var(--color-primary);
}

.tag-input__chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 4px 2px 8px;
  border-radius: 999px;
  background: var(--color-surface-variant, rgba(127, 127, 127, 0.14));
  font-size: var(--text-super-small, 12px);
  color: var(--text-color-primary);
}

.tag-input__chip-dot,
.tag-input__option-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex: 0 0 auto;
}

.tag-input__chip-remove {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  padding: 0;
  border: 0;
  border-radius: 50%;
  background: transparent;
  color: var(--text-color-secondary);
  cursor: pointer;
}

.tag-input__chip-remove:hover {
  background: var(--divider-color);
}

.tag-input__field {
  flex: 1 1 120px;
  min-width: 80px;
  border: 0;
  outline: none;
  background: transparent;
  color: var(--text-color-primary);
  font-size: var(--text-small, 13px);
  line-height: 20px;
}

.tag-input__list {
  margin: 0;
  padding: 4px;
  list-style: none;
  border: 1px solid var(--divider-color);
  border-radius: var(--card-radius);
  background: var(--color-surface-elevated, var(--color-surface));
  max-height: 224px;
  overflow-y: auto;
}

.tag-input__option {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding: 6px 8px;
  border: 0;
  border-radius: var(--card-radius);
  background: transparent;
  color: var(--text-color-primary);
  font-size: var(--text-small, 13px);
  text-align: left;
  cursor: pointer;
}

.tag-input__option--active {
  background: var(--color-surface-variant, rgba(127, 127, 127, 0.14));
}

.tag-input__option-ns {
  color: var(--text-color-secondary);
}

/* 中文译名靠右淡出：主要线索仍是英文标签，译名只帮确认。 */
.tag-input__option-name {
  margin-left: auto;
  padding-left: 8px;
  color: var(--text-color-secondary);
  font-size: var(--text-super-small, 12px);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.tag-input__hint {
  margin: 0;
  font-size: var(--text-super-small, 12px);
  color: var(--text-color-secondary);
}
</style>
