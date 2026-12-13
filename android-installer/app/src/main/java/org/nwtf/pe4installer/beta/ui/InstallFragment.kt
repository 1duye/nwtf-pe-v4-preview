package org.nwtf.pe4installer.beta.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.nwtf.pe4installer.beta.R
import org.nwtf.pe4installer.beta.core.HashUtils
import org.nwtf.pe4installer.beta.core.InstallerController
import org.nwtf.pe4installer.beta.core.InstallerUiState
import org.nwtf.pe4installer.beta.core.IsoSource
import org.nwtf.pe4installer.beta.core.Pe4Spec
import org.nwtf.pe4installer.beta.databinding.DialogConfirmEraseBinding
import org.nwtf.pe4installer.beta.databinding.FragmentInstallBinding
import org.nwtf.pe4installer.beta.storage.UsbDiskSummary
import java.util.Locale

class InstallFragment : Fragment() {
    private var _binding: FragmentInstallBinding? = null
    private val binding get() = _binding!!

    private var lastRenderedUsbKey: String = ""
    private var currentUsbList: List<UsbDiskSummary> = emptyList()
    private var suppressSpinnerCallback: Boolean = false

    private val pickIsoLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            runCatching {
                requireContext().contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            InstallerController.selectExternalIso(requireContext(), uri)
        }

    private val pickSafDirLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@registerForActivityResult
            InstallerController.startSafCopy(requireContext(), uri)
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentInstallBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupControls()
        observeState()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun setupControls() {
        binding.btnPickIso.setOnClickListener {
            pickIsoLauncher.launch(arrayOf("*/*"))
        }

        binding.btnUseEmbeddedIso.setOnClickListener {
            InstallerController.useEmbeddedIso(requireContext())
        }

        binding.toggleInstallMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val isSaf = checkedId == R.id.btnModeSaf
            binding.panelModeSaf.visibility = if (isSaf) View.VISIBLE else View.GONE
            binding.panelModeOtg.visibility = if (isSaf) View.GONE else View.VISIBLE
            if (!isSaf) {
                InstallerController.refreshUsbDevices(requireContext())
            }
        }

