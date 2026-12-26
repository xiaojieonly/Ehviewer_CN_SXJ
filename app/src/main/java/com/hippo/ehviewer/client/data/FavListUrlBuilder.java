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

package com.hippo.ehviewer.client.data;

import static com.hippo.widget.ContentLayout.ContentHelper.GOTO_FIRST_PAGE;
import static com.hippo.widget.ContentLayout.ContentHelper.GOTO_LAST_PAGE;
import static com.hippo.widget.ContentLayout.ContentHelper.GOTO_NEXT_PAGE;
import static com.hippo.widget.ContentLayout.ContentHelper.GOTO_PREV_PAGE;
import static com.hippo.widget.ContentLayout.ContentHelper.TYPE_SOMEWHERE;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.Nullable;

import com.hippo.ehviewer.client.EhUrl;
import com.hippo.ehviewer.widget.GalleryInfoContentHelper;

import okhttp3.HttpUrl;

public class FavListUrlBuilder implements Parcelable {

    public static final int FAV_CAT_ALL = -1;
    public static final int FAV_CAT_LOCAL = -2;

    private int mIndex;
    private String mKeyword;
    private int mFavCat = FAV_CAT_ALL;

    public void setIndex(int index) {
        mIndex = index;
    }

    public void setKeyword(String keyword) {
        mKeyword = keyword;
    }

    public void setFavCat(int favCat) {
        mFavCat = favCat;
    }

    public String getKeyword() {
        return mKeyword;
    }

    public int getFavCat() {
        return mFavCat;
    }

    public static boolean isValidFavCat(int favCat) {
        return favCat >= 0 && favCat <= 9;
    }

    public boolean isLocalFavCat() {
        return mFavCat == FAV_CAT_LOCAL;
    }

    public String jumpHrefBuild(@Nullable String urlOld, @Nullable String appendParam) {
        HttpUrl url = urlOld == null ? null : HttpUrl.parse(urlOld);
        if (url == null) {
            url = HttpUrl.get(build());
        }
        if (appendParam == null || appendParam.trim().isEmpty()) {
            return url.toString();
        }
        String query = appendParam.trim().replaceFirst("^[?&]+", "");
        HttpUrl params = url.newBuilder().encodedQuery(query).build();
        HttpUrl.Builder builder = url.newBuilder().removeAllQueryParameters("");
        for (int i = 0; i < params.querySize(); i++) {
            String key = params.queryParameterName(i);
            if (key.isEmpty()) {
                continue;
            }
            if ("jump".equals(key) || "seek".equals(key)) {
                builder.removeAllQueryParameters("jump").removeAllQueryParameters("seek");
            }
            builder.setQueryParameter(key, params.queryParameterValue(i));
        }
        return builder.build().toString();
    }

    /** Only accept pagination links to the same endpoint as the trusted favorites URL. */
    public static String resolvePostUrl(@Nullable String href, String fallbackUrl) {
        if (href == null || href.trim().isEmpty()) {
            return fallbackUrl;
        }
        HttpUrl base = HttpUrl.get(fallbackUrl);
        HttpUrl target = base.resolve(href.trim());
        if (target == null || !target.newBuilder().query(null).fragment(null).build()
                .equals(base.newBuilder().query(null).fragment(null).build())) {
            return fallbackUrl;
        }
        return target.newBuilder().fragment(null).build().toString();
    }

    public String build(int pageAction, GalleryInfoContentHelper helper){
        switch (pageAction){
            default:
            case GOTO_FIRST_PAGE:
                return helper.firstHref;
            case GOTO_PREV_PAGE:
                return helper.prevHref;
            case GOTO_NEXT_PAGE:
            case TYPE_SOMEWHERE:
                return helper.nextHref;
            case GOTO_LAST_PAGE:
                return helper.lastHref;
        }
    }

    public String build() {
        return build(EhUrl.getFavoritesUrl());
    }

    String build(String baseUrl) {
        HttpUrl.Builder builder = HttpUrl.get(baseUrl).newBuilder();
        if (isValidFavCat(mFavCat)) {
            builder.setQueryParameter("favcat", Integer.toString(mFavCat));
        } else if (mFavCat == FAV_CAT_ALL) {
            builder.setQueryParameter("favcat", "all");
        }
        if (mKeyword != null && !mKeyword.isEmpty()) {
            builder.setQueryParameter("f_search", mKeyword)
                    .setQueryParameter("sn", "on")
                    .setQueryParameter("st", "on")
                    .setQueryParameter("sf", "on");
        }
        if (mIndex > 0) {
            builder.setQueryParameter("page", Integer.toString(mIndex));
        }
        return builder.build().toString();
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeInt(this.mIndex);
        dest.writeString(this.mKeyword);
        dest.writeInt(this.mFavCat);
    }

    public FavListUrlBuilder() {
    }

    protected FavListUrlBuilder(Parcel in) {
        this.mIndex = in.readInt();
        this.mKeyword = in.readString();
        this.mFavCat = in.readInt();
    }

    public static final Creator<FavListUrlBuilder> CREATOR = new Creator<FavListUrlBuilder>() {

        @Override
        public FavListUrlBuilder createFromParcel(Parcel source) {
            return new FavListUrlBuilder(source);
        }

        @Override
        public FavListUrlBuilder[] newArray(int size) {
            return new FavListUrlBuilder[size];
        }
    };
}
