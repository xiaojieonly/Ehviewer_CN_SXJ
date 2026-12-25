package com.hippo.ehviewer.ui.fragment;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.view.View;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.Preference;

import com.hippo.ehviewer.R;
import com.hippo.ehviewer.Settings;
import com.hippo.ehviewer.client.EhTagDatabase;
import com.hippo.ehviewer.util.TagTranslationUtil;
import com.hippo.preference.ListPreference;

public class TagTranslationFragment extends BasePreferenceFragmentCompat
        implements Preference.OnPreferenceChangeListener, Preference.OnPreferenceClickListener {

    private static final String KEY_PREVIEW = "tag_translation_preview";
    private static final String KEY_UPDATE = "tag_translation_update";
    private static final String KEY_SOURCE = "tag_translations_source";

    private ListPreference mDisplayModePref;
    private Preference mPreviewPref;
    private Preference mUpdatePref;

    @Override
    public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
        addPreferencesFromResource(R.xml.tag_translation_settings);

        mDisplayModePref = findPreference(Settings.KEY_TAG_DISPLAY_MODE);
        Preference showPreviewTags = findPreference(Settings.KEY_SHOW_LIST_PREVIEW_TAGS);
        mPreviewPref = findPreference(KEY_PREVIEW);
        mUpdatePref = findPreference(KEY_UPDATE);

        int currentMode = Settings.getTagDisplayMode();
        if (mDisplayModePref != null) {
            mDisplayModePref.setValue(String.valueOf(currentMode));
            mDisplayModePref.setOnPreferenceChangeListener(this);
        }
        if (showPreviewTags != null) {
            showPreviewTags.setOnPreferenceChangeListener(this);
        }
        if (mUpdatePref != null) {
            mUpdatePref.setOnPreferenceClickListener(this);
        }
        Preference sourcePref = findPreference(KEY_SOURCE);
        if (sourcePref != null) {
            String sourceUrl = getString(R.string.settings_eh_tag_translations_source_url);
            if (sourceUrl == null || sourceUrl.isEmpty() || sourceUrl.contains("placeholder")) {
                getPreferenceScreen().removePreference(sourcePref);
            }
        }
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        EhTagDatabase.observeUpdates(getViewLifecycleOwner(), this::refreshStatus);
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshStatus();
    }

    private void refreshStatus() {
        updateDbStatus();
        updateModeSummary(Settings.getTagDisplayMode());
    }

    @Override
    public boolean onPreferenceChange(Preference preference, Object newValue) {
        String key = preference.getKey();
        if (Settings.KEY_TAG_DISPLAY_MODE.equals(key)) {
            int mode = Settings.sanitizeTagDisplayMode(
                    newValue == null ? null : newValue.toString(),
                    Settings.getShowTagTranslations()
            );
            Settings.putTagDisplayMode(mode);
            if (mode != Settings.TAG_DISPLAY_MODE_EN) {
                EhTagDatabase.update(requireContext());
            }
            updateModeSummary(mode);
            Activity activity = getActivity();
            if (activity != null) {
                activity.setResult(Activity.RESULT_OK);
            }
            return true;
        } else if (Settings.KEY_SHOW_LIST_PREVIEW_TAGS.equals(key)) {
            Activity activity = getActivity();
            if (activity != null) {
                activity.setResult(Activity.RESULT_OK);
            }
            return true;
        }
        return true;
    }

    @Override
    public boolean onPreferenceClick(Preference preference) {
        if (KEY_UPDATE.equals(preference.getKey())) {
            Context context = getContext();
            if (context == null) {
                return true;
            }
            if (!EhTagDatabase.isPossible(context)) {
                Toast.makeText(context, R.string.settings_tag_db_unavailable, Toast.LENGTH_SHORT).show();
                return true;
            }
            Toast.makeText(context, R.string.settings_tag_db_updating, Toast.LENGTH_SHORT).show();
            EhTagDatabase.update(context);
            return true;
        }
        return false;
    }

    private void updateModeSummary(int mode) {
        if (mDisplayModePref != null) {
            int resId;
            switch (mode) {
                case Settings.TAG_DISPLAY_MODE_EN:
                    resId = R.string.settings_tag_display_mode_en;
                    break;
                case Settings.TAG_DISPLAY_MODE_ZH_EN:
                    resId = R.string.settings_tag_display_mode_zh_en;
                    break;
                default:
                case Settings.TAG_DISPLAY_MODE_ZH:
                    resId = R.string.settings_tag_display_mode_zh;
                    break;
            }
            mDisplayModePref.setSummary(resId);
        }

        if (mPreviewPref != null) {
            Context context = getContext();
            EhTagDatabase db = context != null ? EhTagDatabase.getInstance(context) : null;
            String s1 = formatSample(db, "female", "女性", "stockings", "长筒袜", mode);
            String s2 = formatSample(db, "language", "语言", "chinese", "中文", mode);
            String s3 = formatSample(db, "parody", "原作", "original", "原创", mode);
            mPreviewPref.setSummary(s1 + "\n" + s2 + "\n" + s3);
        }
    }

    private String formatSample(
            @Nullable EhTagDatabase db,
            String nsEn,
            String fallbackNsZh,
            String bodyEn,
            String fallbackBodyZh,
            int mode
    ) {
        if (db != null) {
            return TagTranslationUtil.formatTag(nsEn + ":" + bodyEn, db, mode);
        }
        return TagTranslationUtil.formatFullPair(nsEn, fallbackNsZh, bodyEn, fallbackBodyZh, mode);
    }

    private void updateDbStatus() {
        if (mUpdatePref == null) {
            return;
        }
        Context context = getContext();
        if (context == null) {
            return;
        }
        if (!EhTagDatabase.isPossible(context)) {
            mUpdatePref.setSummary(R.string.settings_tag_db_unavailable);
            return;
        }
        EhTagDatabase db = EhTagDatabase.getInstance(context);
        if (db != null && db.getTagCount() > 0) {
            mUpdatePref.setSummary(getString(R.string.settings_tag_db_status_loaded, db.getTagCount()));
        } else {
            mUpdatePref.setSummary(R.string.settings_tag_db_status_empty);
        }
    }
}
