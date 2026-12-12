package com.supernova.launcher.ui

import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.tabs.TabLayout

internal class SearchAppTabsHolder(
    private val tabs: TabLayout,
    onSelect: (AppActivityCategory) -> Unit
) : RecyclerView.ViewHolder(tabs) {
    private var selected = AppActivityCategory.RECENT

    init {
        AppActivityCategory.entries.forEach { tabs.addTab(tabs.newTab().setText(it.title), false) }
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                val next = AppActivityCategory.entries[tab.position]
                if (next == selected) return
                selected = next
                onSelect(next)
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
    }

    fun bind(tab: AppActivityCategory, textColor: Int, accentColor: Int) {
        selected = tab
        tabs.setTabTextColors(textColor, textColor)
        tabs.setSelectedTabIndicatorColor(accentColor)
        tabs.getTabAt(tab.ordinal)?.select()
    }
}
