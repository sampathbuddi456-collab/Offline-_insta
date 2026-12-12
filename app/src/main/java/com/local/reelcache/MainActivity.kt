package com.local.reelcache

import android.graphics.Color
import android.os.Bundle
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment

class MainActivity : AppCompatActivity() {

    private lateinit var webFragment: WebFragment
    private lateinit var cacheFragment: CacheFragment
    private lateinit var storiesFragment: StoriesFragment

    private lateinit var tabInstagram: TextView
    private lateinit var tabReels: TextView
    private lateinit var tabStories: TextView

    private var activeTabIndex = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tabInstagram = findViewById(R.id.tab_instagram)
        tabReels = findViewById(R.id.tab_reels)
        tabStories = findViewById(R.id.tab_stories)

        if (savedInstanceState == null) {
            webFragment = WebFragment()
            cacheFragment = CacheFragment()
            storiesFragment = StoriesFragment()

            supportFragmentManager.beginTransaction()
                .add(R.id.fragment_container, storiesFragment, "stories")
                .hide(storiesFragment)
                .add(R.id.fragment_container, cacheFragment, "reels")
                .hide(cacheFragment)
                .add(R.id.fragment_container, webFragment, "web")
                .commit()
        } else {
            webFragment = (supportFragmentManager.findFragmentByTag("web") as? WebFragment) ?: WebFragment()
            cacheFragment = (supportFragmentManager.findFragmentByTag("reels") as? CacheFragment) ?: CacheFragment()
            storiesFragment = (supportFragmentManager.findFragmentByTag("stories") as? StoriesFragment) ?: StoriesFragment()
        }

        tabInstagram.setOnClickListener { switchToTab(0) }
        tabReels.setOnClickListener { switchToTab(1) }
        tabStories.setOnClickListener { switchToTab(2) }
        updateTabStyles(0)
                onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (activeTabIndex == 0 && webFragment.canGoBack()) {
                    webFragment.goBack()
                } else if (activeTabIndex != 0) {
                    switchToTab(0)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun switchToTab(index: Int) {
        if (activeTabIndex == index) return
        activeTabIndex = index

        val target: Fragment = when (index) {
            1 -> cacheFragment
            2 -> storiesFragment
            else -> webFragment
        }

        val tx = supportFragmentManager.beginTransaction()
        if (target != webFragment) tx.hide(webFragment)
        if (target != cacheFragment) tx.hide(cacheFragment)
        if (target != storiesFragment) tx.hide(storiesFragment)
        tx.show(target).commit()

        updateTabStyles(index)
    }

    private fun updateTabStyles(selected: Int) {
        tabInstagram.setTextColor(if (selected == 0) Color.parseColor("#FFFFFF") else Color.parseColor("#777777"))
        tabReels.setTextColor(if (selected == 1) Color.parseColor("#4EA8DE") else Color.parseColor("#777777"))
        tabStories.setTextColor(if (selected == 2) Color.parseColor("#FF9F1C") else Color.parseColor("#777777"))
    }
}
