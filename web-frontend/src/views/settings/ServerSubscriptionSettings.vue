<!--
  ServerSubscriptionSettings.vue — 设置面板「订阅规则」页（autoharvest 功能①，plan-2026-11-29 §5）。

  订阅规则 = 服务器周期拉取 EH 流（订阅标签/关键词/排行榜）→ 规则引擎布尔分流
  → 命中的作品**直接进下载目录**（2026-12 起收件箱不再是必经中转）。本页：

    ① 规则列表：name/kind/enabled/lastRunAt/lastResult + 转化率徽标
       （GET /feedback/stats，RuleFeedbackStatsDto.conversionRate），
       外加一行 `describeRule()` 人话摘要——后端 params 是位掩码和英文字段名，
       列表里必须翻译过来才能读懂。
    ② 添加/编辑规则对话框：分「规则 / 筛选 / 运行」三组，宽屏双列、窄屏单列；
       SUB_TAG 只要标签名，KEYWORD 只要关键词，其余字段所有类型共有——订阅标签
       流同样会混进不要的东西（「只要中文、不要 NTR」就是拿它筛的）。筛选面里
       分类复用搜索页的 CategoryTable（正向"要哪些"，提交时才折算回后端的排除
       位掩码），标签用 TagInput（空格/逗号分隔，带站点补全，裸名对任意命名空间
       生效），排序/语言/上传者/正则收进「高级条件」折叠区。
       **页码起点/终点、LLM 甄别提示、下载标签三项不在表单里**：页码是死参数
       （advanceSearch 恒 0 时 ListUrlBuilder 根本不发 f_spf/f_spt），llmHint 尚无
       消费方，label 固定 0（标签机制整体留给下载页）。
    ③ 删除：确认对话框 → POST /subscription/delete/{id}（后端墓碑化，幂等）。
    ④ 立即刷新：POST /subscription/run/{id} → 202 {jobId} →
       useWebSocket subscribeJob(jobId) 跟踪 SUBSCRIPTION_REFRESH 进度
       （stage/percent/processed/total），完成/失败后刷新列表。

  数据层：规则 CRUD 走姊妹 api/subscription.ts（subscriptionApi）；
  列表信封漂移（{success,data} vs {rules,total}）与 params 双形态由
  api/subscriptionRules.ts 的宽容读取归一化（subscriptionRulesApi.list）。
  后端 save 请求体是字段平铺（keyword/category/minRating/...），本页的
  表单状态按后端 SubscriptionSaveRequest 字段集构造，不传 params 字符串。
