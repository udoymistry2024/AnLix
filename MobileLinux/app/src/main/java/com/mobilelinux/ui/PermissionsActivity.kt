package com.mobilelinux.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.MenuItem
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.mobilelinux.R
import com.mobilelinux.terminal.TerminalManager
import com.mobilelinux.util.PermissionHelper
import com.mobilelinux.util.StorageHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Single place to see and fix every permission AnLix relies on. */
class PermissionsActivity : AppCompatActivity() {

    private lateinit var tvStorageStatus: TextView
    private lateinit var tvNotificationsStatus: TextView
    private lateinit var tvBatteryStatus: TextView
    private lateinit var btnStorage: TextView
    private lateinit var btnNotifications: TextView
    private lateinit var btnBattery: TextView

    private var lastStorageAccess = false

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                openNotificationSettings()
            }
            refresh()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_permissions)

        val toolbar = findViewById<Toolbar>(R.id.permissions_toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            title = "Permissions & access"
        }

        val root = findViewById<View>(R.id.permissions_toolbar)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sysInsets = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                WindowInsetsCompat.Type.displayCutout()
            )
            v.updatePadding(
                top = sysInsets.top,
                left = sysInsets.left,
                right = sysInsets.right
            )
            insets
        }

        val scroll = findViewById<View>(R.id.permissions_scroll)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val navInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.updatePadding(bottom = navInsets.bottom)
            insets
        }

        tvStorageStatus = findViewById(R.id.tv_permission_storage_status)
        tvNotificationsStatus = findViewById(R.id.tv_permission_notifications_status)
        tvBatteryStatus = findViewById(R.id.tv_permission_battery_status)
        btnStorage = findViewById(R.id.btn_permission_storage)
        btnNotifications = findViewById(R.id.btn_permission_notifications)
        btnBattery = findViewById(R.id.btn_permission_battery)

        btnStorage.setOnClickListener { PermissionHelper.openAllFilesAccessSettings(this) }
        btnNotifications.setOnClickListener { requestNotifications() }
        btnBattery.setOnClickListener {
            PermissionHelper.requestIgnoreBatteryOptimizations(this)
        }
        findViewById<View>(R.id.btn_permission_app_info).setOnClickListener {
            PermissionHelper.openAppInfo(this)
        }

        lastStorageAccess = StorageHelper.hasFullStorageAccess(this)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        val storageNow = StorageHelper.hasFullStorageAccess(this)
        if (storageNow && !lastStorageAccess) {
            lastStorageAccess = storageNow
            applyStorageAccess()
        } else {
            lastStorageAccess = storageNow
        }
        refresh()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean =
        if (item.itemId == android.R.id.home) {
            onBackPressedDispatcher.onBackPressed(); true
        } else {
            super.onOptionsItemSelected(item)
        }

    private fun refresh() {
        val green = ContextCompat.getColor(this, R.color.accent_green)
        val muted = ContextCompat.getColor(this, R.color.setup_text_muted)
        val yellow = ContextCompat.getColor(this, R.color.accent_yellow)

        val storageAllowed = StorageHelper.hasFullStorageAccess(this)
        if (storageAllowed) {
            tvStorageStatus.text = "Allowed · terminal sees all phone folders"
            tvStorageStatus.setTextColor(green)
            btnStorage.visibility = View.VISIBLE
            btnStorage.text = "Review"
        } else {
            tvStorageStatus.text = "Not allowed · app-private workspace only"
            tvStorageStatus.setTextColor(yellow)
            btnStorage.visibility = View.VISIBLE
            btnStorage.text = "Allow"
        }

        when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> {
                tvNotificationsStatus.text = "Allowed automatically on Android 12 and older"
                tvNotificationsStatus.setTextColor(muted)
                btnNotifications.visibility = View.GONE
            }
            hasNotificationPermission() -> {
                tvNotificationsStatus.text = "Allowed · setup and service alerts"
                tvNotificationsStatus.setTextColor(green)
                btnNotifications.visibility = View.VISIBLE
                btnNotifications.text = "Review"
            }
            else -> {
                tvNotificationsStatus.text = "Not allowed · setup and service alerts"
                tvNotificationsStatus.setTextColor(yellow)
                btnNotifications.visibility = View.VISIBLE
                btnNotifications.text = "Allow"
            }
        }

        if (PermissionHelper.isBatteryOptimizationIgnored(this)) {
            tvBatteryStatus.text = "Allowed · AnLix runs without battery restrictions"
            tvBatteryStatus.setTextColor(green)
            btnBattery.visibility = View.VISIBLE
            btnBattery.text = "Review"
        } else {
            tvBatteryStatus.text = "Not allowed · background work may pause"
            tvBatteryStatus.setTextColor(yellow)
            btnBattery.visibility = View.VISIBLE
            btnBattery.text = "Allow"
        }
    }

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            openNotificationSettings()
            return
        }
        if (hasNotificationPermission()) {
            openNotificationSettings()
            return
        }
        val prefs = getSharedPreferences("anlix_prefs", Context.MODE_PRIVATE)
        val prompted = prefs.getBoolean("notification_permission_prompted", false)
        prefs.edit().putBoolean("notification_permission_prompted", true).apply()
        if (prompted &&
            !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            openNotificationSettings()
        } else {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun openNotificationSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        } catch (e: ActivityNotFoundException) {
            PermissionHelper.openAppInfo(this)
        }
    }

    private fun applyStorageAccess() {
        lifecycleScope.launch {
            val readable = withContext(Dispatchers.IO) {
                runCatching { StorageHelper.setupSharedStorage(this@PermissionsActivity) }
                StorageHelper.isSharedStorageReadable(this@PermissionsActivity)
            }
            if (readable) {
                val restarted = withContext(Dispatchers.IO) {
                    TerminalManager.getInstance(this@PermissionsActivity)
                        .restartSessionsForStorageChange()
                }
                Toast.makeText(
                    this@PermissionsActivity,
                    if (restarted > 0) {
                        "Phone storage is connected. Terminal sessions restarted."
                    } else {
                        "Phone storage is connected. New sessions can browse /sdcard."
                    },
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(
                    this@PermissionsActivity,
                    "Storage access granted. Reopen AnLix if new sessions cannot see /sdcard.",
                    Toast.LENGTH_LONG
                ).show()
            }
            refresh()
        }
    }
}
