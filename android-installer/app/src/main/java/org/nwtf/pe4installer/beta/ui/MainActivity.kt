package org.nwtf.pe4installer.beta.ui

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import org.nwtf.pe4installer.beta.BuildConfig
import org.nwtf.pe4installer.beta.R
import org.nwtf.pe4installer.beta.core.InstallerController
import org.nwtf.pe4installer.beta.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private var currentNavId: Int = R.id.nav_install

    private val notificationPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    private val usbSystemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    InstallerController.appendLog("检测到 USB 设备接入")
                    InstallerController.refreshUsbDevices(context)
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    InstallerController.appendLog("检测到 USB 设备拔出")
                    InstallerController.refreshUsbDevices(context)
                }
            }
        }
    }

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            val usbManager = getSystemService(Context.USB_SERVICE) as? UsbManager
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) ||
                (device != null && usbManager?.hasPermission(device) == true)
            if (granted) {
                InstallerController.appendLog("已获得 USB OTG 访问权限，正在读取设备容量与分区信息…")
            } else {
                InstallerController.appendLog("未授予 USB OTG 访问权限。")
            }
            InstallerController.refreshUsbDevices(context)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.tvHeaderEdition.text = "v${BuildConfig.VERSION_NAME} · ${BuildConfig.EDITION_LABEL}"

        requestNotificationPermissionIfNeeded()
        InstallerController.initialize(this)

        currentNavId = savedInstanceState?.getInt(STATE_CURRENT_NAV, R.id.nav_install) ?: R.id.nav_install
        setupBottomNavigation(savedInstanceState == null)
        registerUsbReceivers()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            InstallerController.appendLog("系统通知 USB 存储设备已连接")
            InstallerController.refreshUsbDevices(this)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_CURRENT_NAV, currentNavId)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(usbSystemReceiver) }
        runCatching { unregisterReceiver(usbPermissionReceiver) }
        super.onDestroy()
    }

    fun requestUsbPermission(device: UsbDevice) {
        val usbManager = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        if (usbManager.hasPermission(device)) {
            InstallerController.refreshUsbDevices(this)
            return
        }
        val explicitIntent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(packageName)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(this, REQUEST_USB_PERM, explicitIntent, flags)
        InstallerController.appendLog("正在向系统请求 USB OTG 权限…")
        usbManager.requestPermission(device, pi)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun registerUsbReceivers() {
        val sysFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(
            this,
            usbSystemReceiver,
            sysFilter,
            ContextCompat.RECEIVER_EXPORTED
        )
        val permFilter = IntentFilter(ACTION_USB_PERMISSION)
        ContextCompat.registerReceiver(
            this,
            usbPermissionReceiver,
            permFilter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun setupBottomNavigation(isFreshCreate: Boolean) {
        if (isFreshCreate) {
            switchTab(R.id.nav_install)
        }
        binding.bottomNav.selectedItemId = currentNavId
        binding.bottomNav.setOnItemSelectedListener { item ->
            switchTab(item.itemId)
            true
        }
    }

    private fun switchTab(navId: Int) {
        currentNavId = navId
        val tag = tagForNav(navId)
        val fm = supportFragmentManager
        val tx = fm.beginTransaction()
        val existing = fm.findFragmentByTag(tag)

        for (f in fm.fragments) {
            if (f.tag != tag && !f.isHidden) {
                tx.hide(f)
            }
        }
        if (existing == null) {
            tx.add(R.id.fragmentContainer, createFragment(navId), tag)
        } else {
            tx.show(existing)
        }
        tx.commit()
    }

    private fun tagForNav(navId: Int): String = when (navId) {
        R.id.nav_verify -> "tab_verify"
        R.id.nav_about -> "tab_about"
        else -> "tab_install"
    }

    private fun createFragment(navId: Int): Fragment = when (navId) {
        R.id.nav_verify -> VerifyFragment()
        R.id.nav_about -> AboutFragment()
        else -> InstallFragment()
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "org.nwtf.pe4installer.beta.USB_PERMISSION"
        private const val REQUEST_USB_PERM = 4010
        private const val STATE_CURRENT_NAV = "state_current_nav"
    }
}
