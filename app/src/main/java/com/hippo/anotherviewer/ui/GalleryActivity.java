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

package com.hippo.anotherviewer.ui;

import static com.hippo.anotherviewer.ui.scene.download.DownloadsScene.LOCAL_GALLERY_INFO_CHANGE;

import android.animation.Animator;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.res.Configuration;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Resources;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StrictMode;
import android.text.TextUtils;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.MimeTypeMap;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResult;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.util.Consumer;
import androidx.window.java.layout.WindowInfoTrackerCallbackAdapter;
import androidx.window.layout.DisplayFeature;
import androidx.window.layout.FoldingFeature;
import androidx.window.layout.WindowInfoTracker;
import androidx.window.layout.WindowLayoutInfo;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.hippo.android.resource.AttrResources;
import com.hippo.anotherviewer.AppConfig;
import com.hippo.anotherviewer.R;
import com.hippo.anotherviewer.Settings;
import com.hippo.anotherviewer.client.PrivacyMask;
import com.hippo.anotherviewer.client.data.GalleryInfo;
import com.hippo.anotherviewer.SiteDB;
import com.hippo.anotherviewer.dao.DownloadInfo;
import com.hippo.anotherviewer.dao.HistoryInfo;
import com.hippo.anotherviewer.event.GalleryActivityEvent;
import com.hippo.anotherviewer.event.PrivacyMaskChanged;
import com.hippo.anotherviewer.gallery.ArchiveGalleryProvider;
import com.hippo.anotherviewer.gallery.DirGalleryProvider;
import com.hippo.anotherviewer.gallery.DownloadGalleryProvider;
import com.hippo.anotherviewer.gallery.SiteGalleryProvider;
import com.hippo.anotherviewer.gallery.GalleryProvider2;
import com.hippo.anotherviewer.gallery.WebUiGalleryProvider;
import com.hippo.anotherviewer.spider.SpiderDen;
import com.hippo.anotherviewer.spider.SpiderInfo;
import com.hippo.anotherviewer.ui.pane.DuoHingeMonitor;
import com.hippo.anotherviewer.ui.pane.DuoSupport;
import com.hippo.anotherviewer.webui.WebUiConfig;
import com.hippo.anotherviewer.webui.WebUiAutoSyncScheduler;
import com.hippo.anotherviewer.webui.WebUiSettings;
import com.hippo.anotherviewer.widget.FoldPolicy;
import com.hippo.anotherviewer.widget.GalleryGuideView;
import com.hippo.anotherviewer.widget.GalleryHeader;
import com.hippo.anotherviewer.widget.ReversibleSeekBar;
import com.hippo.lib.glgallery.GalleryPageView;
import com.hippo.lib.glgallery.GalleryProvider;
import com.hippo.lib.glgallery.GalleryView;
import com.hippo.lib.glgallery.SimpleAdapter;
import com.hippo.lib.glview.image.ImageWrapper;
import com.hippo.lib.glview.view.GLRootView;
import com.hippo.unifile.UniFile;
import com.hippo.util.ExceptionUtils;
import com.hippo.util.IoThreadPoolExecutor;
import com.hippo.util.SystemUiHelper;
import com.hippo.widget.ColorView;
import com.hippo.lib.yorozuya.AnimationUtils;
import com.hippo.lib.yorozuya.ConcurrentPool;
import com.hippo.lib.yorozuya.IOUtils;
import com.hippo.lib.yorozuya.MathUtils;
import com.hippo.lib.yorozuya.ResourcesUtils;
import com.hippo.lib.yorozuya.SimpleAnimatorListener;
import com.hippo.lib.yorozuya.SimpleHandler;
import com.hippo.lib.yorozuya.ViewUtils;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.microedition.khronos.egl.EGL10;
import javax.microedition.khronos.egl.EGLContext;
import javax.microedition.khronos.egl.EGLDisplay;

public class GalleryActivity extends SiteActivity implements SeekBar.OnSeekBarChangeListener, GalleryView.Listener {

    public static final String ACTION_DIR = "dir";
    public static final String ACTION_EH = "eh";

    public static final String KEY_ACTION = "action";
    public static final String KEY_FILENAME = "filename";
    public static final String KEY_URI = "uri";
    public static final String KEY_GALLERY_INFO = "gallery_info";
    public static final String DATA_IN_EVENT = "data_in_event";
    public static final String KEY_PAGE = "page";
    public static final String KEY_CURRENT_INDEX = "current_index";

    private static final long SLIDER_ANIMATION_DURING = 150;
    private static final long HIDE_SLIDER_DELAY = 3000;

    private static final int WRITE_REQUEST_CODE = 43;

    private String mAction;
    private String mFilename;
    private Uri mUri;
    private GalleryInfo mGalleryInfo;
    private int mPage;
    private String mCacheFileName;

    @Nullable
    private GLRootView mGLRootView;
    @Nullable
    private GalleryView mGalleryView;

    @Nullable
    private GalleryProvider2 mGalleryProvider;
    @Nullable
    private GalleryAdapter mGalleryAdapter;

    @Nullable
    private SystemUiHelper mSystemUiHelper;
    private boolean mShowSystemUi;

    @Nullable
    private ColorView mMaskView;
    @Nullable
    private View mClock;
    @Nullable
    private TextView mProgress;
    @Nullable
    private View mBattery;
    @Nullable
    private View mSeekBarPanel;
    @Nullable
    private ImageView mAutoTransferPanel;
    @Nullable
    private TextView mLeftText;
    @Nullable
    private TextView mRightText;
    @Nullable
    private ReversibleSeekBar mSeekBar;

    private ObjectAnimator mSeekBarPanelAnimator;
    private ObjectAnimator mAutoTransferAnimator;

    private int mLayoutMode;
    private int mSpreadMode;
    // 姿态切换重建视图时 GL 视图的瞬时 currentIndex 可能已被窗口重排重置（回到 0），
    // 用翻页回调里最后已知的页码重建，保证跨屏/折回不丢位置
    private int mLastKnownPageIndex = -1;
    private int mLastRootWidth = -1;
    private int mLastRootHeight = -1;
    private WindowInfoTrackerCallbackAdapter mWindowInfoTracker;
    @Nullable
    private DuoHingeMonitor mDuoHingeMonitor;
    @Nullable
    private DuoHingeMonitor.Listener mDuoHingeListener;
    private final Consumer<WindowLayoutInfo> mWindowLayoutInfoConsumer = info -> {
        if (mGalleryView == null) {
            return;
        }
        int splitX = -1;
        for (DisplayFeature feature : info.getDisplayFeatures()) {
            if (feature instanceof FoldingFeature) {
                FoldingFeature fold = (FoldingFeature) feature;
                // FoldPolicy decides whether the fold actually separates two
                // display panels (FULL occlusion hinge or HALF_OPENED angle);
                // a FLAT glass crease is one continuous screen and keeps the
                // pages flowing across it. Intentional behaviour change: the
                // old logic split on any VERTICAL fold, ignoring state and
                // occlusion.
                splitX = FoldPolicy.readerSplitX(fold.getBounds(),
                        fold.getOrientation() == FoldingFeature.Orientation.VERTICAL
                                ? FoldPolicy.ORIENTATION_VERTICAL
                                : FoldPolicy.ORIENTATION_HORIZONTAL,
                        fold.getState() == FoldingFeature.State.HALF_OPENED
                                ? FoldPolicy.STATE_HALF_OPENED
                                : FoldPolicy.STATE_FLAT,
                        fold.getOcclusionType() == FoldingFeature.OcclusionType.FULL
                                ? FoldPolicy.OCCLUSION_FULL
                                : FoldPolicy.OCCLUSION_NONE,
                        // fold bounds are in window coordinates
                        getWindow().getDecorView().getWidth());
                break;
            }
        }
        if (DuoSupport.isDuoHardware() && mDuoHingeMonitor != null) {
            int width = getWindow().getDecorView().getWidth();
            int height = getWindow().getDecorView().getHeight();
            if (width <= 0 && mDuoHingeMonitor.hasReading() && mDuoHingeMonitor.isDual()) {
                // 窗口还没测量完：不要用空特征把布局压成单页，等 onLayoutChange。
                return;
            }
            if (mDuoHingeMonitor.hasReading() && !mDuoHingeMonitor.isDual()) {
                // 角度明确为单屏（合上/折到背面）：忽略可能残留的折叠特征。
                splitX = -1;
            } else if (splitX < 0 && mDuoHingeMonitor.isDual() && width > height) {
                // 系统没有给出可用折叠特征时，用铰链角度兜底：横屏双屏按窗口中心分页。
                splitX = width / 2;
            }
        }
        if (DuoSupport.isDuoHardware()) {
            // Duo 真机：分离铰链（跨屏）= 双页，单屏/折叠 = 单页，姿态变化时自动切换
            applyDuoPostureLayout(splitX >= 0);
        }
        mGalleryView.setSplitX(splitX);
    };
    private int mSize;
    private int mCurrentIndex;

