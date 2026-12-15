package com.onebitmonochrome.blackboxgallery

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.onebitmonochrome.blackboxgallery.databinding.ItemMediaBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GalleryMediaAdapter(
    private val onClicked: (GalleryMediaItem) -> Unit
) : RecyclerView.Adapter<GalleryMediaAdapter.MediaViewHolder>() {

    private val items = mutableListOf<GalleryMediaItem>()
    private var thumbnailScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun submit(newItems: List<GalleryMediaItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MediaViewHolder {
        return MediaViewHolder(
            ItemMediaBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        )
    }

    override fun onBindViewHolder(holder: MediaViewHolder, position: Int) {
        holder.bind(items[position], onClicked, thumbnailScope)
    }

    override fun getItemCount(): Int = items.size

    override fun onViewRecycled(holder: MediaViewHolder) {
        holder.clearThumbnail()
        super.onViewRecycled(holder)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        thumbnailScope.cancel()
        thumbnailScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        super.onDetachedFromRecyclerView(recyclerView)
    }

    class MediaViewHolder(
        private val binding: ItemMediaBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        private var thumbnailJob: Job? = null
        private var bindToken = 0

        fun bind(item: GalleryMediaItem, onClicked: (GalleryMediaItem) -> Unit, scope: CoroutineScope) {
            thumbnailJob?.cancel()
            val token = ++bindToken
            binding.fileNameView.text = item.displayName
            binding.videoBadge.visibility = if (item.isVideo) android.view.View.VISIBLE else android.view.View.GONE
            if (item.isVideo) {
                binding.thumbnailView.setImageResource(R.drawable.ic_video_placeholder)
            } else {
                binding.thumbnailView.setImageDrawable(null)
            }
            thumbnailJob = scope.launch {
                val bitmap = try {
                    if (item.isVideo) null else withContext(Dispatchers.IO) { loadBitmap(item) }
                } catch (_: Exception) {
                    null
                }
                if (token == bindToken && bitmap != null) {
                    binding.thumbnailView.setImageBitmap(bitmap)
                }
            }
            binding.root.setOnClickListener { onClicked(item) }
        }

        fun clearThumbnail() {
            bindToken++
            thumbnailJob?.cancel()
            thumbnailJob = null
            binding.thumbnailView.setImageDrawable(null)
        }

        private fun loadBitmap(item: GalleryMediaItem): Bitmap? {
            val resolver = binding.root.context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(item.uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            } ?: return null
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null
            }
            val options = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, 320, 320)
            }
            return resolver.openInputStream(item.uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, options)
            }
        }

        private fun calculateInSampleSize(width: Int, height: Int, reqWidth: Int, reqHeight: Int): Int {
            var sampleSize = 1
            var currentWidth = width
            var currentHeight = height
            while (currentWidth / 2 >= reqWidth && currentHeight / 2 >= reqHeight) {
                currentWidth /= 2
                currentHeight /= 2
                sampleSize *= 2
            }
            return sampleSize.coerceAtLeast(1)
        }
    }
}
