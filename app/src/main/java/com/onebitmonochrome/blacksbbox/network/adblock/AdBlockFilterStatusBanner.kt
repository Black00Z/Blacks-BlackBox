package com.onebitmonochrome.blacksbbox.network.adblock

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import androidx.appcompat.app.AppCompatActivity
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.onebitmonochrome.blacksbbox.R
import java.util.UUID

internal class AdBlockFilterStatusBanner(private val activity: AppCompatActivity) {
    private val handler = Handler(Looper.getMainLooper())
    private var container: LinearLayout? = null
    private var label: TextView? = null
    private var progressBar: ProgressBar? = null
    private var workObserver: Observer<List<WorkInfo>>? = null
    private var visible = false
    private val hideResult = Runnable { hide() }

    fun attach() {
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        ensureView(content)
        val observer = Observer<List<WorkInfo>> { workInfoList -> render(workInfoList.orEmpty()) }
        workObserver = observer
        WorkManager.getInstance(activity)
            .getWorkInfosByTagLiveData(AdBlockFilterUpdateScheduler.WORK_TAG)
            .observe(activity, observer)
    }

    fun detach() {
        workObserver?.let { observer ->
            WorkManager.getInstance(activity)
                .getWorkInfosByTagLiveData(AdBlockFilterUpdateScheduler.WORK_TAG)
                .removeObserver(observer)
        }
        workObserver = null
        handler.removeCallbacks(hideResult)
        container?.let { view -> (view.parent as? ViewGroup)?.removeView(view) }
        container = null
        label = null
        progressBar = null
        visible = false
    }

    private fun ensureView(content: FrameLayout) {
        if (container != null) return
        val context = activity
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val textView = TextView(context).apply {
            setTextColor(ContextCompat.getColor(context, R.color.on_surface))
            textSize = 12f
            setPadding(0, 0, 0, dp(7))
            isSingleLine = true
        }
        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.fab_tint))
            progressBackgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.surface_variant))
            progress = 0
        }
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(context, R.color.surface))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), ContextCompat.getColor(context, R.color.surface_variant))
            }
            elevation = dp(4).toFloat()
            visibility = View.GONE
            addView(textView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(bar, LinearLayout.LayoutParams(dp(176), dp(4)))
        }
        val layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START
        ).apply {
            setMargins(dp(16), 0, dp(16), dp(16))
        }
        content.addView(panel, layoutParams)
        container = panel
        label = textView
        progressBar = bar
    }

    private fun render(workInfos: List<WorkInfo>) {
        val running = workInfos
            .filter { it.state == WorkInfo.State.RUNNING && it.progress.keyValueMap.containsKey(AdBlockFilterUpdateScheduler.PROGRESS_PERCENT) }
            .maxByOrNull { it.progress.getInt(AdBlockFilterUpdateScheduler.PROGRESS_PERCENT, 0) }
        if (running != null) {
            val percent = running.progress.getInt(AdBlockFilterUpdateScheduler.PROGRESS_PERCENT, 0).coerceIn(0, 100)
            handler.removeCallbacks(hideResult)
            label?.text = activity.getString(R.string.ad_block_filter_loading, percent)
            progressBar?.progress = percent
            show()
            return
        }

        val recentResult = workInfos
            .filter { it.state == WorkInfo.State.SUCCEEDED || it.state == WorkInfo.State.FAILED }
            .maxByOrNull { it.outputData.getLong(AdBlockFilterUpdateScheduler.RESULT_FINISHED_AT, 0L) }
            ?: return hide()
        val resultId = recentResult.id
        val finishedAt = recentResult.outputData
            .getLong(AdBlockFilterUpdateScheduler.RESULT_FINISHED_AT, 0L)
        if (finishedAt <= 0L || System.currentTimeMillis() - finishedAt > RESULT_DISPLAY_WINDOW_MS ||
            resultId == lastDisplayedResultId
        ) return hide()

        lastDisplayedResultId = resultId
        val succeeded = recentResult.state == WorkInfo.State.SUCCEEDED &&
            recentResult.outputData.getBoolean(AdBlockFilterUpdateScheduler.RESULT_UPDATED, false)
        val failed = recentResult.state == WorkInfo.State.FAILED &&
            recentResult.outputData.getBoolean(AdBlockFilterUpdateScheduler.RESULT_FAILED, false)
        if (!succeeded && !failed) return hide()

        handler.removeCallbacks(hideResult)
        label?.setText(if (succeeded) R.string.ad_block_filter_done else R.string.ad_block_filter_failed)
        if (succeeded) progressBar?.progress = 100
        show()
        handler.postDelayed(hideResult, RESULT_DISPLAY_MS)
    }

    private fun show() {
        if (visible) return
        visible = true
        container?.visibility = View.VISIBLE
        container?.alpha = 0f
        container?.animate()?.alpha(1f)?.setDuration(150L)?.start()
    }

    private fun hide() {
        if (!visible) {
            container?.visibility = View.GONE
            return
        }
        visible = false
        container?.animate()?.cancel()
        container?.animate()?.alpha(0f)?.setDuration(150L)?.withEndAction {
            container?.visibility = View.GONE
        }?.start()
    }

    companion object {
        private const val RESULT_DISPLAY_MS = 1_100L
        private const val RESULT_DISPLAY_WINDOW_MS = 5_000L

        @Volatile
        private var lastDisplayedResultId: UUID? = null
    }
}
