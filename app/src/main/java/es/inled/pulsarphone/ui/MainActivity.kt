package es.inled.pulsarphone.ui

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import es.inled.pulsarphone.PulsarPhoneApp
import es.inled.pulsarphone.R
import es.inled.pulsarphone.data.ConnectionConfig
import es.inled.pulsarphone.data.PcApp
import es.inled.pulsarphone.databinding.ActivityMainBinding
import es.inled.pulsarphone.databinding.ItemSavedDeviceBinding
import es.inled.pulsarphone.net.PulsarApiClient
import es.inled.pulsarphone.service.PhoneStreamService
import es.inled.pulsarphone.service.PulsarAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: AppAdapter
    private var allApps: List<PcApp> = emptyList()

    companion object {
        const val TAB_TOOLS = 0
        const val TAB_DEVICES = 1
        const val TAB_APPS = 2
    }

    // Camera QR Code Scanner Launcher
    private val qrScannerLauncher = registerForActivityResult(ScanContract()) { result ->
        if (result.contents != null) {
            handleScannedUri(result.contents)
        }
    }

    // In-App File Selector for FlyDrop streaming
    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (!uris.isNullOrEmpty()) {
            sendSelectedFilesToPc(uris)
        }
    }

    // MediaProjection Launcher for native phone screen mirroring
    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            PhoneStreamService.start(this, result.resultCode, result.data!!)
            Toast.makeText(this, getString(R.string.phone_cast_started), Toast.LENGTH_SHORT).show()
            binding.tabTools.tvCastPhoneTitle.text = getString(R.string.btn_stop_cast)
            lifecycleScope.launch {
                PulsarApiClient.startPhoneCastToPc(fullscreen = false)
            }
        } else {
            Toast.makeText(this, "Permiso de captura de pantalla cancelado", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupNavigation()
        setupRecyclerView()
        setupListeners()

        handleDeepLink(intent)
        refreshAll()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateNotificationSyncButton()
        checkPhoneCastStatus()
        refreshDevicesTab()
        binding.tabTools.switchAskBeforeAccept.isChecked = PulsarPhoneApp.instance.isFlydropAskBeforeAccept()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let { handleDeepLink(it) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val span = if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) 5 else 3
        (binding.tabApps.appsRecyclerView.layoutManager as? GridLayoutManager)?.spanCount = span
    }

    private fun setupNavigation() {
        binding.bottomNavigation.selectedItemId = R.id.nav_tools
        binding.bottomNavigation.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_tools -> {
                    showTab(TAB_TOOLS)
                    true
                }
                R.id.nav_devices -> {
                    showTab(TAB_DEVICES)
                    refreshDevicesTab()
                    true
                }
                R.id.nav_apps -> {
                    showTab(TAB_APPS)
                    true
                }
                else -> false
            }
        }
    }

    private fun showTab(tab: Int) {
        binding.tabAppsContainer.visibility = if (tab == TAB_APPS) View.VISIBLE else View.GONE
        binding.tabToolsContainer.visibility = if (tab == TAB_TOOLS) View.VISIBLE else View.GONE
        binding.tabDevicesContainer.visibility = if (tab == TAB_DEVICES) View.VISIBLE else View.GONE
    }

    private fun setupRecyclerView() {
        adapter = AppAdapter { app ->
            launchPcApp(app)
        }
        val span = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) 5 else 3
        binding.tabApps.appsRecyclerView.layoutManager = GridLayoutManager(this, span)
        binding.tabApps.appsRecyclerView.adapter = adapter
    }

    private fun setupListeners() {
        // Pull-to-refresh on all views per user requirement
        binding.tabApps.swipeRefresh.setOnRefreshListener { refreshAll() }
        binding.tabTools.swipeRefreshTools.setOnRefreshListener { refreshAll() }
        binding.tabDevices.swipeRefreshDevices.setOnRefreshListener { refreshAll() }

        // Search apps
        binding.tabApps.searchAppsInput.doAfterTextChanged { text ->
            val query = text?.toString().orEmpty()
            binding.tabApps.btnClearSearch.visibility = if (query.isNotBlank()) View.VISIBLE else View.GONE
            filterApps(query)
        }

        binding.tabApps.btnClearSearch.setOnClickListener {
            binding.tabApps.searchAppsInput.text?.clear()
        }

        // Reload connection button (replaces VPN button per user requirement)
        binding.tabTools.btnReloadConnection.setOnClickListener {
            refreshAll()
        }

        binding.tabTools.cardWatchPc.setOnClickListener {
            val intent = Intent(this, DesktopStreamActivity::class.java)
            startActivity(intent)
        }

        binding.tabTools.cardCastPhone.setOnClickListener {
            togglePhoneCastToPc()
        }

        binding.tabTools.cardShell.setOnClickListener {
            if (!PulsarPhoneApp.instance.isConfigured()) {
                Toast.makeText(this, getString(R.string.pc_not_paired), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startActivity(Intent(this, ShellActivity::class.java))
        }

        binding.tabTools.cardClipboard.setOnClickListener {
            syncPhoneClipboardToPc()
        }

        binding.tabTools.cardSendFiles.setOnClickListener {
            filePickerLauncher.launch(arrayOf("*/*"))
        }

        // Notification Switch and Card
        binding.tabTools.switchNotifications.isChecked = isNotificationAccessGranted()
        binding.tabTools.switchNotifications.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && !isNotificationAccessGranted()) {
                binding.tabTools.switchNotifications.isChecked = false
                showNotificationPermissionDialog()
            } else if (!isChecked && isNotificationAccessGranted()) {
                Toast.makeText(this, "Para desactivar, desmarca el acceso en Ajustes", Toast.LENGTH_SHORT).show()
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }

        binding.tabTools.cardNotifications.setOnClickListener {
            if (!isNotificationAccessGranted()) {
                showNotificationPermissionDialog()
            } else {
                lifecycleScope.launch {
                    val appIconBase64 = try {
                        val d = packageManager.getApplicationIcon(packageName)
                        val bmp = android.graphics.Bitmap.createBitmap(96, 96, android.graphics.Bitmap.Config.ARGB_8888)
                        val c = android.graphics.Canvas(bmp)
                        d.setBounds(0, 0, 96, 96)
                        d.draw(c)
                        val stream = java.io.ByteArrayOutputStream()
                        bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 95, stream)
                        android.util.Base64.encodeToString(stream.toByteArray(), android.util.Base64.NO_WRAP)
                    } catch (e: Exception) { null }

                    val res = PulsarApiClient.sendNotification(
                        es.inled.pulsarphone.data.NotificationPayload(
                            appName = "Pulsar Phone",
                            title = "Pulsar Phone",
                            text = getString(R.string.test_notification_sent),
                            packageName = packageName,
                            iconBase64 = appIconBase64
                        )
                    )
                    if (res.isSuccess) {
                        Toast.makeText(this@MainActivity, getString(R.string.test_notification_sent), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        // Flydrop ask before accept
        binding.tabTools.switchAskBeforeAccept.isChecked = PulsarPhoneApp.instance.isFlydropAskBeforeAccept()
        binding.tabTools.switchAskBeforeAccept.setOnCheckedChangeListener { _, isChecked ->
            PulsarPhoneApp.instance.setFlydropAskBeforeAccept(isChecked)
        }
        binding.tabTools.cardFlydropSettings.setOnClickListener {
            binding.tabTools.switchAskBeforeAccept.isChecked = !binding.tabTools.switchAskBeforeAccept.isChecked
        }

        // Inhibit sleep
        binding.tabTools.cardInhibitSleep.setOnClickListener {
            val newVal = !binding.tabTools.switchInhibitSleep.isChecked
            binding.tabTools.switchInhibitSleep.isChecked = newVal
            lifecycleScope.launch {
                PulsarApiClient.setSleepInhibit(newVal)
            }
        }

        // Remote Touchpad & Keyboard
        binding.tabTools.cardTouchpad.setOnClickListener {
            startActivity(Intent(this, TouchpadActivity::class.java))
        }

        // Lock PC Screen
        binding.tabTools.cardLockPc.setOnClickListener {
            lifecycleScope.launch {
                val res = PulsarApiClient.lockPcScreen()
                if (res.isSuccess) {
                    Toast.makeText(this@MainActivity, getString(R.string.pc_locked_toast), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@MainActivity, "Error: ${res.exceptionOrNull()?.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        // Devices Tab
        binding.tabDevices.cardScanQr.setOnClickListener {
            startQrScanner()
        }

        binding.tabDevices.btnManualConnect.setOnClickListener {
            val alias = binding.tabDevices.etManualAlias.text.toString().trim().ifEmpty { "Pulsar PC" }
            val ip = binding.tabDevices.etManualIp.text.toString().trim()
            val token = binding.tabDevices.etManualToken.text.toString().trim()

            if (ip.isEmpty() || token.isEmpty()) {
                Toast.makeText(this, "Introduce la IP y el Token del PC", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val cfg = ConnectionConfig(
                pcIp = ip,
                pcPort = 8989,
                token = token,
                pcAlias = alias
            )
            PulsarPhoneApp.instance.saveDevice(cfg, setActive = true)
            binding.tabDevices.etManualIp.text?.clear()
            binding.tabDevices.etManualToken.text?.clear()
            binding.tabDevices.etManualAlias.text?.clear()

            Toast.makeText(this, getString(R.string.pc_paired_success, alias), Toast.LENGTH_SHORT).show()
            refreshAll()
        }
    }

    fun refreshAll() {
        lifecycleScope.launch {
            binding.tabApps.swipeRefresh.isRefreshing = true
            binding.tabTools.swipeRefreshTools.isRefreshing = true
            binding.tabDevices.swipeRefreshDevices.isRefreshing = true

            refreshStatusAndApps()
            refreshDevicesTab()
            checkPhoneCastStatus()
            updateNotificationSyncButton()

            binding.tabApps.swipeRefresh.isRefreshing = false
            binding.tabTools.swipeRefreshTools.isRefreshing = false
            binding.tabDevices.swipeRefreshDevices.isRefreshing = false
        }
    }

    private fun isNotificationAccessGranted(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        return flat != null && flat.contains(packageName)
    }

    private fun updateNotificationSyncButton() {
        val granted = isNotificationAccessGranted()
        binding.tabTools.switchNotifications.isChecked = granted
        if (granted) {
            binding.tabTools.tvNotificationTitle.text = getString(R.string.btn_notifications)
            binding.tabTools.tvNotificationSubtitle.text = getString(R.string.notifications_enabled)
        } else {
            binding.tabTools.tvNotificationTitle.text = getString(R.string.btn_notifications)
            binding.tabTools.tvNotificationSubtitle.text = getString(R.string.notifications_disabled)
        }
    }

    private fun startQrScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt(getString(R.string.scan_qr_prompt))
            setCameraId(0)
            setBeepEnabled(false)
            setBarcodeImageEnabled(false)
            setOrientationLocked(false)
            setCaptureActivity(PortraitCaptureActivity::class.java)
        }
        qrScannerLauncher.launch(options)
    }

    private fun refreshDevicesTab() {
        val devices = PulsarPhoneApp.instance.getSavedDevices()
        val activeId = PulsarPhoneApp.instance.getActiveDeviceId()

        binding.tabDevices.containerSavedDevices.removeAllViews()

        if (devices.isEmpty()) {
            val emptyTv = android.widget.TextView(this).apply {
                text = getString(R.string.scan_qr_prompt)
                setTextColor(ContextCompat.getColor(this@MainActivity, android.R.color.darker_gray))
                setPadding(16, 24, 16, 24)
            }
            binding.tabDevices.containerSavedDevices.addView(emptyTv)
            return
        }

        val inflater = LayoutInflater.from(this)
        for (dev in devices) {
            val itemBinding = ItemSavedDeviceBinding.inflate(inflater, binding.tabDevices.containerSavedDevices, false)
            itemBinding.tvDeviceAlias.text = dev.pcAlias
            itemBinding.tvDeviceIp.text = "${dev.pcIp}:${dev.pcPort}"

            val isActive = dev.id == activeId || (activeId == null && dev == devices.firstOrNull())
            itemBinding.badgeActiveDevice.visibility = if (isActive) View.VISIBLE else View.GONE
            itemBinding.btnConnectThisDevice.visibility = if (isActive) View.GONE else View.VISIBLE

            // Reload single device per user requirement
            itemBinding.btnReloadDevice.setOnClickListener {
                lifecycleScope.launch {
                    Toast.makeText(this@MainActivity, "Comprobando conexión con ${dev.pcAlias}...", Toast.LENGTH_SHORT).show()
                    val isUp = withContext(Dispatchers.IO) {
                        try {
                            val sock = java.net.Socket()
                            sock.connect(java.net.InetSocketAddress(dev.pcIp, dev.pcPort), 2500)
                            sock.close()
                            true
                        } catch (e: Exception) {
                            false
                        }
                    }
                    if (isUp) {
                        Toast.makeText(this@MainActivity, "Conexión activa con ${dev.pcAlias}", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@MainActivity, "No responde ${dev.pcAlias} (${dev.pcIp})", Toast.LENGTH_LONG).show()
                    }
                    refreshDevicesTab()
                }
            }

            itemBinding.btnConnectThisDevice.setOnClickListener {
                PulsarPhoneApp.instance.setActiveDevice(dev.id)
                Toast.makeText(this, getString(R.string.device_switched, dev.pcAlias), Toast.LENGTH_SHORT).show()
                refreshAll()
            }

            itemBinding.btnDeleteDevice.setOnClickListener {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.remove_device)
                    .setMessage(getString(R.string.remove_device_confirm, dev.pcAlias))
                    .setPositiveButton(R.string.btn_remove) { _, _ ->
                        PulsarPhoneApp.instance.removeDevice(dev.id)
                        Toast.makeText(this, "PC eliminado", Toast.LENGTH_SHORT).show()
                        refreshAll()
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            }

            binding.tabDevices.containerSavedDevices.addView(itemBinding.root)
        }
    }

    private fun handleScannedUri(content: String) {
        val uri = Uri.parse(content)
        if (uri.scheme == "pulsar" && uri.host == "pair") {
            val ip = uri.getQueryParameter("ip") ?: ""
            val vpnIp = uri.getQueryParameter("vpn_ip") ?: ""
            val portStr = uri.getQueryParameter("port") ?: "8989"
            val token = uri.getQueryParameter("token") ?: ""
            val alias = uri.getQueryParameter("alias") ?: "Pulsar PC"

            val targetIp = ip.ifBlank { vpnIp }
            if (targetIp.isNotBlank() && token.isNotBlank()) {
                val cfg = ConnectionConfig(
                    pcIp = targetIp,
                    vpnIp = vpnIp,
                    pcPort = portStr.toIntOrNull() ?: 8989,
                    token = token,
                    pcAlias = alias
                )
                PulsarPhoneApp.instance.saveDevice(cfg, setActive = true)
                Toast.makeText(this, getString(R.string.pc_paired_success, alias), Toast.LENGTH_LONG).show()
                refreshAll()
                return
            }
        }

        Toast.makeText(this, content, Toast.LENGTH_SHORT).show()
    }

    private fun handleDeepLink(intent: Intent) {
        val data: Uri? = intent.data
        if (data != null) {
            handleScannedUri(data.toString())
        }
    }

    private fun refreshStatusAndApps() {
        val cfg = PulsarPhoneApp.instance.getConfig()
        binding.topAppBar.subtitle = "${cfg.pcAlias} (${cfg.pcIp})"

        if (!PulsarPhoneApp.instance.isConfigured()) {
            binding.tabTools.toolsStatusIndicator.backgroundTintList =
                ContextCompat.getColorStateList(this, R.color.status_disconnected)
            binding.tabTools.toolsStatusTitle.text = getString(R.string.vpn_disconnected)
            binding.tabTools.toolsStatusSubtitle.text = getString(R.string.scan_qr_to_pair)

            binding.tabApps.emptyAppsText.visibility = View.VISIBLE
            binding.tabApps.emptyAppsText.text = getString(R.string.scan_qr_to_see_apps)
            binding.tabApps.appsCount.text = getString(R.string.apps_count_format, 0)
            adapter.setApps(emptyList())
            return
        }

        lifecycleScope.launch {
            val isOnline = PulsarApiClient.ping()
            if (isOnline) {
                binding.tabTools.toolsStatusIndicator.backgroundTintList =
                    ContextCompat.getColorStateList(this@MainActivity, R.color.status_connected)
                binding.tabTools.toolsStatusTitle.text = getString(R.string.pc_connected_status, cfg.pcAlias)
                binding.tabTools.toolsStatusSubtitle.text = getString(R.string.secure_tunnel_active, cfg.pcIp)

                val appsResult = PulsarApiClient.getApps()
                if (appsResult.isSuccess) {
                    allApps = appsResult.getOrDefault(emptyList())
                    val currentQuery = binding.tabApps.searchAppsInput.text?.toString().orEmpty()
                    filterApps(currentQuery)
                } else {
                    allApps = emptyList()
                    filterApps("")
                    binding.tabApps.emptyAppsText.visibility = View.VISIBLE
                    binding.tabApps.emptyAppsText.text = getString(R.string.error_fetching_apps)
                }
            } else {
                binding.tabTools.toolsStatusIndicator.backgroundTintList =
                    ContextCompat.getColorStateList(this@MainActivity, R.color.status_disconnected)
                binding.tabTools.toolsStatusTitle.text = getString(R.string.pc_unresponsive_status, cfg.pcAlias)
                binding.tabTools.toolsStatusSubtitle.text = getString(R.string.check_pulsar_vpn_open, cfg.pcIp)
                allApps = emptyList()
                filterApps("")
            }
        }
    }

    private fun filterApps(query: String) {
        val trimmed = query.trim()
        val filtered = if (trimmed.isEmpty()) {
            allApps
        } else {
            allApps.filter { app ->
                app.name.contains(trimmed, ignoreCase = true) ||
                app.categories.any { it.contains(trimmed, ignoreCase = true) }
            }
        }

        adapter.setApps(filtered)
        binding.tabApps.appsCount.text = getString(R.string.apps_count_format, filtered.size)

        if (filtered.isEmpty() && allApps.isNotEmpty()) {
            binding.tabApps.emptyAppsText.visibility = View.VISIBLE
            binding.tabApps.emptyAppsText.text = getString(R.string.no_apps_found_for, trimmed)
        } else if (allApps.isEmpty()) {
            binding.tabApps.emptyAppsText.visibility = View.VISIBLE
            binding.tabApps.emptyAppsText.text = getString(R.string.scan_qr_to_see_apps)
        } else {
            binding.tabApps.emptyAppsText.visibility = View.GONE
        }
    }

    private fun launchPcApp(app: PcApp) {
        val cfg = PulsarPhoneApp.instance.getConfig()
        val broadwayUrl = "http://${cfg.pcIp}:${cfg.broadwayPort}"

        lifecycleScope.launch {
            val res = PulsarApiClient.launchApp(app.id)
            if (res.isSuccess) {
                val intent = Intent(this@MainActivity, BroadwayActivity::class.java).apply {
                    putExtra("APP_URL", broadwayUrl)
                    putExtra("APP_NAME", app.name)
                }
                startActivity(intent)
            } else {
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.error_launching_app, res.exceptionOrNull()?.message ?: ""),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun syncPhoneClipboardToPc() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clip = cm.primaryClip
        if (clip != null && clip.itemCount > 0) {
            val text = clip.getItemAt(0).text?.toString().orEmpty()
            if (text.isNotBlank()) {
                lifecycleScope.launch {
                    val res = PulsarApiClient.syncClipboardToPc(text)
                    if (res.isSuccess) {
                        Toast.makeText(this@MainActivity, getString(R.string.clipboard_sent_to_pc), Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.error_sending, res.exceptionOrNull()?.message ?: ""),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                return
            }
        }
        Toast.makeText(this, getString(R.string.clipboard_empty), Toast.LENGTH_SHORT).show()
    }

    private fun startScreenCapture() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun togglePhoneCastToPc() {
        if (PhoneStreamService.isStreaming()) {
            PhoneStreamService.stop(this)
            lifecycleScope.launch {
                PulsarApiClient.stopPhoneCastToPc()
            }
            Toast.makeText(this@MainActivity, getString(R.string.phone_cast_stopped), Toast.LENGTH_SHORT).show()
            binding.tabTools.tvCastPhoneTitle.text = getString(R.string.btn_cast_to_pc)
        } else {
            if (!PulsarAccessibilityService.isServiceEnabled(this)) {
                showAccessibilityPermissionDialog()
            } else {
                startScreenCapture()
            }
        }
    }

    private fun openAppDetailsSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Ajustes de la aplicación: $packageName", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showAccessibilityPermissionDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_restricted_permission, null)
        val tvTitle = dialogView.findViewById<TextView>(R.id.tvDialogTitle)
        val tvMessage = dialogView.findViewById<TextView>(R.id.tvDialogMessage)
        val btnStep1 = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnStep1)
        val btnStep2 = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnStep2)
        val btnSecondary = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnSecondary)

        tvTitle.text = getString(R.string.perm_dialog_accessibility_title)
        tvMessage.text = getString(R.string.perm_dialog_accessibility_msg)
        btnStep1.text = getString(R.string.perm_step1_unlock)
        btnStep2.text = getString(R.string.perm_step2_accessibility)
        btnSecondary.text = getString(R.string.btn_view_only)

        val isGranted = PulsarAccessibilityService.isServiceEnabled(this)
        if (isGranted) {
            btnStep2.isEnabled = false
            btnStep2.text = "✓ " + getString(R.string.perm_step2_already_granted)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogView)
            .create()

        btnStep1.setOnClickListener {
            openAppDetailsSettings()
        }
        btnStep2.setOnClickListener {
            dialog.dismiss()
            PulsarAccessibilityService.openAccessibilitySettings(this)
        }
        btnSecondary.setOnClickListener {
            dialog.dismiss()
            startScreenCapture()
        }

        dialog.show()
    }

    private fun showNotificationPermissionDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_restricted_permission, null)
        val tvTitle = dialogView.findViewById<TextView>(R.id.tvDialogTitle)
        val tvMessage = dialogView.findViewById<TextView>(R.id.tvDialogMessage)
        val btnStep1 = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnStep1)
        val btnStep2 = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnStep2)
        val btnSecondary = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnSecondary)

        tvTitle.text = getString(R.string.perm_dialog_notifications_title)
        tvMessage.text = getString(R.string.perm_dialog_notifications_msg)
        btnStep1.text = getString(R.string.perm_step1_unlock)
        btnStep2.text = getString(R.string.perm_step2_notifications)
        btnSecondary.text = getString(android.R.string.cancel)

        val isGranted = isNotificationAccessGranted()
        if (isGranted) {
            btnStep2.isEnabled = false
            btnStep2.text = "✓ " + getString(R.string.perm_step2_already_granted)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogView)
            .create()

        btnStep1.setOnClickListener {
            openAppDetailsSettings()
        }
        btnStep2.setOnClickListener {
            dialog.dismiss()
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        btnSecondary.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun checkPhoneCastStatus() {
        if (PhoneStreamService.isStreaming()) {
            binding.tabTools.tvCastPhoneTitle.text = getString(R.string.btn_stop_cast)
        } else {
            binding.tabTools.tvCastPhoneTitle.text = getString(R.string.btn_cast_to_pc)
        }
    }

    private fun sendSelectedFilesToPc(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val total = uris.size
        Toast.makeText(this, getString(R.string.sending_multiple_files, total), Toast.LENGTH_SHORT).show()

        lifecycleScope.launch {
            var sent = 0
            for (uri in uris) {
                val fileName = getFileName(uri) ?: "flydrop_file_${System.currentTimeMillis()}"
                val mimeType = contentResolver.getType(uri) ?: "application/octet-stream"
                val fileSize = try {
                    contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
                } catch (e: Exception) { 0L }
                val res = es.inled.pulsarphone.net.FlydropClient.sendFileToFlydrop(
                    this@MainActivity, uri, fileName, mimeType, fileSize
                )
                if (res.isSuccess) {
                    sent++
                }
            }
            if (sent > 0) {
                Toast.makeText(this@MainActivity, getString(R.string.multiple_files_sent_success, sent, total), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity, getString(R.string.file_transfer_failed), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun getFileName(uri: Uri): String? {
        var name: String? = null
        if (uri.scheme == "content") {
            val cursor = contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val index = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) {
                        name = it.getString(index)
                    }
                }
            }
        }
        if (name == null) {
            name = uri.path
            val cut = name?.lastIndexOf('/') ?: -1
            if (cut != -1) {
                name = name?.substring(cut + 1)
            }
        }
        return name
    }
}
