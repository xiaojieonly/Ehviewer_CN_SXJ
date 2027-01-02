/*
 * Copyright 2016 Hippo Seven
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.hippo.ehviewer.ui;

import android.content.DialogInterface;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.Spinner;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.SearchView;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.google.android.material.textfield.TextInputLayout;
import com.hippo.easyrecyclerview.EasyRecyclerView;
import com.hippo.ehviewer.R;
import com.hippo.ehviewer.client.EhFilter;
import com.hippo.ehviewer.client.EhTagDatabase;
import com.hippo.ehviewer.dao.Filter;
import com.hippo.ehviewer.util.TagTranslationUtil;
import com.hippo.lib.yorozuya.ViewUtils;
import com.hippo.util.DrawableManager;
import com.hippo.view.ViewTransition;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class FilterActivity extends ToolbarActivity {

    private static final String KEY_SEARCH_QUERY = "search_query";

    @Nullable
    private EasyRecyclerView mRecyclerView;
    @Nullable
    private ViewTransition mViewTransition;
    @Nullable
    private TextView mTipView;
    @Nullable
    private Drawable mEmptyDrawable;
    @Nullable
    private Drawable mNoSearchResultDrawable;
    @Nullable
    private FilterAdapter mAdapter;
    @Nullable
    private FilterList mFilterList;
    @NonNull
    private String mSearchQuery = "";

    interface TagTranslator {
        @Nullable
        String translate(int mode, @NonNull String text);
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_filter);
        setNavigationIcon(R.drawable.v_arrow_left_dark_x24);

        if (savedInstanceState != null) {
            mSearchQuery = savedInstanceState.getString(KEY_SEARCH_QUERY, "");
        }

        mFilterList = new FilterList();
        if (!mSearchQuery.isEmpty()) {
            mFilterList.setQuery(mSearchQuery);
        }

        mRecyclerView = (EasyRecyclerView) ViewUtils.$$(this, R.id.recycler_view);
        mTipView = (TextView) ViewUtils.$$(this, R.id.tip);
        mViewTransition = new ViewTransition(mRecyclerView, mTipView);

        mEmptyDrawable = DrawableManager.getVectorDrawable(this, R.drawable.big_filter);
        if (mEmptyDrawable != null) {
            mEmptyDrawable.setBounds(0, 0, mEmptyDrawable.getIntrinsicWidth(), mEmptyDrawable.getIntrinsicHeight());
        }
        mNoSearchResultDrawable = DrawableManager.getVectorDrawable(this, R.drawable.big_search);
        if (mNoSearchResultDrawable != null) {
            mNoSearchResultDrawable.setBounds(0, 0,
                    mNoSearchResultDrawable.getIntrinsicWidth(), mNoSearchResultDrawable.getIntrinsicHeight());
        }

        mAdapter = new FilterAdapter();
        mRecyclerView.setAdapter(mAdapter);
        mRecyclerView.setClipToPadding(false);
        mRecyclerView.setClipChildren(false);
        mRecyclerView.setLayoutManager(new LinearLayoutManager(this));
        mRecyclerView.hasFixedSize();
        mRecyclerView.setItemAnimator(null);

        updateView(false);
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(KEY_SEARCH_QUERY, mSearchQuery);
    }

    private void applySearchQuery(@Nullable String query) {
        String nextQuery = query != null ? query : "";
        if (mSearchQuery.equals(nextQuery)) {
            return;
        }
        mSearchQuery = nextQuery;
        if (mFilterList != null) {
            mFilterList.setQuery(nextQuery);
        }
        if (mAdapter != null) {
            mAdapter.notifyDataSetChanged();
        }
        if (mRecyclerView != null) {
            mRecyclerView.scrollToPosition(0);
        }
        updateView(false);
    }

    private void updateView(boolean animation) {
        if (null == mViewTransition) {
            return;
        }

        if (null == mFilterList || 0 == mFilterList.size()) {
            if (mTipView != null) {
                boolean hasFilters = mFilterList != null && mFilterList.hasAnyFilter();
                mTipView.setText(hasFilters ? R.string.no_filter_search_result : R.string.no_filter);
                Drawable icon = hasFilters ? mNoSearchResultDrawable : mEmptyDrawable;
                mTipView.setCompoundDrawables(null, icon, null, null);
            }
            mViewTransition.showView(1, animation);
        } else {
            mViewTransition.showView(0, animation);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();

        mRecyclerView = null;
        mViewTransition = null;
        mTipView = null;
        mEmptyDrawable = null;
        mNoSearchResultDrawable = null;
        mAdapter = null;
        mFilterList = null;
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        super.onCreateOptionsMenu(menu);
        getMenuInflater().inflate(R.menu.activity_filter, menu);

        MenuItem searchItem = menu.findItem(R.id.action_search);
        if (searchItem != null) {
            View actionView = searchItem.getActionView();
            if (actionView instanceof SearchView) {
                SearchView searchView = (SearchView) actionView;
                searchView.setQueryHint(getString(R.string.search));
                searchView.setMaxWidth(Integer.MAX_VALUE);
                if (!mSearchQuery.isEmpty()) {
                    String restoredQuery = mSearchQuery;
                    searchItem.expandActionView();
                    searchView.setQuery(restoredQuery, false);
                    searchView.clearFocus();
                }
                searchView.setOnQueryTextListener(new SearchView.OnQueryTextListener() {
                    @Override
                    public boolean onQueryTextSubmit(String query) {
                        searchView.clearFocus();
                        return true;
                    }

                    @Override
                    public boolean onQueryTextChange(String newText) {
                        applySearchQuery(newText);
                        return true;
                    }
                });
            }
        }
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        switch (item.getItemId()) {
            case android.R.id.home:
                finish();
                return true;
            case R.id.action_add:
                showAddFilterDialog();
                return true;
            case R.id.action_tip:
                showTipDialog();
                return true;
            default:
                return super.onOptionsItemSelected(item);
        }
    }

    private void showTipDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.filter)
                .setMessage(R.string.filter_tip)
                .show();
    }

    private void showAddFilterDialog() {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.add_filter)
                .setView(R.layout.dialog_add_filter)
                .setPositiveButton(R.string.add, null)
                .show();
        AddFilterDialogHelper helper = new AddFilterDialogHelper();
        helper.setDialog(dialog);
    }

    private void showDeleteFilterDialog(final Filter filter) {
        String message = getString(R.string.delete_filter, filter.text);
        new AlertDialog.Builder(this)
                .setMessage(message)
                .setPositiveButton(R.string.delete, (dialog, which) -> {
                    if (DialogInterface.BUTTON_POSITIVE != which || null == mFilterList) {
                        return;
                    }
                    mFilterList.delete(filter);
                    if (null != mAdapter) {
                        mAdapter.notifyDataSetChanged();
                    }
                    updateView(true);
                }).show();
    }

    @NonNull
    static String normalizeQuery(@Nullable String query) {
        return query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
    }

    static boolean matchesFilter(
            @Nullable Filter filter,
            @NonNull String normalizedQuery,
            @Nullable TagTranslator translator) {
        if (filter == null) {
            return false;
        }
        if (normalizedQuery.isEmpty()) {
            return true;
        }
        if (filter.text == null) {
            return false;
        }
        if (filter.text.toLowerCase(Locale.ROOT).contains(normalizedQuery)) {
            return true;
        }
        if (translator != null
                && (filter.mode == EhFilter.MODE_TAG || filter.mode == EhFilter.MODE_TAG_NAMESPACE)) {
            String translated = translator.translate(filter.mode, filter.text);
            return translated != null && translated.toLowerCase(Locale.ROOT).contains(normalizedQuery);
        }
        return false;
    }

    @Nullable
    private String translateFilterTag(int mode, @NonNull String text) {
        EhTagDatabase ehTags = EhTagDatabase.getInstance(this);
        if (ehTags == null) {
            return null;
        }
        if (mode == EhFilter.MODE_TAG) {
            if (text.indexOf(':') >= 0) {
                return TagTranslationUtil.getTagCN(text, ehTags);
            }
            String direct = ehTags.getTranslation(":" + text);
            return direct != null ? direct : ehTags.getTranslation(text);
        } else if (mode == EhFilter.MODE_TAG_NAMESPACE) {
            String namespace = EhTagDatabase.prefixToNamespace(text + ":");
            if (namespace == null) {
                namespace = text;
            }
            return ehTags.getTranslation("n:" + namespace);
        }
        return null;
    }

    private class AddFilterDialogHelper implements View.OnClickListener {

        @Nullable
        private AlertDialog mDialog;
        @Nullable
        private Spinner mSpinner;
        @Nullable
        private TextInputLayout mInputLayout;
        @Nullable
        private EditText mEditText;

        public void setDialog(AlertDialog dialog) {
            mDialog = dialog;
            mSpinner = (Spinner) ViewUtils.$$(dialog, R.id.spinner);
            mInputLayout = (TextInputLayout) ViewUtils.$$(dialog, R.id.text_input_layout);
            mEditText = mInputLayout.getEditText();
            View button = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
            if (null != button) {
                button.setOnClickListener(this);
            }
        }

        @Override
        public void onClick(View v) {
            if (null == mFilterList || null == mDialog || null == mSpinner ||
                    null == mInputLayout || null == mEditText) {
                return;
            }

            String text = mEditText.getText().toString().trim();
            if (TextUtils.isEmpty(text)) {
                mInputLayout.setError(getString(R.string.text_is_empty));
                return;
            } else {
                mInputLayout.setError(null);
            }
            int mode = mSpinner.getSelectedItemPosition();

            Filter filter = new Filter();
            filter.mode = mode;
            filter.text = text;
            mFilterList.add(filter);

            if (null != mAdapter) {
                mAdapter.notifyDataSetChanged();
            }
            updateView(true);

            mDialog.dismiss();
            mDialog = null;
            mSpinner = null;
            mInputLayout = null;
            mEditText = null;
        }
    }

    private class FilterHolder extends RecyclerView.ViewHolder implements View.OnClickListener {

        private final TextView text;
        private final ImageView icon;

        public FilterHolder(View itemView) {
            super(itemView);
            text = (TextView) ViewUtils.$$(itemView, R.id.text);
            icon = itemView.findViewById(R.id.icon);

            if (null != icon) {
                icon.setOnClickListener(this);
            }
            // click on the filter text to enable/disable it
            text.setOnClickListener(this);
        }

        @Override
        public void onClick(View v) {
            int position = getAdapterPosition();
            if (position < 0 || null == mFilterList || null == mAdapter) {
                return;
            }
            Filter filter = mFilterList.get(position);
            if (SectionedFilterView.MODE_HEADER != filter.mode) {
                if (v instanceof ImageView) {
                    showDeleteFilterDialog(filter);
                } else if (v instanceof TextView) {
                    mFilterList.trigger(filter);

                    //for updating delete line on filter text
                    mAdapter.notifyItemChanged(position);
                }

            }
        }
    }

    private class FilterAdapter extends RecyclerView.Adapter<FilterHolder> {

        private static final int TYPE_ITEM = 0;
        private static final int TYPE_HEADER = 1;

        @Override
        public int getItemViewType(int position) {
            if (null == mFilterList) {
                return TYPE_ITEM;
            }

            if (mFilterList.get(position).mode == SectionedFilterView.MODE_HEADER) {
                return TYPE_HEADER;
            } else {
                return TYPE_ITEM;
            }
        }

        @Override
        public FilterHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            int layoutId;
            switch (viewType) {
                default:
                case TYPE_ITEM:
                    layoutId = R.layout.item_filter;
                    break;
                case TYPE_HEADER:
                    layoutId = R.layout.item_filter_header;
                    break;
            }

            FilterHolder holder = new FilterHolder(getLayoutInflater().inflate(layoutId, parent, false));

            if (R.layout.item_filter == layoutId) {
                holder.icon.setImageDrawable(
                        DrawableManager.getVectorDrawable(FilterActivity.this, R.drawable.v_delete_x24));
            }

            return holder;
        }

        @Override
        public void onBindViewHolder(FilterHolder holder, int position) {
            if (null == mFilterList) {
                return;
            }

            Filter filter = mFilterList.get(position);
            if (SectionedFilterView.MODE_HEADER == filter.mode) {
                holder.text.setText(filter.text);
            } else {
                holder.text.setText(filter.text);
                // add a delete line if the filter is disabled
                if (!filter.enable) {
                    holder.text.setPaintFlags(holder.text.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
                } else {
                    holder.text.setPaintFlags(holder.text.getPaintFlags() & (~Paint.STRIKE_THRU_TEXT_FLAG));
                }
            }
        }

        @Override
        public int getItemCount() {
            return null != mFilterList ? mFilterList.size() : 0;
        }
    }

    static final class SectionedFilterView {

        static final int MODE_HEADER = -1;

        private final List<Filter> mTitleFilterList;
        private final List<Filter> mUploaderFilterList;
        private final List<Filter> mTagFilterList;
        private final List<Filter> mTagNamespaceFilterList;

        private final List<Filter> mShowingTitleList = new ArrayList<>();
        private final List<Filter> mShowingUploaderList = new ArrayList<>();
        private final List<Filter> mShowingTagList = new ArrayList<>();
        private final List<Filter> mShowingTagNamespaceList = new ArrayList<>();

        private final Filter mTitleHeader;
        private final Filter mUploaderHeader;
        private final Filter mTagHeader;
        private final Filter mTagNamespaceHeader;
        @Nullable
        private final TagTranslator mTranslator;

        @NonNull
        private String mNormalizedQuery = "";

        SectionedFilterView(
                List<Filter> titleFilterList,
                List<Filter> uploaderFilterList,
                List<Filter> tagFilterList,
                List<Filter> tagNamespaceFilterList,
                String titleHeaderText,
                String uploaderHeaderText,
                String tagHeaderText,
                String tagNamespaceHeaderText,
                @Nullable TagTranslator translator) {
            mTitleFilterList = titleFilterList;
            mUploaderFilterList = uploaderFilterList;
            mTagFilterList = tagFilterList;
            mTagNamespaceFilterList = tagNamespaceFilterList;
            mTitleHeader = createHeader(titleHeaderText);
            mUploaderHeader = createHeader(uploaderHeaderText);
            mTagHeader = createHeader(tagHeaderText);
            mTagNamespaceHeader = createHeader(tagNamespaceHeaderText);
            mTranslator = translator;
            rebuild();
        }

        private static Filter createHeader(String text) {
            Filter header = new Filter();
            header.mode = MODE_HEADER;
            header.text = text;
            return header;
        }

        void setQuery(@Nullable String query) {
            String normalized = normalizeQuery(query);
            if (!mNormalizedQuery.equals(normalized)) {
                mNormalizedQuery = normalized;
                rebuild();
            }
        }

        void rebuild() {
            filterGroup(mTitleFilterList, mShowingTitleList);
            filterGroup(mUploaderFilterList, mShowingUploaderList);
            filterGroup(mTagFilterList, mShowingTagList);
            filterGroup(mTagNamespaceFilterList, mShowingTagNamespaceList);
        }

        private void filterGroup(List<Filter> source, List<Filter> target) {
            target.clear();
            if (source == null) {
                return;
            }
            for (int i = 0, n = source.size(); i < n; i++) {
                Filter item = source.get(i);
                if (matchesFilter(item, mNormalizedQuery, mTranslator)) {
                    target.add(item);
                }
            }
        }

        boolean hasAnyFilter() {
            return !mTitleFilterList.isEmpty()
                    || !mUploaderFilterList.isEmpty()
                    || !mTagFilterList.isEmpty()
                    || !mTagNamespaceFilterList.isEmpty();
        }

        int size() {
            int count = 0;
            int size = mShowingTitleList.size();
            count += 0 == size ? 0 : size + 1;
            size = mShowingUploaderList.size();
            count += 0 == size ? 0 : size + 1;
            size = mShowingTagList.size();
            count += 0 == size ? 0 : size + 1;
            size = mShowingTagNamespaceList.size();
            count += 0 == size ? 0 : size + 1;
            return count;
        }

        Filter get(int index) {
            int size = mShowingTitleList.size();
            if (0 != size) {
                if (index == 0) {
                    return mTitleHeader;
                } else if (index <= size) {
                    return mShowingTitleList.get(index - 1);
                } else {
                    index -= size + 1;
                }
            }

            size = mShowingUploaderList.size();
            if (0 != size) {
                if (index == 0) {
                    return mUploaderHeader;
                } else if (index <= size) {
                    return mShowingUploaderList.get(index - 1);
                } else {
                    index -= size + 1;
                }
            }

            size = mShowingTagList.size();
            if (0 != size) {
                if (index == 0) {
                    return mTagHeader;
                } else if (index <= size) {
                    return mShowingTagList.get(index - 1);
                } else {
                    index -= size + 1;
                }
            }

            size = mShowingTagNamespaceList.size();
            if (0 != size) {
                if (index == 0) {
                    return mTagNamespaceHeader;
                } else if (index <= size) {
                    return mShowingTagNamespaceList.get(index - 1);
                } else {
                    index -= size + 1;
                }
            }

            throw new IndexOutOfBoundsException();
        }
    }

    private class FilterList {

        private final EhFilter mEhFilter;
        private final SectionedFilterView mView;

        public FilterList() {
            mEhFilter = EhFilter.getInstance();
            mView = new SectionedFilterView(
                    mEhFilter.getTitleFilterList(),
                    mEhFilter.getUploaderFilterList(),
                    mEhFilter.getTagFilterList(),
                    mEhFilter.getTagNamespaceFilterList(),
                    getString(R.string.filter_title),
                    getString(R.string.filter_uploader),
                    getString(R.string.filter_tag),
                    getString(R.string.filter_tag_namespace),
                    FilterActivity.this::translateFilterTag
            );
        }

        public void setQuery(@Nullable String query) {
            mView.setQuery(query);
        }

        public boolean hasAnyFilter() {
            return mView.hasAnyFilter();
        }

        public int size() {
            return mView.size();
        }

        public Filter get(int index) {
            return mView.get(index);
        }

        public void add(Filter filter) {
            mEhFilter.addFilter(filter);
            mView.rebuild();
        }

        public void delete(Filter filter) {
            mEhFilter.deleteFilter(filter);
            mView.rebuild();
        }

        public void trigger(Filter filter) {
            mEhFilter.triggerFilter(filter);
        }
    }
}
