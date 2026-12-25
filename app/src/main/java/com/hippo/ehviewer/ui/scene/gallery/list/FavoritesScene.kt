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
package com.hippo.ehviewer.ui.scene.gallery.list

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.content.res.Resources
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.AsyncTask
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.ImageSpan
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.Toolbar
import androidx.core.view.get
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.amlcurran.showcaseview.ShowcaseView
import com.github.amlcurran.showcaseview.SimpleShowcaseEventListener
import com.github.amlcurran.showcaseview.targets.PointTarget
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.hippo.android.resource.AttrResources
import com.hippo.annotation.Implemented
import com.hippo.app.EditTextDialogBuilder
import com.hippo.drawable.AddDeleteDrawable
import com.hippo.drawable.DrawerArrowDrawable
import com.hippo.easyrecyclerview.EasyRecyclerView
import com.hippo.easyrecyclerview.EasyRecyclerView.CustomChoiceListener
import com.hippo.easyrecyclerview.FastScroller.OnDragHandlerListener
import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhClient
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.EhRequest
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.client.data.FavListUrlBuilder
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.client.parser.FavoritesParser
import com.hippo.ehviewer.ui.CommonOperations
import com.hippo.ehviewer.ui.annotation.DrawerLifeCircle
import com.hippo.ehviewer.ui.annotation.ViewLifeCircle
import com.hippo.ehviewer.ui.annotation.WholeLifeCircle
import com.hippo.ehviewer.ui.dialog.FavoriteListSortDialog
import com.hippo.ehviewer.ui.dialog.FavoriteSlotDialog
import com.hippo.ehviewer.ui.dialog.FavoritesManageDialog
import com.hippo.ehviewer.ui.scene.BaseScene
import com.hippo.ehviewer.ui.scene.EhCallback
import com.hippo.ehviewer.ui.scene.gallery.detail.GalleryDetailScene
import com.hippo.ehviewer.widget.EhDrawerLayout
import com.hippo.ehviewer.widget.GalleryInfoContentHelper
import com.hippo.ehviewer.widget.JumpDateSelector
import com.hippo.ehviewer.widget.JumpDateSelector.OnTimeSelectedListener
import com.hippo.ehviewer.widget.SearchBar
import com.hippo.lib.yorozuya.AssertUtils
import com.hippo.lib.yorozuya.ObjectUtils
import com.hippo.lib.yorozuya.SimpleHandler
import com.hippo.lib.yorozuya.ViewUtils
import com.hippo.ripple.Ripple
import com.hippo.scene.Announcer
import com.hippo.scene.SceneFragment
import com.hippo.util.AppHelper.Companion.hideSoftInput
import com.hippo.util.DrawableManager
import com.hippo.widget.ContentLayout
import com.hippo.widget.FabLayout
import com.hippo.widget.FabLayout.OnClickFabListener
import com.hippo.widget.FabLayout.OnExpandListener
import com.hippo.widget.SearchBarMover
import okhttp3.OkHttpClient
import java.util.concurrent.ExecutorService