    /**
     * Page index last handed to the durable HISTORY-row persist path (page-turn
     * bridge or exit flush). Volatile: written from the GL render thread when a
     * page-turn write is enqueued, read on the main thread in the onPause /
     * onDestroy flush. Lets the flush skip when a queued task already carries
     * the exact same page (same value, same outcome) without regressing it.
     */
    private volatile int mLastPersistedIndex = Integer.MIN_VALUE;
    /** Whether the HISTORY row for this gallery was verified/created this session. */
    private volatile boolean mHistoryRowEnsured;

    private boolean canFinish = false;
    private boolean autoTransferring = false;

    private final ConcurrentPool<NotifyTask> mNotifyTaskPool = new ConcurrentPool<>(3);

    private ScheduledExecutorService transferService = Executors.newSingleThreadScheduledExecutor();
    private final Handler transHandle = new Handler(Looper.getMainLooper());

    private final ValueAnimator.AnimatorUpdateListener mUpdateSliderListener = new ValueAnimator.AnimatorUpdateListener() {
        @Override
        public void onAnimationUpdate(ValueAnimator animation) {
            if (null != mSeekBarPanel) {
                mSeekBarPanel.requestLayout();
            }
            if (null != mAutoTransferPanel) {
                mAutoTransferPanel.requestLayout();
            }
        }
    };

    private final SimpleAnimatorListener mShowSliderListener = new SimpleAnimatorListener() {
        @Override
        public void onAnimationEnd(Animator animation) {
            mSeekBarPanelAnimator = null;
            mAutoTransferAnimator = null;
        }
    };

    private final SimpleAnimatorListener mHideSliderListener = new SimpleAnimatorListener() {
        @Override
        public void onAnimationEnd(Animator animation) {
            mSeekBarPanelAnimator = null;
            if (mSeekBarPanel != null) {
                mSeekBarPanel.setVisibility(View.INVISIBLE);
            }
            mAutoTransferAnimator = null;
            if (mAutoTransferPanel != null) {
                mAutoTransferPanel.setVisibility(View.INVISIBLE);
            }
        }
    };

    private final Runnable mHideSliderRunnable = new Runnable() {
        @Override
        public void run() {
            if (mSeekBarPanel != null) {
                hideSlider(mSeekBarPanel, mSeekBarPanelAnimator);
                hideSlider(mAutoTransferPanel, mAutoTransferAnimator);
            }
        }
    };

    @Override
    protected int getThemeResId(int theme) {
        switch (theme) {
            case Settings.THEME_LIGHT:
            default:
                return R.style.AppTheme_Gallery;
            case Settings.THEME_DARK:
                return R.style.AppTheme_Gallery_Dark;
            case Settings.THEME_BLACK:
                return R.style.AppTheme_Gallery_Black;
        }
    }

    private void buildProvider() {
        if (mGalleryProvider != null) {
            return;
        }

        if (ACTION_DIR.equals(mAction)) {
            if (mFilename != null) {
                mGalleryProvider = new DirGalleryProvider(UniFile.fromFile(new File(mFilename)));
            }
        } else if (ACTION_EH.equals(mAction)) {
            if (mGalleryInfo != null) {
                // Local downloads win over remote reading: read straight from
                // the download folder when it exists (never create it here).
                // 仅当目录存在且 `.anotherviewer` 信息文件有效（SpiderInfo 非 null，
                // 内部已校验 gid/token）时才用本地下载阅读；旧下载/异常下载目录
                // 缺失信息文件时 DownloadGalleryProvider 会直接 STATE_ERROR 且不会
                // 回退，故此时落空继续走下面的远程阅读回退逻辑。
                if (mGalleryInfo instanceof DownloadInfo) {
                    UniFile downloadDir = SpiderDen.getExistingGalleryDownloadDir(mGalleryInfo);
                    if (downloadDir != null && SpiderInfo.getSpiderInfo(mGalleryInfo) != null) {
                        mGalleryProvider = new DownloadGalleryProvider(this, mGalleryInfo, downloadDir);
                    }
                }
                if (mGalleryProvider == null) {
                    // Remote reading (roadmap §2.4): when a WebUI server is
                    // configured and enabled, stream pages from the server instead
                    // of EH. Falls back to the normal provider otherwise.
                    WebUiSettings webUiSettings = new WebUiSettings(this);
                    WebUiConfig webUiConfig = webUiSettings.loadConfig();
                    if (webUiConfig != null && webUiSettings.remoteReadEnabled()) {
                        mGalleryProvider = new WebUiGalleryProvider(this, mGalleryInfo, webUiConfig);
                    } else {
                        mGalleryProvider = new SiteGalleryProvider(this, mGalleryInfo);
                    }
                }
            }
        } else if (Intent.ACTION_VIEW.equals(mAction)) {
            if (mUri != null) {
                // Only support zip now
                mGalleryProvider = new ArchiveGalleryProvider(this, mUri);
            }
        }
    }

    /**
     * eventbus 通知，用于修复跳转奔溃的问题
     *
     * @param event 通知数据对象
     */
    @Subscribe(threadMode = ThreadMode.MAIN, sticky = true)
    public void onGalleryActivityEvent(GalleryActivityEvent event) {
        if (mGalleryProvider != null) {
            return;
        }
        mGalleryInfo = event.galleryInfo;
        mPage = event.pagePosition;
        buildProvider();
        onCreateView(null);
    }

    /**
     * eventbus 通知，内容打码开关切换后重新绑定可见页面。经 provider 的
     * NotifyTask 走 GL 渲染线程（GalleryView.onDataChanged 仅在渲染线程生效）。
     *
     * @param event 通知数据对象
     */
    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onPrivacyMaskChanged(PrivacyMaskChanged event) {
        if (mGalleryProvider != null) {
            mGalleryProvider.notifyDataChanged();
        }
    }

    private void onInit() {
        Intent intent = getIntent();
        if (intent == null) {
            canFinish = true;
            return;
        }

        mAction = intent.getAction();
        mFilename = intent.getStringExtra(KEY_FILENAME);
        mUri = intent.getData();
        mGalleryInfo = intent.getParcelableExtra(KEY_GALLERY_INFO);
        boolean onEvent = intent.getBooleanExtra(DATA_IN_EVENT, false);
        if (!onEvent) {
            canFinish = true;
        }
        mPage = intent.getIntExtra(KEY_PAGE, -1);
        buildProvider();
    }

    private void onRestore(@NonNull Bundle savedInstanceState) {
        mAction = savedInstanceState.getString(KEY_ACTION);
        mFilename = savedInstanceState.getString(KEY_FILENAME);
        mUri = savedInstanceState.getParcelable(KEY_URI);
        mGalleryInfo = savedInstanceState.getParcelable(KEY_GALLERY_INFO);
        mPage = savedInstanceState.getInt(KEY_PAGE, -1);
        mCurrentIndex = savedInstanceState.getInt(KEY_CURRENT_INDEX);
        buildProvider();
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(KEY_ACTION, mAction);
        outState.putString(KEY_FILENAME, mFilename);
        outState.putParcelable(KEY_URI, mUri);
        if (mGalleryInfo != null) {
            outState.putParcelable(KEY_GALLERY_INFO, mGalleryInfo);
        }
        outState.putInt(KEY_PAGE, mPage);
        outState.putInt(KEY_CURRENT_INDEX, mCurrentIndex);
    }

    @Override
    @SuppressWarnings({"WrongConstant"})
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        if (Settings.getReadingFullscreen()) {
            Window w = getWindow();
            w.setFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION, WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            w.setFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS, WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
        }
        super.onCreate(savedInstanceState);
        StrictMode.VmPolicy.Builder builder = new StrictMode.VmPolicy.Builder();
        StrictMode.setVmPolicy(builder.build());
        builder.detectFileUriExposure();