-->
<template>
  <div class="sub-rules">
    <div class="sub-rules__column">
      <header class="sub-rules__header">
        <h1 class="sub-rules__title">订阅规则</h1>
        <span class="sub-rules__status" role="status">
          {{ rules.length ? `${enabledCount}/${rules.length} 启用` : '暂无规则' }}
        </span>
        <RouterLink class="sub-rules__link" to="/subscription-inbox">候选记录</RouterLink>
      </header>

      <p class="sub-rules__desc">
        服务器周期拉取 EH 流，命中的作品直接进下载目录，不再经过收件箱中转。watched tags 与 Android 端共用同一 EH 账号（见「EH 订阅标签」页）。
      </p>

      <!-- ═══ 规则列表 ═════════════════════════════════════════════════ -->
      <section>
        <SectionHeader title="规则列表">
          <template #trailing>
            <button
              type="button"
              class="sub-rules__dict"
              :disabled="dictRefreshing"
              :title="'标签补全用的本地词库，来自 EhTagTranslation，每 24 小时自动更新'"
              @click="refreshTagDictionary"
            >
              <AppIcon name="refresh-dark" size="16px" />
              <span>{{ dictRefreshing ? '更新中…' : '更新标签词库' }}</span>
            </button>
          </template>
        </SectionHeader>
        <PrefCard>
          <p v-if="rules.length === 0" class="sub-rules__empty">还没有订阅规则，点击下方按钮添加</p>
          <div v-for="rule in rules" :key="rule.id" class="rule-row">
            <div class="rule-row__info">
              <div class="rule-row__head">
                <span class="rule-row__name">{{ rule.name }}</span>
                <span class="rule-row__badge rule-row__badge--kind">{{ kindLabel(rule.kind) }}</span>
                <span
                  class="rule-row__badge"
                  :class="rule.enabled ? 'rule-row__badge--on' : 'rule-row__badge--off'"
                >
                  {{ rule.enabled ? '启用' : '停用' }}
                </span>
                <span
                  v-if="conversionOf(rule.id) !== null"
                  class="rule-row__badge rule-row__badge--conv"
                  :title="`转化率 ${(conversionOf(rule.id)! * 100).toFixed(0)}%`"
                >
                  转化 {{ (conversionOf(rule.id)! * 100).toFixed(0) }}%
                </span>
              </div>
              <p class="rule-row__summary">{{ describeRule(rule) }}</p>
              <div class="rule-row__meta">
                <span>最近运行 {{ formatTime(rule.lastRunAt) }}</span>
                <span v-if="rule.intervalOverride" class="rule-row__meta-item">间隔覆盖 {{ rule.intervalOverride }} 分钟</span>
                <span v-if="rule.lastResult" class="rule-row__meta-item rule-row__result" :class="{ 'rule-row__result--error': isResultError(rule.lastResult) }">
                  {{ rule.lastResult }}
                </span>
              </div>
              <p v-if="runningRuleId === rule.id && jobProgress" class="rule-row__progress" role="status">
                {{ jobProgress.stage || '刷新中' }}
                <template v-if="jobProgress.total > 0">
                  · {{ jobProgress.processed }}/{{ jobProgress.total }}（{{ jobProgress.percent }}%）
                </template>
              </p>
            </div>
            <div class="rule-row__actions">
              <button
                type="button"
                class="rule-row__btn"
                :disabled="runningRuleId !== null"
                :aria-label="`立即刷新 ${rule.name}`"
                @click="runRule(rule)"
              >
                <AppIcon name="refresh-dark" size="20px" />
              </button>
              <button
                type="button"
                class="rule-row__btn"
                :aria-label="`导出 JSON：${rule.name}`"
                title="导出 JSON"
                @click="exportRule(rule)"
              >
                <AppIcon name="copy" size="20px" />
              </button>
              <button
                type="button"
                class="rule-row__btn"
                :aria-label="`编辑 ${rule.name}`"
                @click="openEdit(rule)"
              >
                <AppIcon name="pencil-dark" size="20px" />
              </button>
              <button
                type="button"
                class="rule-row__btn rule-row__btn--danger"
                :aria-label="`删除 ${rule.name}`"
                @click="askDelete(rule)"
              >
                <AppIcon name="delete-dark" size="20px" />
              </button>
            </div>
          </div>
        </PrefCard>
      </section>

      <!-- ═══ 拉黑列表（只读，可折叠 + 分类分页） ═══════════════════════
           标题不叫「手机端拉黑」：WebUI 右键拉黑写的也是同一张 filter 表，
           两边共用一份数据，按来源命名只会误导。 -->
      <section>
        <SectionHeader title="拉黑列表">
          <template #trailing>
            <span class="sub-rules__status" role="status">{{ blocks.length }} 条生效</span>
            <button
              type="button"
              class="block-collapse"
              :aria-expanded="blocksOpen"
              @click="blocksOpen = !blocksOpen"
            >
              {{ blocksOpen ? '收起' : '展开' }}
            </button>
          </template>
        </SectionHeader>
        <!-- 默认折叠：376 条 chips 铺开会把整页顶走，真正要用的规则列表反而看不见。 -->
        <PrefCard v-if="blocksOpen">
          <p class="sub-rules__desc">
            手机端「Block the uploader / Block the tag」与 WebUI 右键拉黑都会写进这一份清单，
            两端共用。订阅刷新会先按它们硬性排除——规则再符合也不会自动下载。
          </p>

          <div v-if="blocks.length === 0" class="block-empty">
            还没有拉黑任何标题、上传者或标签
          </div>

          <template v-else>
            <!-- 分页签：上传者 / 标签 / 标题各成一类。混在一个墙里根本没法读——
                 截图里的问题就是 tag 和上传者混排。 -->
            <div class="block-tabs" role="tablist">
              <button
                v-for="tab in blockTabs"
                :key="tab.type"
                type="button"
                role="tab"
                class="block-tabs__tab"
                :class="{ 'block-tabs__tab--active': blockTab === tab.type }"
                :aria-selected="blockTab === tab.type"
                @click="selectBlockTab(tab.type)"
              >
                {{ tab.label }}
                <span class="block-tabs__count">{{ tab.count }}</span>
              </button>
            </div>

            <!-- 二级筛选：标签类按命名空间（female:/male:/artist:…）再分一层。
                 118 条标签混在一起仍然读不了，冒号前那段才是用户的分组心智。 -->
            <div v-if="blockTab === 2 && blockNamespaces.length > 1" class="block-ns">
              <button
                type="button"
                class="block-ns__chip"
                :class="{ 'block-ns__chip--active': blockNamespace === '' }"
                @click="selectNamespace('')"
              >
                全部
              </button>
              <button
                v-for="ns in blockNamespaces"
                :key="ns.name"
                type="button"
                class="block-ns__chip"
                :class="{ 'block-ns__chip--active': blockNamespace === ns.name }"
                @click="selectNamespace(ns.name)"
              >
                {{ ns.label }}
                <span class="block-ns__count">{{ ns.count }}</span>
              </button>
            </div>

            <!-- 搜索：258 个上传者靠肉眼找不现实。 -->
            <div class="block-search">
              <AppIcon name="magnify-dark" size="16px" />
              <input
                v-model="blockQuery"
                class="block-search__input"
                type="search"
                :placeholder="`在 ${blockTabs.find((t) => t.type === blockTab)?.label ?? ''} 中搜索…`"
                aria-label="搜索拉黑条目"
              />
              <button
                v-if="blockQuery"
                type="button"
                class="block-search__clear"
                aria-label="清除搜索"
                @click="blockQuery = ''"
              >
                <AppIcon name="close-dark" size="14px" />
              </button>
            </div>

            <!-- 结果计数：让人知道当前筛出了多少、总共有多少。 -->
            <p v-if="visibleBlocks.length > 0" class="block-count" role="status">
              显示 {{ visibleBlocks.length }} / {{ blockTabs.find((t) => t.type === blockTab)?.count ?? 0 }} 条
            </p>

            <div v-if="visibleBlocks.length === 0" class="block-empty">
              {{ blockQuery || blockNamespace ? '没有匹配的条目' : '这一类没有条目' }}
            </div>
            <!-- 高度上限 + 内部滚动：展开时不再把整页顶走（258 条铺满屏幕的根因）。
                 内层留 padding-bottom，避免最后一行被贴边切断。 -->
            <div v-else class="block-scroll" tabindex="0">
              <div class="block-group__chips">
                <span v-for="item in visibleBlocks" :key="item.id" class="block-group__chip">
                  {{ item.text }}
                </span>
              </div>
            </div>
          </template>
        </PrefCard>
      </section>

      <!-- ═══ 操作 ═══════════════════════════════════════════════════ -->
      <section>
        <PrefCard>
          <div class="sub-rules__actions">
            <!-- 导入与添加并列：两者都是"新建一条规则"，只是来源不同 -->
            <button type="button" class="btn-text btn-text--outline" @click="openImport">
              导入 JSON
            </button>
            <button type="button" class="btn-primary" @click="openCreate">添加规则</button>
          </div>
        </PrefCard>
      </section>

      <!-- ═══ EH 订阅标签（原独立页，合并为只读摘要） ═══════════════════
           它只是「广进模式」规则的输入范围，不参与规则判定本身，所以不再单开
           一页，也不在这里重复提供增删入口（维护请去原页，那里有完整表单）。
           默认折叠 + 只显示少量样本，避免又是一个 chips 墙。 -->
      <section>
        <SectionHeader title="EH 订阅标签">
          <template #trailing>
            <span class="sub-rules__status" role="status">{{ watchedTags.length }} 个</span>
            <button
              type="button"
              class="block-collapse"
              :aria-expanded="watchedOpen"
              @click="watchedOpen = !watchedOpen"
            >
              {{ watchedOpen ? '收起' : '展开' }}
            </button>
          </template>
        </SectionHeader>
        <PrefCard v-if="watchedOpen">
          <p class="sub-rules__desc">
            你在 EH 账号上关注的标签（与 Android 端共用同一账号）。它只决定
            「广进模式」规则能看到哪些作品——不锁关键词的规则直接消费这份流；
            有关键词的规则走搜索，与这里无关。
          </p>
          <p v-if="watchedTags.length === 0" class="block-empty">还没有关注任何标签</p>
          <template v-else>
            <div class="block-group__chips">
              <span
                v-for="tag in watchedTags.slice(0, WATCHED_PREVIEW)"
                :key="tag.name"
                class="block-group__chip"
              >
                {{ tag.name }}
              </span>
            </div>
            <p v-if="watchedTags.length > WATCHED_PREVIEW" class="block-count">
              仅显示前 {{ WATCHED_PREVIEW }} 个，共 {{ watchedTags.length }} 个
            </p>
          </template>
          <div class="sub-rules__actions">
            <RouterLink class="sub-rules__link" to="/settings/server/watched">
              管理订阅标签 →
            </RouterLink>
          </div>
        </PrefCard>
      </section>
    </div>

    <!-- ═══ 添加/编辑对话框 ═══════════════════════════════════════════ -->
    <Transition name="dialog">
      <div v-if="dialogOpen" class="dialog-scrim" @click.self="closeDialog">
        <div class="dialog" role="dialog" aria-modal="true" :aria-label="dialogTitle">
          <header class="dialog__head">
            <h2 class="dialog__title">{{ dialogTitle }}</h2>
            <p class="dialog__lead">规则命中什么就下载什么；筛选条件留空即不筛。</p>
          </header>

          <div class="dialog__form">
            <!-- ── 1. 这条规则要拉什么 ─────────────────────────────── -->
            <section class="dialog__group">
              <h3 class="dialog__group-title">规则</h3>
              <div class="dialog__row">
                <AppTextField
                  v-model="draft.name"
                  label="规则名称"
                  placeholder="例如：东方 Project"
                  :maxlength="256"
                  :error-text="draftErrors.name"
                  @update:model-value="draftErrors.name = ''"
                />
                <AppSelect
                  :model-value="draft.kind"
                  :options="KIND_OPTIONS"
                  label="规则类型"
                  @update:model-value="(v) => (draft.kind = normalizeKindValue(v))"
                />
              </div>
              <p class="dialog__hint">{{ KIND_HINTS[draft.kind] }}</p>

              <AppTextField
                v-if="draft.kind === 0"
                v-model="draft.tagName"
                label="订阅标签名"
                placeholder="例如：original"
                :error-text="draftErrors.tagName"
                @update:model-value="draftErrors.tagName = ''"
              />
              <AppTextField
                v-else-if="draft.kind === 1"
                v-model="draft.keyword"
                label="关键词（留空 = 广进模式）"
                placeholder="留空则不锁关键词，列表里的条目全部进入筛选"
                :error-text="draftErrors.keyword"
                @update:model-value="draftErrors.keyword = ''"
              />
              <!-- 广进模式要讲清楚代价：不锁关键词 = 每轮把列表全量过一遍规则。 -->
              <p v-if="draft.kind === 1 && !draft.keyword.trim()" class="dialog__hint dialog__hint--wide">
                广进模式：不按关键词过滤，列表里出现的作品都会进入筛选（分类/评分/标签/语言照常生效）。
                真正的把关在这里——留空会有更多候选被判为「信息不足」。
              </p>
            </section>

            <!-- ── 2. 筛掉什么（所有类型共享：订阅标签流同样会混进不要的东西） ── -->
            <section class="dialog__group">
              <h3 class="dialog__group-title">筛选</h3>

              <div class="dialog__field">
                <span class="dialog__field-label">只要这些分类</span>
                <p class="dialog__hint">
                  点亮的分类才会被下载。长按可「只看这一类」或「只排除这一类」。
                </p>
                <CategoryTable v-model:selected="draftCategories" />
              </div>

              <div class="dialog__row">
                <AppSelect
                  :model-value="draft.minRating"
                  :options="MIN_RATING_OPTIONS"
                  label="最低评分"
                  @update:model-value="(v) => (draft.minRating = Number(v))"
                />
                <TagInput
                  v-model="draft.includeTags"
                  label="必含标签"
                  hint="须含全部这些标签才下载。"
                  :taken-tags="draft.excludeTags"
                />
                <TagInput
                  v-model="draft.excludeTags"
                  label="排除标签"
                  hint="含任一就不下载——女同、男同、NTR、R18G 排除在这。"
                  :taken-tags="draft.includeTags"
                />
              </div>

              <button
                type="button"
                class="dialog__toggle"
                :aria-expanded="advancedOpen"
                @click="advancedOpen = !advancedOpen"
              >
                <AppIcon :name="advancedOpen ? 'chevron-up' : 'chevron-down'" size="20px" />
                <span>{{ advancedOpen ? '收起高级条件' : '高级条件（排序 / 语言 / 上传者 / 正则）' }}</span>
              </button>

              <div v-if="advancedOpen" class="dialog__advanced">
                <div class="dialog__row">
                  <AppSelect
                    :model-value="draft.sort"
                    :options="SORT_OPTIONS"
                    label="排序"
                    @update:model-value="(v) => (draft.sort = Number(v))"
                  />
                  <AppSelect
                    :model-value="draft.language"
                    :options="LANGUAGE_OPTIONS"
                    label="语言"
                    @update:model-value="(v) => (draft.language = String(v))"
                  />
                  <AppTextField
                    v-model="draft.uploader"
                    label="上传者"
                    placeholder="完全匹配"
                  />
                </div>
                <AppTextField
                  v-model="draft.titleRegex"
                  label="标题正则"
                  placeholder="例如：^\s*\[中文\]"
                />
                <p class="dialog__hint">
                  语言与上传者由服务器在拉回之后判定：明确不符的挡掉，信息不足的交给下面的「吃不准怎么办」。
                </p>
              </div>
            </section>

            <!-- ── 4. 逻辑表达式（可选，取代上面的全部筛选） ────────────────
                 不提供树编辑器：用户手边就有编码 agent，直接写 JSON 比拖节点快且
                 可分享。这里是**唯一**能表达「多选其一 + 整组排除」的入口，所以
                 默认折叠而不是隐藏——折叠是为了不让长文本框压住常用字段。 -->
            <section class="dialog__group">
              <h3 class="dialog__group-title">逻辑表达式</h3>
              <button
                type="button"
                class="dialog__toggle"
                :aria-expanded="exprOpen"
                @click="exprOpen = !exprOpen"
              >
                <AppIcon :name="exprOpen ? 'chevron-up' : 'chevron-down'" size="20px" />
                <span>{{ exprOpen ? '收起高级：逻辑表达式（JSON）' : '高级：逻辑表达式（JSON）' }}</span>
                <span v-if="exprText.trim() && exprResult.ok" class="dialog__toggle-badge">已启用</span>
              </button>

              <div v-if="exprOpen" class="expr">
                <p class="dialog__hint dialog__hint--wide">
                  写上表达式后，上面所有筛选条件都不再生效——它自己就是完整的判定规则。
                  留空则照旧用上面的条件（既有规则不受影响）。
                </p>
                <textarea
                  v-model="exprText"
                  class="expr__input"
                  :class="{ 'expr__input--error': exprError }"
                  rows="8"
                  spellcheck="false"
                  aria-label="逻辑表达式 JSON"
                  placeholder='例如：{"type":"and","of":[{"type":"pred","kind":"tag","value":"ns:a1"}]}'
                />
                <p v-if="exprError" class="expr__error" role="alert">{{ exprError }}</p>
                <p v-else-if="exprDescription" class="expr__summary" role="status">
                  {{ exprDescription }}
                </p>
                <p class="dialog__hint">
                  可用节点：and / or / not / pred。叶子谓词的 kind：
                  tag / uploader / title / titleRegex / category / minRating / language / pages。
                </p>
              </div>
            </section>

            <!-- ── 3. 怎么跑 ───────────────────────────────────────── -->
            <section class="dialog__group">
              <h3 class="dialog__group-title">运行</h3>
              <div class="dialog__row">
                <AppTextField
                  :model-value="numericText(draft.intervalOverride)"
                  label="刷新间隔（分钟）"
                  type="number"
                  placeholder="留空 = 跟随全局"
                  @update:model-value="(v) => onNumericInput('intervalOverride', v)"
                />
                <AppSelect
                  :model-value="draft.ambiguousPolicy"
                  :options="AMBIGUOUS_POLICY_OPTIONS"
                  label="资料不全时"
                  @update:model-value="(v) => (draft.ambiguousPolicy = String(v))"
                />
                <div class="dialog__field dialog__field--inline">
                  <span class="dialog__field-label">启用</span>
                  <AppSwitch
                    :model-value="draft.enabled"
                    aria-label="启用规则"
                    @update:model-value="(v) => (draft.enabled = v)"
                  />
                </div>
              </div>
              <p class="dialog__hint">
                资料不全 = 作品缺语言/上传者/标签，判不出该不该要。选「照下」宁可多收，选「先不下载」只留判得准的（会记在候选记录里）。
              </p>
              <p class="dialog__hint">启用的规则会在下一个调度周期参与自动刷新。</p>
            </section>

            <!-- ── 配置摘要：随时回答「我现在配成什么样、还会下什么」 ──────────
                 用户反馈「怎么确定我少填了什么」——与其让他猜，不如把当前规则
                 的实际效果算给他看，缺什么也点名。 -->
            <section class="dialog__group summary">
              <h3 class="dialog__group-title">这条规则会下什么</h3>
              <ul class="summary__list">
                <li v-for="(line, i) in ruleSummary" :key="i" class="summary__item">
                  {{ line }}
                </li>
              </ul>
              <p v-if="ruleWarnings.length > 0" class="summary__warn" role="status">
                <strong>注意：</strong>{{ ruleWarnings.join('；') }}
              </p>
            </section>
          </div>

          <div class="dialog__actions">
            <button type="button" class="btn-text" @click="closeDialog">取消</button>
            <button type="button" class="btn-primary" :disabled="!canSubmit" @click="submitDialog">
              {{ dialogMode === 'create' ? '添加' : '保存' }}
            </button>
          </div>
        </div>
      </div>
    </Transition>

    <!-- ═══ 删除确认对话框 ════════════════════════════════════════════ -->
    <Transition name="dialog">
      <div v-if="deleteTarget" class="dialog-scrim" @click.self="deleteTarget = null">
        <div class="dialog" role="dialog" aria-modal="true" aria-label="删除确认">
          <h2 class="dialog__title">删除规则</h2>
          <p class="dialog__body">确定删除「{{ deleteTarget.name }}」？该规则将从列表移除（服务器墓碑化，已产生的候选不受影响）。</p>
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

    <!-- ═══ 导入 JSON 对话框 ═════════════════════════════════════════
         粘贴导出文件 → 预览（名称/类型/摘要/表达式人话）→ 确认新建。
         预览是必要的：导入是新建一条会真的自动下载的规则，盲确认后患无穷。 -->
    <Transition name="dialog">
      <div v-if="importOpen" class="dialog-scrim" @click.self="closeImport">
        <div class="dialog" role="dialog" aria-modal="true" aria-label="导入规则 JSON">
          <header class="dialog__head">
            <h2 class="dialog__title">导入规则 JSON</h2>
            <p class="dialog__lead">
              粘贴从「导出 JSON」拿到的内容（单条规则文件），确认后新建一条同名规则。
            </p>
          </header>

          <div class="dialog__form">
            <textarea
              v-model="importText"
              class="expr__input expr__input--tall"
              rows="10"
              spellcheck="false"
              aria-label="规则 JSON"
              placeholder='{"schemaVersion":1,"rule":{"name":"…","kind":1,"params":{…}}}'
              @input="parseImportText"
            />
            <p v-if="importError" class="expr__error" role="alert">{{ importError }}</p>

            <section v-if="importPreview" class="import-preview">
              <h3 class="dialog__group-title">将新建</h3>
              <ul class="summary__list">
                <li class="summary__item">名称：{{ importPreview.name }}</li>
                <li class="summary__item">类型：{{ importPreview.kindLabel }}</li>
                <li class="summary__item">条件：{{ importPreview.summary }}</li>
              </ul>
              <p v-if="importPreview.exprSummary" class="summary__item import-preview__expr">
                表达式：{{ importPreview.exprSummary }}
              </p>
            </section>
          </div>

          <div class="dialog__actions">
            <button type="button" class="btn-text" @click="closeImport">取消</button>
            <button
              type="button"
              class="btn-primary"
              :disabled="!importPreview || importing"
              @click="confirmImport"
            >
              {{ importing ? '导入中…' : '导入' }}
            </button>
          </div>
        </div>
      </div>
    </Transition>

    <!-- Snackbar. -->
    <Transition name="snack">
      <div v-if="snack" class="sub-rules__snackbar" role="status">{{ snack }}</div>
    </Transition>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import {
  subscriptionApi,
  type SubscriptionImportRequest,
  type SubscriptionRuleDto,
  type SubscriptionSaveRequest,
  type BlockedFilterDto,
} from '@/api/subscription'
import {
  subscriptionRulesApi,
  feedbackStatsApi,
  watchedApi,
  RULE_KIND_LABELS,
  type RuleFeedbackStatsDto,
  type RuleParams,
  type SubscriptionRuleKind,
  type SubscriptionRuleRow,
  type WatchedTagDto,
} from '@/api/subscriptionRules'
import { subscribeJob } from '@/composables/useWebSocket'
import type { JobWsEnvelope } from '@/composables/useWebSocket'
import AppIcon from '@/components/atoms/AppIcon.vue'
import CategoryTable from '@/components/search/CategoryTable.vue'
import { includedToMask, maskToIncluded } from '@/components/search/searchFilters'
import { CATEGORY_LABELS, CATEGORY_ORDER, type GalleryCategory } from '@/types/components'
import { describeRuleExpr, parseRuleExpr, validateRuleExpr, type RuleExpr } from '@/utils/ruleExpr'
import {
  AppSelect,
  AppSwitch,
  AppTextField,
  PrefCard,
  SectionHeader,
  TagInput,
} from '@/components/form'

