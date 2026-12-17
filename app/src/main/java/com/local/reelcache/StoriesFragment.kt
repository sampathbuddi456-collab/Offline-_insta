package com.local.reelcache

import android.graphics.BitmapFactory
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

class StoriesFragment : Fragment() {

    private lateinit var viewPager: ViewPager2
    private lateinit var statsText: TextView
    private lateinit var emptyText: TextView

    private var player: ExoPlayer? = null
    private var storyFiles: List<File> = emptyList()
    private var currentPosition = -1
    private var isMuted = false
    private var isUserScrubbing = false

    private val progressHandler = Handler(Looper.getMainLooper())
    private val progressRunnable = object : Runnable {
        override fun run() {
            updateProgress()
            progressHandler.postDelayed(this, 200L)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val view = inflater.inflate(R.layout.fragment_stories, container, false)
        viewPager = view.findViewById(R.id.stories_viewpager)
        statsText = view.findViewById(R.id.stories_stats_text)
        emptyText = view.findViewById(R.id.empty_stories_text)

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

        ReelCacheManager.onStorySavedListener = {
            if (isAdded && isVisible) {
                reloadStories()
            }
        }

        view.findViewById<Button>(R.id.btn_story_users).setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            val webFragment = findWebFragment()
            if (webFragment == null) {
                Toast.makeText(ctx, "Open Instagram tab first", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(ctx, "Loading Story Tray users...", Toast.LENGTH_SHORT).show()
                webFragment.loadStoryTrayUsers()
            }
        }

        view.findViewById<Button>(R.id.btn_story_refresh).setOnClickListener {
            reloadStories()
        }

        view.findViewById<Button>(R.id.btn_story_clear).setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            pausePlayback()
            ReelCacheManager.clearStories(ctx)
            reloadStories()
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
            .setTitle("Select User (${users.size} in Tray)")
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
            .setMessage("Enter any public or followed username to download their stories anonymously:")
            .setView(input)
            .setPositiveButton("Fetch") { _, _ ->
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
            reloadStories()
        }
    }

    fun reloadStories() {
        val ctx = context ?: return
        storyFiles = ReelCacheManager.getCachedStories(ctx)
        val sizeMb = String.format(Locale.US, "%.1f", storyFiles.sumOf { it.length() } / (1024.0 * 1024.0))
        statsText.text = "${storyFiles.size} Stories • $sizeMb MB"

        if (storyFiles.isEmpty()) {
            emptyText.visibility = View.VISIBLE
            viewPager.adapter = null
            releasePlayer()
            return
        }

        emptyText.visibility = View.GONE
        currentPosition = -1
        viewPager.adapter = StoriesAdapter(storyFiles)
        viewPager.post {
            if (isVisible && storyFiles.isNotEmpty()) {
                playAtPosition(0)
            }
        }
    }

    private fun playAtPosition(position: Int) {
        if (position < 0 || position >= storyFiles.size) return
        val ctx = context ?: return
        val file = storyFiles[position]

        val recyclerView = viewPager.getChildAt(0) as? RecyclerView ?: return
        for (i in 0 until recyclerView.childCount) {
            val holder = recyclerView.getChildViewHolder(recyclerView.getChildAt(i)) as? StoryViewHolder
            holder?.playerView?.player = null
            holder?.pausedBadge?.visibility = View.GONE
        }

        val holder = recyclerView.findViewHolderForAdapterPosition(position) as? StoryViewHolder ?: return

        if (file.name.endsWith(".jpg")) {
            pausePlayback()
            currentPosition = position
            holder.playerView.visibility = View.INVISIBLE
            holder.imageView.visibility = View.VISIBLE
            holder.imageView.setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
            setKeepScreenOn(true)
            return
        }

        holder.imageView.visibility = View.GONE
        holder.playerView.visibility = View.VISIBLE

        if (player == null) {
            player = ExoPlayer.Builder(ctx).build().apply {
                repeatMode = Player.REPEAT_MODE_ONE
            }
        }

        holder.playerView.player = player
        if (currentPosition != position) {
            currentPosition = position
            player?.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            player?.prepare()
        }
        player?.volume = if (isMuted) 0f else 1f
        player?.playWhenReady = true
        setKeepScreenOn(true)
        progressHandler.removeCallbacks(progressRunnable)
        progressHandler.post(progressRunnable)
    }
        private fun updateProgress() {
        val p = player ?: return
        if (currentPosition < 0 || currentPosition >= storyFiles.size || isUserScrubbing) return
        if (storyFiles[currentPosition].name.endsWith(".jpg")) return
        val recyclerView = viewPager.getChildAt(0) as? RecyclerView ?: return
        val holder = recyclerView.findViewHolderForAdapterPosition(currentPosition) as? StoryViewHolder ?: return

        val dur = p.duration.takeIf { it > 0L } ?: 0L
        val pos = p.currentPosition.coerceAtLeast(0L)
        holder.seekBar.progress = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
        holder.timeText.text = String.format(Locale.US, "%d:%02d / %d:%02d", (pos / 1000L) / 60L, (pos / 1000L) % 60L, (dur / 1000L) / 60L, (dur / 1000L) % 60L)
    }

    private fun setKeepScreenOn(keepOn: Boolean) {
        if (::viewPager.isInitialized) viewPager.keepScreenOn = keepOn
        val window = activity?.window ?: return
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun pausePlayback() {
        player?.playWhenReady = false
        setKeepScreenOn(false)
        progressHandler.removeCallbacks(progressRunnable)
    }

    private fun releasePlayer() {
        pausePlayback()
        player?.release()
        player = null
        currentPosition = -1
    }

    override fun onPause() {
        super.onPause()
        pausePlayback()
    }

    override fun onDestroyView() {
        ReelCacheManager.onStoryStatusListener = null
        ReelCacheManager.onStoryTrayUsersListener = null
        ReelCacheManager.onStorySavedListener = null
        releasePlayer()
        super.onDestroyView()
    }

    inner class StoriesAdapter(private val files: List<File>) : RecyclerView.Adapter<StoryViewHolder>() {
        private val dateFormat = SimpleDateFormat("MMM dd, hh:mm a", Locale.US)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): StoryViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_reel, parent, false)
            return StoryViewHolder(v)
        }

