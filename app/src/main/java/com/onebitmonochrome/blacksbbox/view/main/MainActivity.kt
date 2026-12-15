package com.onebitmonochrome.blacksbbox.view.main

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.animation.LinearInterpolator
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.viewpager2.widget.ViewPager2
import com.afollestad.materialdialogs.MaterialDialog
import com.afollestad.materialdialogs.input.input
import top.niunaijun.blackbox.BlackBoxCore
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.app.AppFreezeManager
import com.onebitmonochrome.blacksbbox.app.AppManager
import com.onebitmonochrome.blacksbbox.databinding.ActivityMainBinding
import com.onebitmonochrome.blacksbbox.util.inflate
import com.onebitmonochrome.blacksbbox.util.toast
import com.onebitmonochrome.blacksbbox.view.apps.AppsFragment
import com.onebitmonochrome.blacksbbox.view.base.LoadingActivity
import com.onebitmonochrome.blacksbbox.view.fake.FakeManagerActivity
import com.onebitmonochrome.blacksbbox.view.gallery.BlackBoxGalleryActivity
import com.onebitmonochrome.blacksbbox.view.list.ListActivity
import com.onebitmonochrome.blacksbbox.view.spoof.DeviceSpoofingActivity
import com.onebitmonochrome.blacksbbox.view.setting.SettingActivity

class MainActivity : LoadingActivity() {

    private val viewBinding: ActivityMainBinding by inflate()

    private lateinit var mViewPagerAdapter: ViewPagerAdapter

    private val fragmentList = mutableListOf<AppsFragment>()

    private var currentUser = 0
    private var pendingAddAppUserId: Int? = null
    private var freezeFabDragX = 0f
    private var freezeFabDragY = 0f
    private var freezeFabHideY = 0f
    private var freezeFabHideAnimator: ValueAnimator? = null
    private var freezeHoldAnimator: ValueAnimator? = null
    private var freezeHoldRing: FreezeHoldRingDrawable? = null
    private var freezeTouchDown = false
    private var freezeDragUnlocked = false
    private var freezeMovedBeforeUnlock = false
    private var freezeDownRawX = 0f
    private var freezeDownRawY = 0f
    private var freezeDownDragX = 0f
    private var freezeDownDragY = 0f