// TODO Get favorite, modify favorite, add favorite, what a mess!
class FavoritesScene : BaseScene(), EasyRecyclerView.OnItemClickListener,
    EasyRecyclerView.OnItemLongClickListener, OnDragHandlerListener, SearchBarMover.Helper,
    SearchBar.Helper, OnClickFabListener, OnExpandListener, CustomChoiceListener {
    @ViewLifeCircle
    private var mRecyclerView: EasyRecyclerView? = null

    @ViewLifeCircle
    private var mSearchBar: SearchBar? = null

    @ViewLifeCircle
    private var mTopHeader: View? = null

    @ViewLifeCircle
    private var mSwitcherBar: View? = null

    @ViewLifeCircle
    private var mSwitcherScroll: HorizontalScrollView? = null

    @ViewLifeCircle
    private var mSwitcherContainer: LinearLayout? = null

    @ViewLifeCircle
    private var mDrawerButton: ImageButton? = null

    @ViewLifeCircle
    private var mFabLayout: FabLayout? = null

    @ViewLifeCircle
    private var mAdapter: FavoritesAdapter? = null

    @ViewLifeCircle
    private var mHelper: FavoritesHelper? = null

    @ViewLifeCircle
    private var mSearchBarMover: SearchBarMover? = null

    @ViewLifeCircle
    private var mLeftDrawable: DrawerArrowDrawable? = null
    private var mActionFabDrawable: AddDeleteDrawable? = null

    private var mDrawerLayout: EhDrawerLayout? = null

    @DrawerLifeCircle
    private var mDrawerAdapter: FavDrawerAdapter? = null

    @WholeLifeCircle
    private var mClient: EhClient? = null

    @WholeLifeCircle
    private var mFavCatArray: Array<String?>? = null

    @WholeLifeCircle
    private var mFavCountArray: IntArray? = null

    @WholeLifeCircle
    private var mFavSlotOrder: IntArray = IntArray(10) { it }

    @WholeLifeCircle
    private var mUrlBuilder: FavListUrlBuilder? = null

    private var jumpSelectorDialog: AlertDialog? = null
    private var mJumpDateSelector: JumpDateSelector? = null

    var current: Int = 0 // -1 for error
    var limit: Int = 0 // -1 for error

    private var mFavLocalCount = 0
    private var mFavCountSum = 0

    private var mHasFirstRefresh = false
    private var mSearchMode = false

    // Avoid unnecessary search bar update
    private var mOldFavCat: String? = null

    // Avoid unnecessary search bar update
    private var mOldKeyword: String? = null

    // For modify action
    private var mEnableModify = false

    // For modify action
    private var mModifyFavCat = 0

    // For modify action
    private val mModifyGiList: MutableList<GalleryInfo> = ArrayList<GalleryInfo>()

    // For modify action
    private var mModifyAdd = false

    // Backup items moved from cloud -> local so local DB is only updated after cloud delete succeeds
    private val mModifyCloudToLocalBackup: MutableList<GalleryInfo> = ArrayList()

    private var mShowcaseView: ShowcaseView? = null

    private var mResult: FavoritesParser.Result? = null

    private var executorService: ExecutorService? = null

    @ViewLifeCircle
    private var sortDialog: FavoriteListSortDialog? = null


    override fun getNavCheckedItem(): Int {
        return R.id.nav_favourite
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val context = getEHContext()
        AssertUtils.assertNotNull(context)
        executorService = EhApplication.getExecutorService(context!!)
        mClient = EhApplication.getEhClient(context)
        mFavCatArray = Settings.getFavCat()
        mFavCountArray = Settings.getFavCount()
        mFavSlotOrder = Settings.getFavSlotOrder()
        mFavLocalCount = Settings.getFavLocalCount()
        mFavCountSum = Settings.getFavCloudCount()

        if (savedInstanceState == null) {
            onInit()
        } else {
            onRestore(savedInstanceState)
        }
    }

    private fun onInit() {
        mUrlBuilder = FavListUrlBuilder()
        mUrlBuilder!!.setFavCat(Settings.getRecentFavCat())
        mSearchMode = false
    }

    private fun onRestore(savedInstanceState: Bundle) {
        mUrlBuilder = savedInstanceState.getParcelable<FavListUrlBuilder?>(KEY_URL_BUILDER)
        if (mUrlBuilder == null) {
            mUrlBuilder = FavListUrlBuilder()
        }
        mSearchMode = savedInstanceState.getBoolean(KEY_SEARCH_MODE)
        mHasFirstRefresh = savedInstanceState.getBoolean(KEY_HAS_FIRST_REFRESH)
        mFavCountArray = savedInstanceState.getIntArray(KEY_FAV_COUNT_ARRAY)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        val hasFirstRefresh: Boolean
        if (mHelper != null && 1 == mHelper!!.getShownViewIndex()) {
            hasFirstRefresh = false
        } else {
            hasFirstRefresh = mHasFirstRefresh
        }
        outState.putBoolean(KEY_HAS_FIRST_REFRESH, hasFirstRefresh)
        outState.putParcelable(KEY_URL_BUILDER, mUrlBuilder)
        outState.putBoolean(KEY_SEARCH_MODE, mSearchMode)
        outState.putIntArray(KEY_FAV_COUNT_ARRAY, mFavCountArray)
    }

    override fun onDestroy() {
        super.onDestroy()

        mClient = null
        mFavCatArray = null
        mFavCountArray = null
        mFavCountSum = 0
        mUrlBuilder = null
    }

    override fun onCreateView2(
        inflater: LayoutInflater,
        container: ViewGroup?, savedInstanceState: Bundle?
    ): View? {
        val view = inflater.inflate(R.layout.scene_favorites, container, false)
        val contentLayout = view.findViewById<View?>(R.id.content_layout) as ContentLayout
        val activity = getActivity2()
        AssertUtils.assertNotNull(activity)
        mDrawerLayout = ViewUtils.`$$`(activity, R.id.draw_view) as EhDrawerLayout
        mRecyclerView = contentLayout.getRecyclerView()
        val fastScroller = contentLayout.getFastScroller()
        val refreshLayout = contentLayout.getRefreshLayout()
        mTopHeader = ViewUtils.`$$`(view, R.id.favorites_top_header)
        mSwitcherBar = ViewUtils.`$$`(view, R.id.favorites_switcher_bar)
        mSearchBar = ViewUtils.`$$`(view, R.id.search_bar) as SearchBar
        mSwitcherScroll = ViewUtils.`$$`(view, R.id.favorites_switcher_scroll) as HorizontalScrollView
        mSwitcherContainer = ViewUtils.`$$`(view, R.id.favorites_switcher_container) as LinearLayout
        mDrawerButton = ViewUtils.`$$`(view, R.id.favorites_switcher_drawer_btn) as ImageButton
        mFabLayout = ViewUtils.`$$`(view, R.id.fab_layout) as FabLayout

        mSwitcherBar?.let { bar ->
            mDrawerLayout?.addDrawerSwipeExclusionView(bar)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                bar.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    if (v.width > 0 && v.height > 0) {
                        v.systemGestureExclusionRects = listOf(Rect(0, 0, v.width, v.height))
                    }
                }
            }
        }
        mSwitcherScroll?.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }

        val context = getEHContext()
        AssertUtils.assertNotNull(context)
        val resources = context!!.getResources()
        val paddingTopSB = resources.getDimensionPixelOffset(R.dimen.gallery_padding_top_search_bar)
        val switcherHeight = (44 * resources.displayMetrics.density).toInt()

        mHelper = FavoritesHelper()
        mHelper!!.setEmptyString(resources.getString(R.string.gallery_list_empty_hit))
        contentLayout.setHelper(mHelper)
        contentLayout.getFastScroller().setOnDragHandlerListener(this)

        mAdapter = FavoritesAdapter(inflater, resources, mRecyclerView!!, Settings.getListMode())
        mRecyclerView!!.setPadding(
            mRecyclerView!!.getPaddingLeft(),
            mRecyclerView!!.getPaddingTop() + switcherHeight,
            mRecyclerView!!.getPaddingRight(),
            mRecyclerView!!.getPaddingBottom()
        )
        mRecyclerView!!.setSelector(
            Ripple.generateRippleDrawable(
                context, !AttrResources.getAttrBoolean(
                    context, androidx.appcompat.R.attr.isLightTheme
                ), ColorDrawable(Color.TRANSPARENT)
            )
        )
        mRecyclerView!!.setDrawSelectorOnTop(true)
        mRecyclerView!!.setClipToPadding(false)
        mRecyclerView!!.setOnItemClickListener(this)
        mRecyclerView!!.setOnItemLongClickListener(this)
        mRecyclerView!!.setChoiceMode(EasyRecyclerView.CHOICE_MODE_MULTIPLE_CUSTOM)
        mRecyclerView!!.setCustomCheckedListener(this)

        fastScroller.setPadding(
            fastScroller.getPaddingLeft(), fastScroller.getPaddingTop() + paddingTopSB + switcherHeight,
            fastScroller.getPaddingRight(), fastScroller.getPaddingBottom()
        )

        refreshLayout.setHeaderTranslationY((paddingTopSB + switcherHeight).toFloat())

        mLeftDrawable = DrawerArrowDrawable(
            context,
            AttrResources.getAttrColor(context, R.attr.drawableColorPrimary)
        )
        mSearchBar!!.setLeftDrawable(mLeftDrawable)
        mSearchBar!!.setRightDrawable(
            DrawableManager.getVectorDrawable(
                context,
                R.drawable.v_magnify_x24
            )
        )
        mSearchBar!!.setHelper(this)
        mSearchBar!!.setAllowEmptySearch(false)
        updateSearchBar()
        refreshSwitcherBar()
        mDrawerButton?.setOnClickListener {
            if (mRecyclerView != null && mRecyclerView!!.isInCustomChoice()) {
                return@setOnClickListener
            }
            openDrawer(Gravity.RIGHT)
        }
        mSearchBarMover = SearchBarMover(this, mTopHeader ?: mSearchBar, mRecyclerView)

        mActionFabDrawable =
            AddDeleteDrawable(context, resources.getColor(R.color.primary_drawable_dark))
        mFabLayout!!.getPrimaryFab().setImageDrawable(mActionFabDrawable)
        mFabLayout!!.setExpanded(false, false)
        mFabLayout!!.setAutoCancel(true)
        mFabLayout!!.setHidePrimaryFab(false)
        mFabLayout!!.setOnClickFabListener(this)
        mFabLayout!!.setOnExpandListener(this)
        addAboveSnackView(mFabLayout)

        // Restore search mode
        if (mSearchMode) {
            mSearchMode = false
            enterSearchMode(false)
        }

        // Only refresh for the first time
        if (!mHasFirstRefresh) {
            mHasFirstRefresh = true
            mHelper!!.firstRefresh()
        }

        guideCollections()

        return view
    }

    private fun guideCollections() {
        val activity: Activity? = getActivity2()
        if (null == activity || !Settings.getGuideCollections()) {
            return
        }

        val display = activity.getWindowManager().getDefaultDisplay()
        val point = Point()
        display.getSize(point)

        mShowcaseView = ShowcaseView.Builder(activity)
            .withMaterialShowcase()
            .setStyle(R.style.Guide)
            .setTarget(PointTarget(point.x, point.y / 3))
            .blockAllTouches()
            .setContentTitle(R.string.guide_collections_title)
            .setContentText(R.string.guide_collections_text)
            .replaceEndButton(R.layout.button_guide)
            .setShowcaseEventListener(object : SimpleShowcaseEventListener() {
                override fun onShowcaseViewDidHide(showcaseView: ShowcaseView) {
                    mShowcaseView = null
                    ViewUtils.removeFromParent(showcaseView)
                    Settings.putGuideCollections(false)
                    openDrawer(Gravity.RIGHT)
                }
            }).build()
    }

    // keyword of mUrlBuilder, fav cat of mUrlBuilder, mFavCatArray.
    // They changed, call it
    private fun updateSearchBar() {
        val context = getEHContext()
        if (null == context || null == mUrlBuilder || null == mSearchBar || null == mFavCatArray) {
            return
        }

        // Update title
        val favCat = mUrlBuilder!!.getFavCat()
        val favCatName: String?
        if (favCat >= 0 && favCat < 10) {
            favCatName = Settings.getFavCatDisplayName(favCat)
        } else if (favCat == FavListUrlBuilder.FAV_CAT_LOCAL) {
            favCatName = getString(R.string.local_favorites)
        } else {
            favCatName = getString(R.string.cloud_favorites)
        }
        val keyword = mUrlBuilder!!.getKeyword()
        if (TextUtils.isEmpty(keyword)) {
            if (!ObjectUtils.equal(favCatName, mOldFavCat)) {
                mSearchBar!!.setTitle(getString(R.string.favorites_title, favCatName))
            }
        } else {
            if (!ObjectUtils.equal(favCatName, mOldFavCat) || !ObjectUtils.equal(
                    keyword,
                    mOldKeyword
                )
            ) {
                mSearchBar!!.setTitle(getString(R.string.favorites_title_2, favCatName, keyword))
            }
        }

        // Update hint
        if (!ObjectUtils.equal(favCatName, mOldFavCat)) {
            val searchImage = DrawableManager.getVectorDrawable(context, R.drawable.v_magnify_x24)
            val ssb = SpannableStringBuilder("   ")
            ssb.append(getString(R.string.favorites_search_bar_hint, favCatName))
            val textSize = (mSearchBar!!.getEditTextTextSize() * 1.25).toInt()
            if (searchImage != null) {
                searchImage.setBounds(0, 0, textSize, textSize)
                ssb.setSpan(ImageSpan(searchImage), 1, 2, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            mSearchBar!!.setEditTextHint(ssb)
        }

        mOldFavCat = favCatName
        mOldKeyword = keyword

        // Save recent fav cat
        Settings.putRecentFavCat(mUrlBuilder!!.getFavCat())
        refreshSwitcherBar()
    }

    private fun selectFavCat(newFavCat: Int) {
        if (mRecyclerView != null && mRecyclerView!!.isInCustomChoice()) {
            return
        }
        val builder = mUrlBuilder ?: return
        val helper = mHelper ?: return
        if (builder.getFavCat() == newFavCat) {
            return
        }
        exitSearchMode(true)
        builder.setKeyword(null)
        builder.setIndex(0)
        builder.setFavCat(newFavCat)
        mResult = null
        helper.mPages = 0
        helper.firstHref = null
        helper.prevHref = null
        helper.nextHref = null
        helper.lastHref = null
        updateSearchBar()
        mDrawerAdapter?.notifyDataSetChanged()
        helper.refresh()
    }

    @SuppressLint("SetTextI18n")
    private fun refreshSwitcherBar() {
        val context = getEHContext() ?: return
        val container = mSwitcherContainer ?: return
        val builder = mUrlBuilder ?: return
        val inflater = LayoutInflater.from(context)
        val density = context.resources.displayMetrics.density
        val activeCat = builder.getFavCat()
        val accentColor = AttrResources.getAttrColor(context, androidx.appcompat.R.attr.colorAccent)
        val textPrimary = AttrResources.getAttrColor(context, android.R.attr.textColorPrimary)
        val textSecondary = AttrResources.getAttrColor(context, android.R.attr.textColorSecondary)
        val isLight = AttrResources.getAttrBoolean(context, androidx.appcompat.R.attr.isLightTheme)
        val inactiveBg = if (isLight) Color.argb(235, 255, 255, 255) else Color.argb(235, 52, 52, 56)
        val inactiveStroke = if (isLight) Color.argb(45, 0, 0, 0) else Color.argb(65, 255, 255, 255)

        val entries = ArrayList<Triple<Int, String, Int>>(12)
        entries.add(Triple(FavListUrlBuilder.FAV_CAT_LOCAL, getString(R.string.fav_switcher_local), mFavLocalCount))
        entries.add(Triple(FavListUrlBuilder.FAV_CAT_ALL, getString(R.string.fav_switcher_all_cloud), mFavCountSum))
        val displayNames = Settings.getFavCatDisplay()
        val counts = mFavCountArray
        val order = mFavSlotOrder
        for (i in order) {
            val name = displayNames.getOrNull(i)?.takeIf { it.isNotBlank() } ?: "Favorites $i"
            val count = counts?.getOrNull(i) ?: 0
            entries.add(Triple(i, name, count))
        }

        container.removeAllViews()
        var activeView: View? = null
        val dotSize = (9 * density).toInt()
        for ((cat, label, count) in entries) {
            val chip = inflater.inflate(R.layout.item_fav_switcher_chip, container, false)
            val dot = chip.findViewById<View>(R.id.chip_dot)
            val labelView = chip.findViewById<TextView>(R.id.chip_label)
            val countView = chip.findViewById<TextView>(R.id.chip_count)
            val selected = (cat == activeCat)

            labelView.text = label
            countView.text = count.toString()

            if (cat in 0..9) {
                dot.visibility = View.VISIBLE
                dot.background = FavoriteSlotDialog.createColorDot(
                    FavoriteSlotDialog.colorForSlot(cat),
                    if (selected) accentColor else textSecondary,
                    dotSize
                )
            } else {
                dot.visibility = View.GONE
            }

            chip.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16f * density
                if (selected) {
                    setColor(Color.argb(38, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)))
                    setStroke((1.5f * density).toInt().coerceAtLeast(1), accentColor)
                } else {
                    setColor(inactiveBg)
                    setStroke((1f * density).toInt().coerceAtLeast(1), inactiveStroke)
                }
            }
            labelView.setTextColor(if (selected) accentColor else textPrimary)
            countView.setTextColor(if (selected) accentColor else textSecondary)
            chip.setOnClickListener { selectFavCat(cat) }
            container.addView(chip)
            if (selected) {
                activeView = chip
            }
        }

        activeView?.let { target ->
            mSwitcherScroll?.post {
                val scroll = mSwitcherScroll ?: return@post
                val scrollX = target.left - (scroll.width - target.width) / 2
                scroll.smoothScrollTo(scrollX.coerceAtLeast(0), 0)
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()

        if (null != mShowcaseView) {
            ViewUtils.removeFromParent(mShowcaseView)
            mShowcaseView = null
        }

        mHelper?.let { helper ->
            helper.destroy()
            if (1 == helper.getShownViewIndex()) {
                mHasFirstRefresh = false
            }
        }
        mHelper = null
        if (null != mRecyclerView) {
            mRecyclerView!!.stopScroll()
            mRecyclerView = null
        }
        if (null != mFabLayout) {
            removeAboveSnackView(mFabLayout)
            mFabLayout = null
        }

        mAdapter = null

        mSwitcherBar?.let { bar ->
            mDrawerLayout?.removeDrawerSwipeExclusionView(bar)
        }
        mSwitcherBar = null
        mSearchBar = null
        mTopHeader = null
        mSwitcherScroll = null
        mSwitcherContainer = null
        mDrawerButton = null

        mSearchBarMover = null
        mLeftDrawable = null

        mOldFavCat = null
        mOldKeyword = null
    }

    override fun onCreateDrawerView(
        inflater: LayoutInflater,
        container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        val view = inflater.inflate(R.layout.drawer_list_rv, container, false)
        val context = getEHContext()
        val toolbar = ViewUtils.`$$`(view, R.id.toolbar) as Toolbar

        AssertUtils.assertNotNull(context)

        toolbar.setTitle(R.string.collections)
        toolbar.inflateMenu(R.menu.drawer_favorites)
        toolbar.setOnMenuItemClickListener(object : Toolbar.OnMenuItemClickListener {
            override fun onMenuItemClick(item: MenuItem): Boolean {
                val id = item.getItemId()
                when (id) {
                    R.id.action_manage_favorites_slots -> {
                        FavoritesManageDialog.show(context!!) {
                            mFavCatArray = Settings.getFavCat()
                            mFavSlotOrder = Settings.getFavSlotOrder()
                            mOldFavCat = null
                            updateSearchBar()
                            mDrawerAdapter?.notifyDataSetChanged()
                        }
                        return true
                    }

                    R.id.action_default_favorites_slot -> {
                        val order = Settings.getFavSlotOrder()
                        val displayNames = Settings.getFavCatDisplay()
                        val items = arrayOfNulls<String>(12)
                        val slotIds = IntArray(12)
                        items[0] = getString(R.string.fav_manage_default_slot_none)
                        slotIds[0] = Settings.INVALID_DEFAULT_FAV_SLOT
                        items[1] = getString(R.string.local_favorites)
                        slotIds[1] = FavoriteSlotDialog.LOCAL
                        for (i in order.indices) {
                            val slotId = order[i]
                            items[i + 2] = displayNames[slotId]
                            slotIds[i + 2] = slotId
                        }
                        val currentDefault = Settings.getDefaultFavSlot()
                        val checkedIndex = slotIds.indexOf(currentDefault).takeIf { it >= 0 } ?: 0
                        AlertDialog.Builder(context!!)
                            .setTitle(R.string.default_favorites_collection)
                            .setSingleChoiceItems(items, checkedIndex) { dialog, which ->
                                if (which in slotIds.indices) {
                                    Settings.putDefaultFavSlot(slotIds[which])
                                }
                                dialog.dismiss()
                            }.show()
                        return true
                    }
                }
                return false
            }
        })

        val recyclerView = view.findViewById<View?>(R.id.recycler_view_drawer) as EasyRecyclerView
        recyclerView.setLayoutManager(LinearLayoutManager(context))
        recyclerView.addItemDecoration(
            DividerItemDecoration(
                context,
                DividerItemDecoration.VERTICAL
            )
        )

        mDrawerAdapter = FavDrawerAdapter(inflater)
        recyclerView.setAdapter(mDrawerAdapter)
        recyclerView.setOnItemClickListener(this)

        return view
    }

    override fun onDestroyDrawerView() {
        super.onDestroyDrawerView()

        mDrawerAdapter = null
    }

    override fun onBackPressed() {
        if (null != mShowcaseView) {
            return
        }

        if (mRecyclerView != null && mRecyclerView!!.isInCustomChoice()) {
            mRecyclerView!!.outOfCustomChoiceMode()
        } else if (mFabLayout != null && mFabLayout!!.isExpanded()) {
            mFabLayout!!.toggle()
        } else if (mSearchMode) {
            exitSearchMode(true)
        } else {
            finish()
        }
    }

    @Implemented(OnDragHandlerListener::class)
    override fun onStartDragHandler() {
        // Lock right drawer
        setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, Gravity.RIGHT)
    }

    @Implemented(OnDragHandlerListener::class)
    override fun onEndDragHandler() {
        // Restore right drawer
        if (null != mRecyclerView && !mRecyclerView!!.isInCustomChoice()) {
            setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED, Gravity.RIGHT)
        }

        if (mSearchBarMover != null) {
            mSearchBarMover!!.returnSearchBarPosition()
        }
    }

    @Implemented(EasyRecyclerView.OnItemClickListener::class)
    override fun onItemClick(
        parent: EasyRecyclerView?,
        view: View,
        position: Int,
        id: Long
    ): Boolean {
        if (mDrawerLayout != null && mDrawerLayout!!.isDrawerOpen(Gravity.RIGHT)) {
            // Skip if in search mode
            if (mRecyclerView != null && mRecyclerView!!.isInCustomChoice()) {
                return true
            }

            if (mUrlBuilder == null || mHelper == null) {
                return true
            }

            // Local favorite position is 0, All favorite position is 1, cloud slots follow custom order
            val newFavCat = when (position) {
                0 -> FavListUrlBuilder.FAV_CAT_LOCAL
                1 -> FavListUrlBuilder.FAV_CAT_ALL
                else -> mFavSlotOrder.getOrElse(position - 2) { position - 2 }
            }
            selectFavCat(newFavCat)
            closeDrawer(Gravity.RIGHT)
        } else {
            if (mRecyclerView != null && mRecyclerView!!.isInCustomChoice()) {
                mRecyclerView!!.toggleItemChecked(position)
            } else if (mHelper != null) {
                val gi = mHelper!!.getDataAtEx(position)
                if (gi == null) {
                    return true
                }
                val args = Bundle()
                args.putString(
                    GalleryDetailScene.KEY_ACTION,
                    GalleryDetailScene.ACTION_GALLERY_INFO
                )
                args.putParcelable(GalleryDetailScene.KEY_GALLERY_INFO, gi)
                val announcer = Announcer(GalleryDetailScene::class.java).setArgs(args)
                val thumb: View?
                if (null != (view.findViewById<View?>(R.id.thumb).also { thumb = it })) {
                    announcer.setTranHelper(EnterGalleryDetailTransaction(thumb))
                }
                startScene(announcer)
            }
        }
        return true
    }

    @Implemented(EasyRecyclerView.OnItemLongClickListener::class)
    override fun onItemLongClick(
        parent: EasyRecyclerView?,
        view: View?,
        position: Int,
        id: Long
    ): Boolean {
        // Can not into
        if (mRecyclerView != null && !mSearchMode) {
            if (!mRecyclerView!!.isInCustomChoice()) {
                mRecyclerView!!.intoCustomChoiceMode()
            }
            mRecyclerView!!.toggleItemChecked(position)
        }
        return true
    }

    @Implemented(SearchBarMover.Helper::class)
    override fun isValidView(recyclerView: RecyclerView?): Boolean {
        return recyclerView === mRecyclerView
    }

    @Implemented(SearchBarMover.Helper::class)
    override fun getValidRecyclerView(): RecyclerView? {
        return mRecyclerView
    }

    @Implemented(SearchBarMover.Helper::class)
    override fun forceShowSearchBar(): Boolean {
        return false
    }

    @Implemented(SearchBar.Helper::class)
    override fun onClickTitle() {
        // Skip if in search mode
        if (mRecyclerView != null && mRecyclerView!!.isInCustomChoice()) {
            return
        }

        if (!mSearchMode) {
            enterSearchMode(true)
        }
    }

    @Implemented(SearchBar.Helper::class)
    override fun onClickLeftIcon() {
        // Skip if in search mode
        if (mRecyclerView != null && mRecyclerView!!.isInCustomChoice()) {
            return
        }

        if (mSearchMode) {
            exitSearchMode(true)
        } else {
            toggleDrawer(Gravity.LEFT)
        }
    }

    @Implemented(SearchBar.Helper::class)
    override fun onClickRightIcon() {
        // Skip if in search mode
        if (mRecyclerView != null && mRecyclerView!!.isInCustomChoice()) {
            return
        }

        if (!mSearchMode) {
            enterSearchMode(true)
        } else {
            if (mSearchBar != null) {
                mSearchBar!!.applySearch(false)
            }
        }
    }

    @Implemented(SearchBar.Helper::class)
    override fun onSearchEditTextClick() {
    }

    @Implemented(SearchBar.Helper::class)
    override fun onApplySearch(query: String?) {
        // Skip if in search mode
        if (mRecyclerView != null && mRecyclerView!!.isInCustomChoice()) {
            return
        }

        if (mUrlBuilder == null || mHelper == null) {
            return
        }

        // Ensure outOfCustomChoiceMode to avoid error
        if (mRecyclerView != null) {
            mRecyclerView!!.isInCustomChoice()
        }

        exitSearchMode(true)

        mUrlBuilder!!.setKeyword(query)
        updateSearchBar()
        mHelper!!.refresh()
    }

    @Implemented(SearchBar.Helper::class)
    override fun onSearchEditTextBackPressed() {
        onBackPressed()
    }

    override fun onExpand(expanded: Boolean) {
        if (expanded) {
            mActionFabDrawable!!.setDelete(ANIMATE_TIME)
        } else {
            mActionFabDrawable!!.setAdd(ANIMATE_TIME)
        }
    }

    @Implemented(OnClickFabListener::class)
    override fun onClickPrimaryFab(view: FabLayout?, fab: FloatingActionButton?) {
        if (mRecyclerView != null && mFabLayout != null) {
            if (mRecyclerView!!.isInCustomChoice()) {
                mRecyclerView!!.outOfCustomChoiceMode()
            } else {
                mFabLayout!!.toggle()
            }
        }
    }

    private fun showGoToDialog() {
        val context = getEHContext()

        if (null == context || null == mHelper) {
            return
        }

        if (mHelper!!.mPages < 0) {
            showDateJumpDialog(context)
        } else {
            showPageJumpDialog(context)
        }


        //        Context context = getEHContext();
//        if (null == context || null == mHelper) {
//            return;
//        }
    }

    private fun showDateJumpDialog(context: Context) {
        if (mHelper == null) {
            return
        }
        if (mHelper!!.nextHref == null || mHelper!!.nextHref.isEmpty()) {
//            if ((mHelper.nextHref == null || mHelper.nextHref.isEmpty())&&(mHelper.prevHref == null || mHelper.prevHref.isEmpty())) {
            Toast.makeText(getEHContext(), R.string.gallery_list_no_more_data, Toast.LENGTH_LONG)
                .show()
            return
        }
        if (jumpSelectorDialog == null) {
            val linearLayout = getLayoutInflater().inflate(
                R.layout.gallery_list_date_jump_dialog,
                null
            ) as LinearLayout
            mJumpDateSelector =
                linearLayout.findViewById<JumpDateSelector>(R.id.gallery_list_jump_date)
            mJumpDateSelector!!.setOnTimeSelectedListener(OnTimeSelectedListener { urlAppend: String? ->
                this.onTimeSelected(
                    urlAppend!!
                )
            })
            jumpSelectorDialog = AlertDialog.Builder(context).setView(linearLayout).create()
        }
        mJumpDateSelector!!.setFoundMessage(mHelper!!.resultCount)
        jumpSelectorDialog!!.show()
    }

    private fun showPageJumpDialog(context: Context?) {
        val page = mHelper!!.getPageForTop()
        val pages = mHelper!!.getPages()
        val hint = getString(R.string.go_to_hint, page + 1, pages)
        val builder = EditTextDialogBuilder(context, null, hint)
        builder.editText.setInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val dialog = builder.setTitle(R.string.go_to)
            .setPositiveButton(android.R.string.ok, null)
            .show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            .setOnClickListener(View.OnClickListener { v: View? ->
                if (null == mHelper) {
                    dialog.dismiss()
                    return@OnClickListener
                }
                val text = builder.text.trim { it <= ' ' }
                val goTo: Int
                try {
                    goTo = text.toInt() - 1
                } catch (e: NumberFormatException) {
                    builder.setError(getString(R.string.error_invalid_number))
                    return@OnClickListener
                }
                if (goTo < 0 || goTo >= pages) {
                    builder.setError(getString(R.string.error_out_of_range))
                    return@OnClickListener
                }
                builder.setError(null)
                mHelper!!.goTo(goTo)
                hideSoftInput(dialog)
                dialog.dismiss()
            })
    }

    private fun onTimeSelected(urlAppend: String) {
        Log.d(TAG, urlAppend)
        if (urlAppend.isEmpty() || mHelper == null || jumpSelectorDialog == null || mUrlBuilder == null) {
            return
        }
        jumpSelectorDialog!!.dismiss()
        mHelper!!.nextHref = mUrlBuilder!!.jumpHrefBuild(mHelper!!.nextHref, urlAppend)
        // A date jump starts a new page window. Keep its indexes non-negative at the end.
        mHelper!!.doGetData(
            ContentLayout.ContentHelper.TYPE_SOMEWHERE, 0, ContentLayout.ContentHelper.REFRESH_TYPE_HEADER
        )
    }

    @Implemented(OnClickFabListener::class)
    override fun onClickSecondaryFab(view: FabLayout, fab: FloatingActionButton?, position: Int) {
        val context = getEHContext()
        if (null == context || null == mRecyclerView || null == mHelper) {
            return
        }

        if (!mRecyclerView!!.isInCustomChoice()) {
            when (position) {
                0 -> if (mHelper!!.canGoTo()) {
                    showGoToDialog()
                }

                1 -> mHelper!!.refresh()
                5 -> {
                    if (mHelper == null || !mHelper!!.canGoTo()) {

                    } else {
                        val mRandomFavorite = RandomFavorite(context)
                        mRandomFavorite.execute()
                    }
                }

                6 -> {
                    val randomFavorite = RandomFavorite()
                    randomFavorite.random()
                }

                7 -> {
                    if (mUrlBuilder != null) {
                        if (sortDialog == null) {
                            sortDialog = FavoriteListSortDialog(this)
                        }
                        if (mUrlBuilder!!.getFavCat() == FavListUrlBuilder.FAV_CAT_LOCAL) {
                            sortDialog!!.showLocalSort(mResult)
                        } else {
                            sortDialog!!.showCloudSort(mResult)
                        }
                    }
                }
            }
            view.setExpanded(false)
            return
        }

        mModifyGiList.clear()
        val stateArray = mRecyclerView!!.getCheckedItemPositions()
        var i = 0
        val n = stateArray.size()
        while (i < n) {
            if (stateArray.valueAt(i)) {
                val gi = mHelper!!.getDataAtEx(stateArray.keyAt(i))
                if (gi != null) {
                    mModifyGiList.add(gi)
                }
            }
            i++
        }

        when (position) {
            2 -> {
                // Download
                val activity: Activity? = getActivity2()
                if (activity != null) {
                    CommonOperations.startDownload(getActivity2(), mModifyGiList, false)
                }
                mModifyGiList.clear()
                if (mRecyclerView != null && mRecyclerView!!.isInCustomChoice()) {
                    mRecyclerView!!.outOfCustomChoiceMode()
                }
            }

            3 -> {
                // Delete
                val helper: DeleteDialogHelper = DeleteDialogHelper()
                AlertDialog.Builder(context)
                    .setTitle(R.string.delete_favorites_dialog_title)
                    .setMessage(
                        getString(
                            R.string.delete_favorites_dialog_message,
                            mModifyGiList.size
                        )
                    )
                    .setPositiveButton(android.R.string.ok, helper)
                    .setOnCancelListener(helper)
                    .show()
            }

            4 -> {
                // Move using shared colored slot picker
                val currentSlot = when (val cat = mUrlBuilder?.getFavCat()) {
                    FavListUrlBuilder.FAV_CAT_LOCAL -> FavoriteSlotDialog.LOCAL
                    in 0..9 -> cat!!
                    else -> FavoriteSlotDialog.NONE
                }
                FavoriteSlotDialog.showMove(
                    context,
                    currentSlot,
                    R.string.move_favorites_dialog_title,
                    { targetSlot ->
                        applyMoveToSlot(targetSlot)
                    },
                    Runnable {
                        mModifyGiList.clear()
                    }
                )
            }

            8 -> {
                selectAll(view, fab)
            }
        }
    }

    private val showNormalFabsRunnable: Runnable = object : Runnable {
        override fun run() {
            if (mFabLayout != null) {
                mFabLayout!!.setSecondaryFabVisibilityAt(0, true)
                mFabLayout!!.setSecondaryFabVisibilityAt(1, true)
                mFabLayout!!.setSecondaryFabVisibilityAt(2, false)
                mFabLayout!!.setSecondaryFabVisibilityAt(3, false)
                mFabLayout!!.setSecondaryFabVisibilityAt(4, false)
                mFabLayout!!.setSecondaryFabVisibilityAt(5, true)
                mFabLayout!!.setSecondaryFabVisibilityAt(6, true)
                mFabLayout!!.setSecondaryFabVisibilityAt(7, true)
                mFabLayout!!.setSecondaryFabVisibilityAt(8, false)
            }
        }
    }

    private fun showNormalFabs() {
        // Delay showing normal fabs to avoid mutation
        SimpleHandler.getInstance().removeCallbacks(showNormalFabsRunnable)
        SimpleHandler.getInstance().postDelayed(showNormalFabsRunnable, 300)
    }

    private fun showSelectionFabs() {
        SimpleHandler.getInstance().removeCallbacks(showNormalFabsRunnable)

        if (mFabLayout != null) {
            mFabLayout!!.setSecondaryFabVisibilityAt(0, false)
            mFabLayout!!.setSecondaryFabVisibilityAt(1, false)
            mFabLayout!!.setSecondaryFabVisibilityAt(2, true)
            mFabLayout!!.setSecondaryFabVisibilityAt(3, true)
            mFabLayout!!.setSecondaryFabVisibilityAt(4, true)
            mFabLayout!!.setSecondaryFabVisibilityAt(5, false)
            mFabLayout!!.setSecondaryFabVisibilityAt(6, false)
            mFabLayout!!.setSecondaryFabVisibilityAt(7, false)
            mFabLayout!!.setSecondaryFabVisibilityAt(8, true)
        }
    }

    private fun selectAll(view: FabLayout, fab: FloatingActionButton?) {
        if (mRecyclerView != null && !mSearchMode) {
            if (!mRecyclerView!!.isInCustomChoice()) {
                mRecyclerView!!.intoCustomChoiceMode()
            }
        }
        if (checkedAll()) {
            fab?.setImageResource(R.drawable.v_check_dark_x24)
            mRecyclerView!!.outOfCustomChoiceMode()
        } else {
            fab?.setImageResource(R.drawable.v_check_all_dark_x24)
            mRecyclerView!!.checkAll()
        }
    }

    private fun checkedAll(): Boolean {
        if (mRecyclerView == null || mAdapter == null) {
            return false
        }
        return mAdapter!!.getItemCount() == mRecyclerView!!.checkedItemCount
    }

    @Implemented(CustomChoiceListener::class)
    override fun onIntoCustomChoice(view: EasyRecyclerView?) {
        if (mFabLayout != null) {
            showSelectionFabs()
            mFabLayout!!.setAutoCancel(false)
            // Delay expanding action to make layout work fine
            SimpleHandler.getInstance().post(Runnable { mFabLayout!!.setExpanded(true) })
        }
        if (mHelper != null) {
            mHelper!!.setRefreshLayoutEnable(false)
        }
        // Lock drawer
        setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, Gravity.LEFT)
        setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, Gravity.RIGHT)
    }

    @Implemented(CustomChoiceListener::class)
    override fun onOutOfCustomChoice(view: EasyRecyclerView?) {
        if (mFabLayout != null) {
            showNormalFabs()
            mFabLayout!!.setAutoCancel(true)
            mFabLayout!!.setExpanded(false)
            val fabB = mFabLayout!!.get(8) as FloatingActionButton
            fabB.setImageResource(R.drawable.v_check_dark_x24)
        }
        if (mHelper != null) {
            mHelper!!.setRefreshLayoutEnable(true)
        }

        // Unlock drawer
        setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED, Gravity.LEFT)
        setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED, Gravity.RIGHT)
    }

    @Implemented(CustomChoiceListener::class)
    override fun onItemCheckedStateChanged(
        view: EasyRecyclerView,
        position: Int,
        id: Long,
        checked: Boolean
    ) {
        if (view.getCheckedItemCount() == 0) {
            view.outOfCustomChoiceMode()
        } else {
            if (mAdapter != null && view.getCheckedItemCount() < mAdapter!!.getItemCount()) {
                val fabB = mFabLayout!!.get(8) as FloatingActionButton
                fabB.setImageResource(R.drawable.v_check_dark_x24)
            }else{
                val fabB = mFabLayout!!.get(8) as FloatingActionButton
                fabB.setImageResource(R.drawable.v_check_all_dark_x24)
            }
        }
    }

    private fun enterSearchMode(animation: Boolean) {
        if (mSearchMode || mSearchBar == null || mSearchBarMover == null || mLeftDrawable == null) {
            return
        }
        mSearchMode = true
        mSearchBar!!.setState(SearchBar.STATE_SEARCH_LIST, animation)
        mSearchBarMover!!.returnSearchBarPosition(animation)
        mLeftDrawable!!.setArrow(ANIMATE_TIME)
    }

    private fun exitSearchMode(animation: Boolean) {
        if (!mSearchMode || mSearchBar == null || mSearchBarMover == null || mLeftDrawable == null) {
            return
        }
        mSearchMode = false
        mSearchBar!!.setState(SearchBar.STATE_NORMAL, animation)
        mSearchBarMover!!.returnSearchBarPosition()
        mLeftDrawable!!.setMenu(ANIMATE_TIME)
    }

    private fun onGetFavoritesSuccess(result: FavoritesParser.Result, taskId: Int) {
        val helper = mHelper ?: return
        if (mSearchBarMover != null && helper.isCurrentTask(taskId)) {
            mResult = result
            if (result.catArray != null && result.catArray.size == 10) {
                if (mFavCatArray == null || mFavCatArray!!.size != 10) {
                    mFavCatArray = arrayOfNulls(10)
                }
                System.arraycopy(result.catArray, 0, mFavCatArray!!, 0, 10)
                Settings.putFavCat(result.catArray)
            }

            if (result.countArray != null && result.countArray.size == 10) {
                mFavCountArray = result.countArray
                mFavCountSum = 0
                for (i in 0..9) {
                    mFavCountSum += mFavCountArray!![i].coerceAtLeast(0)
                }
                Settings.putFavCount(result.countArray)
            }

            updateSearchBar()
            // Either -1 triggers auto-loading. Only mPages needs it while a cursor exists.
            if (result.nextPage == -1) result.nextPage = 0
            if (result.pages == -1 && result.nextHref.isNullOrBlank()) {
                result.pages = 1 // ContentLayout expands this to the loaded end on append.
            }
            helper.onGetPageData(taskId, result, result.galleryInfoList)
            // Prepending changes the page count but retains the trailing cursor.
            if (!helper.nextHref.isNullOrBlank()) helper.mPages = -1

            if (mDrawerAdapter != null) {
                mDrawerAdapter!!.notifyDataSetChanged()
            }
        }
    }

    private fun onGetFavoritesFailure(e: Exception?, taskId: Int) {
        if (mHelper != null && mSearchBarMover != null &&
            mHelper!!.isCurrentTask(taskId)
        ) {
            mHelper!!.onGetException(taskId, e)
        }
    }

    private fun onGetFavoritesLocal(keyword: String?, taskId: Int) {
        if (mHelper != null && mHelper!!.isCurrentTask(taskId)) {
            val list: MutableList<GalleryInfo?>?
            if (TextUtils.isEmpty(keyword)) {
                list = EhDB.getAllLocalFavorites()
            } else {
                list = EhDB.searchLocalFavorites(keyword)
            }

            if (list.size == 0) {
                mHelper!!.onGetPageData(taskId, 0, 0, ArrayList())
            } else {
                mHelper!!.onGetPageData(taskId, 1, 0, list)
            }

            if (TextUtils.isEmpty(keyword)) {
                mFavLocalCount = list.size
                Settings.putFavLocalCount(mFavLocalCount)
                refreshSwitcherBar()
                if (mDrawerAdapter != null) {
                    mDrawerAdapter!!.notifyDataSetChanged()
                }
            }
        }
    }

    fun updateSort(sort: String?) {
        if (null == mHelper) {
            return
        }
        mHelper!!.refreshSort(sort)
    }

    private inner class DeleteDialogHelper : DialogInterface.OnClickListener,
        DialogInterface.OnCancelListener {
        override fun onClick(dialog: DialogInterface?, which: Int) {
            if (which != DialogInterface.BUTTON_POSITIVE) {
                return
            }
            if (mRecyclerView == null || mHelper == null || mUrlBuilder == null) {
                return
            }

            mRecyclerView!!.outOfCustomChoiceMode()

            if (mUrlBuilder!!.getFavCat() == FavListUrlBuilder.FAV_CAT_LOCAL) { // Delete local fav
                val gidArray = LongArray(mModifyGiList.size)
                var i = 0
                val n = mModifyGiList.size
                while (i < n) {
                    gidArray[i] = mModifyGiList.get(i).gid
                    i++
                }
                EhDB.removeLocalFavorites(gidArray)
                mModifyGiList.clear()
                mHelper!!.refresh()
            } else { // Delete cloud fav
                mEnableModify = true
                mModifyFavCat = -1
                mModifyAdd = false
                mHelper!!.refresh()
            }
        }

        override fun onCancel(dialog: DialogInterface?) {
            mModifyGiList.clear()
        }
    }

    private fun applyMoveToSlot(dstCat: Int) {
        if (mRecyclerView == null || mHelper == null || mUrlBuilder == null) {
            mModifyGiList.clear()
            return
        }
        val srcCat = mUrlBuilder!!.getFavCat()
        if (srcCat == dstCat) {
            mModifyGiList.clear()
            return
        }

        mRecyclerView!!.outOfCustomChoiceMode()

        if (srcCat == FavListUrlBuilder.FAV_CAT_LOCAL) {
            // Upload first; remove ONLY succeeded GIDs inside AddFavoritesListener.
            mEnableModify = true
            mModifyFavCat = dstCat
            mModifyAdd = true
            mModifyCloudToLocalBackup.clear()
            mHelper!!.refresh()
        } else if (dstCat == FavListUrlBuilder.FAV_CAT_LOCAL) {
            // Delete from cloud first; persist locally ONLY after cloud delete succeeds.
            mModifyCloudToLocalBackup.clear()
            mModifyCloudToLocalBackup.addAll(mModifyGiList)
            mEnableModify = true
            mModifyFavCat = -1
            mModifyAdd = false
            mHelper!!.refresh()
        } else {
            mModifyCloudToLocalBackup.clear()
            mEnableModify = true
            mModifyFavCat = dstCat
            mModifyAdd = false
            mHelper!!.refresh()
        }
    }

    private inner class FavoritesAdapter(
        inflater: LayoutInflater, resources: Resources,
        recyclerView: RecyclerView, type: Int
    ) : GalleryAdapter(inflater, resources, recyclerView, type, false, executorService) {
        override fun getItemCount(): Int {
            return if (null != mHelper) mHelper!!.size() else 0
        }

        override fun getDataAt(position: Int): GalleryInfo? {
            return if (null != mHelper) mHelper!!.getDataAtEx(position) else null
        }
    }

    private inner class FavoritesHelper : GalleryInfoContentHelper() {
        override fun getPageData(taskId: Int, type: Int, page: Int) {
            if (type == TYPE_SOMEWHERE && mPages < 0) {
                getExPageData(type, taskId, page)
                return
            }
            val activity = getActivity2()
            if (null == activity || null == mUrlBuilder || null == mClient) {
                return
            }

            if (mEnableModify) {
                mEnableModify = false

                val local = mUrlBuilder!!.getFavCat() == FavListUrlBuilder.FAV_CAT_LOCAL

                if (mModifyAdd) {
                    val gidArray = LongArray(mModifyGiList.size)
                    val tokenArray = arrayOfNulls<String>(mModifyGiList.size)
                    var i = 0
                    val n = mModifyGiList.size
                    while (i < n) {
                        val gi = mModifyGiList.get(i)
                        gidArray[i] = gi.gid
                        tokenArray[i] = gi.token
                        i++
                    }
                    val modifyGiListBackup: MutableList<GalleryInfo> =
                        ArrayList<GalleryInfo>(mModifyGiList)
                    mModifyGiList.clear()

                    val request = EhRequest()
                    request.setMethod(EhClient.METHOD_ADD_FAVORITES_RANGE)
                    request.setCallback(
                        AddFavoritesListener(
                            getContext()!!,
                            activity.getStageId(), getTag(),
                            taskId, mUrlBuilder!!.getKeyword(), modifyGiListBackup
                        )
                    )
                    request.setArgs(gidArray, tokenArray, mModifyFavCat)
                    mClient!!.execute(request)
                } else {
                    val gidArray = LongArray(mModifyGiList.size)
                    var i = 0
                    val n = mModifyGiList.size
                    while (i < n) {
                        gidArray[i] = mModifyGiList.get(i).gid
                        i++
                    }
                    mModifyGiList.clear()

                    val pendingLocalBackup = if (mModifyCloudToLocalBackup.isNotEmpty()) {
                        ArrayList(mModifyCloudToLocalBackup)
                    } else {
                        null
                    }
                    mModifyCloudToLocalBackup.clear()
                    val url: String?
                    if (local) {
                        // Local fav is shown now, but operation need be done for cloud fav
                        url = EhUrl.getFavoritesUrl()
                    } else {
                        url = mUrlBuilder!!.build()
                    }

                    mUrlBuilder!!.setIndex(page)
                    val request = EhRequest()
                    request.setMethod(EhClient.METHOD_MODIFY_FAVORITES)
                    request.setCallback(
                        GetFavoritesListener(
                            getContext()!!,
                            activity.getStageId(), getTag(),
                            taskId, local, mUrlBuilder!!.getKeyword(), pendingLocalBackup
                        )
                    )
                    request.setArgs(url, gidArray, mModifyFavCat, Settings.getShowJpnTitle())
                    mClient!!.execute(request)
                }
            } else if (mUrlBuilder!!.getFavCat() == FavListUrlBuilder.FAV_CAT_LOCAL) {
                val keyword = mUrlBuilder!!.getKeyword()
                SimpleHandler.getInstance().post(Runnable { onGetFavoritesLocal(keyword, taskId) })
            } else {
                mUrlBuilder!!.setIndex(page)
                val url = mUrlBuilder!!.build()
                val request = EhRequest()
                request.setMethod(EhClient.METHOD_GET_FAVORITES)
                request.setCallback(
                    GetFavoritesListener(
                        getContext()!!,
                        activity.getStageId(), getTag(),
                        taskId, false, mUrlBuilder!!.getKeyword()
                    )
                )
                request.setArgs(url, Settings.getShowJpnTitle())
                mClient!!.execute(request)
            }
        }

        override fun getPageData(taskId: Int, type: Int, page: Int, append: String?) {
            val activity = getActivity2()
            if (null == activity || null == mUrlBuilder || null == mClient) {
                return
            }
            mUrlBuilder!!.setIndex(page)
            var url = mUrlBuilder!!.build()
            if (url.contains("?")) {
                url = url + "&" + append
            } else {
                url = url + "?" + append
            }
            val request = EhRequest()
            request.setMethod(EhClient.METHOD_GET_FAVORITES)
            request.setCallback(
                GetFavoritesListener(
                    getContext()!!,
                    activity.getStageId(), getTag(),
                    taskId, false, mUrlBuilder!!.getKeyword()
                )
            )
            request.setArgs(url, Settings.getShowJpnTitle())
            mClient!!.execute(request)
        }

        override fun getExPageData(pageAction: Int, taskId: Int, page: Int) {
            val activity = getActivity2()
            if (mHelper !== this || activity == null || mUrlBuilder == null || mClient == null) {
                return
            }
            val context = getContext() ?: return

            if (mEnableModify) {
                mEnableModify = false

                val local = mUrlBuilder!!.getFavCat() == FavListUrlBuilder.FAV_CAT_LOCAL

                val gidArray = LongArray(mModifyGiList.size)
                if (mModifyAdd) {
                    val tokenArray = arrayOfNulls<String>(mModifyGiList.size)
                    var i = 0
                    val n = mModifyGiList.size
                    while (i < n) {
                        val gi = mModifyGiList.get(i)
                        gidArray[i] = gi.gid
                        tokenArray[i] = gi.token
                        i++
                    }
                    val modifyGiListBackup: MutableList<GalleryInfo> =
                        ArrayList<GalleryInfo>(mModifyGiList)
                    mModifyGiList.clear()

                    val request = EhRequest()
                    request.setMethod(EhClient.METHOD_ADD_FAVORITES_RANGE)
                    request.setCallback(
                        AddFavoritesListener(
                            getContext()!!,
                            activity.getStageId(), getTag(),
                            taskId, mUrlBuilder!!.getKeyword(), modifyGiListBackup
                        )
                    )
                    request.setArgs(gidArray, tokenArray, mModifyFavCat)
                    mClient!!.execute(request)
                } else {
                    var i = 0
                    val n = mModifyGiList.size
                    while (i < n) {
                        gidArray[i] = mModifyGiList.get(i).gid
                        i++
                    }
                    mModifyGiList.clear()

                    val pendingLocalBackup = if (mModifyCloudToLocalBackup.isNotEmpty()) {
                        ArrayList(mModifyCloudToLocalBackup)
                    } else {
                        null
                    }
                    mModifyCloudToLocalBackup.clear()
                    val fallbackUrl = mUrlBuilder!!.build()
                    val url = if (local) {
                        EhUrl.getFavoritesUrl()
                    } else {
                        FavListUrlBuilder.resolvePostUrl(mResult?.nextHref, fallbackUrl)
                    }

                    mUrlBuilder!!.setIndex(page)
                    val request = EhRequest()
                    request.setMethod(EhClient.METHOD_MODIFY_FAVORITES)
                    request.setCallback(
                        GetFavoritesListener(
                            getContext()!!,
                            activity.getStageId(), getTag(),
                            taskId, local, mUrlBuilder!!.getKeyword(), pendingLocalBackup
                        )
                    )
                    request.setArgs(url, gidArray, mModifyFavCat, Settings.getShowJpnTitle())
                    mClient!!.execute(request)
                }
            } else if (mUrlBuilder!!.getFavCat() == FavListUrlBuilder.FAV_CAT_LOCAL) {
                val keyword = mUrlBuilder!!.getKeyword()
                SimpleHandler.getInstance().post(object : Runnable {
                    override fun run() {
                        onGetFavoritesLocal(keyword, taskId)
                    }
                })
            } else {
                val url = mUrlBuilder!!.build(pageAction, this)
                if (url.isNullOrBlank()) {
                    cancelCurrentTask()
                    if (pageAction != GOTO_NEXT_PAGE) {
                        Toast.makeText(context, R.string.gallery_list_action_url_missed, Toast.LENGTH_LONG).show()
                    }
                    return
                }
                mUrlBuilder!!.setIndex(page)
                val request = EhRequest()
                request.setMethod(EhClient.METHOD_GET_FAVORITES)
                request.setCallback(
                    GetFavoritesListener(
                        getContext()!!,
                        activity.getStageId(), getTag(),
                        taskId, false, mUrlBuilder!!.getKeyword()
                    )
                )
                request.setArgs(url, Settings.getShowJpnTitle())
                mClient!!.execute(request)
            }
        }

        override fun getContext(): Context? {
            return this@FavoritesScene.getEHContext()
        }

        override fun notifyDataSetChanged() {
            // Ensure outOfCustomChoiceMode to avoid error
            if (mRecyclerView != null) {
                mRecyclerView!!.outOfCustomChoiceMode()
            }

            if (mAdapter != null) {
                mAdapter!!.notifyDataSetChanged()
            }
        }

        override fun notifyItemRangeRemoved(positionStart: Int, itemCount: Int) {
            if (mAdapter != null) {
                mAdapter!!.notifyItemRangeRemoved(positionStart, itemCount)
            }
        }

        override fun notifyItemRangeInserted(positionStart: Int, itemCount: Int) {
            if (mAdapter != null) {
                mAdapter!!.notifyItemRangeInserted(positionStart, itemCount)
            }
        }

        override fun onShowView(hiddenView: View?, shownView: View?) {
            if (null != mSearchBarMover) {
                mSearchBarMover!!.showSearchBar()
            }
        }

        override fun isDuplicate(d1: GalleryInfo, d2: GalleryInfo): Boolean {
            return d1.gid == d2.gid
        }

        override fun onScrollToPosition(postion: Int) {
            if (0 == postion) {
                if (null != mSearchBarMover) {
                    mSearchBarMover!!.showSearchBar()
                }
            }
        }
    }

    private class AddFavoritesListener(
        context: Context,
        stageId: Int,
        sceneTag: String?,
        private val mTaskId: Int,
        private val mKeyword: String?,
        private val mBackup: MutableList<GalleryInfo>
    ) : EhCallback<FavoritesScene?, LongArray?>(context, stageId, sceneTag) {
        override fun onSuccess(result: LongArray?) {
            val succeeded = result ?: LongArray(0)
            if (succeeded.isNotEmpty()) {
                EhDB.removeLocalFavorites(succeeded)
            }
            if (succeeded.size < mBackup.size) {
                showTip(
                    getApplication().getString(
                        R.string.fav_switcher_partial_move,
                        succeeded.size,
                        mBackup.size
                    ),
                    LENGTH_LONG
                )
            }
            val scene = getScene()
            if (scene != null) {
                scene.onGetFavoritesLocal(mKeyword, mTaskId)
            }
        }

        override fun onFailure(e: Exception?) {
            // Local favorites were NOT deleted prior to upload, so nothing is lost on failure.
            showTip(R.string.fav_dialog_failure, LENGTH_LONG)
            val scene = getScene()
            if (scene != null) {
                scene.onGetFavoritesLocal(mKeyword, mTaskId)
            }
        }

        override fun onCancel() {
        }

        override fun isInstance(scene: SceneFragment?): Boolean {
            return scene is FavoritesScene
        }
    }

    private class GetFavoritesListener(
        context: Context,
        stageId: Int,
        sceneTag: String?,
        private val mTaskId: Int, // Local fav is shown now, but operation need be done for cloud fav
        private val mLocal: Boolean,
        private val mKeyword: String?,
        private val mAddLocalOnSuccess: MutableList<GalleryInfo>? = null
    ) : EhCallback<FavoritesScene?, FavoritesParser.Result?>(context, stageId, sceneTag) {
        override fun onSuccess(result: FavoritesParser.Result?) {
            if (!mAddLocalOnSuccess.isNullOrEmpty()) {
                EhDB.putLocalFavorites(mAddLocalOnSuccess)
                val sceneForCount = getScene()
                if (sceneForCount != null) {
                    sceneForCount.mFavLocalCount = EhDB.getAllLocalFavorites().size
                    Settings.putFavLocalCount(sceneForCount.mFavLocalCount)
                }
            }
            val scene = getScene()
            if (scene != null) {
                if (mLocal) {
                    scene.onGetFavoritesLocal(mKeyword, mTaskId)
                } else {
                    if (result == null) {
                        scene.onGetFavoritesFailure(null, mTaskId)
                    } else {
                        scene.onGetFavoritesSuccess(result, mTaskId)
                    }
                }
            }
        }

        override fun onFailure(e: Exception) {
            val scene = getScene()
            if (scene != null) {
                if (mLocal) {
                    e.printStackTrace()
                    scene.onGetFavoritesLocal(mKeyword, mTaskId)
                } else {
                    scene.onGetFavoritesFailure(e, mTaskId)
                }
            }
        }

        override fun onCancel() {
        }

        override fun isInstance(scene: SceneFragment?): Boolean {
            return scene is FavoritesScene
        }
    }

    private inner class RandomFavorite : AsyncTask<Void?, Void?, GalleryInfo?> {
        var mOkHttpClient: OkHttpClient? = null

        internal constructor(context: Context) {
            mOkHttpClient = EhApplication.getOkHttpClient(context)
        }

        constructor()

        override fun doInBackground(vararg v: Void?): GalleryInfo? {
            publishProgress()
            if (mUrlBuilder == null) {
                return GalleryInfo()
            }
            // local favorities
            if (mUrlBuilder!!.getFavCat() == FavListUrlBuilder.FAV_CAT_LOCAL) {
                val keyword = mUrlBuilder!!.getKeyword()
                val gInfoL: MutableList<GalleryInfo?>?
                if (TextUtils.isEmpty(keyword)) {
                    gInfoL = EhDB.getAllLocalFavorites()
                } else {
                    gInfoL = EhDB.searchLocalFavorites(keyword)
                }
                if (gInfoL.isNullOrEmpty()) {
                    return null
                }
                return gInfoL.get((Math.random() * gInfoL.size).toInt())
            }
            // cloud favorities
            try {
                val lastGInfo: GalleryInfo?
                val firstGInfo: GalleryInfo?
                val url: String?

                if ((mHelper!!.lastHref == null || mHelper!!.lastHref.isEmpty()) && (mHelper!!.firstHref == null || mHelper!!.firstHref.isEmpty())) { // only one page
                    if (mHelper!!.size() <= 0) return null // no gallery

                    return mHelper!!.getDataAtEx((Math.random() * mHelper!!.size()).toInt())
                } else if (mHelper!!.lastHref == null || mHelper!!.lastHref.isEmpty()) { //many pages but user at the last page
                    lastGInfo = mHelper!!.getDataAtEx(mHelper!!.size() - 1)
                    val firstList = EhEngine.getAllFavorites(
                        mOkHttpClient,
                        mHelper!!.firstHref
                    ).galleryInfoList
                    if (firstList.isNullOrEmpty()) return null
                    firstGInfo = firstList[0]
                    url = mHelper!!.firstHref
                } else if (mHelper!!.firstHref == null || mHelper!!.firstHref.isEmpty()) { //many pages but user at the first page
                    val gInfoL =
                        EhEngine.getAllFavorites(mOkHttpClient, mHelper!!.lastHref).galleryInfoList
                    if (gInfoL.isNullOrEmpty()) return null
                    lastGInfo = gInfoL[gInfoL.size - 1]
                    firstGInfo = mHelper!!.getDataAtEx(0)
                    url = mHelper!!.lastHref.replace("&prev=1", "")
                } else { // many pages
                    val gInfoL =
                        EhEngine.getAllFavorites(mOkHttpClient, mHelper!!.lastHref).galleryInfoList
                    val firstList = EhEngine.getAllFavorites(
                        mOkHttpClient,
                        mHelper!!.firstHref
                    ).galleryInfoList
                    if (gInfoL.isNullOrEmpty() || firstList.isNullOrEmpty()) return null
                    lastGInfo = gInfoL[gInfoL.size - 1]
                    firstGInfo = firstList[0]
                    url = mHelper!!.lastHref.replace("&prev=1", "")
                }

                if (firstGInfo == null || lastGInfo == null || url == null) {
                    return null
                }
                val gidDiff = Math.abs(firstGInfo.gid - lastGInfo.gid)
                val block = gidDiff / 50
                if (block <= 0L) {
                    return mHelper!!.getDataAtEx((Math.random() * mHelper!!.size()).toInt())
                }
                val rGInfoL = EhEngine.getAllFavorites(
                    mOkHttpClient,
                    url + "&next=" + (Math.max(firstGInfo.gid, lastGInfo.gid) - gidDiff / block * ((Math.random() * block).toInt()) + 1)
                ).galleryInfoList
                if (rGInfoL.isNullOrEmpty()) return null
                return rGInfoL[(Math.random() * rGInfoL.size).toInt()]
            } catch (e: Throwable) {
                Log.w(TAG, "RandomFavorite failed", e)
                return null
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onProgressUpdate(vararg values: Void?) {
            mHelper?.showProgressBar(true)
        }

        @Deprecated("Deprecated in Java")
        override fun onPostExecute(info: GalleryInfo?) {
            super.onPostExecute(info)

            //抄onItemClick(EasyRecyclerView parent, View view, int position, long id)的跳轉功能
            if (info == null || mHelper == null) return
            val args = Bundle()
            args.putString(GalleryDetailScene.KEY_ACTION, GalleryDetailScene.ACTION_GALLERY_INFO)
            args.putParcelable(GalleryDetailScene.KEY_GALLERY_INFO, info)
            val announcer = Announcer(GalleryDetailScene::class.java).setArgs(args)
            /*View thumb;
            if (null != (thumb = view.findViewById(R.id.thumb))) {
                announcer.setTranHelper(new EnterGalleryDetailTransaction(thumb));
            }*/
            startScene(announcer)
        }

        fun random() {
            if (mHelper == null) {
                return
            }
            val gInfoL = mHelper!!.getData()
            if (gInfoL == null || gInfoL.isEmpty()) {
                return
            }

            onPostExecute(gInfoL.get((Math.random() * gInfoL.size).toInt()))
        }
    }

    private inner class FavDrawerHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        internal val colorDot: View = ViewUtils.`$$`(itemView, R.id.color_dot)
        internal val key: TextView = ViewUtils.`$$`(itemView, R.id.key) as TextView
        internal val value: TextView = ViewUtils.`$$`(itemView, R.id.value) as TextView
    }

    private inner class FavDrawerAdapter(private val mInflater: LayoutInflater) :
        RecyclerView.Adapter<FavDrawerHolder?>() {
        override fun getItemViewType(position: Int): Int {
            return position
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FavDrawerHolder {
            return FavDrawerHolder(mInflater.inflate(R.layout.item_drawer_favorites, parent, false))
        }

        @SuppressLint("SetTextI18n")
        override fun onBindViewHolder(holder: FavDrawerHolder, position: Int) {
            val ctx = holder.itemView.context
            val activeCat = mUrlBuilder?.getFavCat()
            val itemCat = when (position) {
                0 -> FavListUrlBuilder.FAV_CAT_LOCAL
                1 -> FavListUrlBuilder.FAV_CAT_ALL
                else -> mFavSlotOrder.getOrElse(position - 2) { position - 2 }
            }
            val isSelected = (itemCat == activeCat)
            val accentColor = AttrResources.getAttrColor(ctx, androidx.appcompat.R.attr.colorAccent)
            val textPrimary = AttrResources.getAttrColor(ctx, android.R.attr.textColorPrimary)
            val textSecondary = AttrResources.getAttrColor(ctx, android.R.attr.textColorSecondary)
            val dotSize = (12 * ctx.resources.displayMetrics.density).toInt()

            if (0 == position) {
                holder.colorDot.visibility = View.INVISIBLE
                holder.key.setText(R.string.local_favorites)
                holder.value.setText(mFavLocalCount.toString())
                holder.itemView.setEnabled(true)
            } else if (1 == position) {
                holder.colorDot.visibility = View.INVISIBLE
                holder.key.setText(R.string.cloud_favorites)
                holder.value.setText(mFavCountSum.toString())
                holder.itemView.setEnabled(true)
            } else {
                val slot = itemCat
                if (slot !in 0..9 || null == mFavCountArray || mFavCountArray!!.size <= slot) {
                    return
                }
                holder.colorDot.visibility = View.VISIBLE
                holder.colorDot.background = FavoriteSlotDialog.createColorDot(
                    FavoriteSlotDialog.colorForSlot(slot),
                    textSecondary,
                    dotSize
                )
                holder.key.setText(Settings.getFavCatDisplayName(slot))
                holder.value.setText(mFavCountArray!![slot].toString())
                holder.itemView.setEnabled(true)
            }

            holder.key.setTextColor(if (isSelected) accentColor else textPrimary)
            holder.value.setTextColor(if (isSelected) accentColor else textSecondary)
            holder.itemView.setBackgroundColor(
                if (isSelected) Color.argb(28, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
                else Color.TRANSPARENT
            )
        }

        override fun getItemCount(): Int {
            if (null == mFavCatArray) {
                return 2
            }
            return 12
        }
    }

    companion object {
        private const val ANIMATE_TIME = 300L

        private const val KEY_URL_BUILDER = "url_builder"
        private const val KEY_SEARCH_MODE = "search_mode"
        private const val KEY_HAS_FIRST_REFRESH = "has_first_refresh"
        private const val KEY_FAV_COUNT_ARRAY = "fav_count_array"
        private const val TAG = "FavoritesScene"
    }
}
