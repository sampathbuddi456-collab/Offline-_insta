package com.local.reelcache

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var webFragment: WebFragment
    private lateinit var cacheFragment: CacheFragment
    private lateinit var webContainer: FrameLayout
    private lateinit var cacheContainer: FrameLayout
    private lateinit var toggleLoginBtn: TextView
    private lateinit var dataLimitBtn: TextView

    private var showingLogin = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }

        webContainer = findViewById(R.id.web_container)
        cacheContainer = findViewById(R.id.cache_container)
        toggleLoginBtn = findViewById(R.id.btn_toggle_login)
        dataLimitBtn = findViewById(R.id.btn_data_limit)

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

        applyMode(showLogin = false)
        updateLimitLabel()
        DownloadForegroundService.start(this)

        toggleLoginBtn.setOnClickListener { applyMode(showLogin = !showingLogin) }
        dataLimitBtn.setOnClickListener { showLimitDialog() }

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

    private fun showLimitDialog() {
        val labels = arrayOf("50 MB / day", "100 MB / day", "200 MB / day", "500 MB / day", "Unlimited")
        val values = intArrayOf(50, 100, 200, 500, 0)
        AlertDialog.Builder(this)
            .setTitle("Daily Data Limit")
            .setItems(labels) { _, which ->
                ReelCacheManager.setDataLimitMB(this, values[which])
                updateLimitLabel()
            }
            .show()
    }

    private fun updateLimitLabel() {
        val lim = ReelCacheManager.getDataLimitMB(this)
        dataLimitBtn.text = if (lim > 0) "Limit: $lim MB" else "Limit: Unlimited"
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
            toggleLoginBtn.text = "Login / Session"
            toggleLoginBtn.setTextColor(Color.parseColor("#888888"))
        }
    }
}