        if (savedInstanceState == null) {
            onInit();
        } else {
            onRestore(savedInstanceState);
        }
        onCreateView(savedInstanceState);
        //注册事件
        EventBus.getDefault().register(this);
    }

    private void onCreateView(@Nullable Bundle savedInstanceState) {
        if (mGalleryProvider == null) {
            if (!canFinish) {
                return;
            }
            finish();
            return;
        }
        mGalleryProvider.start();

        // Get start page: a deep-linked page wins; otherwise take the best of
        // the local .spm progress and the synced HISTORY row progress (plan D2,
        // same double-source max as SpiderQueen's download-dir + cache).
        int startPage;
        if (savedInstanceState == null) {
            if (mPage >= 0) {
                startPage = mPage;
            } else {
                int providerPage = mGalleryProvider.getStartPage();
                int syncedPage = mGalleryInfo != null ? loadSyncedHistoryPage(mGalleryInfo.gid) : 0;
                startPage = Math.max(providerPage, syncedPage);
            }
        } else {
            startPage = mCurrentIndex;
        }

        if (!isEglAvailable()) {
            mGalleryProvider.stop();
            showGlFallbackView();
            return;
        }

        setContentView(R.layout.activity_gallery);
        mGLRootView = (GLRootView) ViewUtils.$$(this, R.id.gl_root_view);
        mGalleryAdapter = new GalleryAdapter(mGLRootView, mGalleryProvider);
        Resources resources = getResources();
        int readingDirection = Settings.getReadingDirection();
        boolean landscape = resources.getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        int layoutMode = readingDirection;
        int spreadMode = GalleryView.SPREAD_RIGHT_TO_LEFT;
        // Duo 真机：双页/单页完全由折叠姿态决定（fold listener 到达后动态重建，
        // 打开时先按单页渲染），不给用户选择；非 Duo 设备保留用户偏好。
        boolean prefDual = Settings.getReadingDualPage();
        // 双页仅在横屏 + 左右阅读方向下生效
        if (landscape && prefDual
                && (readingDirection == GalleryView.LAYOUT_LEFT_TO_RIGHT
                    || readingDirection == GalleryView.LAYOUT_RIGHT_TO_LEFT)) {
            layoutMode = GalleryView.LAYOUT_DUAL_PAGE;
            spreadMode = readingDirection == GalleryView.LAYOUT_RIGHT_TO_LEFT
                    ? GalleryView.SPREAD_RIGHT_TO_LEFT
                    : GalleryView.SPREAD_LEFT_TO_RIGHT;
        }
        mGalleryView = buildGalleryView(layoutMode, spreadMode, startPage);
        mGLRootView.setContentPane(mGalleryView);
        mGLRootView.setOnGenericMotionListener(this::onGenericMotion);
        mWindowInfoTracker = new WindowInfoTrackerCallbackAdapter(WindowInfoTracker.getOrCreate(this));
        mWindowInfoTracker.addWindowLayoutInfoListener(this,
                ContextCompat.getMainExecutor(this), mWindowLayoutInfoConsumer);
        // Duo 上的 androidx.window 不因窗口尺寸变化重推折叠信息（只在铰链姿态
        // 变化时推送），阅读中跨屏/折回会拿不到新几何：尺寸变化时重注册监听器
        // 强制刷新一次，保证双页/单页即时切换。
        View mainView = findViewById(R.id.main);
        if (mainView != null) {
            mainView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
                if (!DuoSupport.isDuoHardware()) {
                    return;
                }
                int width = r - l;
                int height = b - t;
                if (mLastRootWidth != -1 && (width != mLastRootWidth || height != mLastRootHeight)) {
                    reregisterWindowLayoutInfoListener();
                }
                mLastRootWidth = width;
                mLastRootHeight = height;
                if (mDuoHingeMonitor != null) {
                    applyDuoHingeState();
                }
            });
        }
        mGalleryProvider.setListener(mGalleryAdapter);
        mGalleryProvider.setGLRoot(mGLRootView);

        // System UI helper
        if (Settings.getReadingFullscreen()) {
            Window w = getWindow();
            w.setFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION, WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            w.setFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS, WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
            mSystemUiHelper = new SystemUiHelper(this, SystemUiHelper.LEVEL_IMMERSIVE, SystemUiHelper.FLAG_LAYOUT_IN_SCREEN_OLDER_DEVICES | SystemUiHelper.FLAG_IMMERSIVE_STICKY);
            mSystemUiHelper.hide();
            mShowSystemUi = false;
        }

        mMaskView = (ColorView) ViewUtils.$$(this, R.id.mask);
        mClock = ViewUtils.$$(this, R.id.clock);
        mProgress = (TextView) ViewUtils.$$(this, R.id.progress);
        mBattery = ViewUtils.$$(this, R.id.battery);
        mClock.setVisibility(Settings.getShowClock() ? View.VISIBLE : View.GONE);
        mProgress.setVisibility(Settings.getShowProgress() ? View.VISIBLE : View.GONE);
        mBattery.setVisibility(Settings.getShowBattery() ? View.VISIBLE : View.GONE);

        mSeekBarPanel = ViewUtils.$$(this, R.id.seek_bar_panel);
        mAutoTransferPanel = (ImageView) ViewUtils.$$(this, R.id.auto_transfer);
        mLeftText = (TextView) ViewUtils.$$(mSeekBarPanel, R.id.left);
        mRightText = (TextView) ViewUtils.$$(mSeekBarPanel, R.id.right);
        mSeekBar = (ReversibleSeekBar) ViewUtils.$$(mSeekBarPanel, R.id.seek_bar);
        mSeekBar.setOnSeekBarChangeListener(this);
        mAutoTransferPanel.setOnClickListener(this::autoRead);

        mSize = mGalleryProvider.size();
        mCurrentIndex = startPage;
        if (mGalleryView != null) {
            mLayoutMode = mGalleryView.getLayoutMode();
        }
        mSpreadMode = spreadMode;
        updateSlider();

        // Update keep screen on
        if (Settings.getKeepScreenOn()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }

        // Orientation
        int orientation;
        switch (Settings.getScreenRotation()) {
            default:
            case 0:
                orientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
                break;
            case 1:
                orientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
                break;
            case 2:
                orientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
                break;
            case 3:
                orientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR;
                break;
        }
        setRequestedOrientation(orientation);

        // Screen lightness
        setScreenLightness(Settings.getCustomScreenLightness(), Settings.getScreenLightness());

        // Cutout
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getWindow().getAttributes().layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;

            GalleryHeader galleryHeader = findViewById(R.id.gallery_header);
            galleryHeader.setOnApplyWindowInsetsListener((v, insets) -> {
                galleryHeader.setDisplayCutout(insets.getDisplayCutout());
                return insets;
            });
        }

        if (Settings.getGuideGallery()) {
            FrameLayout mainLayout = (FrameLayout) ViewUtils.$$(this, R.id.main);
            mainLayout.addView(new GalleryGuideView(this));
        }
    }

    /**
     * 封面页开关：Duo 真机双页布局下恒为关闭——跨屏打开即第一页与第二页同屏
     * （不先单独展示封面），其余设备/单页布局保持用户设置原样。
     */
    private boolean isCoverEnabled(int layoutMode) {
        if (DuoSupport.isDuoHardware() && layoutMode == GalleryView.LAYOUT_DUAL_PAGE) {
            return false;
        }
        return Settings.getReadingFirstPageCover();
    }

    private GalleryView buildGalleryView(int layoutMode, int spreadMode, int startPage) {
        Resources resources = getResources();
        return new GalleryView.Builder(this, mGalleryAdapter).setListener(this).setLayoutMode(layoutMode).setSpreadMode(spreadMode).setCoverEnabled(isCoverEnabled(layoutMode)).setScaleMode(Settings.getPageScaling()).setStartPosition(Settings.getStartPosition()).setStartPage(startPage).setBackgroundColor(AttrResources.getAttrColor(this, android.R.attr.colorBackground)).setEdgeColor(AttrResources.getAttrColor(this, R.attr.colorEdgeEffect) & 0xffffff | 0x33000000).setPagerInterval(Settings.getShowPageInterval() ? resources.getDimensionPixelOffset(R.dimen.gallery_pager_interval) : 0).setScrollInterval(Settings.getShowPageInterval() ? resources.getDimensionPixelOffset(R.dimen.gallery_scroll_interval) : 0).setPageMinHeight(resources.getDimensionPixelOffset(R.dimen.gallery_page_min_height)).setPageInfoInterval(resources.getDimensionPixelOffset(R.dimen.gallery_page_info_interval)).setProgressColor(ResourcesUtils.getAttrColor(this, androidx.appcompat.R.attr.colorPrimary)).setProgressSize(resources.getDimensionPixelOffset(R.dimen.gallery_progress_size)).setPageTextColor(AttrResources.getAttrColor(this, android.R.attr.textColorSecondary)).setPageTextSize(resources.getDimensionPixelOffset(R.dimen.gallery_page_text_size)).setPageTextTypeface(Typeface.DEFAULT).setErrorTextColor(resources.getColor(R.color.red_500, null)).setErrorTextSize(resources.getDimensionPixelOffset(R.dimen.gallery_error_text_size)).setDefaultErrorString(resources.getString(R.string.error_unknown)).setEmptyString(resources.getString(R.string.error_empty)).build();
    }

    private boolean isEglAvailable() {
        EGL10 egl = (EGL10) EGLContext.getEGL();
        EGLDisplay display = egl.eglGetDisplay(EGL10.EGL_DEFAULT_DISPLAY);
        if (display == null || display == EGL10.EGL_NO_DISPLAY) {
            return false;
        }

        int[] version = new int[2];
        if (!egl.eglInitialize(display, version)) {
            return false;
        }

        try {
            int[] numConfig = new int[1];
            return egl.eglChooseConfig(display, new int[]{EGL10.EGL_NONE}, null, 0, numConfig)
                    && numConfig[0] > 0;
        } catch (Throwable e) {
            return false;
        } finally {
            egl.eglTerminate(display);
        }
    }

    /**
     * Duo 真机姿态切换：跨屏（分离铰链）= 双页布局，单屏/折叠 = 单页布局。
     * GalleryActivity 声明了 configChanges=screenSize 不会重建，因此布局互斥时
     * 直接重建 GL 内容面板并保留当前页码。
     */
    private void applyDuoPostureLayout(boolean dual) {
        if (mGalleryView == null || mGLRootView == null) {
            return;
        }
        boolean isDual = mGalleryView.getLayoutMode() == GalleryView.LAYOUT_DUAL_PAGE;
        if (dual == isDual) {
            return;
        }
        rebuildDuoLayout(dual);
    }

    /** 按双页/单页强制重建 GL 内容面板，保留当前页码（调用方已确认需要切换）。 */
    private void rebuildDuoLayout(boolean dual) {
        if (mGalleryView == null || mGLRootView == null) {
            return;
        }
        // 窗口重排可能已把 GL 视图的瞬时页码重置为 0，用翻页回调的最后已知页码
        int currentIndex = mLastKnownPageIndex >= 0
                ? mLastKnownPageIndex
                : mGalleryView.getCurrentIndex();
        int layoutMode;
        int spreadMode;
        if (dual) {
            boolean ltr = Settings.getReadingDirection() == GalleryView.LAYOUT_LEFT_TO_RIGHT;
            layoutMode = GalleryView.LAYOUT_DUAL_PAGE;
            spreadMode = ltr ? GalleryView.SPREAD_LEFT_TO_RIGHT : GalleryView.SPREAD_RIGHT_TO_LEFT;
        } else {
            layoutMode = GalleryView.sanitizeLayoutMode(Settings.getReadingDirection());
            spreadMode = GalleryView.SPREAD_RIGHT_TO_LEFT;
        }
        mGalleryView = buildGalleryView(layoutMode, spreadMode, currentIndex);
        mGLRootView.setContentPane(mGalleryView);
        mLastKnownPageIndex = currentIndex;
        // 同步滑块方向的镜像字段，避免重建后 isRightToLeft() 用旧布局判断
        mLayoutMode = layoutMode;
        mSpreadMode = spreadMode;
        updateSlider();
    }

    /** 启动 Duo 铰链角度监听；系统没有折叠特征时用它兜底双页/单页。 */
    private void startDuoHingeMonitor() {
        if (!DuoSupport.isDuoHardware()) {
            return;
        }
        if (mDuoHingeMonitor == null) {
            DuoHingeMonitor monitor = new DuoHingeMonitor(this);
            if (!monitor.isAvailable()) {
                return;
            }
            mDuoHingeListener = this::onDuoHingeChanged;
            monitor.addListener(mDuoHingeListener);
            mDuoHingeMonitor = monitor;
        }
        mDuoHingeMonitor.start();
    }

    private void stopDuoHingeMonitor() {
        DuoHingeMonitor monitor = mDuoHingeMonitor;
        if (monitor == null) {
            return;
        }
        monitor.removeListener(mDuoHingeListener);
        monitor.stop();
        mDuoHingeMonitor = null;
        mDuoHingeListener = null;
    }

    private void onDuoHingeChanged(boolean dual) {
        // 等一帧再应用，避免在传感器回调中重建 GL 内容；同时让窗口尺寸稳定。
        getWindow().getDecorView().post(this::applyDuoHingeState);
    }

    private void applyDuoHingeState() {
        if (mGalleryView == null) {
            return;
        }
        DuoHingeMonitor monitor = mDuoHingeMonitor;
        if (monitor == null) {
            return;
        }
        int width = getWindow().getDecorView().getWidth();
        int height = getWindow().getDecorView().getHeight();
        if (width <= 0 || height <= 0) {
            // 布局还没完成：R.id.main 的 onLayoutChange 会再次调用。
            return;
        }
        boolean dual = monitor.isDual() && width > height;
        applyDuoPostureLayout(dual);
        if (mGalleryView != null) {
            mGalleryView.setSplitX(dual ? width / 2 : -1);
        }
    }

    /** 菜单应用后是否应保留当前的双页布局（只看姿态/尺寸，不管菜单里的单页方向）。 */
    private boolean shouldKeepDualPage(boolean wasDualPage) {
        if (!wasDualPage) {
            return false;
        }
        int width = getWindow().getDecorView().getWidth();
        int height = getWindow().getDecorView().getHeight();
        if (width > 0 && width <= height) {
            return false;
        }
        if (DuoSupport.isDuoHardware() && mDuoHingeMonitor != null) {
            // 角度已明确单屏（折到背面/合上）时不要恢复双页。
            return !mDuoHingeMonitor.hasReading() || mDuoHingeMonitor.isDual();
        }
        return true;
    }

    /** 重注册折叠信息监听：Duo 上窗口尺寸变化不会触发推送，重注册可强制刷新一次几何。 */
    private void reregisterWindowLayoutInfoListener() {
        if (mWindowInfoTracker == null) {
            return;
        }
        mWindowInfoTracker.removeWindowLayoutInfoListener(mWindowLayoutInfoConsumer);
        mWindowInfoTracker.addWindowLayoutInfoListener(this,
                ContextCompat.getMainExecutor(this), mWindowLayoutInfoConsumer);
    }

    private void showGlFallbackView() {
        setContentView(R.layout.activity_gallery_fallback);
        View close = ViewUtils.$$(this, R.id.gl_fallback_close);
        close.setOnClickListener(v -> finish());
        Log.w("GalleryActivity", "EGL init failed, switch to non-GL fallback page");
        Toast.makeText(this, R.string.gallery_gl_fallback_toast, Toast.LENGTH_LONG).show();
    }

    @Override
    protected void onDestroy() {
        // Durability: persist the final page before teardown (covers exits that
        // race the async page-turn write, e.g. BACK-finish right after a turn).
        flushReadingProgress();
        if (mWindowInfoTracker != null) {
            mWindowInfoTracker.removeWindowLayoutInfoListener(mWindowLayoutInfoConsumer);
            mWindowInfoTracker = null;
        }
        stopDuoHingeMonitor();
        if (!transferService.isShutdown()) {
            transferService.shutdown();
            transferService = null;
        }
        mGLRootView = null;
        mGalleryView = null;
        if (mGalleryAdapter != null) {
            mGalleryAdapter.clearUploader();
            mGalleryAdapter = null;
        }
        if (mGalleryProvider != null) {
            mGalleryProvider.setListener(null);
            mGalleryProvider.stop();
            mGalleryProvider = null;
        }

        mMaskView = null;
        mClock = null;
        mProgress = null;
        mBattery = null;
        mSeekBarPanel = null;
        mAutoTransferPanel = null;
        mLeftText = null;
        mRightText = null;
        mSeekBar = null;

        if (transferService != null && !transferService.isShutdown()) {
            transferService.shutdown();
            transferService = null;
        }

        super.onDestroy();
        SimpleHandler.getInstance().removeCallbacks(mHideSliderRunnable);
        //销毁事件
        EventBus.getDefault().unregister(this);
    }

    @Override
    public void onBackPressed() {
        Intent intent = new Intent();
        intent.putExtra("info", mGalleryInfo);
        setResult(LOCAL_GALLERY_INFO_CHANGE, intent);
        super.onBackPressed();
    }

    @Override
    protected void onPause() {
        super.onPause();

        stopDuoHingeMonitor();
        if (mGLRootView != null) {
            mGLRootView.onPause();
        }
        // Durability (plan D2): the GL surface is paused above, so no further
        // page turns can enqueue writes behind this flush. Synchronous but
        // cheap — primary-key history-row ops only.
        flushReadingProgress();
        // 局域网内即时同步：退出阅读器即请求一次同步周期，把刚冲刷的进度
        // 推送到服务器（节流见 requestProgressSync；未配对时静默跳过）
        requestProgressSync();
    }

    @Override
    protected void onResume() {
        super.onResume();

        if (mGLRootView != null) {
            mGLRootView.onResume();
        }
        startDuoHingeMonitor();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);

        SimpleHandler.getInstance().postDelayed(() -> {
            if (hasFocus && mSystemUiHelper != null) {
                if (mShowSystemUi) {
                    mSystemUiHelper.show();
                } else {
                    mSystemUiHelper.hide();
                }
            }
        }, 300);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (mGalleryView == null) {
            return super.onKeyDown(keyCode, event);
        }
        boolean unReverse = !Settings.getReverseVolumePage();
        // Check volume
        if (Settings.getVolumePage()) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                if (isRightToLeft() && unReverse) {
                    mGalleryView.pageRight();
                } else {
                    mGalleryView.pageLeft();
                }
                return true;
            } else if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                if (isRightToLeft() && unReverse) {
                    mGalleryView.pageLeft();
                } else {
                    mGalleryView.pageRight();
                }
                return true;
            }
        }

        // Check keyboard and Dpad
        switch (keyCode) {
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_DPAD_UP:
                if (isRightToLeft()) {
                    mGalleryView.pageRight();
                } else {
                    mGalleryView.pageLeft();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                mGalleryView.pageLeft();
                return true;
            case KeyEvent.KEYCODE_PAGE_DOWN:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (isRightToLeft()) {
                    mGalleryView.pageLeft();
                } else {
                    mGalleryView.pageRight();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                mGalleryView.pageRight();
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_SPACE:
            case KeyEvent.KEYCODE_MENU:
                onTapMenuArea();
                return true;
        }

        return super.onKeyDown(keyCode, event);
    }


    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        // Check volume
        if (Settings.getVolumePage()) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                return true;
            }
        }

        // Check keyboard and Dpad
        if (keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_SPACE || keyCode == KeyEvent.KEYCODE_MENU) {
            return true;
        }

        return super.onKeyUp(keyCode, event);
    }

