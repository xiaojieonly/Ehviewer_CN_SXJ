package com.hippo.anotherviewer.client;

import com.hippo.anotherviewer.client.data.GalleryInfo;

import java.util.List;

/**
 * 列表过滤器的共享入口（core 侧）。
 *
 * 语义与 Android 端 `client/SiteFilter.java` **逐条一致**，但去掉了那边的三处
 * Android 依赖（`android.util.Log` / `SiteDB` / 生成的 `dao.Filter`），改由外部
 * 通过 {@link #install(List)} 注入一组已归一化的 {@link Rule}。这样同一个过滤
 * 实现既能被 Android 用、也能被纯 JVM 的 `anotherviewer-web` 用。
 *
 * 过滤点由 {@link SiteEngine#fillGalleryList} 在列表解析之后统一调用：标题与
 * 上传者在拉取标签之前先过一遍（省掉一次 gdata 补标签请求），标签与命名空间
 * 在标签就位之后再过一遍。**只在列表路径生效**——详情页、图片页、阅读器都不
 * 经过这里，所以"用户直接打开某个画廊"永远不受拉黑影响。
 *
 * 默认状态没有任何规则（{@link #getInstance()} 返回恒真的空实例），因此任何
 * 没有显式注入过滤器的调用方行为不变。
 */
public class SiteFilter {

    /** 过滤模式：与 Android `SiteFilter.MODE_*` 和同步上行的 `filter.type` 同值。 */
    public static final int MODE_TITLE = 0;
    public static final int MODE_UPLOADER = 1;
    public static final int MODE_TAG = 2;
    public static final int MODE_TAG_NAMESPACE = 3;

    private static final SiteFilter EMPTY = new SiteFilter();

    private static volatile SiteFilter sInstance = EMPTY;

    private final List<Rule> mRules;

    private SiteFilter() {
        this.mRules = java.util.Collections.emptyList();
    }

    private SiteFilter(List<Rule> rules) {
        this.mRules = rules;
    }

    public static SiteFilter getInstance() {
        return sInstance;
    }

    /**
     * 用一个规则集替换当前实例（传空即恢复恒真）。调用方负责归一化文本：
     * 标题/标签/命名空间按小写比较，上传者按大小写不敏感比较。
     *
     * 同时刷新 {@link SiteEngine#sSiteFilter}——列表路径读的是那个静态字段，
     * 漏掉它会让注入静默无效。
     */
    public static void install(List<Rule> rules) {
        sInstance = (rules == null || rules.isEmpty()) ? EMPTY : new SiteFilter(rules);
        SiteEngine.sSiteFilter = sInstance;
    }

    /** 恢复"不筛任何东西"的默认状态（主要给测试用）。 */
    public static void reset() {
        install(null);
    }

    /**
     * 外部消费者（订阅规则引擎）是否也需要标签。
     *
     * 列表页只渲染标签预览子集，规则里的标签谓词要准确就必须走 gdata API 补拉
     * （拿到全量标签）。原先这个决定只由「拉黑列表里有没有标签类型」触发，
     * 导致「没设标签拉黑、只写了标签规则」时补拉不会发生，标签谓词静默失明。
     */
    private static volatile boolean sTagsConsumedByRules = false;

    /** 由服务端在规则用到标签谓词时置位；与 [install] 一样是进程级全局状态。 */
    public static void setTagsConsumedByRules(boolean consumed) {
        sTagsConsumedByRules = consumed;
    }

    public static boolean isTagsConsumedByRules() {
        return sTagsConsumedByRules;
    }

    /** Whether the list API pass must be triggered to attach tags. */
    public boolean needTags() {
        // 订阅规则要按标签判定 → 必须补拉全量标签（列表预览子集不够）。
        if (sTagsConsumedByRules) {
            return true;
        }
        for (Rule rule : mRules) {
            if (rule.mode == MODE_TAG || rule.mode == MODE_TAG_NAMESPACE) {
                return true;
            }
        }
        return false;
    }