/* ------------------------------ option lists ----------------------------- */

const KIND_OPTIONS: Array<{ value: SubscriptionRuleKind; label: string }> = [
  { value: 0, label: '订阅标签' },
  { value: 1, label: '关键词' },
  { value: 2, label: 'Torrent' },
  { value: 3, label: '排行榜' },
]

/** 每种规则的拉取流：写清楚"它到底在刷什么"，避免只靠类型名猜。 */
const KIND_HINTS: Record<SubscriptionRuleKind, string> = {
  0: '刷 EH 上某个订阅标签的最新作品。',
  1: '每轮按关键词搜一次 EH，再按下面的筛选条件过一遍。',
  2: '刷 EH torrent 流。',
  3: '刷 EH 排行榜（top list）。',
}

const SORT_OPTIONS: Array<{ value: number; label: string }> = [
  { value: 0, label: '默认' },
  { value: 1, label: '发布时间（新→旧）' },
  { value: 2, label: '评分（高→低）' },
  { value: 3, label: '标题（升序）' },
]

const MIN_RATING_OPTIONS: Array<{ value: number; label: string }> = [
  { value: 0, label: '不限' },
  { value: 3, label: '3 分及以上' },
  { value: 4, label: '4 分及以上' },
  { value: 5, label: '只收 5 分' },
]

/**
 * 语言选项。空串 = 不限。
 *
 * 值是 ISO 大写码（后端推断结果就是这一套），label 写中文——早先这里是个
 * 自由文本框、placeholder 却写 `english / chinese`（可读名），用户照着填
 * 会被 uppercase 成 `CHINESE` 而永不等于 `ZH`。现在选就对了。
 */
const LANGUAGE_OPTIONS: Array<{ value: string; label: string }> = [
  { value: '', label: '不限' },
  { value: 'ZH', label: '中文' },
  { value: 'EN', label: '英文' },
  { value: 'JP', label: '日文' },
  { value: 'KO', label: '韩文' },
  { value: 'ES', label: '西班牙文' },
  { value: 'RU', label: '俄文' },
  { value: 'FR', label: '法文' },
]

/** 资料不全（判不准）时的两种处置，语义见后端 AmbiguousPolicy。 */
const AMBIGUOUS_POLICY_OPTIONS: Array<{ value: string; label: string }> = [
  { value: 'DOWNLOAD', label: '照下（宁可多收）' },
  { value: 'SKIP', label: '先不下载（只要对得准的）' },
]

function kindLabel(kind: SubscriptionRuleKind): string {
  return RULE_KIND_LABELS[kind] ?? `类型 ${kind}`
}

/**
 * 列表行的可读摘要：把 params 摊回一句人话，取代"位掩码/英文字段名"。
 * 只列真正生效的条件；一条都没有时给出诚实提示。
 *
 * 有 `expr` 时**只读表达式**：后端在表达式存在时完全跳过扁平谓词，继续把它们
 * 列出来会让人以为两者同时生效（改了也不管用，但看起来像管用）。
 */
function describeRule(rule: SubscriptionRuleRow): string {
  const expr = readStoredExpr(rule.params)
  if (expr) return describeRuleExpr(expr)
  return describeRuleParams(rule.kind, rule.params)
}

/**
 * 已存规则的表达式（校验通过才返回）。
 *
 * 库里可能躺着不合法的表达式（手工改过库、或后端校验放宽过）。这种时候回落到
 * 扁平摘要而不是抛错：一行的坏数据不该让整个规则列表变成空白。
 */
function readStoredExpr(params: RuleParams): RuleExpr | null {
  if (!params.expr) return null
  const result = validateRuleExpr(params.expr)
  return result.ok ? result.value : null
}

