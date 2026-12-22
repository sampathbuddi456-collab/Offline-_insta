package com.local.reelcache

import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import java.io.File

class CacheFragment : Fragment() {

    private lateinit var viewPager: ViewPager2
    private lateinit var emptyText: TextView
    private val reels = mutableListOf<File>()
    private lateinit var adapter: ReelPagerAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val view = inflater.inflate(R.layout.fragment_cache, container, false)
        viewPager = view.findViewById(R.id.reels_viewpager)
        emptyText = view.findViewById(R.id.empty_state_text)

        context?.let { BackupManager.restoreIfNeeded(it) }

        adapter = ReelPagerAdapter(
            items = reels,
            onSave = { file ->
                val ctx = context ?: return@ReelPagerAdapter
                val ok = ReelCacheManager.saveToGallery(ctx, file)
                Toast.makeText(
                    ctx,
                    if (ok) "Saved to Gallery" else "Save failed",
                    Toast.LENGTH_SHORT
                ).show()
            },
            onRemove = { position, file ->
                val ctx = context ?: return@ReelPagerAdapter
                ReelCacheManager.deleteReel(ctx, file)
                if (position in reels.indices) {
                    reels.removeAt(position)
                    adapter.notifyItemRemoved(position)
                    adapter.notifyItemRangeChanged(position, reels.size)
                }
                updateEmptyState()
                Toast.makeText(ctx, "Reel removed", Toast.LENGTH_SHORT).show()
            }
        )
        viewPager.adapter = adapter

        ReelCacheManager.onBatchProgressListener = { _, newReelSaved ->
            if (newReelSaved && isAdded) {
                refreshReels()
            }
        }

        refreshReels()
        return view
    }

    override fun onResume() {
        super.onResume()
        refreshReels()
        context?.let { BackupManager.autoBackup(it) }
    }

    private fun refreshReels() {
        val ctx = context ?: return
        val fresh = ReelCacheManager.getCachedReels(ctx)
        if (fresh.size != reels.size || fresh.firstOrNull()?.name != reels.firstOrNull()?.name) {
            reels.clear()
            reels.addAll(fresh)
            adapter.notifyDataSetChanged()
        }
        updateEmptyState()
    }

    private fun updateEmptyState() {
        emptyText.visibility = if (reels.isEmpty()) View.VISIBLE else View.GONE
    }

    override fun onDestroyView() {
        ReelCacheManager.onBatchProgressListener = null
        super.onDestroyView()
    }
    private class ReelPagerAdapter(
        private val items: List<File>,
        private val onSave: (File) -> Unit,
        private val onRemove: (Int, File) -> Unit
    ) : RecyclerView.Adapter<ReelPagerAdapter.ReelViewHolder>() {

        inner class ReelViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val videoView: VideoView = itemView.findViewById(R.id.reel_video_view)
            val saveBtn: TextView = itemView.findViewById(R.id.btn_save_reel)
            val removeBtn: TextView = itemView.findViewById(R.id.btn_remove_reel)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ReelViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_reel, parent, false)
            return ReelViewHolder(v)
        }

        override fun onBindViewHolder(holder: ReelViewHolder, position: Int) {
            val file = items[position]
            holder.videoView.setVideoURI(Uri.fromFile(file))
            holder.videoView.setOnPreparedListener { mp ->
                mp.isLooping = true
                holder.videoView.start()
            }
            holder.videoView.setOnClickListener {
                if (holder.videoView.isPlaying) holder.videoView.pause() else holder.videoView.start()
            }
            holder.saveBtn.setOnClickListener { onSave(file) }
            holder.removeBtn.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    holder.videoView.stopPlayback()
                    onRemove(pos, items[pos])
                }
            }
        }

        override fun onViewRecycled(holder: ReelViewHolder) {
            holder.videoView.stopPlayback()
            super.onViewRecycled(holder)
        }

        override fun getItemCount(): Int = items.size
    }
}