    /** 整体判定（标题 + 上传者 + 标签 + 命名空间），任一命中即过滤。 */
    public boolean filterGalleryInfo(GalleryInfo gi) {
        return filterTitle(gi) && filterUploader(gi) && filterTag(gi) && filterTagNamespace(gi);
    }

    /** @return false 表示该条目应被丢弃 */
    public boolean filterTitle(GalleryInfo info) {
        if (info == null) {
            return false;
        }
        String title = info.title;
        if (title == null || mRules.isEmpty()) {
            return true;
        }
        String lower = title.toLowerCase();
        for (Rule rule : mRules) {
            if (rule.mode == MODE_TITLE && lower.contains(rule.text)) {
                return false;
            }
        }
        return true;
    }

    /** @return false 表示该条目应被丢弃 */
    public boolean filterUploader(GalleryInfo info) {
        if (info == null) {
            return false;
        }
        String uploader = info.uploader;
        if (uploader == null || mRules.isEmpty()) {
            return true;
        }
        for (Rule rule : mRules) {
            if (rule.mode == MODE_UPLOADER && uploader.equalsIgnoreCase(rule.text)) {
                return false;
            }
        }
        return true;
    }

    /** @return false 表示该条目应被丢弃 */
    public boolean filterTag(GalleryInfo info) {
        if (info == null) {
            return false;
        }
        String[] tags = info.simpleTags;
        if (tags == null || mRules.isEmpty()) {
            return true;
        }
        for (String tag : tags) {
            for (Rule rule : mRules) {
                if (rule.mode == MODE_TAG && matchTag(tag, rule.text)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** @return false 表示该条目应被丢弃 */
    public boolean filterTagNamespace(GalleryInfo info) {
        if (info == null) {
            return false;
        }
        String[] tags = info.simpleTags;
        if (tags == null || mRules.isEmpty()) {
            return true;
        }
        for (String tag : tags) {
            for (Rule rule : mRules) {
                if (rule.mode == MODE_TAG_NAMESPACE && matchTagNamespace(tag, rule.text)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * 标签匹配：裸名（无冒号）按「任一命名空间命中即算」，带冒号则要求全串相等。
     *
     * 与 Android `SiteFilter.matchTag` 的差别只有一处、而且是**放宽**：那边
     * 只要双方都带命名空间且不同就拒，这里同名前缀仍然要求命名空间一致（同样
     * 拒绝），但对"标签带命名空间、规则是裸名"的情况一律算命中——用户不会去记
     * netorare 挂在 misc 下，这条在 web 侧是主要用法。
     */
    static boolean matchTag(String tag, String filter) {
        if (tag == null || filter == null) {
            return false;
        }
        String tagNamespace = null;
        String tagName = tag;
        int index = tag.indexOf(':');
        if (index >= 0) {
            tagNamespace = tag.substring(0, index);
            tagName = tag.substring(index + 1);
        }
        int filterIndex = filter.indexOf(':');
        if (filterIndex < 0) {
            return tagName.equalsIgnoreCase(filter);
        }
        String filterNamespace = filter.substring(0, filterIndex);
        String filterName = filter.substring(filterIndex + 1);
        return tagNamespace != null && tagNamespace.equalsIgnoreCase(filterNamespace)
                && tagName.equalsIgnoreCase(filterName);
    }

    static boolean matchTagNamespace(String tag, String filter) {
        if (tag == null || filter == null) {
            return false;
        }
        int index = tag.indexOf(':');
        return index >= 0 && tag.substring(0, index).equalsIgnoreCase(filter);
    }

    /** 一条已归一化的过滤规则。 */
    public static final class Rule {
        public final int mode;
        public final String text;

        /**
         * 文本在这里统一归一化：上传者保留原串（比较时忽略大小写），其余按小写——
         * 标题/标签的匹配是大小写不敏感的，调用方传什么都行。
         */
        public Rule(int mode, String text) {
            this.mode = mode;
            this.text = (mode == MODE_UPLOADER) ? text : text.toLowerCase();
        }
    }
}