/** 扁平谓词 → 一句人话（无 expr 的规则、以及导入预览都用它）。 */
function describeRuleParams(kind: SubscriptionRuleKind, p: RuleParams): string {
  const parts: string[] = []
  if (kind === 0) {
    if (p.keyword) parts.push(`标签 ${p.keyword}`)
  } else if (kind === 1) {
    if (p.keyword) parts.push(`关键词「${p.keyword}」`)
  }
  const included = maskToIncluded(typeof p.category === 'number' ? p.category : 0)
  if (included.length < CATEGORY_ORDER.length) {
    if (included.length === 0) parts.push('排除全部分类')
    else parts.push(`只收 ${included.map((c) => CATEGORY_LABELS[c]).join('/')}`)
  }
  if (typeof p.minRating === 'number' && p.minRating > 0) parts.push(`评分 ≥ ${p.minRating}`)
  if (Array.isArray(p.includeTags) && p.includeTags.length) parts.push(`必含 ${p.includeTags.join('、')}`)
  if (Array.isArray(p.excludeTags) && p.excludeTags.length) parts.push(`排除 ${p.excludeTags.join('、')}`)
  if (p.language) parts.push(`语言 ${p.language}`)
  if (p.uploader) parts.push(`上传者 ${p.uploader}`)
  if (p.titleRegex) parts.push(`标题正则 ${p.titleRegex}`)
  const sortLabel = SORT_OPTIONS.find((o) => o.value === p.sort && p.sort !== 0)?.label
  if (sortLabel) parts.push(sortLabel)
  if (p.ambiguousPolicy === 'SKIP') parts.push('资料不全不下')
  if (!parts.length) return '未设筛选条件，拉到的全部下载'
  return parts.join(' · ')
}

function normalizeKindValue(value: string | number): SubscriptionRuleKind {
  const n = Number(value)
  return n === 0 || n === 1 || n === 2 || n === 3 ? (n as SubscriptionRuleKind) : 1
}

/* ------------------------------ numeric inputs --------------------------- */

/**
 * 数值输入的空态。AppTextField 的 v-model 是 `string`（透传原生 input 的
 * value），这里 `v-model.number` 会写入 number 或 ""——两者都收敛为
 * `number | null`：number 原样保留，"" / 非数字 → null（空 = 用后端缺省）。
 * 提交时再 `?? 0` 归零，见 buildPayload。
 */
function toNumberOrNull(value: unknown): number | null {
  if (typeof value === 'number') return Number.isFinite(value) ? value : null
  if (typeof value === 'string') {
    const trimmed = value.trim()
    if (!trimmed) return null
    const parsed = Number(trimmed)
    return Number.isFinite(parsed) ? parsed : null
  }
  return null
}

/** 数值自动更正为不低于 0 的整数（空输入仍保持 null）。 */
function normalizeIntDraft(value: unknown): number | null {
  const parsed = toNumberOrNull(value)
  return parsed === null ? null : Math.max(0, Math.floor(parsed))
}

function onNumericInput(key: NumericDraftKey, value: unknown): void {
  draft[key] = normalizeIntDraft(value)
}

/** 数值草稿 → 输入框字符串（null → ''，让 placeholder 生效）。 */
function numericText(value: number | null): string {
  return value === null ? '' : String(value)
}

/* --------------------------------- state --------------------------------- */

const rules = ref<SubscriptionRuleRow[]>([])
const feedback = ref<Map<number, RuleFeedbackStatsDto>>(new Map())
const snack = ref('')
let snackTimer: number | undefined

const enabledCount = computed(() => rules.value.filter((r) => r.enabled).length)

/**
 * 手机端拉黑（只读）。分区按 Android `SiteFilter.MODE_*` 归类，与后端
 * `BlockedFilterDto.type` 同值——用户看到的是"拉黑了哪些上传者/标签"，
 * 而不是一串 mode 数字。
 */
const blocks = ref<BlockedFilterDto[]>([])

/** 默认折叠：376 条 chips 会淹没规则列表（用户实际要操作的东西）。 */
const blocksOpen = ref(false)

/** 当前查看的拉黑分类（0=标题 1=上传者 2=标签 3=命名空间）。 */
const blockTab = ref(1)

/** 拉黑条目内的搜索词（258 个上传者靠肉眼找不现实）。 */
const blockQuery = ref('')

/** EH 订阅标签摘要（原独立页）：默认折叠，只展示少量样本。 */
const watchedTags = ref<WatchedTagDto[]>([])
const watchedOpen = ref(false)

/** 展开后最多展示多少个标签样本（超出的去原页看）。 */
const WATCHED_PREVIEW = 24

async function loadWatchedTags(): Promise<void> {
  try {
    watchedTags.value = await watchedApi.list()
  } catch (error) {
    // 摘要区拉取失败不该挡住规则管理，静默降级为空。
    console.error('[ServerSubscriptionSettings] failed to load watched tags', error)
    watchedTags.value = []
  }
}

/**
 * 标签类的二级筛选：命名空间（冒号前那段）。
 *
 * EH 的标签是 `namespace:name` 结构（female:/male:/artist:/parody:…），
 * 118 条平铺仍然读不了——用户找的是「我拉黑了哪些 female 标签」，
 * 而不是在一堆混排里逐条扫。
 */
const blockNamespace = ref('')

/** 命名空间展示名（EH 的常见命名空间；未知的原样显示）。 */
const NAMESPACE_LABELS: Record<string, string> = {
  female: 'female 女性',
  male: 'male 男性',
  mixed: 'mixed 混合',
  other: 'other 其他',
  artist: 'artist 画师',
  group: 'group 社团',
  parody: 'parody 原作',
  character: 'character 角色',
  language: 'language 语言',
  reclass: 'reclass 重分类',
  cosplayer: 'cosplayer 男装',
  location: 'location 场景',
}

/** 当前分类下的命名空间及数量（按数量降序）。 */
const blockNamespaces = computed(() => {
  if (blockTab.value !== 2) return []
  const counts = new Map<string, number>()
  for (const b of blocks.value) {
    if (b.type !== 2) continue
    const idx = b.text.indexOf(':')
    const ns = idx > 0 ? b.text.slice(0, idx).toLowerCase() : ''
    if (!ns) continue
    counts.set(ns, (counts.get(ns) ?? 0) + 1)
  }
  return [...counts.entries()]
    .sort((a, b) => b[1] - a[1])
    .map(([name, count]) => ({ name, count, label: NAMESPACE_LABELS[name] ?? name }))
})

/** 切命名空间时保留搜索词（同一类内细化，用户通常还要继续找）。 */
function selectNamespace(ns: string): void {
  blockNamespace.value = ns
}

const BLOCK_TYPE_LABELS: Record<number, string> = {
  0: '标题',
  1: '上传者',
  2: '标签',
  3: '标签命名空间',
}

/** 分页签：只显示有内容的分类，并带上各自数量。 */
const blockTabs = computed(() =>
  Object.entries(BLOCK_TYPE_LABELS)
    .map(([type, label]) => ({
      type: Number(type),
      label,
      count: blocks.value.filter((b) => b.type === Number(type)).length,
    }))
    .filter((t) => t.count > 0),
)

/** 当前分页签下的条目（含命名空间二级筛选 + 搜索过滤，均大小写不敏感）。 */
const visibleBlocks = computed(() => {
  const q = blockQuery.value.trim().toLowerCase()
  const ns = blockTab.value === 2 ? blockNamespace.value.toLowerCase() : ''
  return blocks.value.filter((b) => {
    if (b.type !== blockTab.value) return false
    if (ns) {
      const idx = b.text.indexOf(':')
      const own = idx > 0 ? b.text.slice(0, idx).toLowerCase() : ''
      if (own !== ns) return false
    }
    return !q || b.text.toLowerCase().includes(q)
  })
})

/** 切换分类时清空二级筛选与搜索：它们按类无意义，留着会让人以为该类变空了。 */
function selectBlockTab(type: number): void {
  blockTab.value = type
  blockQuery.value = ''
  blockNamespace.value = ''
}

function conversionOf(ruleId: number): number | null {
  const stat = feedback.value.get(ruleId)
  return stat ? stat.conversionRate : null
}

