package com.local.reelcache

import android.graphics.Color
import android.os.Bundle
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var webFragment: WebFragment
    private lateinit var cacheFragment: CacheFragment
    private lateinit var webContainer: FrameLayout
    private lateinit var cacheContainer: FrameLayout
    private lateinit var toggleLoginBtn: TextView

    private var showingLogin = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webContainer = findViewById(R.id.web_container)
        cacheContainer = findViewById(R.id.cache_container)
        toggleLoginBtn = findViewById(R.id.btn_toggle_login)

        if (savedInstanceState == null) {
            webFragment = WebFragment()
            cacheFragment = CacheFragment()

            supportFragmentManager.beginTransaction()
                .add(R.id.web_container, webFragment, "web")
                .add(R.id.cache_container, cacheFragment, "reels")
                .commit()
        } else {
            webFragment = (supportFragmentManager.findFragmentByTag("web") as? WebFragment) ?: WebFragment()
            cacheFragment = (supportFragmentManager.findFragmentByTag("reels") as? CacheFragment) ?: CacheFragment()
        }

        // Start directly on the single-screen Reels view with WebView transparent behind it
        applyMode(showLogin = false)

        toggleLoginBtn.setOnClickListener {
            applyMode(showLogin = !showingLogin)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (showingLogin && webFragment.canGoBack()) {
                    webFragment.goBack()
                } else if (showingLogin) {
                    applyMode(showLogin = false)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun applyMode(showLogin: Boolean) {
        showingLogin = showLogin
        if (showLogin) {
            webContainer.alpha = 1f
            webContainer.bringToFront()
            webFragment.setBackgroundMode(false)
            toggleLoginBtn.text = "Back to Reels"
            toggleLoginBtn.setTextColor(Color.parseColor("#4EA8DE"))
        } else {
            webContainer.alpha = 0f
            cacheContainer.bringToFront()
            webFragment.setBackgroundMode(true)
            toggleLoginBtn.text = "Login / Check Instagram Session"
            toggleLoginBtn.setTextColor(Color.parseColor("#888888"))
        }
    }
}
