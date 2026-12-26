package com.hippo.ehviewer.util;

import static com.hippo.ehviewer.client.EhTagDatabase.normalizeTag;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ReplacementSpan;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hippo.android.resource.AttrResources;
import com.hippo.ehviewer.R;
import com.hippo.ehviewer.Settings;
import com.hippo.ehviewer.client.EhTagDatabase;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class TagTranslationUtil {

    private static final int MAX_PREVIEW_TAGS = 8;

    private static final Pattern SEARCH_TAG = Pattern.compile("([a-z]+):(?:\"([^\"$:]+)\\$?\"|([^\"$:]+)\\$?)");

    public static String formatValue(@Nullable String english, @Nullable String chinese, int mode) {
        String en = normalizeTag(english);
        if (en.isEmpty() || mode == Settings.TAG_DISPLAY_MODE_EN) {
            return en;
        }
        String zh = normalizeTag(chinese);
        if (zh.isEmpty() || zh.equalsIgnoreCase(en)) {
            return en;
        }
        return mode == Settings.TAG_DISPLAY_MODE_ZH_EN ? zh + " (" + en + ")" : zh;
    }

    public static String formatFullPair(
            @Nullable String namespaceEn,
            @Nullable String namespaceZh,
            @Nullable String bodyEn,
            @Nullable String bodyZh,
            int mode
    ) {
        String ns = normalizeTag(namespaceEn);
        String body = normalizeTag(bodyEn);
        if (ns.isEmpty() || body.isEmpty()) {
            return "";
        }
        String en = ns + ":" + body;
        if (mode == Settings.TAG_DISPLAY_MODE_EN) {
            return en;
        }
        String zh = formatValue(ns, namespaceZh, Settings.TAG_DISPLAY_MODE_ZH) + ":"
                + formatValue(body, bodyZh, Settings.TAG_DISPLAY_MODE_ZH);
        return formatValue(en, zh, mode);
    }

    public static String formatNamespace(@Nullable String namespaceEn, @Nullable EhTagDatabase ehTags, int mode) {
        String ns = normalizeTag(namespaceEn);
        if (ns.isEmpty() || mode == Settings.TAG_DISPLAY_MODE_EN || ehTags == null) {
            return ns;
        }
        String prefix = EhTagDatabase.namespaceToPrefix(ns);
        if (prefix == null) {
            return ns;
        }
        return formatValue(ns, ehTags.getTranslation("n:" + EhTagDatabase.prefixToNamespace(prefix)), mode);
    }

    public static String formatTagBody(
            @Nullable String namespaceOrPrefix,
            @Nullable String bodyEn,
            @Nullable EhTagDatabase ehTags,
            int mode
    ) {
        String body = normalizeTag(bodyEn);
        if (body.isEmpty() || namespaceOrPrefix == null || mode == Settings.TAG_DISPLAY_MODE_EN || ehTags == null) {
            return body;
        }
        // Unqualified tags and misc use an empty prefix. Unknown namespaces have no lookup key.
        String prefix = namespaceOrPrefix.isEmpty() ? "" : EhTagDatabase.namespaceToPrefix(normalizeTag(namespaceOrPrefix));
        return prefix == null ? body : formatValue(body, ehTags.getTranslation(prefix + body), mode);
    }

    public static String formatTag(@Nullable String rawTag, @Nullable EhTagDatabase ehTags, int mode) {
        String tag = normalizeTag(rawTag);
        int colon = tag.indexOf(':');
        if (colon < 0) {
            return formatTagBody("", tag, ehTags, mode);
        }
        String ns = normalizeTag(tag.substring(0, colon));
        String body = normalizeTag(tag.substring(colon + 1));
        if (ns.isEmpty() || body.isEmpty()) {
            return "";
        }
        if (mode == Settings.TAG_DISPLAY_MODE_EN || ehTags == null) {
            return ns + ":" + body;
        }
        String prefix = EhTagDatabase.namespaceToPrefix(ns);
        if (prefix == null) {
            return ns + ":" + body;
        }
        String nsZh = ehTags.getTranslation("n:" + EhTagDatabase.prefixToNamespace(prefix));
        String bodyZh = ehTags.getTranslation(prefix + body);
        return formatFullPair(ns, nsZh, body, bodyZh, mode);
    }

    public static String formatPreviewChipLabel(@Nullable String rawTag, @Nullable EhTagDatabase ehTags, int mode) {
        String tag = normalizeTag(rawTag);
        int colon = tag.indexOf(':');
        if (colon < 0) {
            return formatTagBody("", tag, ehTags, mode);
        }
        String ns = normalizeTag(tag.substring(0, colon));
        return ns.isEmpty() ? "" : formatTagBody(ns, tag.substring(colon + 1), ehTags, mode);
    }

    public static String formatQuickSearchName(@Nullable String name, @Nullable String keyword,
                                               @Nullable EhTagDatabase db, int mode) {
        String query = normalizeTag(keyword);
        String title = normalizeTag(name);
        if (query.indexOf(':') < 1) {
            return title;
        }
        // Suggestions use e.g. f:"long hair$" and separate successive tags with two spaces.
        String[] terms = query.split("  ", -1);
        String[] names = title.isEmpty() || title.equals(query) ? terms : title.split("  ", -1);
        if (names.length != terms.length) {
            return title;
        }
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < terms.length; i++) {
            Matcher match = SEARCH_TAG.matcher(terms[i]);
            if (!match.matches() || EhTagDatabase.namespaceToPrefix(match.group(1)) == null) {
                return title;
            }
            String body = normalizeTag(match.group(2) != null ? match.group(2) : match.group(3));
            if (body.isEmpty()) {
                return title;
            }
            String tag = match.group(1) + ":" + body;
            // Only replace a generated name. A custom title can itself contain Chinese or colons.
            boolean generated = names[i].equals(terms[i]) || names[i].equals(tag);
            String translated = generated && mode == Settings.TAG_DISPLAY_MODE_EN
                    ? null : formatTag(tag, db, Settings.TAG_DISPLAY_MODE_ZH);
            if (!generated && !names[i].equals(translated)) {
                return title;
            }
            if (i > 0) {
                result.append("  ");
            }
            result.append(formatValue(tag, translated, mode));
        }
        return result.toString();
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
        int padV = (int) Math.ceil(density);

        SpannableStringBuilder ssb = new SpannableStringBuilder();
        int count = 0;
        for (String raw : simpleTags) {
            if (count >= MAX_PREVIEW_TAGS) {
                break;
            }
            String label = formatPreviewChipLabel(raw, ehTags, mode);
            if (label.isEmpty()) {
                continue;
            }
            if (count > 0) {
                ssb.append(' ');
            }
            int start = ssb.length();
            ssb.append(label);
            int end = ssb.length();
            ssb.setSpan(new RoundedTagSpan(subtleBg, textColor, padH, radius, padV), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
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
        private final int padV;

        RoundedTagSpan(int bgColor, int textColor, float padH, float radius, int padV) {
            this.bgColor = bgColor;
            this.textColor = textColor;
            this.padH = padH;
            this.radius = radius;
            this.padV = padV;
        }

        @Override
        public int getSize(@NonNull Paint paint, CharSequence text, int start, int end, @Nullable Paint.FontMetricsInt fm) {
            if (fm != null) {
                paint.getFontMetricsInt(fm);
                fm.ascent -= padV;
                fm.descent += padV;
                fm.top = Math.min(fm.top, fm.ascent);
                fm.bottom = Math.max(fm.bottom, fm.descent);
            }
            // The space between spans supplies the only horizontal gap.
            return (int) Math.ceil(paint.measureText(text, start, end) + padH * 2f);
        }

        @Override
        public void draw(@NonNull Canvas canvas, CharSequence text, int start, int end,
                         float x, int top, int y, int bottom, @NonNull Paint paint) {
            float textWidth = paint.measureText(text, start, end);
            float rectTop = Math.max(top, y + paint.ascent() - padV);
            float rectBottom = Math.min(bottom, y + paint.descent() + padV);
            int oldColor = paint.getColor();
            paint.setColor(bgColor);
            canvas.drawRoundRect(x, rectTop, x + textWidth + padH * 2f, rectBottom, radius, radius, paint);
            paint.setColor(textColor);
            canvas.drawText(text, start, end, x + padH, y, paint);
            paint.setColor(oldColor);
        }
    }

    private static String joinTag(@Nullable String[] parts) {
        if (parts == null) {
            return "";
        }
        StringBuilder tag = new StringBuilder();
        for (String part : parts) {
            String value = normalizeTag(part);
            if (value.isEmpty()) {
                return "";
            }
            if (tag.length() > 0) {
                tag.append(':');
            }
            tag.append(value);
        }
        return tag.toString();
    }

    public static String getTagCN(@Nullable String[] tags, @Nullable EhTagDatabase ehTags) {
        return getTagCN(joinTag(tags), ehTags);
    }

    public static String getTagCNBody(@Nullable String[] tags, @Nullable EhTagDatabase ehTags) {
        return formatPreviewChipLabel(joinTag(tags), ehTags, Settings.TAG_DISPLAY_MODE_ZH);
    }

    public static String getTagCN(@Nullable String tag, @Nullable EhTagDatabase ehTags) {
        return formatTag(tag, ehTags, Settings.TAG_DISPLAY_MODE_ZH);
    }
}