function formatTime(ts: number | null | undefined): string {
  if (!ts) return '从未'
  const d = new Date(ts)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

/** 后端 lastResult 语义：以 error/failed 开头的视为错误结果。 */
function isResultError(result: string | null | undefined): boolean {
  if (!result) return false
  const lower = result.toLowerCase()
  return lower.startsWith('error') || lower.startsWith('failed') || lower.includes('exception')
}

const dictRefreshing = ref(false)

/**
 * 手动更新标签词库。词库只在缺失/过期时才需要手动拉（正常每 24 小时自动一次）；
 * 导入 0 条表示上游没变或拉取失败，两种都提示，免得用户以为点了没反应。
 */
async function refreshTagDictionary(): Promise<void> {
  if (dictRefreshing.value) return
  dictRefreshing.value = true
  try {
    const imported = await subscriptionApi.refreshTagDictionary()
    showSnack(imported > 0 ? `词库已更新 ${imported} 条` : '上游没有变化，或拉取失败')
  } catch (error) {
    console.error('[ServerSubscriptionSettings] tag dictionary refresh failed', error)
    showSnack('词库更新失败')
  } finally {
    dictRefreshing.value = false
  }
}

function showSnack(message: string): void {
  snack.value = message
  if (snackTimer) window.clearTimeout(snackTimer)
  snackTimer = window.setTimeout(() => {
    snack.value = ''
  }, 2600)
}

/* --------------------------------- load ---------------------------------- */

async function loadRules(): Promise<void> {
  try {
    rules.value = await subscriptionRulesApi.list()
  } catch (error) {
    console.error('[ServerSubscriptionSettings] failed to load rules', error)
    rules.value = []
  }
}

async function loadFeedback(): Promise<void> {
  try {
    const stats = await feedbackStatsApi.stats()
    feedback.value = new Map(stats.map((s) => [s.ruleId, s]))
  } catch (error) {
    console.error('[ServerSubscriptionSettings] failed to load feedback stats', error)
    feedback.value = new Map()
  }
}

async function loadBlocks(): Promise<void> {
  blocks.value = await subscriptionApi.blocks()
}

onMounted(() => {
  void loadRules()
  void loadFeedback()
  void loadBlocks()
  void loadWatchedTags()
})

onBeforeUnmount(() => {
  if (snackTimer) window.clearTimeout(snackTimer)
  // detachJob 是订阅返回的解绑函数（null = 未订阅），卸载时可能仍为空。
  detachJob?.()
  detachJob = null
})

/* ------------------------------- run a rule ------------------------------- */

interface JobProgressState {
  stage: string
  percent: number
  processed: number
  total: number
}

const runningRuleId = ref<number | null>(null)
const jobProgress = ref<JobProgressState | null>(null)
let activeJobId: string | null = null
let detachJob: (() => void) | null = null

async function runRule(rule: SubscriptionRuleRow): Promise<void> {
  if (runningRuleId.value !== null) {
    showSnack('已有刷新任务进行中，请稍候')
    return
  }
  try {
    const { jobId } = await subscriptionApi.run(rule.id)
    activeJobId = jobId
    runningRuleId.value = rule.id
    jobProgress.value = { stage: '提交中', percent: 0, processed: 0, total: 0 }
    showSnack(`已提交「${rule.name}」刷新任务`)
    detachJob = subscribeJob(jobId, onJobEvent)
  } catch (error) {
    console.error('[ServerSubscriptionSettings] failed to run rule', error)
    const code = (error as { response?: { data?: { error?: { code?: string } } } })?.response?.data?.error?.code
    if (code === 'SUBSCRIPTION_REFRESH_RUNNING') {
      showSnack('已有刷新任务进行中，请稍候')
    } else {
      showSnack('刷新任务提交失败')
    }
  }
}

function onJobEvent(event: JobWsEnvelope): void {
  const p = event.payload
  if (!p || p.jobId !== activeJobId) return
  switch (event.type) {
    case 'job.started':
      jobProgress.value = {
        stage: p.stage ?? '',
        percent: p.percent ?? 0,
        processed: p.processed ?? 0,
        total: p.total ?? 0,
      }
      break
    case 'job.progress':
      jobProgress.value = {
        stage: p.stage ?? jobProgress.value?.stage ?? '',
        percent: p.percent ?? jobProgress.value?.percent ?? 0,
        processed: p.processed ?? jobProgress.value?.processed ?? 0,
        total: p.total ?? jobProgress.value?.total ?? 0,
      }
      break
    case 'job.completed':
      jobProgress.value = null
      runningRuleId.value = null
      activeJobId = null
      detachJob?.()
      detachJob = null
      showSnack('刷新完成')
      void loadRules()
      break
    case 'job.failed':
      jobProgress.value = null
      runningRuleId.value = null
      activeJobId = null
      detachJob?.()
      detachJob = null
      showSnack(`刷新失败：${p.error ?? '未知错误'}`)
      void loadRules()
      break
  }
}

/* ----------------------------- dialog: create ----------------------------- */

const dialogOpen = ref(false)
const dialogMode = ref<'create' | 'edit'>('create')

interface RuleDraft {
  id?: number
  name: string
  kind: SubscriptionRuleKind
  tagName: string
  keyword: string
  minRating: number
  /** 分类一律用「包含」语义在 UI 上编辑，提交时才折算回后端的排除位掩码。 */
  includedCategories: GalleryCategory[]
  sort: number
  includeTags: string[]
  excludeTags: string[]
  language: string
  uploader: string
  titleRegex: string
  /** AMBIGUOUS 处置：DOWNLOAD（缺省）| SKIP。 */
  ambiguousPolicy: string
  /** 后端仍是 Int（0 = 默认），表单里不暴露。 */
  label: number
  intervalOverride: number | null
  enabled: boolean
  /**
   * LLM 甄别提示词（后端 `rule.llmHint`，**不在** params 里）。
   *
   * 表单不提供输入框，但它必须原样回传：早先 buildPayload 硬编码 `llmHint:
   * null`，在 UI 里改个名字就把用户写好的提示词抹掉了。
   */
  llmHint: string | null
  /**
   * 编辑态的**原始 params**（新建态为空对象）。
   *
   * 为什么留着：表单只认识十几个字段，而 params 会随功能迭代加新键（`expr`
   * 就是第一个）。提交时从这份原始对象展开、只覆盖表单真正编辑过的字段，
   * 未知字段才能原样活下去——否则每次在 UI 里改个名字，后端的新配置就被抹掉。
   */
  paramsRaw: Record<string, unknown>
}

/** RuleDraft 中走数值输入（v-model.number）的字段。 */
type NumericDraftKey = 'intervalOverride'

const draftErrors = reactive<{ name: string; keyword: string; tagName: string }>({
  name: '',
  keyword: '',
  tagName: '',
})

function emptyDraft(): RuleDraft {
  return {
    name: '',
    kind: 1,
    tagName: '',
    keyword: '',
    minRating: 0,
    includedCategories: [...CATEGORY_ORDER],
    sort: 0,
    includeTags: [],
    excludeTags: [],
    language: '',
    uploader: '',
    titleRegex: '',
    ambiguousPolicy: 'DOWNLOAD',
    label: 0,
    intervalOverride: null,
    enabled: true,
    llmHint: null,
    paramsRaw: {},
  }
}

const draft = reactive<RuleDraft>(emptyDraft())

/* ------------------------- 逻辑表达式（expr） ---------------------------- */

/**
 * 表达式文本框的原始内容（**不是**解析后的对象）。
 *
 * 必须存文本：用户写到一半的 JSON 是不合法的，用对象做 v-model 会在每次
 * 输入时把他的手稿打回上一次的合法版本——那比不支持编辑还气人。
 */
const exprText = ref('')

/** 表达式区块是否展开（长文本框默认收起，避免压住常用字段）。 */
const exprOpen = ref(false)

/** 实时解析结果：输入即校验，submit 也靠它做闸门。 */
const exprResult = computed(() => parseRuleExpr(exprText.value))

/** 空文本框不算错误——「留空 = 不启用」是这套 UI 的默认态。 */
const exprError = computed(() => {
  if (!exprText.value.trim()) return ''
  return exprResult.value.ok ? '' : exprResult.value.error
})

/** 合法时给出人话摘要（回复任务书里那句「满足…且不满足…」）。 */
const exprDescription = computed(() =>
  exprResult.value.ok ? describeRuleExpr(exprResult.value.value) : '',
)

/** 提交用的值：空 → null（照旧走扁平字段）。 */
const exprValue = computed<RuleExpr | null>(() =>
  exprText.value.trim() && exprResult.value.ok ? exprResult.value.value : null,
)

/**
 * 表达式是否真的接管判定。
 *
 * 判断条件是「解析通过」而不是「非空」：写到一半的 JSON 不接管任何东西，
 * 此时摘要继续描述扁平字段才是诚实的（否则输入框空着一个字就宣告"分类不再生效"）。
 */
const exprActive = computed(() => exprValue.value !== null)

/**
 * 配置摘要：把当前草稿翻译成「这条规则实际会下载什么」。
 *
 * 用户反馈「输入框大小不一，看不出少填了什么」——与其靠视觉判断，不如直接把
 * 规则的行为用人话列出来：命中什么、怎么排除、什么情况下会犹豫。
 */
const ruleSummary = computed(() => {
  const lines: string[] = []

  // 1) 来源
  if (draft.kind === 0) {
    lines.push(`来源：EH 订阅标签流「${draft.tagName.trim() || '（未填）'}」`)
  } else if (draft.keyword.trim()) {
    lines.push(`来源：关键词「${draft.keyword.trim()}」的搜索结果`)
  } else {
    lines.push('来源：EH 订阅标签流全量（广进模式，不锁关键词）')
  }

  // 2) 分类
  const included = draft.includedCategories
  if (exprActive.value) {
    // 表达式生效时分类/评分/标签全被跳过——照旧列出来会让人以为两者叠加。
    lines.push('分类：由下面的逻辑表达式决定（本页的分类/评分/标签不再生效）')
  } else if (included.length === 0) {
    lines.push('分类：全不选 → 不会下载任何作品')
  } else if (included.length >= 10) {
    lines.push('分类：不限')
  } else {
    lines.push(`分类：${included.join('、')}`)
  }

  // 3) 附加筛选
  if (exprActive.value) {
    lines.push(`判定：${exprDescription.value}`)
  } else {
    const filters: string[] = []
    if (draft.includeTags.length > 0) filters.push(`必含标签 ${draft.includeTags.join('、')}`)
    if (draft.excludeTags.length > 0) filters.push(`排除标签 ${draft.excludeTags.join('、')}`)
    if (draft.minRating > 0) filters.push(`评分 ≥ ${draft.minRating}`)
    if (draft.language.trim()) filters.push(`语言 ${draft.language.trim()}`)
    if (draft.uploader.trim()) filters.push(`上传者 ${draft.uploader.trim()}`)
    if (draft.titleRegex.trim()) filters.push(`标题正则 /${draft.titleRegex.trim()}/`)
    lines.push(filters.length > 0 ? `筛选：${filters.join('，')}` : '筛选：无（全部通过）')
  }

  // 4) 模糊处置
  lines.push(
    draft.ambiguousPolicy === 'skip'
      ? '资料不全：只记录，不下载'
      : '资料不全：照常下载',
  )
  lines.push(draft.enabled ? '状态：启用，下一个调度周期开始运行' : '状态：停用')

  return lines
})

/** 明显会出问题、或与用户意图不符的配置，点名提示。 */
const ruleWarnings = computed(() => {
  const out: string[] = []
  // 表达式生效时扁平字段一律不参与判定，针对它们的告警全是噪音。
  if (!exprActive.value) {
    if (draft.includedCategories.length === 0) {
      out.push('没有选中任何分类，这条规则永远不会下载')
    }
    if (draft.kind === 1 && !draft.keyword.trim() && draft.includeTags.length === 0 &&
        draft.excludeTags.length === 0 && draft.minRating === 0 &&
        !draft.language.trim() && !draft.uploader.trim() && !draft.titleRegex.trim()) {
      out.push('没有任何筛选条件，会把它能看到的所有作品都下载下来')
    }
    if (draft.titleRegex.trim()) {
      try {
        new RegExp(draft.titleRegex.trim())
      } catch {
        out.push('标题正则语法有误，保存后该规则不会命中任何作品')
      }
    }
  }
  return out
})


/** CategoryTable 的 v-model（正向语义：点亮的才要）。 */
const draftCategories = computed<GalleryCategory[]>({
  get: () => draft.includedCategories,
  set: (next) => {
    draft.includedCategories = [...next]
  },
})

/** 高级条件默认收起：绝大部分规则只填关键词 + 筛选。 */
const advancedOpen = ref(false)

const dialogTitle = computed(() => (dialogMode.value === 'create' ? '添加规则' : '编辑规则'))

const canSubmit = computed(() => {
  if (!draft.name.trim()) return false
  if (draft.kind === 0 && !draft.tagName.trim()) return false
  // 关键词**允许留空** = 广进模式：不锁关键词，列表里的条目全部进入筛选，
  // 只由分类/评分/标签/语言把关（后端 hasNoPredicate 会返回 ACCEPT）。
  // 表达式写了但不合法 = 提交上去会被后端拒，这里先拦住（错误文案已在文本框下方）。
  if (exprText.value.trim() && !exprResult.value.ok) return false
  return true
})

function openCreate(): void {
  Object.assign(draft, emptyDraft())
  draftErrors.name = ''
  draftErrors.keyword = ''
  draftErrors.tagName = ''
  exprText.value = ''
  advancedOpen.value = false
  exprOpen.value = false
  dialogMode.value = 'create'
  dialogOpen.value = true
}

function openEdit(rule: SubscriptionRuleRow): void {
  Object.assign(draft, emptyDraft())
  draft.id = rule.id
  draft.name = rule.name
  draft.kind = rule.kind
  draft.enabled = rule.enabled
  if (typeof rule.label === 'number') draft.label = rule.label
  if (typeof rule.intervalOverride === 'number') draft.intervalOverride = rule.intervalOverride
  // llmHint 在表单里没有输入框，但它是规则的一部分——原样带回，别在保存时抹掉。
  draft.llmHint = typeof rule.llmHint === 'string' ? rule.llmHint : null
  const p = rule.params
  // 原始 params 整份带走：buildPayload 从它展开，未知字段（含 expr）才不会丢。
  draft.paramsRaw = { ...(rule.params as unknown as Record<string, unknown>) }
  if (p.keyword) draft.keyword = p.keyword
  if (typeof p.minRating === 'number' && p.minRating > 0) draft.minRating = p.minRating
  if (typeof p.sort === 'number') draft.sort = p.sort
  if (Array.isArray(p.includeTags) && p.includeTags.length) draft.includeTags = [...p.includeTags]
  if (Array.isArray(p.excludeTags) && p.excludeTags.length) draft.excludeTags = [...p.excludeTags]
  if (typeof p.language === 'string') draft.language = p.language
  if (typeof p.uploader === 'string') draft.uploader = p.uploader
  if (typeof p.titleRegex === 'string') draft.titleRegex = p.titleRegex
  if (p.ambiguousPolicy === 'SKIP') draft.ambiguousPolicy = 'SKIP'
  // 后端的 category 是排除位掩码；UI 上翻成正向的"要哪些分类"。
  draft.includedCategories = maskToIncluded(typeof p.category === 'number' ? p.category : 0)
  // SUB_TAG 规则：标签名写入 keyword（后端 params.keyword 即拉取流键）。
  if (rule.kind === 0 && p.keyword) draft.tagName = p.keyword
  // 表达式回显成「格式化后的 JSON」：库里是压缩过的一行，直接塞进文本框
  // 谁也看不清；用户要改的是结构，缩进能让分支对齐。
  exprText.value = p.expr ? formatExprForEditing(p.expr) : ''
  // 已存了表达式就自动展开——否则编辑时看不到「真正生效的是它」。
  exprOpen.value = Boolean(exprText.value)
  advancedOpen.value = Boolean(
    draft.sort || draft.language || draft.uploader || draft.titleRegex,
  )
  draftErrors.name = ''
  draftErrors.keyword = ''
  draftErrors.tagName = ''
  dialogMode.value = 'edit'
  dialogOpen.value = true
}

/** 表达式 → 编辑用文本（2 空格缩进；本身就是字符串等异常形态则原样）。 */
function formatExprForEditing(raw: unknown): string {
  try {
    return JSON.stringify(raw, null, 2)
  } catch {
    return ''
  }
}

function closeDialog(): void {
  dialogOpen.value = false
}

/* ------------------------------- save flow -------------------------------- */

/** 保存防抖（600ms，同 AdminProcessing 的 pendingPayload 模式）。 */
let saveTimer: number | undefined
let pendingSave: (() => Promise<void>) | null = null

function scheduleSave(fn: () => Promise<void>): void {
  pendingSave = fn
  if (saveTimer) window.clearTimeout(saveTimer)
  saveTimer = window.setTimeout(() => {
    saveTimer = undefined
    const fn = pendingSave
    pendingSave = null
    if (fn) void fn()
  }, 600)
}

function flushPendingSave(): void {
  if (saveTimer) {
    window.clearTimeout(saveTimer)
    saveTimer = undefined
  }
  const fn = pendingSave
  pendingSave = null
  if (fn) void fn()
}

/**
 * 草稿 → 保存请求体。
 *
 * **从原始 params 展开，再覆盖表单编辑过的字段**——这是这次修复的核心。
 *
 * 早先这里是从零重构（每个字段挨个赋值），后果有两个，都是静默的：
 *   1. 表单不认识的键被整份丢弃。后端新增的 `expr` 会在用户在 UI 里改个名字
 *      的瞬间消失，规则行为随之改变，而用户什么提示都看不到。
 *   2. `advanceSearch` / `pageFrom` / `pageTo` / `llmHint` 被硬编码成
 *      0/0/0/null，把库里存着的值一起擦掉（这几项表单里根本没有对应输入框）。
 *
 * 所以现在的规矩是：**只有表单真正拥有的字段才写**，其余一律沿用原值。
 * 新增字段时也必须遵守——默认值写在 emptyDraft，不要写在这里。
 */
function buildPayload(): SubscriptionSaveRequest | null {
  const name = draft.name.trim()
  if (!name) return null
  const keyword = draft.kind === 0 ? draft.tagName.trim() : draft.keyword.trim()
  if (draft.kind === 0 && !keyword) return null
  // 关键词规则**允许留空** = 广进模式：不锁关键词，列表里的条目全部进入筛选，
  // 只由分类/评分/标签/语言这些条件把关。后端 `hasNoPredicate()` 对空参数返回
  // ACCEPT（纯拉取流），所以这里不必造假关键词。

  // 未知键（含 expr）先整份铺开，随后逐个被表单字段覆盖。
  // 类型断言有边界：paramsRaw 来自 API 层（可能含任意键），而 payload 只声明了
  // 已知字段——这正是我们要保留「未知键也原样发回去」的意图，故不逐键过滤。
  const base = { ...draft.paramsRaw } as Record<string, unknown>

  const payload = {
    ...base,
    name,
    kind: draft.kind,
    keyword,
    // 分类仍是后端的排除位掩码，由 UI 的"包含分类"折算而来（全选 = 0）。
    category: includedToMask(draft.includedCategories),
    minRating: draft.minRating,
    sort: draft.sort,
    language: draft.language.trim() || null,
    uploader: draft.uploader.trim() || null,
    includeTags: [...draft.includeTags],
    excludeTags: [...draft.excludeTags],
    titleRegex: draft.titleRegex.trim() || null,
    enabled: draft.enabled,
    label: draft.label,
    intervalOverride: draft.intervalOverride,
    ambiguousPolicy: draft.ambiguousPolicy,
    // 表单没有 llmHint 输入框 → 沿用原值（新建态为 null）。
    llmHint: draft.llmHint,
    // 表达式：空文本框 → null（**显式清空**，否则旧表达式会跟着原始 params 复活）。
    expr: exprValue.value,
  } as SubscriptionSaveRequest

  if (draft.id !== undefined && draft.id !== null) {
    payload.id = draft.id
  } else {
    // 新建态没有原始 params 可选，缺省值补齐在这里——只补**确实没有**的键，
    // 不去覆盖库里存着的值（这正是上面那段注释说的规矩）。
    Object.assign(payload, {
      advanceSearch: base.advanceSearch ?? 0,
      pageFrom: base.pageFrom ?? 0,
      pageTo: base.pageTo ?? 0,
    })
  }

  return payload
}

async function submitDialog(): Promise<void> {
  const payload = buildPayload()
  if (!payload) {
    if (!draft.name.trim()) draftErrors.name = '名称不能为空'
    else if (draft.kind === 0) draftErrors.tagName = '标签名不能为空'
    return
  }
  // canSubmit 已经禁用了按钮，但键盘回车/程序调用仍可能走到这里：表达式不合法时
  // 绝不提交——存进去的表达式后端会在下一轮刷新才报错。
  if (exprText.value.trim() && !exprResult.value.ok) {
    showSnack('逻辑表达式有误，请先修正')
    return
  }
  // 编辑态：即时保存（防抖）；新建态：立即提交（避免用户等待感）。
  if (dialogMode.value === 'edit') {
    scheduleSave(async () => {
      await saveRule(payload)
    })
    closeDialog()
  } else {
    await saveRule(payload)
  }
}

async function saveRule(payload: SubscriptionSaveRequest): Promise<void> {
  // 回滚快照（同 AdminFilterSlots 模式：失败还原 + snackbar）。
  const snapshot = [...rules.value]
  try {
    await subscriptionApi.save(payload)
    await Promise.all([loadRules(), loadFeedback()])
    showSnack('规则已保存')
  } catch (error) {
    console.error('[ServerSubscriptionSettings] failed to save rule', error)
    rules.value = snapshot
    const code = (error as { response?: { data?: { error?: { code?: string; message?: string } } } })?.response?.data?.error
    if (code?.code === 'RULE_NAME_EXISTS') {
      showSnack('规则名已存在')
    } else if (code?.message) {
      showSnack(`保存失败：${code.message}`)
    } else {
      showSnack('保存失败，已还原')
    }
  }
}

/* ------------------------------- delete flow ------------------------------ */

const deleteTarget = ref<SubscriptionRuleRow | null>(null)
const deleting = ref(false)

function askDelete(rule: SubscriptionRuleRow): void {
  deleteTarget.value = rule
}

async function confirmDelete(): Promise<void> {
  const target = deleteTarget.value
  if (!target || deleting.value) return
  deleting.value = true
  try {
    await subscriptionApi.delete(target.id)
    await Promise.all([loadRules(), loadFeedback()])
    showSnack(`已删除「${target.name}」`)
    deleteTarget.value = null
  } catch (error) {
    console.error('[ServerSubscriptionSettings] failed to delete rule', error)
    showSnack('删除失败，请重试')
  } finally {
    deleting.value = false
  }
}

/* --------------------------- 导出 / 导入 JSON ----------------------------- */

/**
 * 复制整条规则到剪贴板（导出）。
 *
 * 走服务端 `/export` 而不是把列表行 JSON 化：导出文件带 `schemaVersion`，导入
 * 侧靠它识别结构版本；自己在前端拼一份就少这一层，将来改结构时就没法兼容。
 */
async function exportRule(rule: SubscriptionRuleRow): Promise<void> {
  const file = await subscriptionApi.exportRule(rule.id)
  if (!file) {
    showSnack('导出失败，请重试')
    return
  }
  const ok = await copyText(JSON.stringify(file, null, 2))
  showSnack(ok ? `已复制「${rule.name}」的 JSON` : '复制失败，剪贴板不可用')
}

/**
 * 剪贴板写入：`navigator.clipboard` 只在 HTTPS/localhost 存在，而本应用常被
 * 部署在内网 http 上——那种环境下只写 clipboard API，按钮会静默失效。
 * 回退方案（临时 textarea + execCommand）与 GalleryDetailPane 的分享同源。
 */
async function copyText(text: string): Promise<boolean> {
  if (navigator.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(text)
      return true
    } catch {
      /* 权限被拒或非安全上下文：落到下面的 textarea 方案 */
    }
  }
  try {
    const area = document.createElement('textarea')
    area.value = text
    area.setAttribute('readonly', '')
    area.style.position = 'fixed'
    area.style.left = '-9999px'
    area.style.opacity = '0'
    document.body.appendChild(area)
    area.select()
    area.setSelectionRange(0, text.length)
    const ok = document.execCommand('copy')
    document.body.removeChild(area)
    return ok
  } catch {
    return false
  }
}

