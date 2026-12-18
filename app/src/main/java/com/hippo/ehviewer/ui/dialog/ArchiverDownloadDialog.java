package com.hippo.ehviewer.ui.dialog;

import static com.hippo.ehviewer.ui.scene.BaseScene.LENGTH_LONG;
import static com.hippo.ehviewer.ui.scene.BaseScene.LENGTH_SHORT;

import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.net.Uri;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.hippo.app.ListCheckBoxDialogBuilder;
import com.hippo.ehviewer.EhApplication;
import com.hippo.ehviewer.R;
import com.hippo.ehviewer.Settings;
import com.hippo.ehviewer.client.EhClient;
import com.hippo.ehviewer.client.EhRequest;
import com.hippo.ehviewer.client.data.ArchiverData;
import com.hippo.ehviewer.client.data.GalleryDetail;
import com.hippo.ehviewer.client.exception.NoHAtHClientException;
import com.hippo.ehviewer.dao.DownloadLabel;
import com.hippo.ehviewer.download.ArchiverDownloadCompleter;
import com.hippo.ehviewer.download.ArchiverDownloader;
import com.hippo.ehviewer.download.DownloadManager;
import com.hippo.ehviewer.ui.MainActivity;
import com.hippo.ehviewer.ui.scene.EhCallback;
import com.hippo.ehviewer.widget.LimitsCountView;
import com.hippo.ehviewer.ui.scene.gallery.detail.GalleryDetailScene;
import com.hippo.scene.SceneFragment;

import java.util.List;

