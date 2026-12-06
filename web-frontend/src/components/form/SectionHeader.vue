<template>
  <h2 class="section-header">
    <AppIcon v-if="icon" :name="icon" class="section-header__icon" :size="size" />
    <span>{{ title }}</span>
    <!-- 标题右侧的零散动作（如「更新标签词库」）。 -->
    <span v-if="$slots.trailing" class="section-header__trailing">
      <slot name="trailing" />
    </span>
  </h2>
</template>

<script setup lang="ts">
/**
 * SectionHeader — uppercase primary-colored group heading with an optional
 * leading icon (icon and title share one line — UX-11).
 */
import AppIcon from '@/components/atoms/AppIcon.vue'

withDefaults(
  defineProps<{
    title: string
    /** AppIcon name shown before the title. */
    icon?: string
    /** Icon size in px (default 18). */
    size?: string
  }>(),
  {
    icon: undefined,
    size: '18px',
  },
)
</script>

<style scoped>
.section-header {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 22px 4px 8px;
  padding: 16px var(--keyline-margin, 16px) 4px;
  font-size: clamp(12px, 14px, 16px);
  font-weight: 700;
  letter-spacing: 0.08em;
  text-transform: uppercase;
  color: var(--color-primary-text);
}

.section-header__icon {
  flex-shrink: 0;
}

/* 右侧动作：不参与大写/字距，保持可读。 */
.section-header__trailing {
  margin-left: auto;
  text-transform: none;
  letter-spacing: normal;
  font-weight: 400;
}
</style>