const importOpen = ref(false)
const importText = ref('')
const importing = ref(false)

/** 解析后的导入预览；null = 还没粘对东西。 */
interface ImportPreview {
  payload: SubscriptionImportRequest
  name: string
  kindLabel: string
  summary: string
  exprSummary: string
}

const importError = ref('')
const importPreview = ref<ImportPreview | null>(null)

function openImport(): void {
  importText.value = ''
  importError.value = ''
  importPreview.value = null
  importing.value = false
  importOpen.value = true
}

function closeImport(): void {
  importOpen.value = false
}

/**
 * 边粘边解析（textarea 的 @input 走这里）。
 *
 * 不校验到「一定能导入」才给预览——只做本地结构检查，其余交给后端：它才是
 * 字段语义的权威（比如 kind 范围、重名）。本地能挡住的是「粘错了东西」，
 * 那才是最高频的错误。
 */
function parseImportText(): void {
  importError.value = ''
  importPreview.value = null
  const raw = importText.value.trim()
  if (!raw) return

  let parsed: unknown
  try {
    parsed = JSON.parse(raw)
  } catch (error) {
    importError.value = `JSON 无法解析：${(error as Error).message}`
    return
  }
  if (typeof parsed !== 'object' || parsed === null) {
    importError.value = '内容不是一个 JSON 对象'
    return
  }

  const outer = parsed as Record<string, unknown>
  // 兼容两种粘贴：完整导出文件 {schemaVersion, rule} 与裸规则对象。
  const ruleSource = 'rule' in outer ? outer.rule : outer
  if (typeof ruleSource !== 'object' || ruleSource === null) {
    importError.value = '缺少 rule 字段'
    return
  }
  const rule = ruleSource as Record<string, unknown>
  const name = typeof rule.name === 'string' ? rule.name.trim() : ''
  if (!name) {
    importError.value = '规则缺少 name'
    return
  }
  const kind = normalizeKindValue(typeof rule.kind === 'number' ? rule.kind : Number(rule.kind))
  const params = (typeof rule.params === 'object' && rule.params !== null
    ? rule.params
    : {}) as RuleParams

  // 表达式同样在本地过一遍：后端会拒（400 EXPR_INVALID），但用户更想在这里
  // 就看到「哪一段写错了」，而不是等一次往返。
  let exprSummary = ''
  if (params.expr) {
    const result = validateRuleExpr(params.expr)
    if (!result.ok) {
      importError.value = `表达式有误：${result.error}`
      return
    }
    exprSummary = describeRuleExpr(result.value)
  }

  importPreview.value = {
    payload: {
      // schemaVersion 原样带上（缺省按 1，与后端同一约定）；后端只读 rule。
      schemaVersion: typeof outer.schemaVersion === 'number' ? outer.schemaVersion : 1,
      rule: ruleSource as SubscriptionRuleDto,
    },
    name,
    kindLabel: kindLabel(kind),
    // 有表达式时摘要只讲表达式——导入的是它的行为，不是扁平字段。
    summary: exprSummary || describeRuleParams(kind, params),
    exprSummary,
  }
}

