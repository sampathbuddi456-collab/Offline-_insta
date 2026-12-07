package com.local.reelcache

import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton

class MainActivity : AppCompatActivity() {

    private lateinit var webFragment: WebFragment
    private lateinit var cacheFragment: CacheFragment
    private lateinit var toggleButton: ExtendedFloatingActionButton
    private var showingCache = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        toggleButton = findViewById(R.id.btn_toggle_mode)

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
            showingCache = cacheFragment.isVisible
            updateToggleAppearance()
        }

        toggleButton.setOnClickListener {
            if (showingCache) {
                switchToInstagram()
            } else {
                switchToCache()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    showingCache -> switchToInstagram()
                    webFragment.isVisible && webFragment.canGoBack() -> webFragment.goBack()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun switchToCache() {
        showingCache = true
        supportFragmentManager.beginTransaction()
            .hide(webFragment)
            .show(cacheFragment)
            .commit()
        cacheFragment.reloadAndPlay()
        updateToggleAppearance()
    }

    private fun switchToInstagram() {
        showingCache = false
        cacheFragment.pausePlayback()
        supportFragmentManager.beginTransaction()
            .hide(cacheFragment)
            .show(webFragment)
            .commit()
        updateToggleAppearance()
    }

    private fun updateToggleAppearance() {
        if (showingCache) {
            toggleButton.text = "Instagram"
            toggleButton.icon = ContextCompat.getDrawable(this, android.R.drawable.ic_menu_compass)
        } else {
            toggleButton.text = "Cache"
            toggleButton.icon = ContextCompat.getDrawable(this, android.R.drawable.ic_media_play)
        }
    }
}
