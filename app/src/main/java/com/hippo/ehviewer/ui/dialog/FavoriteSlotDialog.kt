package com.hippo.ehviewer.ui.dialog

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.DialogInterface
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhEngine
import com.hippo.ehviewer.client.EhRequestBuilder
import com.hippo.ehviewer.client.EhUrl
import com.hippo.ehviewer.client.data.GalleryInfo
import com.hippo.ehviewer.databinding.DialogFavoriteSlotBinding
import com.hippo.ehviewer.databinding.ItemFavoriteSlotBinding
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import org.jsoup.Jsoup
import java.io.IOException

object FavoriteSlotDialog {
    // GalleryInfo slot IDs differ from the drawer's FavListUrlBuilder categories.
    const val NONE = -2
    const val LOCAL = -1
    const val UNKNOWN_CLOUD = -3
    const val NOTE_LIMIT = 250

    // Same order as GalleryListParser.FAVORITE_SLOT_RGB.
    private val colors = intArrayOf(
        0x000000, 0xf00000, 0xf0a000, 0xd0d000, 0x008000,
        0x90f040, 0x40b0f0, 0x0000f0, 0x500080, 0xe080e0
    )

    data class Slot(val id: Int, val name: String, val count: Int, val color: Int)

    fun colorForSlot(slotId: Int): Int {
        return if (slotId in colors.indices) colors[slotId] or Color.BLACK else Color.GRAY
    }

    fun slots(context: Context): List<Slot> {
        val names = Settings.getFavCatDisplay()
        val counts = Settings.getFavCount()
        val order = Settings.getFavSlotOrder()
        return buildList {
            add(Slot(LOCAL, context.getString(R.string.local_favorites), Settings.getFavLocalCount(), Color.GRAY))
            for (id in order) {
                if (id in colors.indices) {
                    add(Slot(id, names[id], counts[id], colorForSlot(id)))
                }
            }
        }
    }