async function confirmImport(): Promise<void> {
  const preview = importPreview.value
  if (!preview || importing.value) return
  importing.value = true
  try {
    await subscriptionApi.importRule(preview.payload)
    await Promise.all([loadRules(), loadFeedback()])
    showSnack(`已导入「${preview.name}」`)
    importOpen.value = false
  } catch (error) {
    console.error('[ServerSubscriptionSettings] failed to import rule', error)
    const code = (error as { response?: { data?: { error?: { code?: string; message?: string } } } })
      ?.response?.data?.error
    // 409 重名与 400 表达式非法都要说清楚——否则用户只看到"什么都没发生"。
    if (code?.code === 'RULE_NAME_EXISTS') {
      importError.value = '已有同名规则，请先改个名字再导入（导出文件里的 name 字段）'
    } else if (code?.code === 'EXPR_INVALID') {
      importError.value = `表达式被服务器拒绝：${code.message ?? ''}`
    } else if (code?.message) {
      importError.value = `导入失败：${code.message}`
    } else {
      importError.value = '导入失败，请重试'
    }
  } finally {
    importing.value = false
  }
}

onBeforeUnmount(() => {
  flushPendingSave()
})
</script>

<style scoped>
/* Scene shell — content column lives inside SettingsLayout. */
.sub-rules {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  background: var(--color-bg);
}

.sub-rules__column {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
}

.sub-rules__header {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 20px var(--keyline-margin) 0;
}

.sub-rules__title {
  margin: 0;
  font-size: clamp(17px, 20px, 24px);
  font-weight: 600;
  letter-spacing: 0.01em;
  color: var(--text-color-primary);
}

.sub-rules__status {
  font-size: var(--text-super-small, 12px);
  color: var(--text-color-secondary);
}

.sub-rules__link {
  margin-left: auto;
  padding: 4px 10px;
  border-radius: var(--card-radius);
  color: var(--color-primary-dark);
  font-size: var(--text-small, 13px);
  font-weight: 600;
  text-decoration: none;
}

.sub-rules__link:hover {
  background: var(--color-surface);
  text-decoration: underline;
}

.sub-rules__desc {
  margin: 6px var(--keyline-margin) 0;
  font-size: var(--text-small);
  color: var(--text-color-secondary);
  line-height: 1.5;
}

.sub-rules__empty {
  margin: 0;
  padding: 28px var(--keyline-margin, 16px);
  text-align: center;
  font-size: var(--text-small);
  color: var(--text-color-secondary);
}

.sub-rules__actions {
  display: flex;
  justify-content: flex-end;
  padding: 16px var(--keyline-margin, 16px);
}

/* 手机端拉黑：只读分组，每组一行标签 chips。 */
.block-empty {
  margin: 0;
  padding: 20px var(--keyline-margin, 16px);
  text-align: center;
  font-size: var(--text-small);
  color: var(--text-color-secondary);
}

.block-group-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 4px var(--keyline-margin, 16px) 16px;
}

.block-group {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.block-group__label {
  font-size: var(--text-super-small, 12px);
  font-weight: 600;
  color: var(--text-color-secondary);
}

.block-group__chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.block-group__chip {
  padding: 3px 10px;
  border: 1px solid var(--divider-color);
  border-radius: 999px;
  background: var(--color-surface);
  font-size: var(--text-super-small, 12px);
  color: var(--text-color-primary);
  word-break: break-all;
}

/* 拉黑区块的折叠按钮：376 条 chips 会把规则列表顶出屏幕，默认收起。 */
.block-collapse {
  padding: 3px 10px;
  border: 1px solid var(--divider-color);
  border-radius: 999px;
  background: transparent;
  color: var(--color-accent);
  font-size: var(--text-super-small, 12px);
  cursor: pointer;
}

.block-collapse:hover {
  background: var(--color-surface);
}

/* 拉黑分类分页签：上传者 / 标签 / …，数量随标签一起显示。 */
.block-tabs {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin: 10px 0;
}

/* 拉黑条目搜索框：与列表同宽，输入即过滤。 */
.block-search {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
  padding: 6px 10px;
  border: 1px solid var(--divider-color);
  border-radius: 8px;
  background: var(--color-surface);
}

.block-search__input {
  flex: 1;
  min-width: 0;
  border: none;
  background: transparent;
  color: var(--text-color-primary);
  font-size: var(--text-super-small, 12px);
  outline: none;
}

.block-search__clear {
  display: inline-flex;
  padding: 0;
  border: none;
  background: transparent;
  color: var(--text-color-secondary);
  cursor: pointer;
}

/* 高度上限 + 内部滚动：258 条 chips 铺满桌面会把整页顶走。
   做成明确的滚动面板（描边 + 圆角 + 内边距），避免看起来像内容被裁掉。 */
.block-scroll {
  max-height: 320px;
  overflow-y: auto;
  padding: 10px;
  border: 1px solid var(--divider-color);
  border-radius: 8px;
  background: var(--color-bg);
  /* 底部渐变提示还有内容；不遮挡最后一行（用 padding 撑出空间）。 */
  scrollbar-width: thin;
  outline: none;
}

.block-scroll > .block-group__chips {
  padding-bottom: 4px;
}

.block-scroll:focus-visible {
  outline: 2px solid var(--color-accent);
  outline-offset: 2px;
}

/* 标签的命名空间二级筛选：比主分页签轻一档，视觉上从属。 */
.block-ns {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 10px;
  padding-bottom: 10px;
  border-bottom: 1px dashed var(--divider-color);
}

.block-ns__chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 3px 10px;
  border: 1px solid transparent;
  border-radius: 999px;
  background: var(--color-surface);
  color: var(--text-color-secondary);
  font-size: var(--text-super-small, 12px);
  cursor: pointer;
}

