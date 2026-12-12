package com.local.reelcache

import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CacheFragment : Fragment() {

    private lateinit var viewPager: ViewPager2
    private lateinit var statsText: TextView
    private lateinit var emptyText: TextView
    private lateinit var preloadTenButton: Button

    private var player: ExoPlayer? = null
    private var reelFiles: List<File> = emptyList()
    private var currentPosition = -1

    private var isMuted = false
    private var currentSpeed = 1.0f
    private var isUserScrubbing = false

    private val progressHandler = Handler(Looper.getMainLooper())
    private val progressRunnable = object : Runnable {
        override fun run() {
            updateActiveReelProgress()
            progressHandler.postDelayed(this, 200L)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val view = inflater.inflate(R.layout.fragment_cache, container, false)
        viewPager = view.findViewById(R.id.reels_viewpager)
        statsText = view.findViewById(R.id.cache_stats_text)
        emptyText = view.findViewById(R.id.empty_cache_text)
        preloadTenButton = view.findViewById(R.id.btn_preload_ten)

        updatePreloadButton(ReelCacheManager.getBatchRemaining())

        ReelCacheManager.onStoryStatusListener = { msg ->
            if (isAdded && context != null) {
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        }

        ReelCacheManager.onStoryTrayUsersListener = { users ->
            if (isAdded && context != null) {
                showUserPickerDialog(users)
            }
        }

        ReelCacheManager.onBatchProgressListener = { remaining, newItemSaved ->
            if (isAdded) {
                updatePreloadButton(remaining)
                if (newItemSaved) {
                    val ctx = context
                    if (ctx != null) {
                        val updatedCount = ReelCacheManager.getCachedReels(ctx).size
                        val sizeMb = String.format(Locale.US, "%.1f", ReelCacheManager.getTotalSizeMB(ctx))
                        statsText.text = "$updatedCount Items • $sizeMb MB"
                        if (reelFiles.isEmpty()) {
                            reloadAndPlay(showShuffleToast = false)
                        }
                    }
                    if (remaining == 0 && ReelCacheManager.getBatchRemaining() == 0) {
                        findWebFragment()?.stopAutoPreload()
                    }
                }
            }
        }

        view.findViewById<Button>(R.id.btn_stories).setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            val webFragment = findWebFragment()
            if (webFragment == null) {
                Toast.makeText(ctx, "Open Instagram tab first", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(ctx, "Loading Story Tray users...", Toast.LENGTH_SHORT).show()
                webFragment.loadStoryTrayUsers()
            }
        }

        preloadTenButton.setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            val webFragment = findWebFragment()
            if (ReelCacheManager.getBatchRemaining() > 0) {
                ReelCacheManager.stopBatchPreload()
                webFragment?.stopAutoPreload()
                Toast.makeText(ctx, "Stopped 10+ preloading", Toast.LENGTH_SHORT).show()
            } else if (webFragment != null) {
                ReelCacheManager.startBatchPreload(10)
                webFragment.startAutoPreload10()
                Toast.makeText(ctx, "Loading 10 unseen Reels into cache...", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(ctx, "Open Instagram tab first, then tap 10+", Toast.LENGTH_SHORT).show()
            }
        }

        view.findViewById<Button>(R.id.btn_shuffle_cache).setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            reloadAndPlay(showShuffleToast = true)
            if (reelFiles.isEmpty()) {
                Toast.makeText(ctx, "No cached items to shuffle", Toast.LENGTH_SHORT).show()
            }
        }

        view.findViewById<Button>(R.id.btn_refresh_cache).setOnClickListener {
            reloadAndPlay(showShuffleToast = false)
        }

        view.findViewById<Button>(R.id.btn_clear_cache).setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            pausePlayback()
            ReelCacheManager.clearAll(ctx)
            reloadAndPlay(showShuffleToast = false)
        }

        viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                super.onPageSelected(position)
                playAtPosition(position)
            }
        })

        return view
    }

    private fun showUserPickerDialog(users: List<ReelCacheManager.StoryUser>) {
        val ctx = context ?: return
        val webFragment = findWebFragment() ?: return

        if (users.isEmpty()) {
            showManualUsernameDialog()
            return
        }

        val labels = users.map { u ->
            val badge = if (u.hasUnseen) "● " else ""
            val namePart = if (u.fullName.isNotEmpty()) " (${u.fullName})" else ""
            "$badge@${u.username}$namePart"
        }.toTypedArray()

        AlertDialog.Builder(ctx)
            .setTitle("Select User to Fetch Stories (${users.size})")
            .setItems(labels) { _, which ->
                val selected = users[which]
                webFragment.fetchStoriesAnonymously(selected.username, selected.userId)
            }
            .setNeutralButton("Enter @username...") { _, _ ->
                showManualUsernameDialog()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showManualUsernameDialog() {
        val ctx = context ?: return
        val webFragment = findWebFragment() ?: return

        val input = EditText(ctx).apply {
            hint = "Enter @username"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setPadding(48, 32, 48, 32)
        }

        AlertDialog.Builder(ctx)
            .setTitle("Fetch User Stories")
            .setMessage("Enter any public or followed username to download their active stories without getting seen:")
            .setView(input)
            .setPositiveButton("Fetch Stories") { _, _ ->
                val user = input.text.toString().trim()
                if (user.isNotEmpty()) {
                    webFragment.fetchStoriesAnonymously(user, "")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun findWebFragment(): WebFragment? {
        return parentFragmentManager.fragments.filterIsInstance<WebFragment>().firstOrNull()
            ?: activity?.supportFragmentManager?.fragments?.filterIsInstance<WebFragment>()?.firstOrNull()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            pausePlayback()
        } else {
            reloadAndPlay(showShuffleToast = false)
        }
    }

    private fun updatePreloadButton(remaining: Int) {
        if (!::preloadTenButton.isInitialized) return
        if (remaining > 0) {
            preloadTenButton.text = "10+ ($remaining)"
            preloadTenButton.setTextColor(Color.parseColor("#FFD166"))
        } else {
            preloadTenButton.text = "10+"
            preloadTenButton.setTextColor(Color.parseColor("#52B788"))
        }
    }

    private fun setKeepScreenOn(keepOn: Boolean) {
        if (::viewPager.isInitialized) {
            viewPager.keepScreenOn = keepOn
        }
        val window = activity?.window ?: return
        if (keepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    fun reloadAndPlay(showShuffleToast: Boolean = false) {
        val ctx = context ?: return
        updatePreloadButton(ReelCacheManager.getBatchRemaining())
        val fetched = ReelCacheManager.getCachedReels(ctx)
        reelFiles = if (showShuffleToast && fetched.size > 1) fetched.shuffled() else fetched

        val sizeMb = String.format(Locale.US, "%.1f", ReelCacheManager.getTotalSizeMB(ctx))
        statsText.text = "${reelFiles.size} Items • $sizeMb MB"

        if (reelFiles.isEmpty()) {
            emptyText.visibility = View.VISIBLE
            viewPager.adapter = null
            releasePlayer()
            return
        }

        emptyText.visibility = View.GONE
        currentPosition = -1
        viewPager.adapter = ReelsAdapter(reelFiles)
        viewPager.post {
            if (isVisible && reelFiles.isNotEmpty()) {
                playAtPosition(0)
            }
        }

        if (showShuffleToast) {
            Toast.makeText(ctx, "Shuffled ${reelFiles.size} items", Toast.LENGTH_SHORT).show()
        }
    }

    private fun playAtPosition(position: Int) {
        if (position < 0 || position >= reelFiles.size) return
        val ctx = context ?: return
        val file = reelFiles[position]

        val recyclerView = viewPager.getChildAt(0) as? RecyclerView ?: return
        for (i in 0 until recyclerView.childCount) {
            val holder = recyclerView.getChildViewHolder(recyclerView.getChildAt(i)) as? ReelViewHolder
            holder?.playerView?.player = null
            holder?.pausedBadge?.visibility = View.GONE
        }

        val currentHolder = recyclerView.findViewHolderForAdapterPosition(position) as? ReelViewHolder ?: return

        if (file.name.endsWith(".jpg")) {
            pausePlayback()
            currentPosition = position
            currentHolder.playerView.visibility = View.INVISIBLE
            currentHolder.storyImageView.visibility = View.VISIBLE
            val bmp = BitmapFactory.decodeFile(file.absolutePath)
            currentHolder.storyImageView.setImageBitmap(bmp)
            setKeepScreenOn(true)
            return
        }

        currentHolder.storyImageView.visibility = View.GONE
        currentHolder.playerView.visibility = View.VISIBLE

        if (player == null) {
            player = ExoPlayer.Builder(ctx).build().apply {
                repeatMode = Player.REPEAT_MODE_ONE
                addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        setKeepScreenOn(isPlaying)
                    }
                })
            }
        }

        currentHolder.playerView.player = player
        if (currentPosition != position) {
            currentPosition = position
            player?.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            player?.prepare()
        }
        player?.volume = if (isMuted) 0f else 1f
        player?.setPlaybackSpeed(currentSpeed)
        player?.playWhenReady = true
        setKeepScreenOn(true)
        startProgressUpdater()
    }

    private fun startProgressUpdater() {
        progressHandler.removeCallbacks(progressRunnable)
        progressHandler.post(progressRunnable)
    }

    private fun stopProgressUpdater() {
        progressHandler.removeCallbacks(progressRunnable)
    }

    private fun updateActiveReelProgress() {
        val p = player ?: return
        if (currentPosition < 0 || currentPosition >= reelFiles.size || isUserScrubbing) return
        if (reelFiles[currentPosition].name.endsWith(".jpg")) return

        val recyclerView = viewPager.getChildAt(0) as? RecyclerView ?: return
        val holder = recyclerView.findViewHolderForAdapterPosition(currentPosition) as? ReelViewHolder ?: return

        val durationMs = p.duration.takeIf { it > 0L } ?: 0L
        val posMs = p.currentPosition.coerceAtLeast(0L)

        if (durationMs > 0L) {
            val permille = ((posMs * 1000L) / durationMs).toInt().coerceIn(0, 1000)
            holder.seekBar.progress = permille
        } else {
            holder.seekBar.progress = 0
        }
        holder.timeText.text = "${formatDuration(posMs)} / ${formatDuration(durationMs)}"
    }

    private fun formatDuration(ms: Long): String {
        val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%d:%02d", minutes, seconds)
    }

    private fun showTransientBadge(holder: ReelViewHolder, label: String, keepVisible: Boolean = false) {
        holder.pausedBadge.text = label
        holder.pausedBadge.visibility = View.VISIBLE
        if (!keepVisible) {
            holder.pausedBadge.removeCallbacks(null)
            holder.pausedBadge.postDelayed({
                if (player?.isPlaying == true) {
                    holder.pausedBadge.visibility = View.GONE
                }
            }, 650L)
        }
    }

    fun pausePlayback() {
        player?.playWhenReady = false
        setKeepScreenOn(false)
        stopProgressUpdater()
    }

    private fun releasePlayer() {
        stopProgressUpdater()
        setKeepScreenOn(false)
        player?.release()
        player = null
        currentPosition = -1
    }

    override fun onPause() {
        super.onPause()
        pausePlayback()
    }

    override fun onDestroyView() {
        ReelCacheManager.onBatchProgressListener = null
        ReelCacheManager.onStoryStatusListener = null
        ReelCacheManager.onStoryTrayUsersListener = null
        releasePlayer()
        super.onDestroyView()
    }

    inner class ReelsAdapter(private val files: List<File>) : RecyclerView.Adapter<ReelViewHolder>() {

        private val dateFormat = SimpleDateFormat("MMM dd, hh:mm a", Locale.US)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ReelViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_reel, parent, false)
            return ReelViewHolder(v)
        }

        override fun onBindViewHolder(holder: ReelViewHolder, position: Int) {
            val file = files[position]
            val kb = file.length() / 1024
            val isStory = file.name.startsWith("story_")
            val isImage = file.name.endsWith(".jpg")

            val tag = if (isStory) {
                val parts = file.nameWithoutExtension.split("_")
                val user = parts.getOrNull(1) ?: "story"
                "STORY @$user • "
            } else {
                ""
            }

            holder.infoText.text = "$tag#${position + 1} • ${kb} KB • ${dateFormat.format(Date(file.lastModified()))}"
            holder.pausedBadge.visibility = View.GONE

            if (isImage) {
                holder.storyImageView.visibility = View.VISIBLE
                holder.playerView.visibility = View.INVISIBLE
                holder.storyImageView.setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
                holder.timeText.text = "PHOTO STORY"
                holder.seekBar.visibility = View.INVISIBLE
                holder.muteButton.visibility = View.GONE
                holder.speedButton.visibility = View.GONE
            } else {
                holder.storyImageView.visibility = View.GONE
                holder.playerView.visibility = View.VISIBLE
                holder.timeText.text = "0:00 / 0:00"
                holder.seekBar.visibility = View.VISIBLE
                holder.seekBar.progress = 0
                holder.muteButton.visibility = View.VISIBLE
                holder.speedButton.visibility = View.VISIBLE
            }

            holder.muteButton.text = if (isMuted) "🔇" else "🔊"
            holder.speedButton.text = formatSpeedLabel(currentSpeed)

            holder.saveButton.setOnClickListener {
                val ctx = holder.itemView.context
                val ok = ReelCacheManager.saveToGallery(ctx, file)
                val msg = if (ok) "Saved to Gallery (OfflineInsta)" else "Failed to save to Gallery"
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            }

            holder.muteButton.setOnClickListener {
                isMuted = !isMuted
                player?.volume = if (isMuted) 0f else 1f
                holder.muteButton.text = if (isMuted) "🔇" else "🔊"
                showTransientBadge(holder, if (isMuted) "MUTED" else "UNMUTED")
            }

            holder.speedButton.setOnClickListener {
                currentSpeed = when (currentSpeed) {
                    1.0f -> 1.5f
                    1.5f -> 2.0f
                    else -> 1.0f
                }
                player?.setPlaybackSpeed(currentSpeed)
                val label = formatSpeedLabel(currentSpeed)
                holder.speedButton.text = label
                showTransientBadge(holder, "SPEED $label")
            }

            holder.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val dur = player?.duration?.takeIf { it > 0L } ?: 0L
                        val previewMs = (dur * progress) / 1000L
                        holder.timeText.text = "${formatDuration(previewMs)} / ${formatDuration(dur)}"
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    isUserScrubbing = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    val p = player
                    val sb = seekBar
                    if (p != null && sb != null && p.duration > 0L) {
                        val targetMs = (p.duration * sb.progress) / 1000L
                        p.seekTo(targetMs)
                    }
                    isUserScrubbing = false
                }
            })

            holder.itemView.setOnClickListener {
                if (isImage) return@setOnClickListener
                val p = player ?: return@setOnClickListener
                if (p.isPlaying) {
                    p.pause()
                    showTransientBadge(holder, "PAUSED", keepVisible = true)
                    setKeepScreenOn(false)
                } else {
                    p.play()
                    holder.pausedBadge.visibility = View.GONE
                    setKeepScreenOn(true)
                }
            }
        }

        private fun formatSpeedLabel(speed: Float): String {
            return when (speed) {
                1.5f -> "1.5x"
                2.0f -> "2x"
                else -> "1x"
            }
        }

        override fun getItemCount(): Int = files.size
    }

    class ReelViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val playerView: PlayerView = view.findViewById(R.id.player_view)
        val storyImageView: ImageView = view.findViewById(R.id.story_image_view)
        val infoText: TextView = view.findViewById(R.id.reel_info_text)
        val timeText: TextView = view.findViewById(R.id.reel_time_text)
        val seekBar: SeekBar = view.findViewById(R.id.reel_seekbar)
        val saveButton: TextView = view.findViewById(R.id.btn_reel_save)
        val muteButton: TextView = view.findViewById(R.id.btn_reel_mute)
        val speedButton: TextView = view.findViewById(R.id.btn_reel_speed)
        val pausedBadge: TextView = view.findViewById(R.id.paused_badge)
    }
}
