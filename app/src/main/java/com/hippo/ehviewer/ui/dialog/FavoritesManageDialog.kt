package com.hippo.ehviewer.ui.dialog

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.DialogInterface
import android.graphics.Rect
import android.text.InputFilter
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.hippo.android.resource.AttrResources
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.databinding.DialogFavoritesManageBinding
import java.util.Collections

object FavoritesManageDialog {

    private data class SlotEntry(
        val slotId: Int,
        val cloudName: String,
        val count: Int,
        var alias: String
    ) {
        val displayName: String
            get() = alias.trim().ifEmpty { cloudName }

        val isCustomized: Boolean
            get() = alias.trim().isNotEmpty() && alias.trim() != cloudName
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
    fun show(context: Context, onSaved: Runnable) {
        if (isActivityUnavailable(context)) {
            return
        }
        val builder = AlertDialog.Builder(context)
        val dialogContext = builder.context
        val inflater = LayoutInflater.from(dialogContext)
        val binding = DialogFavoritesManageBinding.inflate(inflater)

        val cloudNames = Settings.getFavCat()
        val aliases = Settings.getFavCatAliases()
        val counts = Settings.getFavCount()
        val initialOrder = Settings.getFavSlotOrder()
        var pendingDefaultSlot = Settings.getDefaultFavSlot()

        val entries = MutableList(10) { idx ->
            val slotId = initialOrder[idx]
            val cloudName = cloudNames.getOrNull(slotId)?.takeIf { it.isNotBlank() } ?: "Favorites $slotId"
            SlotEntry(
                slotId = slotId,
                cloudName = cloudName,
                count = counts.getOrNull(slotId) ?: 0,
                alias = aliases.getOrNull(slotId)?.trim().orEmpty()
            )
        }

        // Constrain dialog list height so bottom buttons remain visible on compact screens.
        val maxListHeight = (dialogContext.resources.displayMetrics.heightPixels * 0.48f).toInt()
        binding.slotList.layoutManager = LinearLayoutManager(dialogContext)
        (binding.slotList.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.slotList.layoutParams = binding.slotList.layoutParams.apply {
            height = maxListHeight
        }

        fun renderDefaultSlot() {
            val remembered = pendingDefaultSlot in FavoriteSlotDialog.LOCAL..9
            val dotSize = (10 * dialogContext.resources.displayMetrics.density).toInt()
            val strokeColor = AttrResources.getAttrColor(dialogContext, android.R.attr.textColorSecondary)
            when {
                pendingDefaultSlot == FavoriteSlotDialog.LOCAL -> {
                    binding.defaultSlotDot.isVisible = true
                    binding.defaultSlotDot.background = FavoriteSlotDialog.createColorDot(
                        android.graphics.Color.GRAY,
                        strokeColor,
                        dotSize
                    )
                    binding.defaultSlotValue.setText(R.string.local_favorites)
                }
                pendingDefaultSlot in 0..9 -> {
                    val entry = entries.firstOrNull { it.slotId == pendingDefaultSlot }
                    binding.defaultSlotDot.isVisible = true
                    binding.defaultSlotDot.background = FavoriteSlotDialog.createColorDot(
                        FavoriteSlotDialog.colorForSlot(pendingDefaultSlot),
                        strokeColor,
                        dotSize
                    )
                    binding.defaultSlotValue.text = entry?.displayName ?: "Favorites $pendingDefaultSlot"
                }
                else -> {
                    binding.defaultSlotDot.isVisible = false
                    binding.defaultSlotValue.setText(R.string.fav_manage_default_slot_none)
                }
            }
            binding.defaultSlotAction.setText(
                if (remembered) R.string.fav_manage_default_slot_clear else R.string.fav_manage_default_slot_choose
            )
        }

        fun showDefaultSlotPicker() {
            if (isActivityUnavailable(context)) return
            val items = arrayOfNulls<String>(12)
            val slotIds = IntArray(12)
            items[0] = context.getString(R.string.fav_manage_default_slot_none)
            slotIds[0] = Settings.INVALID_DEFAULT_FAV_SLOT
            items[1] = context.getString(R.string.local_favorites)
            slotIds[1] = FavoriteSlotDialog.LOCAL
            for (i in entries.indices) {
                items[i + 2] = entries[i].displayName
                slotIds[i + 2] = entries[i].slotId
            }
            val checkedIndex = slotIds.indexOf(pendingDefaultSlot).takeIf { it >= 0 } ?: 0
            AlertDialog.Builder(context)
                .setTitle(R.string.default_favorites_collection)
                .setSingleChoiceItems(items, checkedIndex) { d, which ->
                    if (which in slotIds.indices) {
                        pendingDefaultSlot = slotIds[which]
                        renderDefaultSlot()
                    }
                    d.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        binding.defaultSlotRow.setOnClickListener { showDefaultSlotPicker() }
        binding.defaultSlotAction.setOnClickListener {
            if (pendingDefaultSlot in FavoriteSlotDialog.LOCAL..9) {
                pendingDefaultSlot = Settings.INVALID_DEFAULT_FAV_SLOT
                renderDefaultSlot()
            } else {
                showDefaultSlotPicker()
            }
        }
        renderDefaultSlot()

        var itemTouchHelper: ItemTouchHelper? = null
        lateinit var adapter: ManageAdapter

        fun showRenameDialog(position: Int) {
            if (position !in entries.indices || isActivityUnavailable(context)) return
            val entry = entries[position]
            val renameBuilder = AlertDialog.Builder(context)
            val inputContext = renameBuilder.context
            val density = inputContext.resources.displayMetrics.density
            val padH = (20 * density).toInt()
            val padV = (8 * density).toInt()

            val editText = EditText(inputContext).apply {
                isSingleLine = true
                hint = context.getString(R.string.fav_manage_slots_rename_hint, entry.cloudName)
                filters = arrayOf(InputFilter.LengthFilter(Settings.MAX_FAV_ALIAS_LENGTH))
                setText(entry.alias.ifEmpty { entry.cloudName })
                selectAll()
            }
            val container = FrameLayout(inputContext).apply {
                setPadding(padH, padV, padH, 0)
                addView(
                    editText,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }

            renameBuilder
                .setTitle(R.string.fav_manage_slots_rename)
                .setView(container)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val raw = editText.text?.toString()?.trim().orEmpty()
                    entry.alias = if (raw.isEmpty() || raw == entry.cloudName) "" else raw
                    val idx = entries.indexOf(entry)
                    if (idx >= 0) adapter.notifyItemChanged(idx)
                    renderDefaultSlot()
                    binding.slotList.post {
                        binding.slotList.requestLayout()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(R.string.fav_manage_slots_reset) { _, _ ->
                    entry.alias = ""
                    val idx = entries.indexOf(entry)
                    if (idx >= 0) adapter.notifyItemChanged(idx)
                    renderDefaultSlot()
                    binding.slotList.post {
                        binding.slotList.requestLayout()
                    }
                }
                .show()
        }

        adapter = ManageAdapter(
            inflater = inflater,
            entries = entries,
            onStartDrag = { holder -> itemTouchHelper?.startDrag(holder) },
            onRename = { pos -> showRenameDialog(pos) }
        )
        binding.slotList.adapter = adapter
        binding.slotList.addItemDecoration(object : RecyclerView.ItemDecoration() {
            private val divider = (dialogContext.resources.displayMetrics.density * 1f).toInt()
            override fun getItemOffsets(
                outRect: Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State
            ) {
                outRect.bottom = divider
            }
        })

        itemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = true

            override fun isItemViewSwipeEnabled(): Boolean = false

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION || from == to) {
                    return false
                }
                if (from < to) {
                    for (i in from until to) {
                        Collections.swap(entries, i, i + 1)
                    }
                } else {
                    for (i in from downTo to + 1) {
                        Collections.swap(entries, i, i - 1)
                    }
                }
                adapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                // Swipe disabled
            }

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    viewHolder?.itemView?.alpha = 0.85f
                    viewHolder?.itemView?.elevation = 8f
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.alpha = 1f
                viewHolder.itemView.elevation = 0f
            }
        })
        itemTouchHelper.attachToRecyclerView(binding.slotList)

        val dialog = builder
            .setTitle(R.string.fav_manage_slots_title)
            .setView(binding.root)
            .setPositiveButton(R.string.page_menu_save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.fav_manage_slots_reset, null)
            .show()

        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val newOrder = IntArray(10) { idx -> entries[idx].slotId }
            val newAliases = Array(10) { "" }
            for (entry in entries) {
                val trimmed = entry.alias.trim()
                newAliases[entry.slotId] = if (trimmed == entry.cloudName) "" else trimmed
            }
            Settings.putFavSlotOrder(newOrder)
            Settings.putFavCatAliases(newAliases)
            Settings.putDefaultFavSlot(pendingDefaultSlot)
            dialog.dismiss()
            Toast.makeText(context, R.string.fav_manage_slots_saved, Toast.LENGTH_SHORT).show()
            onSaved.run()
        }

        dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
            entries.sortBy { it.slotId }
            for (entry in entries) {
                entry.alias = ""
            }
            pendingDefaultSlot = Settings.INVALID_DEFAULT_FAV_SLOT
            renderDefaultSlot()
            adapter.notifyDataSetChanged()
            binding.slotList.scrollToPosition(0)
        }
    }

    private class ManageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val dragHandle: ImageView = itemView.findViewById(R.id.drag_handle)
        val dot: View = itemView.findViewById(R.id.dot)
        val name: TextView = itemView.findViewById(R.id.name)
        val subtitle: TextView = itemView.findViewById(R.id.subtitle)
        val count: TextView = itemView.findViewById(R.id.count)
        val editBtn: ImageButton = itemView.findViewById(R.id.edit_btn)
    }

    private class ManageAdapter(
        private val inflater: LayoutInflater,
        private val entries: List<SlotEntry>,
        private val onStartDrag: (RecyclerView.ViewHolder) -> Unit,
        private val onRename: (Int) -> Unit
    ) : RecyclerView.Adapter<ManageViewHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ManageViewHolder {
            return ManageViewHolder(inflater.inflate(R.layout.item_favorite_manage_row, parent, false))
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: ManageViewHolder, position: Int) {
            val ctx = holder.itemView.context
            val entry = entries[position]
            val dotSize = (12 * ctx.resources.displayMetrics.density).toInt()
            val strokeColor = AttrResources.getAttrColor(ctx, android.R.attr.textColorSecondary)

            holder.dot.background = FavoriteSlotDialog.createColorDot(
                FavoriteSlotDialog.colorForSlot(entry.slotId),
                strokeColor,
                dotSize
            )
            holder.name.text = entry.displayName
            holder.subtitle.text = if (entry.isCustomized) {
                ctx.getString(R.string.fav_manage_slots_slot_customized, entry.slotId, entry.cloudName)
            } else {
                ctx.getString(R.string.fav_manage_slots_slot_label, entry.slotId)
            }
            holder.count.text = entry.count.toString()

            holder.dragHandle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    onStartDrag(holder)
                }
                false
            }
            val clickRename = View.OnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onRename(pos)
                }
            }
            holder.itemView.setOnClickListener(clickRename)
            holder.editBtn.setOnClickListener(clickRename)
        }

        override fun getItemCount(): Int = entries.size
    }
}