.block-ns__chip:hover {
  border-color: var(--divider-color);
}

.block-ns__chip--active {
  border-color: var(--color-accent);
  color: var(--color-accent);
  font-weight: 500;
}

.block-ns__count {
  opacity: 0.7;
  font-variant-numeric: tabular-nums;
}

/* 结果计数：当前筛出多少 / 该类共多少。 */
.block-count {
  margin: 0 0 8px;
  font-size: var(--text-super-small, 12px);
  color: var(--text-color-secondary);
  font-variant-numeric: tabular-nums;
}

.block-tabs__tab {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 12px;
  border: 1px solid var(--divider-color);
  border-radius: 999px;
  background: transparent;
  color: var(--text-color-secondary);
  font-size: var(--text-super-small, 12px);
  cursor: pointer;
}

.block-tabs__tab--active {
  border-color: var(--color-accent);
  background: var(--color-accent);
  color: #fff;
}

.block-tabs__count {
  padding: 0 6px;
  border-radius: 999px;
  background: var(--translucent-bg);
  font-variant-numeric: tabular-nums;
  font-size: var(--text-super-small, 12px);
}

.block-tabs__tab--active .block-tabs__count {
  background: rgba(255, 255, 255, 0.25);
}

/* 标题右侧的词库刷新：低调的描边小按钮，不抢「添加规则」的主次。 */
.sub-rules__dict {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 4px 10px;
  border: 1px solid var(--divider-color);
  border-radius: 999px;
  background: transparent;
  color: var(--text-color-secondary);
  font-size: var(--text-super-small, 12px);
  cursor: pointer;
}

.sub-rules__dict:hover:not(:disabled) {
  color: var(--color-primary-text);
  border-color: var(--color-primary);
}

.sub-rules__dict:disabled {
  opacity: 0.6;
  cursor: default;
}

/* --------------------------------- rule row ------------------------------- */

.rule-row {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 14px var(--keyline-margin, 16px);
  border-bottom: 1px solid var(--color-divider);
}

.rule-row:last-child {
  border-bottom: none;
}

.rule-row__info {
  flex: 1 1 auto;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.rule-row__head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.rule-row__name {
  font-size: clamp(13px, 14px, 16px);
  font-weight: 700;
  color: var(--text-color-primary);
}

.rule-row__badge {
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  border-radius: var(--card-radius);
  font-size: var(--text-super-small, 12px);
  background: var(--color-surface);
  color: var(--text-color-secondary);
}

.rule-row__badge--on {
  background: color-mix(in srgb, var(--color-primary) 14%, transparent);
  color: var(--color-primary-dark);
}

.rule-row__badge--off {
  opacity: 0.6;
}

.rule-row__badge--conv {
  background: color-mix(in srgb, var(--color-accent) 16%, transparent);
  color: var(--color-accent);
  font-weight: 700;
}

.rule-row__summary {
  margin: 2px 0 0;
  font-size: var(--text-small, 13px);
  color: var(--text-color-primary);
  overflow-wrap: anywhere;
}

.rule-row__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 14px;
  font-size: var(--text-super-small, 12px);
  color: var(--text-color-secondary);
}

.rule-row__result {
  overflow-wrap: anywhere;
}

.rule-row__result--error {
  color: var(--color-error);
}

.rule-row__progress {
  margin: 0;
  font-size: var(--text-super-small, 12px);
  color: var(--color-primary-dark);
}

.rule-row__actions {
  flex: 0 0 auto;
  display: flex;
  gap: 2px;
}

.rule-row__btn {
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

.rule-row__btn:hover:not(:disabled) {
  background: var(--color-surface);
}

.rule-row__btn:disabled {
  opacity: 0.4;
  cursor: default;
}

.rule-row__btn--danger {
  color: var(--color-error);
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
  width: min(720px, 100%);
  max-height: calc(100dvh - 48px);
  overflow-y: auto;
  padding: 20px 20px 12px;
  border-radius: var(--card-radius);
  background: var(--color-background-floating);
  box-shadow: 0 8px 24px var(--shadow-color);
}

.dialog__head {
  margin-bottom: 14px;
}

.dialog__title {
  margin: 0 0 4px;
  font-size: clamp(16px, 18px, 22px);
  font-weight: 700;
  color: var(--text-color-primary);
}

.dialog__lead {
  margin: 0;
  font-size: var(--text-super-small, 12px);
  color: var(--text-color-secondary);
}

.dialog__body {
  margin: 0 0 16px;
  font-size: clamp(13px, 14px, 16px);
  color: var(--text-color-secondary);
  line-height: 1.5;
}

.dialog__form {
  display: flex;
  flex-direction: column;
  gap: 18px;
}

/* 分组：每组有标题 + 分隔，字段不再平铺成一片。 */
.dialog__group {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding-top: 16px;
  border-top: 1px solid var(--color-divider);
}

.dialog__group:first-of-type {
  padding-top: 0;
  border-top: none;
}

.dialog__group-title {
  margin: 0;
  font-size: var(--text-small, 13px);
  font-weight: 700;
  letter-spacing: 0.04em;
  text-transform: uppercase;
  color: var(--color-primary-dark);
}

/* 行：宽屏并排，窄屏自动落成单列。 */
.dialog__row {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 12px;
  align-items: start;
}

.dialog__field {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-width: 0;
}

.dialog__field--inline {
  flex-direction: row;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-height: var(--field-height, 48px);
}

.dialog__field-label {
  font-size: var(--text-small, 13px);
  font-weight: 600;
  color: var(--text-color-primary);
}

.dialog__toggle {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  align-self: flex-start;
  padding: 6px 12px 6px 8px;
  border: 1px solid var(--color-divider);
  border-radius: var(--field-radius, var(--card-radius));
  background: transparent;
  color: var(--text-color-secondary);
  font-size: var(--text-small, 13px);
  font-weight: 600;
  cursor: pointer;
  transition: background-color 150ms var(--ease-decelerate-quart);
}

.dialog__toggle:hover {
  background: var(--color-surface);
}

.dialog__advanced {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 12px;
  border-radius: var(--field-radius, var(--card-radius));
  background: var(--color-surface);
}

/* CategoryTable 复用搜索页组件：这里只去掉它的面板外壳。 */
.dialog__field :deep(.category-table) {
  margin: 0;
}

.dialog__hint {
  margin: 0;
  font-size: var(--text-super-small, 12px);
  color: var(--text-color-secondary);
}

/* 跨整行的说明（广进模式警示）：占满对话框宽度，不挤在输入框旁边。 */
.dialog__hint--wide {
  grid-column: 1 / -1;
  margin-top: 6px;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--color-surface);
  line-height: 1.5;
}

/* 折叠按钮上的「已启用」徽标：不用展开就知道这条规则走的是表达式。 */
.dialog__toggle-badge {
  padding: 1px 7px;
  border-radius: 999px;
  background: color-mix(in srgb, var(--color-accent) 16%, transparent);
  color: var(--color-accent);
  font-size: var(--text-super-small);
  font-weight: 700;
}

/* --------------------------- 逻辑表达式（JSON） --------------------------- */

.expr {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px;
  border-radius: var(--field-radius, var(--card-radius));
  background: var(--color-surface);
}

/* 等宽字体不是装饰：JSON 的分支靠缩进辨认，比例字体下 of[1] 和 of[ 1] 一样难读。 */
.expr__input {
  width: 100%;
  padding: 10px;
  border: 1px solid var(--color-divider);
  border-radius: var(--field-radius, var(--card-radius));
  background: var(--color-background-floating);
  color: var(--text-color-primary);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: var(--text-super-small);
  line-height: 1.5;
  resize: vertical;
  box-sizing: border-box;
}

.expr__input:focus {
  outline: none;
  border-color: var(--color-accent);
}

/* 错误态描边沿用 AppTextField 的红色语义，用户不必读文案也知道哪块不对。 */
.expr__input--error {
  border-color: var(--color-error, #b00020);
}

.expr__input--tall {
  min-height: 180px;
}

/* 错误文案：路径在前，等宽渲染，方便对着文本框数 of[1]。 */
.expr__error {
  margin: 0;
  color: var(--color-error, #b00020);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: var(--text-super-small);
  line-height: 1.5;
  overflow-wrap: anywhere;
}

/* 人话摘要：合法时的即时回执，回答「我写的这段到底会下什么」。 */
.expr__summary {
  margin: 0;
  padding: 8px 10px;
  border-radius: 8px;
  background: color-mix(in srgb, var(--color-accent) 10%, transparent);
  color: var(--text-color-primary);
  font-size: var(--text-super-small);
  line-height: 1.6;
}

/* 导入预览：确认前把「将新建什么」摊开，避免盲确认。 */
.import-preview {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 12px;
  border-radius: var(--field-radius, var(--card-radius));
  background: var(--color-surface);
}

.import-preview__expr {
  color: var(--text-color-primary);
  overflow-wrap: anywhere;
}

/* 配置摘要：把规则的实际行为列成人话，回答「我现在会下什么」。 */
.summary__list {
  margin: 0;
  padding: 0;
  list-style: none;
}

.summary__item {
  padding: 3px 0;
  font-size: var(--text-super-small, 12px);
  color: var(--text-color-secondary);
  line-height: 1.5;
}

.summary__warn {
  margin: 8px 0 0;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--color-surface);
  color: var(--color-red-500);
  font-size: var(--text-super-small, 12px);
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

/* 导入按钮：描边而非填充——它是次要入口（多数人从「添加规则」开始），
   但要比纯文字按钮更容易被发现。 */
.btn-text--outline {
  margin-right: 8px;
  padding: 8px 16px;
  border: 1px solid var(--color-divider);
  color: var(--text-color-primary);
  font-weight: 600;
}

.btn-text--outline:hover {
  border-color: var(--color-accent);
  color: var(--color-accent);
}

/* --------------------------------- snackbar -------------------------------- */

.sub-rules__snackbar {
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