    companion object {
        private const val TAG = "MainActivity"
        private const val STATE_CURRENT_USER_ID = "currentUserId"
        private const val STATE_PENDING_ADD_APP_USER_ID = "pendingAddAppUserId"
        private const val STORAGE_PERMISSION_REQUEST_CODE = 1001
        private const val VPN_PERMISSION_REQUEST_CODE = 1002
        private const val FREEZE_DRAG_HOLD_MS = 900L
        private const val FLOAT_BUTTON_ANIMATION_MS = 200L
        private const val FREEZE_POSITION_MARGIN_DP = 8f
        private const val FREEZE_POSITION_X_RATIO = "freezeFabPositionXRatio"
        private const val FREEZE_POSITION_Y_RATIO = "freezeFabPositionYRatio"

        fun start(context: Context) {
            val intent = Intent(context, MainActivity::class.java)
            context.startActivity(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        try {
            super.onCreate(savedInstanceState)
            val restoredUserId = savedInstanceState
                    ?.takeIf { it.containsKey(STATE_CURRENT_USER_ID) }
                    ?.getInt(STATE_CURRENT_USER_ID)
            pendingAddAppUserId = savedInstanceState
                    ?.takeIf { it.containsKey(STATE_PENDING_ADD_APP_USER_ID) }
                    ?.getInt(STATE_PENDING_ADD_APP_USER_ID)

            try {
                BlackBoxCore.get().onBeforeMainActivityOnCreate(this)
            } catch (e: Exception) {
                Log.e(TAG, "Error in onBeforeMainActivityOnCreate: ${e.message}")
            }

            setContentView(viewBinding.root)
            initToolbar(viewBinding.toolbarLayout.toolbar, R.string.app_name)
            initViewPager(restoredUserId)
            initFreezeFab()
            initToolbarSubTitle()

            
            checkStoragePermission()

            
            checkVpnPermission()

            try {
                BlackBoxCore.get().onAfterMainActivityOnCreate(this)
            } catch (e: Exception) {
                Log.e(TAG, "Error in onAfterMainActivityOnCreate: ${e.message}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Critical error in onCreate: ${e.message}")
            
            showErrorDialog("Failed to initialize app: ${e.message}")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val selectedUserId = getPageUserId(viewBinding.viewPager.currentItem) ?: currentUser
        outState.putInt(STATE_CURRENT_USER_ID, selectedUserId)
        pendingAddAppUserId?.let { userId ->
            outState.putInt(STATE_PENDING_ADD_APP_USER_ID, userId)
        }
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        if (savedInstanceState.containsKey(STATE_CURRENT_USER_ID)) {
            val restoredUserId = savedInstanceState.getInt(STATE_CURRENT_USER_ID)
            viewBinding.viewPager.post {
                if (!isFinishing && !isDestroyed) {
                    val restoredPage = fragmentList.indexOfFirst { page ->
                        page.arguments?.getInt("userID", page.userID) == restoredUserId
                    }
                    if (restoredPage >= 0) {
                        currentUser = restoredUserId
                        viewBinding.viewPager.setCurrentItem(restoredPage, false)
                        updateUserRemark(currentUser)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        try {
            updateFreezeFabState()
        } catch (e: Exception) {
            Log.e(TAG, "Error refreshing freeze FAB state: ${e.message}")
        }
    }

    private fun checkStoragePermission() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                
                if (!android.os.Environment.isExternalStorageManager()) {
                    Log.w(TAG, "MANAGE_EXTERNAL_STORAGE permission not granted")
                    showStoragePermissionDialog()
                }
            } else {
                
                if (androidx.core.content.ContextCompat.checkSelfPermission(
                                this,
                                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                        ) != android.content.pm.PackageManager.PERMISSION_GRANTED ||
                                androidx.core.content.ContextCompat.checkSelfPermission(
                                        this,
                                        android.Manifest.permission.READ_EXTERNAL_STORAGE
                                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    Log.w(
                            TAG,
                            "Storage permissions not granted on Android ${android.os.Build.VERSION.SDK_INT}"
                    )
                    requestLegacyStoragePermission()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking storage permission: ${e.message}")
        }
    }

    private fun requestLegacyStoragePermission() {
        try {
            androidx.core.app.ActivityCompat.requestPermissions(
                    this,
                    arrayOf(
                            android.Manifest.permission.READ_EXTERNAL_STORAGE,
                            android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ),
                    STORAGE_PERMISSION_REQUEST_CODE
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error requesting storage permission: ${e.message}")
        }
    }

    override fun onRequestPermissionsResult(
            requestCode: Int,
            permissions: Array<out String>,
            grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == STORAGE_PERMISSION_REQUEST_CODE) {
            if (grantResults.isNotEmpty() &&
                            grantResults.all {
                                it == android.content.pm.PackageManager.PERMISSION_GRANTED
                            }
            ) {
                Log.d(TAG, "Storage permissions granted")
            } else {
                Log.w(TAG, "Storage permissions denied")
            }
        }
    }

    private fun showStoragePermissionDialog() {
        try {
            MaterialDialog(this).show {
                title(text = "Storage Permission Required")
                message(
                        text =
                                "This app needs 'All Files Access' permission to properly run sandboxed apps. Without this permission, some apps may not work correctly.\n\nPlease grant permission in the next screen."
                )
                positiveButton(text = "Grant Permission") { openAllFilesAccessSettings() }
                negativeButton(text = "Later") { Log.w(TAG, "User postponed storage permission") }
                cancelable(false)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error showing storage permission dialog: ${e.message}")
        }
    }

    private fun openAllFilesAccessSettings() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val intent =
                        Intent(
                                android.provider.Settings
                                        .ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
                        )
                intent.data = Uri.parse("package:$packageName")
                storagePermissionResult.launch(intent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error opening storage settings: ${e.message}")
            
            try {
                val intent =
                        Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                storagePermissionResult.launch(intent)
            } catch (e2: Exception) {
                Log.e(TAG, "Error opening fallback storage settings: ${e2.message}")
            }
        }
    }

    private val storagePermissionResult =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                try {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        if (android.os.Environment.isExternalStorageManager()) {
                            Log.d(TAG, "Storage permission granted!")
                        } else {
                            Log.w(TAG, "Storage permission still not granted")
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error handling storage permission result: ${e.message}")
                }
            }

    
    private fun checkVpnPermission() {
        try {
            val vpnEnabled = try {
                AppManager.mBlackBoxLoader.useVpnNetwork()
            } catch (e: Exception) {
                Log.e(TAG, "Error reading VPN setting: ${e.message}")
                false
            }

            if (android.os.Build.VERSION.SDK_INT >= 34) {
                if (vpnEnabled) {
                    Log.w(TAG, "VPN setting enabled on SDK>=34; forcing disable (unsupported)")
                    try {
                        AppManager.mBlackBoxLoader.invalidUseVpnNetwork(false)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error disabling VPN setting: ${e.message}")
                    }
                }
                return
            }

            if (!vpnEnabled) {
                Log.d(TAG, "VPN setting disabled; skipping VPN permission")
                return
            }

            val vpnIntent = VpnService.prepare(this)
            if (vpnIntent != null) {
                // Per UX requirement: only prompt for VPN permission when user explicitly
                // enables the toggle in Settings. If permission is missing at startup,
                // disable the toggle and let the user re-enable it to trigger the prompt.
                Log.w(TAG, "VPN setting enabled but permission missing; disabling setting")
                try {
                    AppManager.mBlackBoxLoader.invalidUseVpnNetwork(false)
                } catch (e: Exception) {
                    Log.e(TAG, "Error disabling VPN setting: ${e.message}")
                }
            } else {
                
                Log.d(TAG, "VPN permission already granted")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking VPN permission: ${e.message}")
        }
    }

    private val vpnPermissionResult =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                try {
                    if (result.resultCode == RESULT_OK) {
                        Log.d(TAG, "VPN permission granted!")
                        
                    } else {
                        Log.w(TAG, "VPN permission denied by user")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error handling VPN permission result: ${e.message}")
                }
            }

    private fun showErrorDialog(message: String) {
        try {
            MaterialDialog(this).show {
                title(text = "Error")
                message(text = message)
                positiveButton(text = "OK") { finish() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error showing error dialog: ${e.message}")
            finish()
        }
    }

    private fun initToolbarSubTitle() {
        try {
            updateUserRemark(currentUser)
            
            viewBinding.toolbarLayout.toolbar.getChildAt(1)?.setOnClickListener {
                try {
                    MaterialDialog(this).show {
                        title(res = R.string.userRemark)
                        input(
                                hintRes = R.string.userRemark,
                                prefill = viewBinding.toolbarLayout.toolbar.subtitle
                        ) { _, input ->
                            try {
                                AppManager.mRemarkSharedPreferences.edit {
                                    putString("Remark$currentUser", input.toString())
                                    viewBinding.toolbarLayout.toolbar.subtitle = input
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "Error saving user remark: ${e.message}")
                            }
                        }
                        positiveButton(res = R.string.done)
                        negativeButton(res = R.string.cancel)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error showing remark dialog: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in initToolbarSubTitle: ${e.message}")
        }
    }

    private fun getPageUserId(position: Int): Int? {
        val fragment = fragmentList.getOrNull(position) ?: return null
        return fragment.arguments?.getInt("userID", fragment.userID) ?: fragment.userID
    }

    private fun initViewPager(restoredUserId: Int?) {
        try {
            val userList = BlackBoxCore.get().users
            userList.forEach { fragmentList.add(AppsFragment.newInstance(it.id)) }

            fragmentList.add(AppsFragment.newInstance(userList.size))
            val defaultUserId = userList.firstOrNull()?.id
                    ?: getPageUserId(0)
                    ?: 0
            val selectedUserId = restoredUserId
                    ?.takeIf { savedId -> fragmentList.indices.any { getPageUserId(it) == savedId } }
                    ?: defaultUserId
            val selectedPage = fragmentList.indices.indexOfFirst {
                getPageUserId(it) == selectedUserId
            }
                    .takeIf { it >= 0 }
                    ?: 0
            currentUser = getPageUserId(selectedPage) ?: defaultUserId

            mViewPagerAdapter = ViewPagerAdapter(this)
            mViewPagerAdapter.replaceData(fragmentList)
            viewBinding.viewPager.adapter = mViewPagerAdapter
            viewBinding.viewPager.offscreenPageLimit = 1
            viewBinding.viewPager.setPageTransformer { page, position ->
                val absPos = kotlin.math.abs(position)
                val scale = 0.94f + ((1f - absPos.coerceAtMost(1f)) * 0.06f)
                page.scaleX = scale
                page.scaleY = scale
                page.alpha = 0.75f + ((1f - absPos.coerceAtMost(1f)) * 0.25f)
                page.translationX = -position * 22f
            }
            viewBinding.dotsIndicator.setViewPager2(viewBinding.viewPager)
            viewBinding.viewPager.registerOnPageChangeCallback(
                    object : ViewPager2.OnPageChangeCallback() {
                        override fun onPageSelected(position: Int) {
                            try {
                                super.onPageSelected(position)
                                currentUser = getPageUserId(position) ?: currentUser
                                updateUserRemark(currentUser)
                                showFloatButton(true)
                            } catch (e: Exception) {
                                Log.e(TAG, "Error in onPageSelected: ${e.message}")
                            }
                        }
                    }
            )
            viewBinding.viewPager.setCurrentItem(selectedPage, false)
        } catch (e: Exception) {
            Log.e(TAG, "Error in initViewPager: ${e.message}")
        }
    }

    fun showAddAppOptions(userId: Int) {
        AlertDialog.Builder(this)
                .setTitle(R.string.add_app)
                .setItems(
                        arrayOf(
                                getString(R.string.installed_apps),
                                getString(R.string.app_packages),
                                getString(R.string.restore_from_package)
                        )
                ) { _, choice ->
                    when (choice) {
                        0 -> {
                            val intent = Intent(this, ListActivity::class.java)
                            intent.putExtra("userID", userId)
                            pendingAddAppUserId = userId
                            apkPathResult.launch(intent)
                        }
                        1 -> {
                            pendingAddAppUserId = userId
                            appPackageResult.launch("*/*")
                        }
                        2 -> {
                            // ViewPager2 may restore a Fragment instance that differs from the
                            // instances originally supplied in fragmentList. Resolve the attached
                            // page after the options dialog has dismissed instead of retaining a
                            // potentially detached instance.
                            viewBinding.root.post {
                                val targetFragment = supportFragmentManager.fragments
                                        .filterIsInstance<AppsFragment>()
                                        .firstOrNull { it.userID == userId && it.isAdded }
                                if (!isFinishing && !isDestroyed && targetFragment != null) {
                                    targetFragment.showRestorePackagePicker()
                                } else {
                                    val attachedUserIds = supportFragmentManager.fragments
                                            .filterIsInstance<AppsFragment>()
                                            .map { it.userID }
                                    Log.w(TAG, "Restore profile unavailable for userId=$userId; attachedUserIds=$attachedUserIds")
                                    toast(R.string.restore_profile_unavailable)
                                }
                            }
                        }
                    }
                }
                .show()
    }

    private fun initFreezeFab() {
        try {
            updateFreezeFabState()
            restoreFreezeFabPosition()
            viewBinding.freezeFab.setOnClickListener {
                try {
                    if (AppFreezeManager.isGlobalAutoFreezeEnabled()) {
                        AppFreezeManager.setGlobalAutoFreezeEnabled(false)
                        updateFreezeFabState()
                        toast(R.string.auto_freeze_master_disabled)
                    } else {
                        AlertDialog.Builder(this)
                                .setTitle(R.string.auto_freeze_toggle_title)
                                .setMessage(R.string.auto_freeze_toggle_message)
                                .setPositiveButton(R.string.enable) { _, _ ->
                                    AppFreezeManager.setGlobalAutoFreezeEnabled(true)
                                    updateFreezeFabState()
                                    toast(R.string.auto_freeze_master_enabled)
                                }
                                .setNegativeButton(R.string.cancel, null)
                                .show()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error toggling auto-freeze: ${e.message}")
                }
            }
            viewBinding.freezeFab.setOnTouchListener { fab, event ->
                handleFreezeFabTouch(fab, event)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in initFreezeFab: ${e.message}")
        }
    }

    private fun handleFreezeFabTouch(fab: android.view.View, event: MotionEvent): Boolean {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                freezeTouchDown = false
                freezeHoldAnimator?.cancel()
                freezeHoldAnimator = null
                removeFreezeHoldRing()
                freezeTouchDown = true
                freezeDragUnlocked = false
                freezeMovedBeforeUnlock = false
                freezeDownRawX = event.rawX
                freezeDownRawY = event.rawY
                freezeDownDragX = freezeFabDragX
                freezeDownDragY = freezeFabDragY
                fab.isPressed = true
                showFreezeHoldRing()
                freezeHoldAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = FREEZE_DRAG_HOLD_MS
                    interpolator = LinearInterpolator()
                    addUpdateListener { animation ->
                        freezeHoldRing?.progress = animation.animatedValue as Float
                        updateFreezeHoldRingBounds()
                    }
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) {
                            if (animation === freezeHoldAnimator &&
                                    freezeTouchDown && !freezeMovedBeforeUnlock) {
                                freezeDragUnlocked = true
                                removeFreezeHoldRing()
                                fab.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            }
                        }
                    })
                    start()
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!freezeTouchDown) return true
                val deltaX = event.rawX - freezeDownRawX
                val deltaY = event.rawY - freezeDownRawY
                if (!freezeDragUnlocked) {
                    if (kotlin.math.abs(deltaX) > touchSlop || kotlin.math.abs(deltaY) > touchSlop) {
                        freezeMovedBeforeUnlock = true
                        freezeHoldAnimator?.cancel()
                        removeFreezeHoldRing()
                        fab.isPressed = false
                    }
                } else {
                    setFreezeFabDragPosition(
                            freezeDownDragX + deltaX,
                            freezeDownDragY + deltaY
                    )
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val wasDrag = freezeDragUnlocked
                freezeTouchDown = false
                freezeHoldAnimator?.cancel()
                freezeHoldAnimator = null
                removeFreezeHoldRing()
                fab.isPressed = false
                if (wasDrag) {
                    saveFreezeFabPosition()
                } else if (!freezeMovedBeforeUnlock) {
                    fab.performClick()
                }
                freezeDragUnlocked = false
                return true
            }

            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                val wasDrag = freezeDragUnlocked
                freezeTouchDown = false
                freezeHoldAnimator?.cancel()
                freezeHoldAnimator = null
                removeFreezeHoldRing()
                fab.isPressed = false
                if (wasDrag) saveFreezeFabPosition()
                freezeDragUnlocked = false
                freezeMovedBeforeUnlock = true
                return true
            }
        }
        return true
    }

    private fun showFreezeHoldRing() {
        val ring = FreezeHoldRingDrawable(
                resources.displayMetrics.density,
                ContextCompat.getColor(this, R.color.fab_tint)
        )
        freezeHoldRing = ring
        viewBinding.root.overlay.add(ring)
        updateFreezeHoldRingBounds()
    }

    private fun updateFreezeHoldRingBounds() {
        val ring = freezeHoldRing ?: return
        val fab = viewBinding.freezeFab
        if (fab.width == 0 || fab.height == 0) return
        val radiusPadding = dp(8f).toInt()
        val centerX = fab.x + fab.width / 2f
        val centerY = fab.y + fab.height / 2f
        val halfWidth = fab.width / 2 + radiusPadding
        val halfHeight = fab.height / 2 + radiusPadding
        ring.setBounds(
                (centerX - halfWidth).toInt(),
                (centerY - halfHeight).toInt(),
                (centerX + halfWidth).toInt(),
                (centerY + halfHeight).toInt()
        )
        ring.invalidateSelf()
    }

    private fun removeFreezeHoldRing() {
        freezeHoldRing?.let(viewBinding.root.overlay::remove)
        freezeHoldRing = null
    }

    private fun restoreFreezeFabPosition() {
        viewBinding.root.post {
            val preferences = getPreferences(Context.MODE_PRIVATE)
            if (!preferences.contains(FREEZE_POSITION_X_RATIO) ||
                    !preferences.contains(FREEZE_POSITION_Y_RATIO)) return@post

            val fab = viewBinding.freezeFab
            val margin = dp(FREEZE_POSITION_MARGIN_DP)
            val availableX = (viewBinding.root.width - fab.width - margin * 2f).coerceAtLeast(0f)
            val availableY = (viewBinding.root.height - fab.height - margin * 2f).coerceAtLeast(0f)
            val left = margin + preferences.getFloat(FREEZE_POSITION_X_RATIO, 1f) * availableX
            val top = margin + preferences.getFloat(FREEZE_POSITION_Y_RATIO, 1f) * availableY
            setFreezeFabDragPosition(left - fab.left, top - fab.top)
        }
    }

    private fun setFreezeFabDragPosition(x: Float, y: Float) {
        val fab = viewBinding.freezeFab
        val root = viewBinding.root
        val margin = dp(FREEZE_POSITION_MARGIN_DP)
        val minX = margin - fab.left
        val maxX = root.width - margin - fab.right
        val minY = margin - fab.top
        val maxY = root.height - margin - fab.bottom
        freezeFabDragX = x.coerceIn(minX, maxX.coerceAtLeast(minX))
        freezeFabDragY = y.coerceIn(minY, maxY.coerceAtLeast(minY))
        applyFreezeFabTranslation()
        updateFreezeHoldRingBounds()
    }

    private fun applyFreezeFabTranslation() {
        viewBinding.freezeFab.translationX = freezeFabDragX
        viewBinding.freezeFab.translationY = freezeFabDragY + freezeFabHideY
    }

    private fun saveFreezeFabPosition() {
        val fab = viewBinding.freezeFab
        val root = viewBinding.root
        val margin = dp(FREEZE_POSITION_MARGIN_DP)
        val availableX = (root.width - fab.width - margin * 2f).coerceAtLeast(1f)
        val availableY = (root.height - fab.height - margin * 2f).coerceAtLeast(1f)
        val xRatio = ((fab.left + freezeFabDragX - margin) / availableX).coerceIn(0f, 1f)
        val yRatio = ((fab.top + freezeFabDragY - margin) / availableY).coerceIn(0f, 1f)
        getPreferences(Context.MODE_PRIVATE).edit {
            putFloat(FREEZE_POSITION_X_RATIO, xRatio)
            putFloat(FREEZE_POSITION_Y_RATIO, yRatio)
        }
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun updateFreezeFabState() {
        val enabled = AppFreezeManager.isGlobalAutoFreezeEnabled()
        viewBinding.freezeFab.setImageResource(
                if (enabled) R.drawable.ic_snowflake else R.drawable.ic_snowflake_off
        )
        viewBinding.freezeFab.imageTintList = null
        viewBinding.freezeFab.backgroundTintList =
                ColorStateList.valueOf(
                        ContextCompat.getColor(
                                this,
                                if (enabled) {
                                    R.color.fab_tint
                                } else {
                                    R.color.surface_variant
                                }
                        )
                )
        viewBinding.freezeFab.contentDescription =
                getString(
                        if (enabled) {
                            R.string.auto_freeze_toggle_on
                        } else {
                            R.string.auto_freeze_toggle_off
                        }
                )
    }

    fun showFloatButton(show: Boolean) {
        try {
            freezeFabHideAnimator?.cancel()
            val start = freezeFabHideY
            val target = if (show) 0f else dp(120f)
            freezeFabHideAnimator = ValueAnimator.ofFloat(start, target).apply {
                duration = FLOAT_BUTTON_ANIMATION_MS
                addUpdateListener { animation ->
                    freezeFabHideY = animation.animatedValue as Float
                    applyFreezeFabTranslation()
                }
                start()
            }
            viewBinding.freezeFab.animate()
                    .alpha(if (show) 1f else 0f)
                    .setDuration(FLOAT_BUTTON_ANIMATION_MS)
                    .start()
        } catch (e: Exception) {
            Log.e(TAG, "Error in showFloatButton: ${e.message}")
        }
    }

    override fun onDestroy() {
        freezeTouchDown = false
        freezeMovedBeforeUnlock = true
        freezeHoldAnimator?.cancel()
        freezeHoldAnimator = null
        freezeFabHideAnimator?.cancel()
        removeFreezeHoldRing()
        super.onDestroy()
    }

    fun scanUser() {
        try {
            val userList = BlackBoxCore.get().users

            if (fragmentList.size == userList.size) {
                fragmentList.add(AppsFragment.newInstance(fragmentList.size))
            } else if (fragmentList.size > userList.size + 1) {
                fragmentList.removeLast()
            }

            mViewPagerAdapter.notifyDataSetChanged()
        } catch (e: Exception) {
            Log.e(TAG, "Error in scanUser: ${e.message}")
        }
    }

    private fun updateUserRemark(userId: Int) {
        try {
            var remark =
                    AppManager.mRemarkSharedPreferences.getString("Remark$userId", "User $userId")
            if (remark.isNullOrEmpty()) {
                remark = "User $userId"
            }

            viewBinding.toolbarLayout.toolbar.subtitle = remark
        } catch (e: Exception) {
            Log.e(TAG, "Error updating user remark: ${e.message}")
            viewBinding.toolbarLayout.toolbar.subtitle = "User $userId"
        }
    }

    private fun consumePendingAddAppUserId(): Int? {
        val targetUserId = pendingAddAppUserId
        pendingAddAppUserId = null
        return targetUserId
    }

    private val apkPathResult =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                val targetUserId = consumePendingAddAppUserId()
                try {
                    if (result.resultCode == RESULT_OK) {
                        val source = result.data?.getStringExtra("source")
                        if (source != null && targetUserId != null) {
                            installIntoUser(targetUserId, source)
                        } else if (source != null) {
                            Log.w(TAG, "Installed-app picker returned a source without a saved target user")
                            toast(R.string.install_profile_unavailable)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error handling APK path result: ${e.message}")
                }
            }

    private val appPackageResult =
            registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                val targetUserId = consumePendingAddAppUserId()
                if (uri != null) {
                    if (targetUserId != null) {
                        installIntoUser(targetUserId, uri.toString())
                    } else {
                        Log.w(TAG, "APK picker returned a URI without a saved target user")
                        toast(R.string.install_profile_unavailable)
                    }
                }
            }

    private fun installIntoUser(userId: Int, source: String) {
        val targetFragment = supportFragmentManager.fragments
                .filterIsInstance<AppsFragment>()
                .firstOrNull { it.userID == userId && it.isAdded && !it.isRemoving }
        if (targetFragment == null) {
            val attachedUserIds = supportFragmentManager.fragments
                    .filterIsInstance<AppsFragment>()
                    .filter { it.isAdded && !it.isRemoving }
                    .map { it.userID }
            Log.w(TAG, "No attached app page for userId=$userId; attachedUserIds=$attachedUserIds")
            toast(R.string.install_profile_unavailable)
            return
        }
        targetFragment.installApk(source)
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        try {
            menuInflater.inflate(R.menu.menu_main, menu)
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error creating options menu: ${e.message}")
            return false
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        try {
            when (item.itemId) {
                R.id.main_setting -> {
                    SettingActivity.start(this)
                }
                R.id.fake_location -> {
                    
                    val intent = Intent(this, FakeManagerActivity::class.java)
                    intent.putExtra("userID", currentUser)
                    startActivity(intent)
                }
                R.id.device_spoofing -> {
                    DeviceSpoofingActivity.start(this, currentUser)
                }
                R.id.blackbox_gallery -> {
                    BlackBoxGalleryActivity.start(this, currentUser)
                }
            }

            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error handling menu item selection: ${e.message}")
            return false
        }
    }
}
