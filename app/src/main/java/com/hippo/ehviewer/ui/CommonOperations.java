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

import android.app.Activity;
import android.content.Intent;

import com.hippo.app.ListCheckBoxDialogBuilder;
import com.hippo.ehviewer.EhApplication;
import com.hippo.ehviewer.EhDB;
import com.hippo.ehviewer.FavouriteStatusRouter;
import com.hippo.ehviewer.R;
import com.hippo.ehviewer.Settings;
import com.hippo.ehviewer.client.EhClient;
import com.hippo.ehviewer.client.EhEngine;
import com.hippo.ehviewer.client.EhRequest;
import com.hippo.ehviewer.client.data.GalleryDetail;
import com.hippo.ehviewer.client.data.GalleryInfo;
import com.hippo.ehviewer.dao.DownloadLabel;
import com.hippo.ehviewer.download.DownloadManager;
import com.hippo.ehviewer.download.DownloadService;
import com.hippo.ehviewer.ui.dialog.FavoriteSlotDialog;
import com.hippo.ehviewer.ui.scene.BaseScene;
import com.hippo.unifile.UniFile;
import com.hippo.lib.yorozuya.IOUtils;
import com.hippo.lib.yorozuya.collect.LongList;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class CommonOperations {

    private static void doAddToFavorites(Activity activity, GalleryInfo galleryInfo,
                                         int slot, String note, EhClient.Callback<Void> listener) {
        if (slot == FavoriteSlotDialog.LOCAL) {
            try {
                EhDB.putLocalFavorite(galleryInfo);
            } catch (RuntimeException e) {
                listener.onFailure(e);
                return;
            }
            listener.onSuccess(null);
        } else if (slot >= 0 && slot <= 9) {
            EhClient client = EhApplication.getEhClient(activity);
            EhRequest request = new EhRequest();
            request.setMethod(EhClient.METHOD_ADD_FAVORITES);
            // An unchanged server note may exceed the editor limit. Let the engine preserve it.
            String noteArg = note != null && note.length() > EhEngine.MAX_FAV_NOTE_LENGTH ? null : note;
            request.setArgs(galleryInfo.gid, galleryInfo.token, slot, noteArg);
            request.setCallback(listener);
            client.execute(request);
        } else if (slot == FavoriteSlotDialog.NONE) {
            removeFromFavorites(activity, galleryInfo, listener);
        } else {
            listener.onFailure(new Exception("Invalid favorite slot: " + slot));
        }
    }

    private static int resolveCurrentSlot(GalleryInfo galleryInfo) {
        boolean isLocal = EhDB.containLocalFavorites(galleryInfo.gid);
        if (galleryInfo instanceof GalleryDetail) {
            GalleryDetail detail = (GalleryDetail) galleryInfo;
            if (detail.isFavorited) {
                if (detail.favoriteSlot >= 0 && detail.favoriteSlot <= 9) {
                    return detail.favoriteSlot;
                }
                if (detail.favoriteName != null) {
                    String target = detail.favoriteName.trim();
                    String[] favCat = Settings.getFavCat();
                    for (int i = 0; i < favCat.length && i < 10; i++) {
                        if (favCat[i] != null && favCat[i].trim().equalsIgnoreCase(target)) {
                            detail.favoriteSlot = i;
                            return i;
                        }
                    }
                }
                return FavoriteSlotDialog.UNKNOWN_CLOUD;
            }
            return isLocal ? FavoriteSlotDialog.LOCAL : FavoriteSlotDialog.NONE;
        }
        if (galleryInfo.favoriteSlot >= 0 && galleryInfo.favoriteSlot <= 9) {
            return galleryInfo.favoriteSlot;
        }
        return isLocal ? FavoriteSlotDialog.LOCAL : FavoriteSlotDialog.NONE;
    }

    private static String slotNameFor(int slot) {
        if (slot >= 0 && slot <= 9) {
            String[] favCat = Settings.getFavCat();
            return favCat[slot];
        }
        return null;
    }

    public static void addToFavorites(final Activity activity, final GalleryInfo galleryInfo,
                                      final EhClient.Callback<Void> listener, boolean forceDialog) {
        int defaultSlot = Settings.getDefaultFavSlot();
        int currentSlot = resolveCurrentSlot(galleryInfo);
        if (currentSlot != FavoriteSlotDialog.NONE) {
            manageFavorites(activity, galleryInfo, listener);
            return;
        }
        if (!forceDialog && defaultSlot >= -1 && defaultSlot <= 9) {
            String newFavoriteName = slotNameFor(defaultSlot);
            // Pass null note for cloud default-add so any pre-existing server note is fetched and preserved.
            String noteArg = defaultSlot >= 0 ? null : "";
            doAddToFavorites(activity, galleryInfo, defaultSlot, noteArg,
                    new DelegateFavoriteCallback(listener, galleryInfo, newFavoriteName, defaultSlot, false));
        } else {
            FavoriteSlotDialog.show(activity, galleryInfo, FavoriteSlotDialog.NONE,
                    (selectedSlot, note, remember) -> {
                        if (remember && selectedSlot >= -1 && selectedSlot <= 9) {
                            Settings.putDefaultFavSlot(selectedSlot);
                        } else if (!remember) {
                            Settings.putDefaultFavSlot(Settings.INVALID_DEFAULT_FAV_SLOT);
                        }
                        if (selectedSlot == FavoriteSlotDialog.NONE) {
                            listener.onCancel();
                            return;
                        }
                        String newFavoriteName = slotNameFor(selectedSlot);
                        doAddToFavorites(activity, galleryInfo, selectedSlot, note,
                                new DelegateFavoriteCallback(listener, galleryInfo, newFavoriteName, selectedSlot, false));
                    },
                    listener::onCancel);
        }
    }

    public static void manageFavorites(final Activity activity, final GalleryInfo galleryInfo,
                                       final EhClient.Callback<Void> listener) {
        int currentSlot = resolveCurrentSlot(galleryInfo);
        boolean wasLocal = EhDB.containLocalFavorites(galleryInfo.gid);
        boolean knownCloud = (galleryInfo instanceof GalleryDetail && ((GalleryDetail) galleryInfo).isFavorited)
                || (galleryInfo.favoriteSlot >= 0 && galleryInfo.favoriteSlot <= 9);
        FavoriteSlotDialog.show(activity, galleryInfo, currentSlot,
                (selectedSlot, note, remember, existingCloud) -> {
                    if (selectedSlot == FavoriteSlotDialog.NONE) {
                        removeFromFavorites(activity, galleryInfo, listener);
                        return;
                    }
                    if (selectedSlot == FavoriteSlotDialog.LOCAL) {
                        // Save locally FIRST so a cloud-delete failure or crash can never lose the favorite.
                        try {
                            EhDB.putLocalFavorite(galleryInfo);
                        } catch (RuntimeException e) {
                            listener.onFailure(e);
                            return;
                        }
                        if (knownCloud) {
                            EhClient client = EhApplication.getEhClient(activity);
                            EhRequest request = new EhRequest();
                            request.setMethod(EhClient.METHOD_ADD_FAVORITES);
                            request.setArgs(galleryInfo.gid, galleryInfo.token, -1, "");
                            request.setCallback(new DelegateFavoriteCallback(
                                    listener, galleryInfo, null, FavoriteSlotDialog.LOCAL, false));
                            client.execute(request);
                        } else {
                            new DelegateFavoriteCallback(
                                    listener, galleryInfo, null, FavoriteSlotDialog.LOCAL, false)
                                    .onSuccess(null);
                        }
                    } else if (selectedSlot >= 0 && selectedSlot <= 9) {
                        String newFavoriteName = slotNameFor(selectedSlot);
                        // The popup may reveal an existing cloud favorite missing from the list.
                        boolean wasCloud = knownCloud || existingCloud;
                        boolean removeLocalAfterCloudAdd = wasLocal && !wasCloud;
                        doAddToFavorites(activity, galleryInfo, selectedSlot, note,
                                new DelegateFavoriteCallback(
                                        listener, galleryInfo, newFavoriteName, selectedSlot, removeLocalAfterCloudAdd));
                    } else {
                        listener.onFailure(new Exception("Invalid favorite slot: " + selectedSlot));
                    }
                },
                listener::onCancel);
    }

    public static void removeFromFavorites(Activity activity, GalleryInfo galleryInfo,
                                           final EhClient.Callback<Void> listener) {
        boolean isLocal = EhDB.containLocalFavorites(galleryInfo.gid);
        boolean isCloud = (galleryInfo instanceof GalleryDetail && ((GalleryDetail) galleryInfo).isFavorited)
                || (galleryInfo.favoriteSlot >= 0 && galleryInfo.favoriteSlot <= 9);
        if (isLocal && !isCloud) {
            EhDB.removeLocalFavorites(galleryInfo.gid);
            new DelegateFavoriteCallback(listener, galleryInfo, null, FavoriteSlotDialog.NONE, false)
                    .onSuccess(null);
            return;
        }
        // Delete from cloud FIRST; only remove local copy on success so failed requests never lose local data.
        EhClient client = EhApplication.getEhClient(activity);
        EhRequest request = new EhRequest();
        request.setMethod(EhClient.METHOD_ADD_FAVORITES);
        request.setArgs(galleryInfo.gid, galleryInfo.token, -1, "");
        request.setCallback(new DelegateFavoriteCallback(
                listener, galleryInfo, null, FavoriteSlotDialog.NONE, isLocal));
        client.execute(request);
    }

    private static class DelegateFavoriteCallback implements EhClient.Callback<Void> {

        private final EhClient.Callback<Void> delegate;
        private final GalleryInfo info;
        private final String newFavoriteName;
        private final int slot;
        private final boolean removeLocalOnSuccess;

        DelegateFavoriteCallback(EhClient.Callback<Void> delegate, GalleryInfo info,
                                 String newFavoriteName, int slot,
                                 boolean removeLocalOnSuccess) {
            this.delegate = delegate;
            this.info = info;
            this.newFavoriteName = newFavoriteName;
            this.slot = slot;
            this.removeLocalOnSuccess = removeLocalOnSuccess;
        }

        @Override
        public void onSuccess(Void result) {
            if (removeLocalOnSuccess) {
                EhDB.removeLocalFavorites(info.gid);
            }
            FavouriteStatusRouter.applyStatus(info, slot, newFavoriteName);
            EhApplication.getFavouriteStatusRouter().modifyFavourites(info.gid, slot, newFavoriteName);
            delegate.onSuccess(result);
        }

        @Override
        public void onFailure(Exception e) {
            delegate.onFailure(e);
        }

        @Override
        public void onCancel() {
            delegate.onCancel();
        }
    }

    public static void startDownload(final MainActivity activity, final GalleryInfo galleryInfo, boolean forceDefault) {
        startDownload(activity, Collections.singletonList(galleryInfo), forceDefault);
    }

    // TODO Add context if activity and context are different style
    public static void startDownload(final MainActivity activity, final List<GalleryInfo> galleryInfos, boolean forceDefault) {
        final DownloadManager dm = EhApplication.getDownloadManager(activity);

        LongList toStart = new LongList();
        List<GalleryInfo> toAdd = new ArrayList<>();
        for (GalleryInfo gi : galleryInfos) {
            if (dm.containDownloadInfo(gi.gid)) {
                toStart.add(gi.gid);
            } else {
                toAdd.add(gi);
            }
        }

        if (!toStart.isEmpty()) {
            Intent intent = new Intent(activity, DownloadService.class);
            intent.setAction(DownloadService.ACTION_START_RANGE);
            intent.putExtra(DownloadService.KEY_GID_LIST, toStart);
            activity.startService(intent);
        }

        if (toAdd.isEmpty()) {
            activity.showTip(R.string.added_to_download_list, BaseScene.LENGTH_SHORT);
            return;
        }

        boolean justStart = forceDefault;
        String label = null;
        // Get default download label
        if (!justStart && Settings.getHasDefaultDownloadLabel()) {
            label = Settings.getDefaultDownloadLabel();
            justStart = label == null || dm.containLabel(label);
        }
        // If there is no other label, just use null label
        if (!justStart && 0 == dm.getLabelList().size()) {
            justStart = true;
            label = null;
        }

        if (justStart) {
            // Got default label
            for (GalleryInfo gi : toAdd) {
                Intent intent = new Intent(activity, DownloadService.class);
                intent.setAction(DownloadService.ACTION_START);
                intent.putExtra(DownloadService.KEY_LABEL, label);
                intent.putExtra(DownloadService.KEY_GALLERY_INFO, gi);
                activity.startService(intent);
            }
            // Notify
            activity.showTip(R.string.added_to_download_list, BaseScene.LENGTH_SHORT);
        } else {
            // Let use chose label
            List<DownloadLabel> list = dm.getLabelList();
            final String[] items = new String[list.size() + 1];
            items[0] = activity.getString(R.string.default_download_label_name);
            for (int i = 0, n = list.size(); i < n; i++) {
                items[i + 1] = list.get(i).getLabel();
            }

            new ListCheckBoxDialogBuilder(activity, items,
                    (builder, dialog, position) -> {
                        String label1;
                        if (position == 0) {
                            label1 = null;
                        } else {
                            label1 = items[position];
                            if (!dm.containLabel(label1)) {
                                label1 = null;
                            }
                        }
                        // Start download
                        for (GalleryInfo gi : toAdd) {
                            Intent intent = new Intent(activity, DownloadService.class);
                            intent.setAction(DownloadService.ACTION_START);
                            intent.putExtra(DownloadService.KEY_LABEL, label1);
                            intent.putExtra(DownloadService.KEY_GALLERY_INFO, gi);
                            activity.startService(intent);
                        }
                        // Save settings
                        if (builder.isChecked()) {
                            Settings.putHasDefaultDownloadLabel(true);
                            Settings.putDefaultDownloadLabel(label1);
                        } else {
                            Settings.putHasDefaultDownloadLabel(false);
                        }
                        // Notify
                        activity.showTip(R.string.added_to_download_list, BaseScene.LENGTH_SHORT);
                    }, activity.getString(R.string.remember_download_label), false)
                    .setTitle(R.string.download)
                    .show();
        }
    }

    public static void ensureNoMediaFile(UniFile file) {
        if (null == file) {
            return;
        }

        UniFile noMedia = file.createFile(".nomedia");
        if (null == noMedia) {
            return;
        }

        InputStream is = null;
        try {
            is = noMedia.openInputStream();
        } catch (IOException e) {
            // Ignore
        } finally {
            IOUtils.closeQuietly(is);
        }
    }

    public static void removeNoMediaFile(UniFile file) {
        if (null == file) {
            return;
        }

        UniFile noMedia = file.subFile(".nomedia");
        if (null != noMedia && noMedia.isFile()) {
            noMedia.delete();
        }
    }
}