        binding.btnSafWrite.setOnClickListener {
            if (InstallerController.state.value.isoSource == null) {
                Toast.makeText(requireContext(), "请先选择 PE4-pre ISO 镜像文件", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            pickSafDirLauncher.launch(null)
        }

        binding.btnUsbRefresh.setOnClickListener {
            InstallerController.refreshUsbDevices(requireContext())
        }

        binding.spinnerUsbDevices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerCallback) return
                val target = currentUsbList.getOrNull(position) ?: return
                InstallerController.selectUsbDevice(target.usbDevice.deviceName)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.btnUsbGrant.setOnClickListener {
            val target = InstallerController.state.value.selectedUsb ?: return@setOnClickListener
            (activity as? MainActivity)?.requestUsbPermission(target.usbDevice)
        }

        binding.btnUsbFlash.setOnClickListener {
            val state = InstallerController.state.value
            if (state.isoSource == null) {
                Toast.makeText(requireContext(), "请先选择 PE4-pre ISO 镜像文件", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val target = state.selectedUsb ?: return@setOnClickListener
            showEraseConfirmationDialog(target)
        }

        binding.btnCancelTask.setOnClickListener {
            InstallerController.cancelActiveTask()
        }

        binding.btnDismissOutcome.setOnClickListener {
            InstallerController.clearOutcomeBanner()
        }

        binding.btnCopyLog.setOnClickListener {
            val logs = InstallerController.state.value.logs
            val text = if (logs.isEmpty()) getString(R.string.log_empty) else logs.joinToString("\n")
            copyToClipboard("NWTF PE4-pre 日志", text)
        }
    }

    private fun observeState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                InstallerController.state.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: InstallerUiState) {
        val ctx = requireContext()
        val busy = state.task.busy

        // 1. ISO Source Card
        val iso = state.isoSource
        val hasEmbedded = IsoSource.hasEmbeddedIso(ctx)
        if (iso == null) {
            binding.tvIsoName.text = getString(R.string.iso_not_selected)
            binding.tvIsoMeta.text = getString(R.string.iso_not_selected_hint)
            binding.tvIsoBadge.text = "未选择"
            binding.tvIsoBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        } else {
            binding.tvIsoName.text = iso.displayName
            val sizeStr = HashUtils.formatBytes(iso.sizeBytes)
            val pinDesc = when {
                iso.isEmbedded -> "APK 内置镜像 · SHA-256 基准已锁定"
                iso is IsoSource.External && iso.matchesOfficialPin == true -> "已校验 · 与官方 PE4-pre 完全一致"
                iso is IsoSource.External && iso.matchesOfficialPin == false -> "外部自定义镜像 · 哈希与默认基准不同"
                iso.sizeBytes == Pe4Spec.IMAGE_SIZE -> "大小匹配官方基准 · 写入时自动校验 SHA-256"
                else -> "大小与官方基准 (${HashUtils.formatBytes(Pe4Spec.IMAGE_SIZE)}) 不同"
            }
            binding.tvIsoMeta.text = "$sizeStr · $pinDesc"
            binding.tvIsoBadge.text = if (iso.isEmbedded) "内置" else "本地"
            binding.tvIsoBadge.setTextColor(ContextCompat.getColor(ctx, R.color.brand_primary))
        }
        binding.btnPickIso.isEnabled = !busy
        binding.btnUseEmbeddedIso.visibility = if (hasEmbedded && (iso == null || !iso.isEmbedded)) {
            View.VISIBLE
        } else {
            View.GONE
        }
        binding.btnUseEmbeddedIso.isEnabled = !busy

        // 2. SAF & OTG controls
        binding.btnSafWrite.isEnabled = !busy && iso != null
        binding.btnUsbRefresh.isEnabled = !busy

        renderUsbSection(state, busy, iso != null)

        // 3. Progress & Outcome & Logs
        val task = state.task
        binding.tvProgressStage.text = if (task.title.isNotEmpty() && task.busy) {
            "${task.title}：${task.stage}"
        } else {
            task.stage
        }

        if (task.busy && !task.indeterminate && task.bytesTotal > 0L) {
            binding.tvProgressMetrics.text = String.format(
                Locale.US,
                "%d%% · %.1f MB/s",
                task.percent,
                task.speedMBps
            )
        } else if (task.busy) {
            binding.tvProgressMetrics.text = "处理中…"
        } else {
            binding.tvProgressMetrics.text = ""
        }

        if (task.busy && task.indeterminate) {
            if (!binding.progressBar.isIndeterminate) {
                binding.progressBar.visibility = View.INVISIBLE
                binding.progressBar.isIndeterminate = true
                binding.progressBar.visibility = View.VISIBLE
            }
        } else {
            if (binding.progressBar.isIndeterminate) {
                binding.progressBar.visibility = View.INVISIBLE
                binding.progressBar.isIndeterminate = false
                binding.progressBar.visibility = View.VISIBLE
            }
            binding.progressBar.progress = if (task.busy || task.bytesTotal > 0L) task.percent else 0
        }

        binding.btnCancelTask.visibility = if (task.busy) View.VISIBLE else View.GONE

        when {
            !task.lastError.isNullOrBlank() -> {
                binding.boxOutcome.visibility = View.VISIBLE
                binding.boxOutcome.setBackgroundResource(R.drawable.bg_outcome_error)
                binding.tvOutcomeText.setTextColor(ContextCompat.getColor(ctx, R.color.status_danger_text))
                binding.tvOutcomeText.text = task.lastError
            }
            !task.lastOutcome.isNullOrBlank() -> {
                binding.boxOutcome.visibility = View.VISIBLE
                binding.boxOutcome.setBackgroundResource(R.drawable.bg_outcome_ok)
                binding.tvOutcomeText.setTextColor(ContextCompat.getColor(ctx, R.color.status_ok_text))
                binding.tvOutcomeText.text = task.lastOutcome
            }
            else -> {
                binding.boxOutcome.visibility = View.GONE
            }
        }

        binding.tvLogs.text = if (state.logs.isEmpty()) {
            getString(R.string.log_empty)
        } else {
            state.logs.joinToString("\n")
        }
    }

    private fun renderUsbSection(state: InstallerUiState, busy: Boolean, hasIso: Boolean) {
        val devices = state.usbDevices
        val selected = state.selectedUsb
        currentUsbList = devices

        val usbKey = devices.joinToString("|") { d ->
            "${d.usbDevice.deviceName}:${d.title}:${d.totalBytes}:${d.hasPermission}"
        } + "#${selected?.usbDevice?.deviceName.orEmpty()}"

        if (devices.isEmpty()) {
            lastRenderedUsbKey = ""
            binding.spinnerUsbDevices.visibility = View.GONE
            binding.tvUsbStatus.text = getString(R.string.usb_no_device)
            binding.btnUsbGrant.visibility = View.GONE
            binding.btnUsbFlash.visibility = View.GONE
            return
        }

        binding.spinnerUsbDevices.visibility = View.VISIBLE
        if (usbKey != lastRenderedUsbKey) {
            lastRenderedUsbKey = usbKey
            val labels = devices.map { d ->
                val cap = d.totalBytes?.let { " (${HashUtils.formatDecimalCapacity(it)})" } ?: ""
                "${d.title}$cap"
            }
            suppressSpinnerCallback = true
            val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, labels)
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            binding.spinnerUsbDevices.adapter = adapter
            val selIdx = devices.indexOfFirst { it.usbDevice.deviceName == selected?.usbDevice?.deviceName }
                .coerceAtLeast(0)
            binding.spinnerUsbDevices.setSelection(selIdx, false)
            suppressSpinnerCallback = false
        }
        binding.spinnerUsbDevices.isEnabled = !busy

        if (selected == null) return

        val vidPid = String.format(Locale.US, "%04X:%04X", selected.usbDevice.vendorId, selected.usbDevice.productId)
        val statusText = buildString {
            appendLine("设备：${selected.title} ($vidPid)")
            if (!selected.hasPermission) {
                append("状态：${getString(R.string.usb_permission_missing)}")
            } else if (selected.probeError != null) {
                append("读取失败：${selected.probeError}")
            } else {
                val cap = selected.totalBytes?.let {
                    "${HashUtils.formatDecimalCapacity(it)} (${selected.blockCount} 扇区 × ${selected.blockSize} B)"
                } ?: "正在探测容量…"
                appendLine("容量：$cap")
                if (selected.serialNumber.isNotBlank()) {
                    appendLine("序列号：${selected.serialNumber}")
                }
                append("分区检测：${selected.probe?.summary ?: "已授权"}")
            }
        }
        binding.tvUsbStatus.text = statusText

        if (!selected.hasPermission) {
            binding.btnUsbGrant.visibility = View.VISIBLE
            binding.btnUsbGrant.isEnabled = !busy
            binding.btnUsbFlash.visibility = View.GONE
        } else {
            binding.btnUsbGrant.visibility = View.GONE
            binding.btnUsbFlash.visibility = View.VISIBLE
            binding.btnUsbFlash.isEnabled = !busy && hasIso && selected.probeError == null
        }
    }

