package com.supernova.launcher.ui

import androidx.annotation.StringRes
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.tabs.TabLayout
import com.supernova.launcher.R

internal enum class SearchAppActivityTab(@StringRes val title: Int) {
    FREQUENT(R.string.search_app_tab_frequent),
    RECENT(R.string.search_app_tab_recent),
    NEW_AND_UPDATED(R.string.search_app_tab_new_and_updated)
}

internal class SearchAppTabsHolder(
    private val tabs: TabLayout,
    onSelect: (SearchAppActivityTab) -> Unit
) : RecyclerView.ViewHolder(tabs) {
    private var selected = SearchAppActivityTab.RECENT

    init {
        SearchAppActivityTab.entries.forEach { tabs.addTab(tabs.newTab().setText(it.title), false) }
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                val next = SearchAppActivityTab.entries[tab.position]
                if (next == selected) return
                selected = next
                onSelect(next)
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
    }

    fun bind(tab: SearchAppActivityTab, textColor: Int, accentColor: Int) {
        selected = tab
        tabs.setTabTextColors(textColor, textColor)
        tabs.setSelectedTabIndicatorColor(accentColor)
        tabs.getTabAt(tab.ordinal)?.select()
    }
}