//    private GalleryPageView findPageByIndex(int index) {
//        if (mGalleryView != null) {
//            return mGalleryView.findPageByIndex(index);
//        } else {
//            return null;
//        }
//    }

    private void autoRead(View view) {
        autoTransferring = !autoTransferring;
        if (mAutoTransferPanel == null) {
            return;
        }

        if (!autoTransferring) {
            mAutoTransferPanel.setImageResource(R.drawable.ic_start_play_24);
            transferService.shutdown();
        } else {
            mAutoTransferPanel.setImageResource(R.drawable.ic_pause_circle);
            if (transferService.isShutdown()) {
                transferService = Executors.newSingleThreadScheduledExecutor();
            }
            long initialDelay = Settings.getStartTransferTime();
            long waitTime = initialDelay * 2L;
            try {
                transferService.scheduleWithFixedDelay(() -> transHandle.post(() -> {
                    if (mGalleryView == null) {
                        return;
                    }
                    if (isRightToLeft()) {
                        mGalleryView.pageLeft();
                    } else {
                        mGalleryView.pageRight();
                    }
                }), initialDelay, waitTime, TimeUnit.SECONDS);
            } catch (IllegalArgumentException ignore) {

            }
        }
    }

    public boolean onGenericMotion(View view, MotionEvent motionEvent) {
        if (mGalleryView == null) {
            return false;
        }

        if (motionEvent.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) {
            if (motionEvent.getAction() == MotionEvent.ACTION_SCROLL) {
                float scrollY = motionEvent.getAxisValue(MotionEvent.AXIS_VSCROLL);
                if (scrollY == 0) return false;  // wrong input
                if (isRightToLeft()) {
                    if (scrollY > 0) {
                        mGalleryView.pageLeft();
                    } else {
                        mGalleryView.pageRight();
                    }
                } else {
                    if (scrollY < 0) {
                        mGalleryView.pageLeft();
                    } else {
                        mGalleryView.pageRight();
                    }
                }
                return true;
            }
        }
        return false;
    }

    @SuppressLint("SetTextI18n")
    private void updateProgress() {
        if (mProgress == null) {
            return;
        }
        if (mSize <= 0 || mCurrentIndex < 0) {
            mProgress.setText(null);
        } else {
            mProgress.setText((mCurrentIndex + 1) + "/" + mSize);
        }
    }

    private boolean isRightToLeft() {
        return mLayoutMode == GalleryView.LAYOUT_RIGHT_TO_LEFT
                || (mLayoutMode == GalleryView.LAYOUT_DUAL_PAGE
                    && mSpreadMode == GalleryView.SPREAD_RIGHT_TO_LEFT);
    }

    @SuppressLint("SetTextI18n")
    private void updateSlider() {
        if (mSeekBar == null || mRightText == null || mLeftText == null || mSize <= 0 || mCurrentIndex < 0) {
            return;
        }

        TextView start;
        TextView end;
        if (isRightToLeft()) {
            start = mRightText;
            end = mLeftText;
            mSeekBar.setReverse(true);
        } else {
            start = mLeftText;
            end = mRightText;
            mSeekBar.setReverse(false);
        }
        start.setText(Integer.toString(mCurrentIndex + 1));
        end.setText(Integer.toString(mSize));
        mSeekBar.setMax(mSize - 1);
        mSeekBar.setProgress(mCurrentIndex);
    }

    @Override
    @SuppressLint("SetTextI18n")
    public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
        TextView start;
        if (isRightToLeft()) {
            start = mRightText;
        } else {
            start = mLeftText;
        }
        if (fromUser && null != start) {
            start.setText(Integer.toString(progress + 1));
        }
    }

    @Override
    public void onStartTrackingTouch(SeekBar seekBar) {
        SimpleHandler.getInstance().removeCallbacks(mHideSliderRunnable);
    }

    @Override
    public void onStopTrackingTouch(SeekBar seekBar) {
        SimpleHandler.getInstance().postDelayed(mHideSliderRunnable, HIDE_SLIDER_DELAY);
        int progress = seekBar.getProgress();
        if (progress != mCurrentIndex && null != mGalleryView) {
            mGalleryView.setCurrentPage(progress);
        }
    }

    /**
     * Reading progress persisted in the HISTORY row (plan D2): the value that
     * rides the WebUI sync push/pull and is written by this very activity on
     * every page turn. Synchronous single primary-key lookup on the open
     * path, same style as GalleryDetailScene's direct SiteDB access; 0 when
     * the row does not exist (gallery never opened from the detail scene).
     */
    private static int loadSyncedHistoryPage(long gid) {
        HistoryInfo info = SiteDB.loadHistoryInfo(gid);
        return info != null ? info.page : 0;
    }

    @Override
    public void onUpdateCurrentIndex(int index) {
        if (index >= 0 && null != mGalleryProvider) {
            mGalleryProvider.putStartPage(index);
            mLastKnownPageIndex = index;
        }

        // Bridge the reading progress into the HISTORY row (plan D2): store
        // the page and refresh time so the sync push ledger (keyed on time)
        // re-pushes the row and it stays at the top of the history list.
        // Single choke point shared by every provider (download/online/
        // archive/WebUI proxy). Off the UI thread, mirroring
        // SpiderQueen.putStartPage's .spm write.
        persistHistoryPage(index);
        // 长时间阅读中途也保持服务器侧快速跟进（60 秒节流）
        if (index >= 0) {
            requestProgressSync();
        }

        NotifyTask task = mNotifyTaskPool.pop();
        if (task == null) {
            task = new NotifyTask();
        }
        task.setData(NotifyTask.KEY_CURRENT_INDEX, index);
        SimpleHandler.getInstance().post(task);
    }

    /**
     * Durable HISTORY-row write for the current reading page (plan D2). A
     * negative index is the GL view's INVALID_INDEX teardown/rebuild artifact —
     * never a real reading position; persisting it would zero both the HISTORY
     * row page and the .spm start page and thereby clear the progress.
     */
    private void persistHistoryPage(int index) {
        if (index < 0 || mGalleryInfo == null) {
            return;
        }
        final long gid = mGalleryInfo.gid;
        mLastPersistedIndex = index;
        IoThreadPoolExecutor.Companion.getInstance().execute(() -> {
            try {
                ensureHistoryRow(gid);
                SiteDB.updateHistoryPage(gid, index);
            } catch (Throwable e) {
                ExceptionUtils.throwIfFatal(e);
            }
        });
    }

    /**
     * Guarantees a HISTORY row exists for this gallery before the first page
     * write of the session. The row is normally created by the detail scene on
     * visit (or DownloadManager when a download is added), but direct reads —
     * DownloadsScene "read" on an old download, deep links, the WebUI hand-off
     * — can find none, and {@link SiteDB#updateHistoryPage} silently no-ops
     * then: the progress would never persist locally nor sync to the server.
     * Creating it here (once per session, under the SiteDB class lock shared
     * with updateHistoryPage) keeps "reading creates history" semantics for
     * every provider at this single choke point.
     */
    private void ensureHistoryRow(long gid) {
        if (mHistoryRowEnsured) {
            return;
        }
        synchronized (SiteDB.class) {
            // Re-check under the lock: a concurrent writer may have created it.
            if (SiteDB.loadHistoryInfo(gid) == null) {
                SiteDB.putHistoryInfo(mGalleryInfo);
            }
        }
        mHistoryRowEnsured = true;
    }

    /**
     * Exit flush (plan D2 durability): synchronously persists the current page
     * when the reader leaves the foreground or is destroyed. The per-page-turn
     * bridge already writes on every index change, but its write runs on a
     * shared IO executor — a swipe-kill/crash right after the last page turn
     * could drop the still-queued task. This flush closes that window (and
     * covers any index set without a page turn). No-op when the queued bridge
     * write already carries exactly this page. Safe to call from both onPause
     * and onDestroy; every SiteDB call is a primary-key read/update.
     */
    /** 进度同步请求的最小间隔：吸收连续翻页与 pause/destroy 的重复触发。 */
    private static final long PROGRESS_SYNC_MIN_INTERVAL_MS = 60_000L;
    private static volatile long sLastProgressSyncRequest = 0L;

    /**
     * 请求一次自动同步（未配对/失败均静默）。翻页与退出阅读器都会调用，
     * 以 60 秒节流避免高频打点；服务器侧增量推送（ledger），多余周期无写放大。
     */
    private void requestProgressSync() {
        long now = System.currentTimeMillis();
        long last = sLastProgressSyncRequest;
        if (now - last < PROGRESS_SYNC_MIN_INTERVAL_MS) {
            return;
        }
        sLastProgressSyncRequest = now;
        WebUiAutoSyncScheduler.triggerOnce(this);
    }

    private void flushReadingProgress() {
        GalleryInfo info = mGalleryInfo;
        int index = mCurrentIndex;
        if (info == null || index < 0 || index == mLastPersistedIndex) {
            return;
        }
        mLastPersistedIndex = index;
        try {
            ensureHistoryRow(info.gid);
            SiteDB.updateHistoryPage(info.gid, index);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
        }
    }

    @Override
    public void onTapSliderArea() {
        NotifyTask task = mNotifyTaskPool.pop();
        if (task == null) {
            task = new NotifyTask();
        }
        task.setData(NotifyTask.KEY_TAP_SLIDER_AREA, 0);
        SimpleHandler.getInstance().post(task);
    }

    @Override
    public void onTapMenuArea() {
        NotifyTask task = mNotifyTaskPool.pop();
        if (task == null) {
            task = new NotifyTask();
        }
        task.setData(NotifyTask.KEY_TAP_MENU_AREA, 0);
        SimpleHandler.getInstance().post(task);
    }

    @Override
    public void onTapErrorText(int index) {
        NotifyTask task = mNotifyTaskPool.pop();
        if (task == null) {
            task = new NotifyTask();
        }
        task.setData(NotifyTask.KEY_TAP_ERROR_TEXT, index);
        SimpleHandler.getInstance().post(task);
    }

    @Override
    public void onLongPressPage(int index) {
        NotifyTask task = mNotifyTaskPool.pop();
        if (task == null) {
            task = new NotifyTask();
        }
        task.setData(NotifyTask.KEY_LONG_PRESS_PAGE, index);
        SimpleHandler.getInstance().post(task);
    }

    @Override
    public void onAutoTransferDone() {
        if (autoTransferring) {
            autoRead(mAutoTransferPanel);
        }
    }

