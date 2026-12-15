package com.onebitmonochrome.blacksbbox.view.base

import com.onebitmonochrome.blacksbbox.network.adblock.AdBlockFilterStatusBanner
import com.onebitmonochrome.blacksbbox.network.adblock.AdBlockFilterUpdateScheduler
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar


open class BaseActivity : AppCompatActivity() {

    private var adBlockFilterStatusBanner: AdBlockFilterStatusBanner? = null

    override fun onResume() {
        super.onResume()
        AdBlockFilterUpdateScheduler.onAppForegrounded(this)
        adBlockFilterStatusBanner = AdBlockFilterStatusBanner(this).also { it.attach() }
    }

    override fun onPause() {
        adBlockFilterStatusBanner?.detach()
        adBlockFilterStatusBanner = null
        super.onPause()
    }

    protected fun initToolbar(toolbar: Toolbar,title:Int, showBack: Boolean = false, onBack: (() -> Unit)? = null) {
        setSupportActionBar(toolbar)
        toolbar.setTitle(title)
        if (showBack) {
            supportActionBar?.let {
                it.setDisplayHomeAsUpEnabled(true)
                toolbar.setNavigationOnClickListener {
                    if (onBack != null) {
                        onBack()
                    }
                    finish()
                }
            }
        }
    }

    protected fun currentUserID():Int{
        return intent.getIntExtra("userID", 0)
    }
}
