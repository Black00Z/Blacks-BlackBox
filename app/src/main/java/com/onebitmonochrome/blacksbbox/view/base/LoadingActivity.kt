package com.onebitmonochrome.blacksbbox.view.base

import android.util.Log
import android.view.KeyEvent
import com.roger.catloadinglibrary.CatLoadingView
import com.onebitmonochrome.blacksbbox.R


abstract class LoadingActivity : BaseActivity() {

    private var loadingRequested = false
    private var loadingUpdatePosted = false
    private var loadingShowPending = false
    private var loadingDismissPending = false

    companion object {
        private const val TAG = "LoadingActivity"
        private const val LOADING_DIALOG_TAG = "blackbox_loading"
    }

    override fun onPostResume() {
        super.onPostResume()
        updateLoadingDialog()
    }

    fun showLoading() {
        loadingRequested = true
        updateLoadingDialog()
    }

    fun hideLoading() {
        loadingRequested = false
        updateLoadingDialog()
    }

    private fun updateLoadingDialog() {
        if (loadingUpdatePosted || isFinishing || isDestroyed) return

        loadingUpdatePosted = true
        window.decorView.post {
            loadingUpdatePosted = false
            if (isFinishing || isDestroyed) return@post

            val fragmentManager = supportFragmentManager
            val currentDialog = fragmentManager.findFragmentByTag(LOADING_DIALOG_TAG) as? CatLoadingView

            if (!loadingRequested) {
                if (currentDialog?.isAdded == true && !loadingDismissPending) {
                    loadingDismissPending = true
                    currentDialog.dismissAllowingStateLoss()
                    window.decorView.post {
                        loadingDismissPending = false
                        updateLoadingDialog()
                    }
                }
                return@post
            }

            if (fragmentManager.isStateSaved) return@post
            if (loadingDismissPending) return@post
            if (currentDialog?.isAdded == true) {
                preventBackDismiss(currentDialog)
                return@post
            }
            if (loadingShowPending) return@post

            val dialog = CatLoadingView().apply {
                setBackgroundColor(R.color.primary)
                setClickCancelAble(false)
            }
            loadingShowPending = true
            try {
                dialog.show(fragmentManager, LOADING_DIALOG_TAG)
            } catch (error: IllegalStateException) {
                loadingShowPending = false
                Log.w(TAG, "Could not show loading dialog", error)
                return@post
            }

            // DialogFragment.show() commits asynchronously. Wait for that transaction before
            // touching the dialog or reconciling a hide request that arrived in the meantime.
            window.decorView.post {
                loadingShowPending = false
                val addedDialog =
                    fragmentManager.findFragmentByTag(LOADING_DIALOG_TAG) as? CatLoadingView
                if (addedDialog?.isAdded == true) preventBackDismiss(addedDialog)
                updateLoadingDialog()
            }
        }
    }

    private fun preventBackDismiss(dialog: CatLoadingView) {
        dialog.dialog?.setOnKeyListener { _, keyCode, _ ->
            keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE
        }
    }
}