public class ArchiverDownloadDialog implements
        DialogInterface.OnDismissListener, EhClient.Callback<ArchiverData> {
    final private GalleryDetail galleryDetail;
    final private Context context;
    final private GalleryDetailScene detailScene;
    private Dialog dialog;
    private TextView galleryNameView;
    private TextView currentFunds;
    private TextView originalCost;
    private TextView originalSize;
    private TextView resampleCost;
    private TextView resampleSize;
    private Button resampleDownload;
    private Button originalDownload;
    private ProgressBar progressBar;
    private LinearLayout body;
    private ArchiverData data = new ArchiverData();

    public ArchiverDownloadDialog(GalleryDetail galleryDetail, GalleryDetailScene detailScene) {
        this.galleryDetail = galleryDetail;
        this.detailScene = detailScene;
        this.context = detailScene.getEHContext();
    }

    public void showDialog() {
        dialog = new AlertDialog.Builder(context)
                .setTitle(R.string.dialog_archiver_title)
                .setView(R.layout.dialog_archiver)
                .setOnDismissListener(this)
                .show();

        galleryNameView = dialog.findViewById(R.id.dialog_archiver_gallery_name);
        currentFunds = dialog.findViewById(R.id.dialog_archiver_current_funds);
        originalCost = dialog.findViewById(R.id.dialog_archiver_original_cost);
        originalSize = dialog.findViewById(R.id.dialog_archiver_original_size);
        resampleCost = dialog.findViewById(R.id.dialog_archiver_resample_cost);
        resampleSize = dialog.findViewById(R.id.dialog_archiver_resample_size);
        resampleDownload = dialog.findViewById(R.id.dialog_archiver_resample_download);
        originalDownload = dialog.findViewById(R.id.dialog_archiver_original_download);
        progressBar = dialog.findViewById(R.id.dialog_archiver_progress);
        body = dialog.findViewById(R.id.dialog_archiver_body);
        resampleDownload.setOnClickListener(this::onArchiverDownload);
        originalDownload.setOnClickListener(this::onArchiverDownload);
        EhRequest mRequest = new EhRequest().setMethod(EhClient.METHOD_ARCHIVER)
                .setArgs(galleryDetail.archiveUrl, galleryDetail.gid, galleryDetail.token)
                .setCallback(this);

        assert mRequest != null;

        EhApplication.getEhClient(context).execute(mRequest);
    }

    private void onArchiverDownload(View view) {
        try {
            String url = null;
            String dltype = null;
            String dlcheck = null;
            if (view == originalDownload) {
                url = data.originalUrl;
                dltype = "org";
                dlcheck = "Download Original Archive";
            } else if (view == resampleDownload) {
                url = data.resampleUrl;
                dltype = "res";
                dlcheck = "Download Resample Archive";
            }

            if (url == null) {
                return;
            }
            MainActivity activity = detailScene.getActivity2();

            if (null != context && null != activity && galleryDetail != null) {
                EhRequest request = new EhRequest();
                request.setMethod(EhClient.METHOD_DOWNLOAD_ARCHIVER);
                request.setArgs(url, galleryDetail.archiveUrl, dltype, dlcheck);
                request.setCallback(new DownloadArchiverListener(context, activity.getStageId(), detailScene.getTag(), this));
                EhApplication.getEhClient(context).execute(request);
            }

        } finally {
            progressBar.setVisibility(View.VISIBLE);
            body.setVisibility(View.INVISIBLE);
        }
    }

    @Override
    public void onDismiss(DialogInterface dialog) {
        // 下载在应用内继续；完成由 ArchiverDownloadCompleter 处理
    }

    @Override
    public void onSuccess(ArchiverData result) {
        data = result;
        bindGalleryName(result);
        bindFunds(result);
        String oC = context.getString(R.string.archiver_dialog_cost, data.originalCost);
        String rC = context.getString(R.string.archiver_dialog_cost, data.resampleCost);
        originalCost.setText(oC);
        resampleCost.setText(rC);

        String oS = context.getString(R.string.archiver_dialog_size, data.originalSize);
        String rS = context.getString(R.string.archiver_dialog_size, data.resampleSize);

        originalSize.setText(oS);
        resampleSize.setText(rS);
        progressBar.setVisibility(View.GONE);
        body.setVisibility(View.VISIBLE);
    }

    /**
     * 显示归档页上的画廊名。解析不到标题时改用详情里已有的标题。
     */
    private void bindGalleryName(ArchiverData result) {
        String name = result.galleryName;
        if (name == null || name.isEmpty()) {
            name = galleryDetail == null ? null : galleryDetail.title;
        }
        if (name == null) {
            name = "";
        }
        galleryNameView.setText(name);
    }

    /**
     * 显示余额。页面带有 GP 时直接使用；没有时读取侧栏配额，尚未加载则等请求回来再填。
     * 对话框已关闭、未登录或配额请求失败时保留「当前拥有」文案。
     */
    private void bindFunds(ArchiverData result) {
        String label = context.getString(R.string.archiver_dialog_current_funds);
        if (result.funds != null && !result.funds.isEmpty()) {
            currentFunds.setText(label + result.funds);
            return;
        }
        currentFunds.setText(label);
        MainActivity activity = detailScene.getActivity2();
        if (activity == null) {
            return;
        }
        LimitsCountView limitsCountView = activity.getLimitsCountView();
        if (limitsCountView == null) {
            return;
        }
        limitsCountView.loadImageLimits(text -> {
            if (dialog != null && dialog.isShowing()) {
                currentFunds.setText(label + text);
            }
        });
    }

    @Override
    public void onFailure(Exception e) {
    }

    @Override
    public void onCancel() {

    }

    private class DownloadArchiverListener extends EhCallback<GalleryDetailScene, String> {
        final Context context;

        public DownloadArchiverListener(Context context, int stageId, String sceneTag, ArchiverDownloadDialog archiverDownloadDialog) {
            super(context, stageId, sceneTag);
            this.context = context;
        }

        @Override
        public void onSuccess(String downloadUrl) {
            if (dialog != null && !dialog.isShowing()) {
                return;
            }

            if (downloadUrl == null || downloadUrl.trim().isEmpty()) {
                Toast.makeText(context, R.string.download_state_failed, Toast.LENGTH_LONG).show();
                return;
            }

            progressBar.setVisibility(View.INVISIBLE);
            body.setVisibility(View.VISIBLE);
            dialog.dismiss();

            String fileName = ArchiverDownloadCompleter.createFileName(galleryDetail.title, galleryDetail.gid);
            if (fileName.isEmpty()) {
                Toast.makeText(context, R.string.download_state_failed, Toast.LENGTH_LONG).show();
                return;
            }

            Uri downloadUri = Uri.parse(downloadUrl);
            String scheme = downloadUri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                Log.w("ArchiverDownloadDialog", "Invalid download URL scheme: " + downloadUrl);
                Toast.makeText(context, R.string.download_state_failed, Toast.LENGTH_LONG).show();
                return;
            }

            ArchiverDownloader downloader = ArchiverDownloader.getInstance(context);
            if (downloader == null) {
                Toast.makeText(context, R.string.download_state_failed, Toast.LENGTH_LONG).show();
                return;
            }

            chooseLabelThenStart(downloadUrl, fileName, downloader);
        }

        @Override
        public void onFailure(Exception e) {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
            if (e instanceof NoHAtHClientException) {
                showTip(R.string.download_h_h_failure_no_hath, LENGTH_LONG);
            } else {
                showTip(R.string.download_archive_failure, LENGTH_LONG);
            }
        }

        @Override
        public void onCancel() {
        }

        @Override
        public boolean isInstance(SceneFragment scene) {
            return scene instanceof GalleryDetailScene;
        }
    }

    /**
     * 按档案默认分组记忆决定是否弹窗；选定后启动下载并绑定详情页进度。
     */
    private void chooseLabelThenStart(String downloadUrl, String fileName,
            ArchiverDownloader downloader) {
        MainActivity activity = detailScene.getActivity2();
        if (activity == null) {
            Toast.makeText(context, R.string.download_state_failed, Toast.LENGTH_LONG).show();
            return;
        }
        DownloadManager dm = EhApplication.getDownloadManager(context);
        boolean justStart = false;
        String label = null;
        if (Settings.getHasDefaultArchiverDownloadLabel()) {
            label = Settings.getDefaultArchiverDownloadLabel();
            justStart = label == null || dm.containLabel(label);
        }
        if (!justStart && dm.getLabelList().isEmpty()) {
            justStart = true;
            label = null;
        }
        if (justStart) {
            startArchiverDownload(downloader, downloadUrl, fileName, label);
            return;
        }
        List<DownloadLabel> list = dm.getLabelList();
        final String[] items = new String[list.size() + 1];
        items[0] = context.getString(R.string.default_download_label_name);
        for (int i = 0, n = list.size(); i < n; i++) {
            items[i + 1] = list.get(i).getLabel();
        }
        new ListCheckBoxDialogBuilder(activity, items,
                (builder, dialog, position) -> {
                    String selected;
                    if (position == 0) {
                        selected = null;
                    } else {
                        selected = items[position];
                        if (!dm.containLabel(selected)) {
                            selected = null;
                        }
                    }
                    if (builder != null && builder.isChecked()) {
                        Settings.putHasDefaultArchiverDownloadLabel(true);
                        Settings.putDefaultArchiverDownloadLabel(selected);
                    } else {
                        Settings.putHasDefaultArchiverDownloadLabel(false);
                    }
                    startArchiverDownload(downloader, downloadUrl, fileName, selected);
                }, context.getString(R.string.remember_download_label), false)
                .setTitle(R.string.dialog_archiver_title)
                .show();
    }

    /**
     * 启动档案下载并提示用户，同时在详情页显示进度条。
     */
    private void startArchiverDownload(ArchiverDownloader downloader, String downloadUrl,
            String fileName, String label) {
        downloader.start(context, galleryDetail, downloadUrl, fileName, label);
        detailScene.bindArchiverProgress(galleryDetail);
        MainActivity activity = detailScene.getActivity2();
        if (activity != null) {
            activity.showTip(R.string.download_archive_started, LENGTH_SHORT);
        } else {
            Toast.makeText(context, R.string.download_archive_started, Toast.LENGTH_SHORT).show();
        }
    }
}