    private fun showEraseConfirmationDialog(target: UsbDiskSummary) {
        val dialogBinding = DialogConfirmEraseBinding.inflate(layoutInflater)
        val cap = target.totalBytes?.let { HashUtils.formatDecimalCapacity(it) } ?: "未知容量"
        val vidPid = String.format(Locale.US, "%04X:%04X", target.usbDevice.vendorId, target.usbDevice.productId)
        val ventoyWarning = if (target.probe?.isVentoyMbr == true) {
            "\n\n注意：检测到该 U 盘已有 Ventoy 分区！如想保留原数据，请取消并改用“保留数据 (SAF)”模式。"
        } else {
            ""
        }
        dialogBinding.tvEraseWarning.text = buildString {
            appendLine("即将彻底清空以下 USB 存储设备并重新分区安装 Ventoy ${Pe4Spec.VENTOY_VERSION} + PE4-pre：")
            appendLine()
            appendLine("· 设备：${target.title}")
            appendLine("· VID:PID：$vidPid")
            appendLine("· 容量：$cap")
            if (target.serialNumber.isNotBlank()) {
                appendLine("· 序列号：${target.serialNumber}")
            }
            append("此操作不可撤销，请确保已备份重要文件且写入期间不要拔出 U 盘。")
            append(ventoyWarning)
        }

        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.confirm_erase_title)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.confirm_erase_negative, null)
            .setPositiveButton(R.string.confirm_erase_positive) { _, _ ->
                InstallerController.startUsbVentoyInstall(requireContext(), target)
            }
            .create()

        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positive.isEnabled = false
            dialogBinding.etEraseConfirm.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    positive.isEnabled = s?.toString()?.trim().equals("ERASE", ignoreCase = true)
                }
            })
        }
        dialog.show()
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(requireContext(), R.string.toast_copied, Toast.LENGTH_SHORT).show()
    }
}
