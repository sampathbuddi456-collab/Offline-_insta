package com.local.reelcache

import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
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

    private var player: ExoPlayer? = null
    private var reelFiles: List<File> = emptyList()
    private var currentPosition = -1

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val view = inflater.inflate(R.layout.fragment_cache, container, false)
        viewPager = view.findViewById(R.id.reels_viewpager)
        statsText = view.findViewById(R.id.cache_stats_text)
        emptyText = view.findViewById(R.id.empty_cache_text)

        view.findViewById<Button>(R.id.btn_refresh_cache).setOnClickListener {
            reloadAndPlay()
        }

        view.findViewById<Button>(R.id.btn_clear_cache).setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            pausePlayback()
            ReelCacheManager.clearAll(ctx)
            reloadAndPlay()
        }

        viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                super.onPageSelected(position)
                playAtPosition(position)
            }
        })

        return view
    }

    fun reloadAndPlay() {
        val ctx = context ?: return
        reelFiles = ReelCacheManager.getCachedReels(ctx)
        val sizeMb = String.format(Locale.US, "%.1f", ReelCacheManager.getTotalSizeMB(ctx))
        statsText.text = "${reelFiles.size} Reels • $sizeMb MB"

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
    }

    private fun playAtPosition(position: Int) {
        if (position < 0 || position >= reelFiles.size) return
        val ctx = context ?: return

        if (player == null) {
            player = ExoPlayer.Builder(ctx).build().apply {
                repeatMode = Player.REPEAT_MODE_ONE
            }
        }

        val recyclerView = viewPager.getChildAt(0) as? RecyclerView ?: return
        for (i in 0 until recyclerView.childCount) {
            val holder = recyclerView.getChildViewHolder(recyclerView.getChildAt(i)) as? ReelViewHolder
            holder?.playerView?.player = null
            holder?.pausedBadge?.visibility = View.GONE
        }

        val currentHolder = recyclerView.findViewHolderForAdapterPosition(position) as? ReelViewHolder
        if (currentHolder != null) {
            currentHolder.playerView.player = player
            if (currentPosition != position) {
                currentPosition = position
                player?.setMediaItem(MediaItem.fromUri(Uri.fromFile(reelFiles[position])))
                player?.prepare()
            }
            player?.playWhenReady = true
        }
    }

    fun pausePlayback() {
        player?.playWhenReady = false
    }

    private fun releasePlayer() {
        player?.release()
        player = null
        currentPosition = -1
    }

    override fun onPause() {
        super.onPause()
        pausePlayback()
    }

    override fun onDestroyView() {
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
            holder.infoText.text = "#${position + 1} • ${kb} KB • ${dateFormat.format(Date(file.lastModified()))}"
            holder.pausedBadge.visibility = View.GONE

            holder.itemView.setOnClickListener {
                val p = player ?: return@setOnClickListener
                if (p.isPlaying) {
                    p.pause()
                    holder.pausedBadge.visibility = View.VISIBLE
                } else {
                    p.play()
                    holder.pausedBadge.visibility = View.GONE
                }
            }
        }

        override fun getItemCount(): Int = files.size
    }

    class ReelViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val playerView: PlayerView = view.findViewById(R.id.player_view)
        val infoText: TextView = view.findViewById(R.id.reel_info_text)
        val pausedBadge: TextView = view.findViewById(R.id.paused_badge)
    }
}
