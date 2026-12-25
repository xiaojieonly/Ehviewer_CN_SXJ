package com.hippo.ehviewer.util;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ReplacementSpan;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hippo.android.resource.AttrResources;
import com.hippo.ehviewer.R;
import com.hippo.ehviewer.Settings;
import com.hippo.ehviewer.client.EhTagDatabase;

public class TagTranslationUtil {

    private static final int MAX_PREVIEW_TAGS = 8;

    private static boolean hasMeaningfulTranslation(@Nullable String chinese, @Nullable String english) {
        if (chinese == null) {
            return false;
        }
        String trimmed = chinese.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) {
            return false;
        }
        return english == null || !trimmed.equalsIgnoreCase(english.trim());
    }

    public static String formatValue(@NonNull String english, @Nullable String chinese, int mode) {
        if (mode == Settings.TAG_DISPLAY_MODE_EN) {
            return english;
        }
        if (!hasMeaningfulTranslation(chinese, english)) {
            return english;
        }
        String zh = chinese.trim();
        if (mode == Settings.TAG_DISPLAY_MODE_ZH_EN) {
            return zh + " (" + english + ")";
        }
        return zh;
    }

    public static String formatFullPair(
            @NonNull String namespaceEn,
            @Nullable String namespaceZh,
            @NonNull String bodyEn,
            @Nullable String bodyZh,
            int mode
    ) {
        if (mode == Settings.TAG_DISPLAY_MODE_EN) {
            return namespaceEn + ":" + bodyEn;
        }
        boolean hasNs = hasMeaningfulTranslation(namespaceZh, namespaceEn);
        boolean hasBody = hasMeaningfulTranslation(bodyZh, bodyEn);
        if (!hasNs && !hasBody) {
            return namespaceEn + ":" + bodyEn;
        }
        String zhPart = (hasNs ? namespaceZh.trim() : namespaceEn) + ":" + (hasBody ? bodyZh.trim() : bodyEn);
        if (mode == Settings.TAG_DISPLAY_MODE_ZH_EN) {
            return zhPart + " (" + namespaceEn + ":" + bodyEn + ")";
        }
        return zhPart;
    }

    public static String formatNamespace(@NonNull String namespaceEn, @Nullable EhTagDatabase ehTags, int mode) {
        if (mode == Settings.TAG_DISPLAY_MODE_EN || ehTags == null) {
            return namespaceEn;
        }
        String zh = ehTags.getTranslation("n:" + namespaceEn);
        return formatValue(namespaceEn, zh, mode);
    }

    public static String formatTagBody(
            @Nullable String namespaceOrPrefix,
            @NonNull String bodyEn,
            @Nullable EhTagDatabase ehTags,
            int mode
    ) {
        if (mode == Settings.TAG_DISPLAY_MODE_EN || ehTags == null) {
            return bodyEn;
        }
        String prefix = namespaceOrPrefix == null ? "" : translationPrefix(namespaceOrPrefix);
        String zh = ehTags.getTranslation(prefix + bodyEn);
        return formatValue(bodyEn, zh, mode);
    }

    public static String formatTag(@Nullable String rawTag, @Nullable EhTagDatabase ehTags, int mode) {
        if (rawTag == null) {
            return "";
        }
        if (mode == Settings.TAG_DISPLAY_MODE_EN || ehTags == null) {
            return rawTag;
        }
        int colon = rawTag.indexOf(':');
        if (colon <= 0 || colon >= rawTag.length() - 1) {
            String zh = ehTags.getTranslation(rawTag);
            return formatValue(rawTag, zh, mode);
        }
        String rawNs = rawTag.substring(0, colon);
        String bodyEn = rawTag.substring(colon + 1);
        String fullNs = EhTagDatabase.prefixToNamespace(rawNs + ":");
        if (fullNs == null) {
            fullNs = rawNs;
        }
        String nsZh = ehTags.getTranslation("n:" + fullNs);
        String bodyZh = ehTags.getTranslation(translationPrefix(rawNs) + bodyEn);
        return formatFullPair(rawNs, nsZh, bodyEn, bodyZh, mode);
    }

    public static String formatPreviewChipLabel(
            @NonNull String rawTag,
            @Nullable EhTagDatabase ehTags,
            int mode
    ) {
        int colon = rawTag.indexOf(':');
        if (colon <= 0 || colon >= rawTag.length() - 1) {
            return formatTagBody("", rawTag, ehTags, mode);
        }
        String rawNs = rawTag.substring(0, colon);
        String bodyEn = rawTag.substring(colon + 1);
        return formatTagBody(rawNs, bodyEn, ehTags, mode);
    }

    public static void bindPreviewTags(@Nullable TextView view, @Nullable String[] simpleTags) {
        if (view == null) {
            return;
        }
        if (!Settings.getShowListPreviewTags() || simpleTags == null || simpleTags.length == 0) {
            view.setText(null);
            view.setVisibility(View.GONE);
            return;
        }
        Context context = view.getContext();
        int mode = Settings.getTagDisplayMode();
        EhTagDatabase ehTags = (mode != Settings.TAG_DISPLAY_MODE_EN) ? EhTagDatabase.getInstance(context) : null;
        int bgColor = AttrResources.getAttrColor(context, R.attr.tagBackgroundColor);
        int textColor = AttrResources.getAttrColor(context, android.R.attr.textColorPrimary);
        int subtleBg = Color.argb(180, Color.red(bgColor), Color.green(bgColor), Color.blue(bgColor));
        float density = context.getResources().getDisplayMetrics().density;
        float padH = 5f * density;
        float radius = 4f * density;
        float gap = 4f * density;

        SpannableStringBuilder ssb = new SpannableStringBuilder();
        int count = 0;
        for (String raw : simpleTags) {
            if (count >= MAX_PREVIEW_TAGS) {
                break;
            }
            if (TextUtils.isEmpty(raw)) {
                continue;
            }
            String label = formatPreviewChipLabel(raw.trim(), ehTags, mode);
            if (label.isEmpty()) {
                continue;
            }
            if (count > 0) {
                ssb.append(' ');
            }
            int start = ssb.length();
            ssb.append(label);
            int end = ssb.length();
            ssb.setSpan(new RoundedTagSpan(subtleBg, textColor, padH, radius, gap), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            count++;
        }

        if (count == 0) {
            view.setText(null);
            view.setVisibility(View.GONE);
        } else {
            view.setText(ssb);
            view.setVisibility(View.VISIBLE);
        }
    }

    private static final class RoundedTagSpan extends ReplacementSpan {
        private final int bgColor;
        private final int textColor;
        private final float padH;
        private final float radius;
        private final float gap;
        private final RectF rect = new RectF();

        RoundedTagSpan(int bgColor, int textColor, float padH, float radius, float gap) {
            this.bgColor = bgColor;
            this.textColor = textColor;
            this.padH = padH;
            this.radius = radius;
            this.gap = gap;
        }

        @Override
        public int getSize(@NonNull Paint paint, CharSequence text, int start, int end, @Nullable Paint.FontMetricsInt fm) {
            return Math.round(paint.measureText(text, start, end) + padH * 2f + gap);
        }

        @Override
        public void draw(@NonNull Canvas canvas, CharSequence text, int start, int end,
                         float x, int top, int y, int bottom, @NonNull Paint paint) {
            float textWidth = paint.measureText(text, start, end);
            Paint.FontMetrics fm = paint.getFontMetrics();
            float rectTop = y + fm.ascent - padH * 0.25f;
            float rectBottom = y + fm.descent + padH * 0.25f;
            rect.set(x, rectTop, x + textWidth + padH * 2f, rectBottom);
            int oldColor = paint.getColor();
            paint.setColor(bgColor);
            canvas.drawRoundRect(rect, radius, radius, paint);
            paint.setColor(textColor);
            canvas.drawText(text, start, end, x + padH, y, paint);
            paint.setColor(oldColor);
        }
    }

    public static String getTagCN(String[] tags, EhTagDatabase ehTags) {
        if (ehTags != null && tags.length == 2) {
            String namespace = EhTagDatabase.prefixToNamespace(tags[0] + ":");
            if (namespace == null) {
                namespace = tags[0];
            }
            String group = ehTags.getTranslation("n:" + namespace);
            String prefix = translationPrefix(tags[0]);
            String tagStr = ehTags.getTranslation(prefix + tags[1]);
            boolean hasGroup = hasMeaningfulTranslation(group, namespace);
            boolean hasTag = hasMeaningfulTranslation(tagStr, tags[1]);
            return (hasGroup ? group.trim() : tags[0]) + ":" + (hasTag ? tagStr.trim() : tags[1]);
        } else {
            StringBuilder s = new StringBuilder();
            for (int i = 0; i < tags.length; i++) {
                if (i > 0) {
                    s.append(':');
                }
                s.append(tags[i]);
            }
            return s.toString();
        }
    }

    public static String getTagCNBody(String[] tags, EhTagDatabase ehTags) {
        if (ehTags != null && tags.length == 2) {
            String prefix = translationPrefix(tags[0]);
            String tagstr = ehTags.getTranslation(prefix + tags[1]);
            return hasMeaningfulTranslation(tagstr, tags[1]) ? tagstr.trim() : tags[1];
        } else {
            StringBuilder s = new StringBuilder();
            for (String i : tags) {
                s.append(i);
            }
            return s.toString();
        }
    }

    public static String getTagCN(String tag, EhTagDatabase ehTags) {
        return getTagCN(tag.split(":"), ehTags);
    }

    /**
     * Resolve lookup prefix for a full namespace ({@code location}) or short prefix ({@code loc}).
     */
    private static String translationPrefix(String namespaceOrPrefix) {
        if (EhTagDatabase.prefixToNamespace(namespaceOrPrefix + ":") != null) {
            return namespaceOrPrefix + ":";
        }
        String prefix = EhTagDatabase.namespaceToPrefix(namespaceOrPrefix);
        return prefix != null ? prefix : "";
    }
}