//    @Override
//    public boolean onGenericMotionEvent(MotionEvent event) {
//        //The input source is a pointing device associated with a display.
//        //输入源为可显示的指针设备，如：mouse pointing device(鼠标指针),stylus pointing device(尖笔设备)
//        if (0 != (event.getSource() & InputDevice.SOURCE_CLASS_POINTER)) {
//            switch (event.getAction()) {
//                // process the scroll wheel movement...处理滚轮事件
//                case MotionEvent.ACTION_SCROLL:
//                    //获得垂直坐标上的滚动方向,也就是滚轮向下滚
//                    if (event.getAxisValue(MotionEvent.AXIS_VSCROLL) < 0.0f) {
//                        Log.i("fortest::onGenericMotionEvent", "down");
//                    }
//                    //获得垂直坐标上的滚动方向,也就是滚轮向上滚
//                    else {
//                        Log.i("fortest::onGenericMotionEvent", "up");
//                    }
//                    return true;
//            }
//        }
//        return super.onGenericMotionEvent(event);
//    }


    private void showSlider(View sliderPanel, ObjectAnimator animator) {
        if (null != mSeekBarPanelAnimator) {
            animator.cancel();
        }
        if (sliderPanel == mAutoTransferPanel) {
            sliderPanel.setTranslationX(sliderPanel.getWidth());
            animator = ObjectAnimator.ofFloat(sliderPanel, "translationX", 0.0f);
        } else {
            sliderPanel.setTranslationY(sliderPanel.getHeight());
            animator = ObjectAnimator.ofFloat(sliderPanel, "translationY", 0.0f);
        }

        sliderPanel.setVisibility(View.VISIBLE);


        animator.setDuration(SLIDER_ANIMATION_DURING);
        animator.setInterpolator(AnimationUtils.FAST_SLOW_INTERPOLATOR);
        animator.addUpdateListener(mUpdateSliderListener);
        animator.addListener(mShowSliderListener);
        animator.start();

        if (null != mSystemUiHelper) {
            mSystemUiHelper.show();
            mShowSystemUi = true;
        }
    }


    private void hideSlider(View sliderPanel, ObjectAnimator animator) {
        if (null != animator) {
            animator.cancel();
        }
        if (sliderPanel == mAutoTransferPanel) {
            animator = ObjectAnimator.ofFloat(sliderPanel, "translationX", sliderPanel.getWidth());
        } else {
            animator = ObjectAnimator.ofFloat(sliderPanel, "translationY", sliderPanel.getHeight());
        }

        animator.setDuration(SLIDER_ANIMATION_DURING);
        animator.setInterpolator(AnimationUtils.SLOW_FAST_INTERPOLATOR);
        animator.addUpdateListener(mUpdateSliderListener);
        animator.addListener(mHideSliderListener);
        animator.start();

        if (null != mSystemUiHelper) {
            mSystemUiHelper.hide();
            mShowSystemUi = false;
        }
    }

    /**
     * @param lightness 0 - 200
     */
    private void setScreenLightness(boolean enable, int lightness) {
        if (null == mMaskView) {
            return;
        }

        Window w = getWindow();
        WindowManager.LayoutParams lp = w.getAttributes();
        if (enable) {
            lightness = MathUtils.clamp(lightness, 0, 200);
            if (lightness > 100) {
                mMaskView.setColor(0);
                // Avoid BRIGHTNESS_OVERRIDE_OFF,
                // screen may be off when lp.screenBrightness is 0.0f
                lp.screenBrightness = Math.max((lightness - 100) / 100.0f, 0.01f);
            } else {
                mMaskView.setColor(MathUtils.lerp(0xde, 0x00, lightness / 100.0f) << 24);
                // Pure mask dimming: leave the system backlight alone.
                lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            }
        } else {
            mMaskView.setColor(0);
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        }
        w.setAttributes(lp);
    }

    private void shareImage(int page) {
        if (null == mGalleryProvider) {
            return;
        }

        File dir = AppConfig.getExternalTempDir();
        if (null == dir) {
            Toast.makeText(this, R.string.error_cant_create_temp_file, Toast.LENGTH_SHORT).show();
            return;
        }
        UniFile file;
        if (null == (file = mGalleryProvider.save(page, UniFile.fromFile(dir), mGalleryProvider.getImageFilename(page)))) {
            Toast.makeText(this, R.string.error_cant_save_image, Toast.LENGTH_SHORT).show();
            return;
        }
        String filename = file.getName();
        if (filename == null) {
            Toast.makeText(this, R.string.error_cant_save_image, Toast.LENGTH_SHORT).show();
            return;
        }


        String mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(MimeTypeMap.getFileExtensionFromUrl(filename));
        if (TextUtils.isEmpty(mimeType)) {
            mimeType = "image/jpeg";
        }

        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.putExtra(Intent.EXTRA_STREAM, file.getUri());
        intent.setType(mimeType);

        try {
            startActivity(Intent.createChooser(intent, getString(R.string.share_image)));
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            Toast.makeText(this, R.string.error_cant_find_activity, Toast.LENGTH_SHORT).show();
        }
    }

    private void saveImage(int page) {
        if (null == mGalleryProvider) {
            return;
        }

        File dir = AppConfig.getExternalImageDir();
        if (null == dir) {
            Toast.makeText(this, R.string.error_cant_save_image, Toast.LENGTH_SHORT).show();
            return;
        }
        UniFile file;
        if (null == (file = mGalleryProvider.save(page, UniFile.fromFile(dir), mGalleryProvider.getImageFilename(page)))) {
            Toast.makeText(this, R.string.error_cant_save_image, Toast.LENGTH_SHORT).show();
            return;
        }

        Toast.makeText(this, getString(R.string.image_saved, file.getUri()), Toast.LENGTH_SHORT).show();

        // Sync media store
        sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, file.getUri()));
    }

    private void saveImageTo(int page) {
        if (null == mGalleryProvider) {
            return;
        }
        File dir = getCacheDir();
        UniFile file;
        if (null == (file = mGalleryProvider.save(page, UniFile.fromFile(dir), mGalleryProvider.getImageFilename(page)))) {
            Toast.makeText(this, R.string.error_cant_save_image, Toast.LENGTH_SHORT).show();
            return;
        }
        String filename = file.getName();
        if (filename == null) {
            Toast.makeText(this, R.string.error_cant_save_image, Toast.LENGTH_SHORT).show();
            return;
        }
        mCacheFileName = filename;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        intent.putExtra(Intent.EXTRA_TITLE, filename);
        try {
            startActivityForResult(intent, WRITE_REQUEST_CODE);
//            registerForActivityResult(intent, WRITE_REQUEST_CODE);
//            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), this::saveImageDats)
//                    .launch(intent);
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            Toast.makeText(this, R.string.error_cant_find_activity, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent resultData) {
        super.onActivityResult(requestCode, resultCode, resultData);
        if (requestCode == WRITE_REQUEST_CODE && resultCode == Activity.RESULT_OK) {
            if (resultData != null) {
                Uri uri = resultData.getData();
                String filepath = getCacheDir() + "/" + mCacheFileName;
                File cacheFile = new File(filepath);

                InputStream is = null;
                OutputStream os = null;
                ContentResolver resolver = getContentResolver();

                try {
                    is = new FileInputStream(cacheFile);
                    os = resolver.openOutputStream(uri);
                    IOUtils.copy(is, os);
                } catch (IOException e) {
                    e.printStackTrace();
                } finally {
                    IOUtils.closeQuietly(is);
                    IOUtils.closeQuietly(os);
                }

                cacheFile.delete();

                Toast.makeText(this, getString(R.string.image_saved, uri.getPath()), Toast.LENGTH_SHORT).show();
                // Sync media store
                sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, uri));
            }
        }
    }

    private void saveImageDats(ActivityResult result) {
        if (result == null) {
            return;
        }
        if (result.getResultCode() != Activity.RESULT_OK) {
            return;
        }
        Intent resultData = result.getData();
        if (resultData != null) {
            Uri uri = resultData.getData();
            String filepath = getCacheDir() + "/" + mCacheFileName;
            File cacheFile = new File(filepath);

            InputStream is = null;
            OutputStream os = null;
            ContentResolver resolver = getContentResolver();

            try {
                is = new FileInputStream(cacheFile);
                os = resolver.openOutputStream(uri);
                IOUtils.copy(is, os);
            } catch (IOException e) {
                e.printStackTrace();
            } finally {
                IOUtils.closeQuietly(is);
                IOUtils.closeQuietly(os);
            }

            boolean deleted = cacheFile.delete();
            if (!deleted) {
                cacheFile.deleteOnExit();
            }

            Toast.makeText(this, getString(R.string.image_saved, uri.getPath()), Toast.LENGTH_SHORT).show();
            // Sync media store
            sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, uri));
        }
    }


    private void showPageDialog(final int page) {
        Resources resources = GalleryActivity.this.getResources();
        AlertDialog.Builder builder = new AlertDialog.Builder(GalleryActivity.this);
        builder.setTitle(resources.getString(R.string.page_menu_title, page + 1));

        final CharSequence[] items;
        items = new CharSequence[]{getString(R.string.page_menu_refresh), getString(R.string.page_menu_share), getString(R.string.page_menu_save), getString(R.string.page_menu_save_to)};
        pageDialogListener(builder, items, page);
        builder.show();
    }

    private void pageDialogListener(AlertDialog.Builder builder, CharSequence[] items, int page) {
        builder.setItems(items, (dialog, which) -> {
            if (mGalleryProvider == null) {
                return;
            }

            // 内容打码：除刷新外的操作（分享/保存/另存为）都会导出原图，一律拦截
            if (PrivacyMask.isEnabled() && which != 0) {
                Toast.makeText(GalleryActivity.this, R.string.privacy_mask_reader_placeholder, Toast.LENGTH_SHORT).show();
                return;
            }

            switch (which) {
                case 0: // Refresh
                    mGalleryProvider.removeCache(page);
                    mGalleryProvider.forceRequest(page);
                    break;
                case 1: // Share
                    shareImage(page);
                    break;
                case 2: // Save
                    saveImage(page);
                    break;
                case 3: // Save to
                    saveImageTo(page);
                    break;
            }
        });
    }

    private class GalleryMenuHelper implements DialogInterface.OnClickListener {

        private final View mView;
        private final Spinner mScreenRotation;
        private final Spinner mReadingDirection;
        private final Spinner mScaleMode;
        private final Spinner mStartPosition;
        private final SeekBar mStartTransferTime;
        private final SwitchCompat mKeepScreenOn;
        private final SwitchCompat mShowClock;
        private final SwitchCompat mShowProgress;
        private final SwitchCompat mShowBattery;
        private final SwitchCompat mShowPageInterval;
        private final SwitchCompat mVolumePage;
        private final SwitchCompat mReverseVolumePage;
        private final SwitchCompat mReadingFullscreen;
        private final SwitchCompat mCustomScreenLightness;
        private final SeekBar mScreenLightness;

        @SuppressLint("InflateParams")
        public GalleryMenuHelper(Context context) {
            mView = LayoutInflater.from(context).inflate(R.layout.dialog_gallery_menu, null);
            mScreenRotation = mView.findViewById(R.id.screen_rotation);
            mReadingDirection = mView.findViewById(R.id.reading_direction);
            mScaleMode = mView.findViewById(R.id.page_scaling);
            mStartPosition = mView.findViewById(R.id.start_position);
            mStartTransferTime = mView.findViewById(R.id.start_transfer_time);
            mKeepScreenOn = mView.findViewById(R.id.keep_screen_on);
            mShowClock = mView.findViewById(R.id.show_clock);
            mShowProgress = mView.findViewById(R.id.show_progress);
            mShowBattery = mView.findViewById(R.id.show_battery);
            mShowPageInterval = mView.findViewById(R.id.show_page_interval);
            mVolumePage = mView.findViewById(R.id.volume_page);
            mReverseVolumePage = mView.findViewById(R.id.reverse_volume_page);
            mReadingFullscreen = mView.findViewById(R.id.reading_fullscreen);
            mCustomScreenLightness = mView.findViewById(R.id.custom_screen_lightness);
            mScreenLightness = mView.findViewById(R.id.screen_lightness);

            mScreenRotation.setSelection(Settings.getScreenRotation());
            mReadingDirection.setSelection(Settings.getReadingDirection());
            mScaleMode.setSelection(Settings.getPageScaling());
            mStartPosition.setSelection(Settings.getStartPosition());
            mStartTransferTime.setProgress(Settings.getStartTransferTime());
            mKeepScreenOn.setChecked(Settings.getKeepScreenOn());
            mShowClock.setChecked(Settings.getShowClock());
            mShowProgress.setChecked(Settings.getShowProgress());
            mShowBattery.setChecked(Settings.getShowBattery());
            mShowPageInterval.setChecked(Settings.getShowPageInterval());
            mVolumePage.setChecked(Settings.getVolumePage());
            mReverseVolumePage.setChecked(Settings.getReverseVolumePage());
            mReadingFullscreen.setChecked(Settings.getReadingFullscreen());
            mCustomScreenLightness.setChecked(Settings.getCustomScreenLightness());
            mScreenLightness.setProgress(Settings.getScreenLightness());
            mScreenLightness.setEnabled(Settings.getCustomScreenLightness());

            mVolumePage.setOnCheckedChangeListener(this::onVolumePageChange);

            if (Settings.getVolumePage()) {
                mReverseVolumePage.setVisibility(View.VISIBLE);

            } else {
                mReverseVolumePage.setVisibility(View.GONE);
            }

            mCustomScreenLightness.setOnCheckedChangeListener((buttonView, isChecked) -> mScreenLightness.setEnabled(isChecked));
        }

        private void onVolumePageChange(CompoundButton compoundButton, boolean b) {            if (compoundButton.isChecked()) {
                mReverseVolumePage.setVisibility(View.VISIBLE);
            } else {
                mReverseVolumePage.setVisibility(View.GONE);
            }
        }

        public View getView() {
            return mView;
        }

        @Override
        public void onClick(DialogInterface dialog, int which) {
            if (mGalleryView == null) {
                return;
            }
            // 菜单里的“阅读方向”是单页方向。Duo/折叠设备当前处于双页时，
            // 应用设置不能顺手把布局降回单页（否则改任何一项都会回单屏）。
            boolean wasDualPage = mLayoutMode == GalleryView.LAYOUT_DUAL_PAGE
                    || mGalleryView.getLayoutMode() == GalleryView.LAYOUT_DUAL_PAGE;

            int screenRotation = mScreenRotation.getSelectedItemPosition();
            int layoutMode = GalleryView.sanitizeLayoutMode(mReadingDirection.getSelectedItemPosition());
            int scaleMode = GalleryView.sanitizeScaleMode(mScaleMode.getSelectedItemPosition());
            int startPosition = GalleryView.sanitizeStartPosition(mStartPosition.getSelectedItemPosition());
            boolean keepScreenOn = mKeepScreenOn.isChecked();
            boolean showClock = mShowClock.isChecked();
            boolean showProgress = mShowProgress.isChecked();
            boolean showBattery = mShowBattery.isChecked();
            boolean showPageInterval = mShowPageInterval.isChecked();
            boolean volumePage = mVolumePage.isChecked();
            boolean reverseVolumePage = mReverseVolumePage.isChecked();
            boolean readingFullscreen = mReadingFullscreen.isChecked();
            boolean customScreenLightness = mCustomScreenLightness.isChecked();

            int screenLightness = mScreenLightness.getProgress();
            int transferTime = mStartTransferTime.getProgress();

            boolean oldReadingFullscreen = Settings.getReadingFullscreen();

            Settings.putScreenRotation(screenRotation);
            Settings.putReadingDirection(layoutMode);
            Settings.putPageScaling(scaleMode);
            Settings.putStartPosition(startPosition);
            Settings.putStartTransferTime(transferTime);
            Settings.putKeepScreenOn(keepScreenOn);
            Settings.putShowClock(showClock);
            Settings.putShowProgress(showProgress);
            Settings.putShowBattery(showBattery);
            Settings.putShowPageInterval(showPageInterval);
            Settings.putVolumePage(volumePage);
            Settings.putReadingFullscreen(readingFullscreen);
            Settings.putCustomScreenLightness(customScreenLightness);
            Settings.putScreenLightness(screenLightness);
            Settings.putReverseVolumePage(reverseVolumePage);
            if (!volumePage) {
                mReverseVolumePage.setVisibility(View.GONE);
            } else {
                mReverseVolumePage.setVisibility(View.VISIBLE);
            }

            int orientation;
            switch (screenRotation) {                default:
                case 0:
                    orientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
                    break;
                case 1:
                    orientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
                    break;
                case 2:
                    orientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
                    break;
                case 3:
                    orientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR;
                    break;
            }
            setRequestedOrientation(orientation);

            mGalleryView.setLayoutMode(layoutMode);
            mGalleryView.setScaleMode(scaleMode);
            mGalleryView.setStartPosition(startPosition);
            if (keepScreenOn) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
            if (mClock != null) {
                mClock.setVisibility(showClock ? View.VISIBLE : View.GONE);
            }
            if (mProgress != null) {
                mProgress.setVisibility(showProgress ? View.VISIBLE : View.GONE);
            }
            if (mBattery != null) {
                mBattery.setVisibility(showBattery ? View.VISIBLE : View.GONE);
            }
            mGalleryView.setPagerInterval(showPageInterval ? getResources().getDimensionPixelOffset(R.dimen.gallery_pager_interval) : 0);
            mGalleryView.setScrollInterval(showPageInterval ? getResources().getDimensionPixelOffset(R.dimen.gallery_scroll_interval) : 0);
            setScreenLightness(customScreenLightness, screenLightness);

            // Update slider
            mLayoutMode = layoutMode;
            updateSlider();

            // 双页姿态下菜单只改“单页方向”等偏好，不能改变当前的双页布局。
            if (shouldKeepDualPage(wasDualPage)) {
                rebuildDuoLayout(true);
            }

            if (oldReadingFullscreen != readingFullscreen) {
                recreate();
            }
        }
    }

    private class NotifyTask implements Runnable {

        public static final int KEY_LAYOUT_MODE = 0;
        public static final int KEY_SIZE = 1;
        public static final int KEY_CURRENT_INDEX = 2;
        public static final int KEY_TAP_SLIDER_AREA = 3;
        public static final int KEY_TAP_MENU_AREA = 4;
        public static final int KEY_TAP_ERROR_TEXT = 5;
        public static final int KEY_LONG_PRESS_PAGE = 6;

        private int mKey;
        private int mValue;

        public void setData(int key, int value) {
            mKey = key;
            mValue = value;
        }

        private void onTapMenuArea() {
            AlertDialog.Builder builder = new AlertDialog.Builder(GalleryActivity.this);
            GalleryMenuHelper helper = new GalleryMenuHelper(builder.getContext());
            builder.setTitle(R.string.gallery_menu_title).setView(helper.getView()).setPositiveButton(android.R.string.ok, helper).show();
        }

        private void onTapSliderArea() {
            if (mSeekBarPanel == null || mSize <= 0 || mCurrentIndex < 0 || mAutoTransferPanel == null) {
                return;
            }

            SimpleHandler.getInstance().removeCallbacks(mHideSliderRunnable);

            if (mSeekBarPanel.getVisibility() == View.VISIBLE) {
                hideSlider(mSeekBarPanel, mSeekBarPanelAnimator);
                hideSlider(mAutoTransferPanel, mAutoTransferAnimator);
            } else {
                showSlider(mSeekBarPanel, mSeekBarPanelAnimator);
                showSlider(mAutoTransferPanel, mAutoTransferAnimator);
                SimpleHandler.getInstance().postDelayed(mHideSliderRunnable, HIDE_SLIDER_DELAY);
            }
        }

        private void onTapErrorText(int index) {
            if (mGalleryProvider != null) {
                mGalleryProvider.forceRequest(index);
            }
        }

        private void onLongPressPage(final int index) {
            showPageDialog(index);
        }

        @Override
        public void run() {
            switch (mKey) {
                case KEY_LAYOUT_MODE:
                    GalleryActivity.this.mLayoutMode = mValue;
                    updateSlider();
                    break;
                case KEY_SIZE:
                    GalleryActivity.this.mSize = mValue;
                    updateSlider();
                    updateProgress();
                    break;
                case KEY_CURRENT_INDEX:
                    GalleryActivity.this.mCurrentIndex = mValue;
                    updateSlider();
                    updateProgress();
                    break;
                case KEY_TAP_MENU_AREA:
                    onTapMenuArea();
                    break;
                case KEY_TAP_SLIDER_AREA:
                    onTapSliderArea();
                    break;
                case KEY_TAP_ERROR_TEXT:
                    onTapErrorText(mValue);
                    break;
                case KEY_LONG_PRESS_PAGE:
                    onLongPressPage(mValue);
                    break;
            }
            mNotifyTaskPool.push(this);
        }
    }

    private class GalleryAdapter extends SimpleAdapter {

        public GalleryAdapter(@NonNull GLRootView glRootView, @NonNull GalleryProvider provider) {
            super(glRootView, provider);
        }

        @Override
        public void onPageSucceed(int index, ImageWrapper image) {
            // 内容打码：图片照常在后台下载（预热缓存/统计不变），但不上屏，
            // 页面只显示占位信息（对齐 WebUI 的灰占位行为）
            if (PrivacyMask.isEnabled()) {
                GalleryPageView page = mGalleryView != null ? mGalleryView.findPageByIndex(index) : null;
                if (page != null) {
                    page.showInfo();
                    page.setImage(null);
                    if (mShowIndex) {
                        page.setPage(index + 1);
                    } else {
                        page.hidePage();
                    }
                    page.setProgress(GalleryPageView.PROGRESS_GONE);
                    page.setError(getString(R.string.privacy_mask_reader_placeholder), mGalleryView, false);
                }
                return;
            }
            super.onPageSucceed(index, image);
        }

        @Override
        public void onDataChanged() {
            super.onDataChanged();

            if (mGalleryProvider != null) {
                int size = mGalleryProvider.size();
                NotifyTask task = mNotifyTaskPool.pop();
                if (task == null) {
                    task = new NotifyTask();
                }
                task.setData(NotifyTask.KEY_SIZE, size);
                SimpleHandler.getInstance().post(task);
            }
        }
    }

}