    fun createColorDot(color: Int, strokeColor: Int, sizePx: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setStroke(1, strokeColor)
            setSize(sizePx, sizePx)
        }
    }

    private fun isActivityUnavailable(context: Context): Boolean {
        var ctx: Context? = context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) {
                return ctx.isFinishing || ctx.isDestroyed
            }
            ctx = ctx.baseContext
        }
        return false
    }

    @JvmStatic
    fun showMove(
        context: Context,
        currentSlot: Int,
        titleRes: Int,
        onSelect: (Int) -> Unit,
        onCancel: Runnable? = null
    ) {
        if (isActivityUnavailable(context)) {
            onCancel?.run()
            return
        }
        val builder = AlertDialog.Builder(context)
        val inflater = LayoutInflater.from(builder.context)
        val view = DialogFavoriteSlotBinding.inflate(inflater)
        val items = slots(context)
        val rows = items.associateWith { ItemFavoriteSlotBinding.inflate(inflater, view.slots, true) }
        var submitted = false

        view.remember.isVisible = false
        view.noteLayout.isVisible = false
        view.noteStatus.isVisible = false

        val dialog = builder.setTitle(titleRes)
            .setView(view.root)
            .setNegativeButton(android.R.string.cancel, null)
            .show()

        dialog.setOnDismissListener {
            if (!submitted) onCancel?.run()
        }

        for ((slot, row) in rows) {
            bindRow(row, slot, currentSlot, currentSlot)
            row.root.setOnClickListener {
                submitted = true
                dialog.dismiss()
                onSelect(slot.id)
            }
        }
    }

    fun bindRow(row: ItemFavoriteSlotBinding, slot: Slot, current: Int, selected: Int) {
        row.name.text = slot.name
        row.count.text = slot.count.toString()
        row.dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(slot.color)
            setStroke(1, row.count.currentTextColor)
        }
        row.current.isVisible = slot.id == current
        row.choice.isChecked = slot.id == selected
        row.root.isSelected = row.choice.isChecked
    }

    fun interface Listener {
        fun onSelect(slot: Int, note: String, remember: Boolean)
    }

    @JvmStatic
    fun show(context: Context, info: GalleryInfo, current: Int, listener: Listener, onCancel: Runnable) {
        show(context, info, current, { slot, note, remember, _ ->
            listener.onSelect(slot, note, remember)
        }, onCancel)
    }

    fun interface SelectionListener {
        fun onSelect(slot: Int, note: String, remember: Boolean, existingCloud: Boolean)
    }

    @JvmStatic
    fun show(context: Context, info: GalleryInfo, current: Int, listener: SelectionListener, onCancel: Runnable) {
        if (isActivityUnavailable(context)) {
            onCancel.run()
            return
        }
        val managing = current != NONE
        val builder = AlertDialog.Builder(context)
        val inflater = LayoutInflater.from(builder.context)
        val view = DialogFavoriteSlotBinding.inflate(inflater)
        val items = slots(context)
        val rows = items.associateWith { ItemFavoriteSlotBinding.inflate(inflater, view.slots, true) }
        var active = current
        var selected = current
        var selectionTouched = false
        var submitted = false
        var loaded: CloudFavorite? = null
        var displayedNote = ""
        var pending: Call? = null

        view.remember.isVisible = !managing
        builder.setTitle(if (managing) R.string.fav_dialog_manage else R.string.add_favorites_dialog_title)
            .setView(view.root)
            .setPositiveButton(R.string.page_menu_save, null)
            .setNegativeButton(android.R.string.cancel, null)
        if (managing) {
            builder.setNeutralButton(R.string.fav_dialog_remove) { _, _ ->
                submitted = true
                listener.onSelect(NONE, "", false, loaded?.existing == true)
            }
        }
        val dialog = builder.show()
        val save = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        dialog.setOnDismissListener {
            pending?.cancel()
            if (!submitted) onCancel.run()
        }

        fun render() {
            for ((slot, row) in rows) {
                bindRow(row, slot, active, selected)
            }
            val cloud = selected in colors.indices || selected == UNKNOWN_CLOUD
            val noteReady = loaded != null
            view.noteLayout.isVisible = cloud && noteReady
            view.noteStatus.isVisible = cloud && !noteReady
            save.isEnabled = selected == LOCAL || (selected in colors.indices && noteReady)
        }

        fun scrollToSelection() {
            val row = rows.entries.firstOrNull { it.key.id == selected }?.value ?: return
            view.slotScroll.post { view.slotScroll.scrollTo(0, row.root.top - view.slotScroll.height / 2) }
        }

        // A local or apparently new gallery can still have a server note.
        fun loadNote() {
            view.noteStatus.setText(R.string.fav_dialog_loading)
            view.noteStatus.isEnabled = false
            pending = fetchNote(context, info) { favorite ->
                view.root.post {
                    if (isActivityUnavailable(context) || !dialog.isShowing) return@post
                    pending = null
                    if (favorite == null) {
                        view.noteStatus.setText(R.string.fav_dialog_retry)
                        view.noteStatus.isEnabled = true
                    } else {
                        loaded = favorite
                        view.note.setText(favorite.note)
                        displayedNote = view.note.text.toString()
                        if (favorite.slot != null && (favorite.existing || current != LOCAL && current != NONE)) {
                            if (!selectionTouched) selected = favorite.slot
                            active = favorite.slot
                        }
                        render()
                        scrollToSelection()
                    }
                }
            }
        }
        for ((slot, row) in rows) {
            row.root.setOnClickListener {
                selectionTouched = true
                selected = slot.id
                render()
                if (selected in colors.indices && loaded == null && pending == null) loadNote()
            }
        }
        save.setOnClickListener {
            val edited = view.note.text.toString()
            val note = when {
                selected == LOCAL -> ""
                edited == displayedNote -> loaded?.note ?: return@setOnClickListener
                else -> EhEngine.normalizeFavoriteNote(edited)
            }
            submitted = true
            dialog.dismiss()
            listener.onSelect(selected, note, view.remember.isChecked, loaded?.existing == true)
        }
        render()
        scrollToSelection()

        view.noteStatus.setOnClickListener { loadNote() }
        if (current in colors.indices || current == UNKNOWN_CLOUD) loadNote()
    }

    private data class CloudFavorite(val slot: Int?, val note: String, val existing: Boolean)

    private fun fetchNote(context: Context, info: GalleryInfo, complete: (CloudFavorite?) -> Unit): Call {
        val url = EhUrl.getAddFavorites(info.gid, info.token)
        val request = EhRequestBuilder(url, url).build()
        val call = EhApplication.getOkHttpClient(context).newCall(request)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = complete(null)

            override fun onResponse(call: Call, response: Response) {
                val favorite = try {
                    response.use {
                        if (!it.isSuccessful) return@use null
                        val form = Jsoup.parse(it.body()?.string() ?: return@use null)
                        val note = EhEngine.parseFavoriteNoteField(form) ?: return@use null
                        val slot = form.selectFirst("input[name=favcat][checked]")?.attr("value")
                            ?.toIntOrNull()?.takeIf { id -> id in colors.indices }
                        val existing = note.isNotEmpty() || form.selectFirst("input[value=favdel]") != null
                        CloudFavorite(slot, note, existing)
                    }
                } catch (e: Exception) {
                    null
                }
                complete(favorite)
            }
        })
        return call
    }
}
