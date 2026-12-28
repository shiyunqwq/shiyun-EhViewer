/*
 * Copyright 2022 Moedog
 *
 * This file is part of EhViewer
 */
package com.hippo.ehviewer.ui.fragment

import android.annotation.SuppressLint
import android.content.DialogInterface
import android.graphics.Paint
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.EditText
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.MenuProvider
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.hippo.easyrecyclerview.EasyRecyclerView
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhFilter
import com.hippo.ehviewer.dao.Filter
import com.hippo.view.ViewTransition
import com.hippo.yorozuya.ViewUtils
import java.util.Locale

class FilterFragment : BaseFragment() {
    private var mViewTransition: ViewTransition? = null
    private var mAdapter: FilterAdapter = FilterAdapter()
    private var mChipGroup: ChipGroup? = null
    private var mSearchEditText: TextInputEditText? = null
    private val mMenuProvider: MenuProvider = FilterMenuProvider()

    private var mSelectedMode: Int = MODE_ALL
    private var mSearchQuery: String = ""
    private val mCollapsedModes = HashSet<Int>()
    private val mDisplayItems = ArrayList<DisplayItem>()

    private sealed class DisplayItem {
        data class Header(
            val mode: Int,
            val title: String,
            val count: Int,
            val collapsed: Boolean,
        ) : DisplayItem()

        data class Entry(val filter: Filter) : DisplayItem()
    }

    inner class FilterMenuProvider : MenuProvider {
        override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
            menuInflater.inflate(R.menu.activity_filter, menu)
        }

