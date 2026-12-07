package com.local.reelcache

import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.bottomnavigation.BottomNavigationView

class MainActivity : AppCompatActivity() {

    private lateinit var webFragment: WebFragment
    private lateinit var cacheFragment: CacheFragment

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (savedInstanceState == null) {
            webFragment = WebFragment()
            cacheFragment = CacheFragment()

            supportFragmentManager.beginTransaction()
                .add(R.id.fragment_container, cacheFragment, "CACHE")
                .hide(cacheFragment)
                .add(R.id.fragment_container, webFragment, "WEB")
                .commit()
        } else {
            webFragment = supportFragmentManager.findFragmentByTag("WEB") as WebFragment
            cacheFragment = supportFragmentManager.findFragmentByTag("CACHE") as CacheFragment
        }

        val bottomNav = findViewById<BottomNavigationView>(R.id.bottom_navigation)
        bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_instagram -> {
                    cacheFragment.pausePlayback()
                    supportFragmentManager.beginTransaction()
                        .hide(cacheFragment)
                        .show(webFragment)
                        .commit()
                    true
                }
                R.id.nav_cache -> {
                    supportFragmentManager.beginTransaction()
                        .hide(webFragment)
                        .show(cacheFragment)
                        .commit()
                    cacheFragment.reloadAndPlay()
                    true
                }
                else -> false
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webFragment.isVisible && webFragment.canGoBack()) {
                    webFragment.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }
}