        override fun onBindViewHolder(holder: StoryViewHolder, position: Int) {
            val file = files[position]
            val user = file.nameWithoutExtension
                .removePrefix("story_")
                .substringBeforeLast("_")
                .ifEmpty { "story" }

            val isImage = file.name.endsWith(".jpg")

            holder.infoText.text = "@$user • ${position + 1}/${files.size} • ${dateFormat.format(Date(file.lastModified()))}"
            holder.speedButton.visibility = View.GONE
            holder.pausedBadge.visibility = View.GONE

            if (isImage) {
                holder.imageView.visibility = View.VISIBLE
                holder.playerView.visibility = View.INVISIBLE
                holder.imageView.setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
                holder.timeText.text = "PHOTO"
                holder.seekBar.visibility = View.INVISIBLE
                holder.muteButton.visibility = View.GONE
            } else {
                holder.imageView.visibility = View.GONE
                holder.playerView.visibility = View.VISIBLE
                holder.timeText.text = "0:00 / 0:00"
                holder.seekBar.visibility = View.VISIBLE
                holder.muteButton.visibility = View.VISIBLE
                holder.muteButton.text = if (isMuted) "🔇" else "🔊"
            }

            holder.saveButton.setOnClickListener {
                val ok = ReelCacheManager.saveToGallery(holder.itemView.context, file)
                Toast.makeText(holder.itemView.context, if (ok) "Saved to Gallery" else "Save failed", Toast.LENGTH_SHORT).show()
            }

            holder.muteButton.setOnClickListener {
                isMuted = !isMuted
                player?.volume = if (isMuted) 0f else 1f
                holder.muteButton.text = if (isMuted) "🔇" else "🔊"
            }

            holder.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(sb: SeekBar?) { isUserScrubbing = true }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val p = player
                    if (p != null && sb != null && p.duration > 0L) p.seekTo((p.duration * sb.progress) / 1000L)
                    isUserScrubbing = false
                }
            })

            holder.itemView.setOnClickListener {
                if (isImage) return@setOnClickListener
                val p = player ?: return@setOnClickListener
                if (p.isPlaying) {
                    p.pause()
                    holder.pausedBadge.text = "PAUSED"
                    holder.pausedBadge.visibility = View.VISIBLE
                    setKeepScreenOn(false)
                } else {
                    p.play()
                    holder.pausedBadge.visibility = View.GONE
                    setKeepScreenOn(true)
                }
            }
        }

        override fun getItemCount(): Int = files.size
    }

    class StoryViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val playerView: PlayerView = view.findViewById(R.id.player_view)
        val imageView: ImageView = view.findViewById(R.id.story_image_view)
        val infoText: TextView = view.findViewById(R.id.reel_info_text)
        val timeText: TextView = view.findViewById(R.id.reel_time_text)
        val seekBar: SeekBar = view.findViewById(R.id.reel_seekbar)
        val saveButton: TextView = view.findViewById(R.id.btn_reel_save)
        val muteButton: TextView = view.findViewById(R.id.btn_reel_mute)
        val speedButton: TextView = view.findViewById(R.id.btn_reel_speed)
        val pausedBadge: TextView = view.findViewById(R.id.paused_badge)
    }
}