        override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
            if (menuItem.itemId == R.id.action_tip) {
                showTipDialog()
                return true
            }
            return false
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View? {
        val view = inflater.inflate(R.layout.activity_filter, container, false)
        val recyclerView: RecyclerView =
            ViewUtils.`$$`(view, R.id.recycler_view) as EasyRecyclerView
        val tip = ViewUtils.`$$`(view, R.id.tip) as TextView
        mViewTransition = ViewTransition(recyclerView, tip)
        val fab = view.findViewById<FloatingActionButton>(R.id.fab)
        mChipGroup = view.findViewById(R.id.category_chip_group)
        mSearchEditText = view.findViewById(R.id.search_edit_text)

        val drawable = ContextCompat.getDrawable(requireActivity(), R.drawable.big_filter)
        drawable!!.setBounds(0, 0, drawable.intrinsicWidth, drawable.intrinsicHeight)
        tip.setCompoundDrawables(null, drawable, null, null)

        // Default-collapse all filter categories in "All" view so long lists are easy to scan
        mCollapsedModes.addAll(
            listOf(
                EhFilter.MODE_TAG,
                EhFilter.MODE_TITLE,
                EhFilter.MODE_UPLOADER,
                EhFilter.MODE_TAG_NAMESPACE,
                EhFilter.MODE_COMMENTER,
                EhFilter.MODE_COMMENT,
            ),
        )

        recyclerView.adapter = mAdapter
        recyclerView.clipToPadding = false
        recyclerView.clipChildren = false
        recyclerView.layoutManager = LinearLayoutManager(requireContext())
        val defaultItemAnimator = recyclerView.itemAnimator as DefaultItemAnimator?
        defaultItemAnimator?.supportsChangeAnimations = false

        mSearchEditText?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                mSearchQuery = s?.toString()?.trim().orEmpty()
                rebuildDisplayList(animation = false)
            }
        })

        setupCategoryChips()
        fab.setOnClickListener { showAddFilterDialog() }
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        rebuildDisplayList(animation = false)
        requireActivity().addMenuProvider(mMenuProvider)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        mViewTransition = null
        mChipGroup = null
        mSearchEditText = null
        requireActivity().removeMenuProvider(mMenuProvider)
    }

    private fun getCategorySpecs(): List<Pair<Int, String>> = listOf(
        MODE_ALL to getString(R.string.filter_category_all),
        EhFilter.MODE_TAG to getString(R.string.filter_tag),
        EhFilter.MODE_TITLE to getString(R.string.filter_title),
        EhFilter.MODE_UPLOADER to getString(R.string.filter_uploader),
        EhFilter.MODE_TAG_NAMESPACE to getString(R.string.filter_tag_namespace),
        EhFilter.MODE_COMMENTER to getString(R.string.filter_commenter),
        EhFilter.MODE_COMMENT to getString(R.string.filter_comment),
    )

    private fun getListForMode(mode: Int): List<Filter> = when (mode) {
        EhFilter.MODE_TITLE -> EhFilter.titleFilterList
        EhFilter.MODE_UPLOADER -> EhFilter.uploaderFilterList
        EhFilter.MODE_TAG -> EhFilter.tagFilterList
        EhFilter.MODE_TAG_NAMESPACE -> EhFilter.tagNamespaceFilterList
        EhFilter.MODE_COMMENTER -> EhFilter.commenterFilterList
        EhFilter.MODE_COMMENT -> EhFilter.commentFilterList
        else -> emptyList()
    }

    private fun getTotalCount(): Int =
        EhFilter.titleFilterList.size +
            EhFilter.uploaderFilterList.size +
            EhFilter.tagFilterList.size +
            EhFilter.tagNamespaceFilterList.size +
            EhFilter.commenterFilterList.size +
            EhFilter.commentFilterList.size

    private fun setupCategoryChips() {
        val group = mChipGroup ?: return
        group.removeAllViews()
        val ctx = requireContext()
        for ((mode, label) in getCategorySpecs()) {
            val chip = Chip(ctx).apply {
                id = View.generateViewId()
                tag = mode
                isCheckable = true
                isCheckedIconVisible = false
                isChecked = (mode == mSelectedMode)
                text = formatChipLabel(mode, label)
                setOnClickListener {
                    mSelectedMode = mode
                    rebuildDisplayList(animation = false)
                }
            }
            group.addView(chip)
        }
    }

    private fun refreshChipCounts() {
        val group = mChipGroup ?: return
        val specs = getCategorySpecs().associate { it.first to it.second }
        for (i in 0 until group.childCount) {
            val chip = group.getChildAt(i) as? Chip ?: continue
            val mode = chip.tag as? Int ?: continue
            val label = specs[mode] ?: continue
            chip.text = formatChipLabel(mode, label)
            chip.isChecked = (mode == mSelectedMode)
        }
    }

    private fun formatChipLabel(mode: Int, label: String): String {
        val count = if (mode == MODE_ALL) getTotalCount() else getListForMode(mode).size
        return if (count > 0) "$label ($count)" else label
    }

    private fun matchesQuery(filter: Filter, queryLower: String): Boolean {
        if (queryLower.isEmpty()) return true
        val raw = filter.text.orEmpty().lowercase(Locale.ROOT)
        if (raw.contains(queryLower)) return true
        if (Settings.showTagTranslations) {
            val translated = EhFilter.applyTranslation(filter).orEmpty().lowercase(Locale.ROOT)
            if (translated.contains(queryLower)) return true
        }
        return false
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun rebuildDisplayList(animation: Boolean) {
        mDisplayItems.clear()
        val q = mSearchQuery.lowercase(Locale.ROOT)
        val sections = listOf(
            EhFilter.MODE_TAG to getString(R.string.filter_tag),
            EhFilter.MODE_UPLOADER to getString(R.string.filter_uploader),
            EhFilter.MODE_TAG_NAMESPACE to getString(R.string.filter_tag_namespace),
            EhFilter.MODE_TITLE to getString(R.string.filter_title),
            EhFilter.MODE_COMMENTER to getString(R.string.filter_commenter),
            EhFilter.MODE_COMMENT to getString(R.string.filter_comment),
        )

        for ((mode, title) in sections) {
            if (mSelectedMode != MODE_ALL && mSelectedMode != mode) continue
            val source = getListForMode(mode)
            val filtered = if (q.isEmpty()) source else source.filter { matchesQuery(it, q) }
            if (filtered.isEmpty()) continue

            val isSingleCategory = mSelectedMode != MODE_ALL
            val collapsed = !isSingleCategory && q.isEmpty() && mCollapsedModes.contains(mode)
            mDisplayItems.add(DisplayItem.Header(mode, title, filtered.size, collapsed))
            if (!collapsed) {
                for (item in filtered) {
                    mDisplayItems.add(DisplayItem.Entry(item))
                }
            }
        }

        refreshChipCounts()
        mAdapter.notifyDataSetChanged()
        updateView(animation)
    }

    private fun updateView(animation: Boolean) {
        if (null == mViewTransition) {
            return
        }
        if (mDisplayItems.isEmpty()) {
            mViewTransition!!.showView(1, animation)
        } else {
            mViewTransition!!.showView(0, animation)
        }
    }

    private fun showTipDialog() {
        AlertDialog.Builder(requireActivity())
            .setTitle(R.string.filter)
            .setMessage(R.string.filter_tip)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showAddFilterDialog() {
        val dialog = AlertDialog.Builder(requireActivity())
            .setTitle(R.string.add_filter)
            .setView(R.layout.dialog_add_filter)
            .setPositiveButton(R.string.add, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        AddFilterDialogHelper(dialog)
    }

    private fun showDeleteFilterDialog(filter: Filter) {
        val message = getString(R.string.delete_filter, filter.text)
        AlertDialog.Builder(requireActivity())
            .setMessage(message)
            .setPositiveButton(R.string.delete) { _: DialogInterface?, which: Int ->
                if (DialogInterface.BUTTON_POSITIVE != which) {
                    return@setPositiveButton
                }
                EhFilter.deleteFilter(filter)
                rebuildDisplayList(animation = true)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun getFragmentTitle(): Int = R.string.filter

    private class FilterHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val checkbox: MaterialCheckBox? = itemView.findViewById(R.id.checkbox)
        val text: TextView? = itemView.findViewById(R.id.text)
        val headerToggle: TextView? = itemView.findViewById(R.id.header_toggle)
        val delete: ImageView? = itemView.findViewById(R.id.delete)
    }

    private inner class AddFilterDialogHelper(dialog: AlertDialog) : View.OnClickListener {
        private var mDialog: AlertDialog = dialog
        private var mSpinner: Spinner = ViewUtils.`$$`(dialog, R.id.spinner) as Spinner
        private var mInputLayout: TextInputLayout = ViewUtils.`$$`(dialog, R.id.text_input_layout) as TextInputLayout
        private var mEditText: EditText = mInputLayout.editText!!

        init {
            if (mSelectedMode in 0..5) {
                mSpinner.setSelection(mSelectedMode)
            }
            updateHelperText(mSpinner.selectedItemPosition)
            mSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    updateHelperText(position)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
            val button: View? = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            button?.setOnClickListener(this)
        }

        private fun updateHelperText(mode: Int) {
            mInputLayout.helperText = if (mode == EhFilter.MODE_TAG) {
                getString(R.string.filter_tag_conditional_hint)
            } else {
                null
            }
        }

        override fun onClick(v: View) {
            val text = mEditText.text.toString().trim { it <= ' ' }
            if (TextUtils.isEmpty(text)) {
                mInputLayout.error = getString(R.string.text_is_empty)
                return
            } else {
                mInputLayout.error = null
            }
            val mode = mSpinner.selectedItemPosition
            val filter = Filter()
            filter.mode = mode
            filter.text = text
            if (!EhFilter.addFilter(filter)) {
                mInputLayout.error = getString(R.string.label_text_exist)
                return
            } else {
                mInputLayout.error = null
            }
            mCollapsedModes.remove(mode)
            rebuildDisplayList(animation = true)
            mDialog.dismiss()
        }
    }

    private inner class FilterAdapter : RecyclerView.Adapter<FilterHolder>() {
        override fun getItemViewType(position: Int): Int = when (mDisplayItems[position]) {
            is DisplayItem.Header -> TYPE_HEADER
            is DisplayItem.Entry -> TYPE_ITEM
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FilterHolder {
            val layoutId: Int = when (viewType) {
                TYPE_ITEM -> R.layout.item_filter
                TYPE_HEADER -> R.layout.item_filter_header
                else -> R.layout.item_filter
            }
            return FilterHolder(layoutInflater.inflate(layoutId, parent, false))
        }

        override fun onBindViewHolder(holder: FilterHolder, position: Int) {
            when (val item = mDisplayItems[position]) {
                is DisplayItem.Header -> {
                    holder.text?.text = "${item.title} (${item.count})"
                    val canCollapse = mSelectedMode == MODE_ALL && mSearchQuery.isEmpty()
                    if (canCollapse) {
                        holder.headerToggle?.visibility = View.VISIBLE
                        holder.headerToggle?.text = if (item.collapsed) {
                            getString(R.string.filter_expand) + " ▸"
                        } else {
                            getString(R.string.filter_collapse) + " ▾"
                        }
                        holder.itemView.setOnClickListener {
                            if (mCollapsedModes.contains(item.mode)) {
                                mCollapsedModes.remove(item.mode)
                            } else {
                                mCollapsedModes.add(item.mode)
                            }
                            rebuildDisplayList(animation = false)
                        }
                    } else {
                        holder.headerToggle?.visibility = View.GONE
                        holder.itemView.setOnClickListener(null)
                    }
                }

                is DisplayItem.Entry -> {
                    val filter = item.filter
                    val enabled = filter.enable == true
                    holder.checkbox?.text = if (Settings.showTagTranslations) {
                        EhFilter.applyTranslation(filter)
                    } else {
                        filter.text
                    }
                    holder.checkbox?.isChecked = enabled
                    holder.checkbox?.alpha = if (enabled) 1.0f else 0.45f
                    holder.checkbox?.paintFlags = if (enabled) {
                        (holder.checkbox?.paintFlags ?: 0) and Paint.STRIKE_THRU_TEXT_FLAG.inv()
                    } else {
                        (holder.checkbox?.paintFlags ?: 0) or Paint.STRIKE_THRU_TEXT_FLAG
                    }
                    holder.itemView.setOnClickListener {
                        EhFilter.triggerFilter(filter)
                        notifyItemChanged(holder.bindingAdapterPosition)
                    }
                    holder.delete?.setOnClickListener { showDeleteFilterDialog(filter) }
                }
            }
        }

        override fun getItemCount(): Int = mDisplayItems.size
    }

    companion object {
        private const val MODE_ALL = -1
        private const val TYPE_ITEM = 0
        private const val TYPE_HEADER = 1
    }
}
