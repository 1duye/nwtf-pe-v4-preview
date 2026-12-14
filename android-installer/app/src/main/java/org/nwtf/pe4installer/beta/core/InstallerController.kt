package org.nwtf.pe4installer.beta.core

import android.content.Context
import android.hardware.usb.UsbManager
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.nwtf.pe4installer.beta.BuildConfig
import org.nwtf.pe4installer.beta.service.InstallForegroundService
import org.nwtf.pe4installer.beta.storage.SafIsoCopier
import org.nwtf.pe4installer.beta.storage.UsbDiskSummary
import org.nwtf.pe4installer.beta.storage.UsbMassStorageDevice
import org.nwtf.pe4installer.beta.storage.VentoyAssetLoader
import org.nwtf.pe4installer.beta.storage.VentoyDiskWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class TaskProgressState(
    val busy: Boolean = false,
    val title: String = "",
    val stage: String = "就绪",
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val speedMBps: Double = 0.0,
    val indeterminate: Boolean = false,
    val lastOutcome: String? = null,
    val lastError: String? = null
) {
    val percent: Int
        get() = if (bytesTotal > 0L) ((bytesDone * 100L) / bytesTotal).toInt().coerceIn(0, 100) else 0
}

data class InstallerUiState(
    val isoSource: IsoSource? = null,
    val usbDevices: List<UsbDiskSummary> = emptyList(),
    val selectedUsbDeviceName: String? = null,
    val task: TaskProgressState = TaskProgressState(),
    val logs: List<String> = emptyList(),
    val verifyReport: String = ""
) {
    val selectedUsb: UsbDiskSummary?
        get() = usbDevices.firstOrNull { it.usbDevice.deviceName == selectedUsbDeviceName }
            ?: usbDevices.firstOrNull()
}

object InstallerController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(InstallerUiState())
    val state: StateFlow<InstallerUiState> = _state.asStateFlow()

    private var activeJob: Job? = null
    private val cancelFlag = AtomicBoolean(false)
    private val usbIoActive = AtomicBoolean(false)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun initialize(context: Context) {
        val appCtx = context.applicationContext
        if (_state.value.isoSource == null) {
            val cached = RemoteImageCache.cached(appCtx)
            if (cached != null) {
                _state.update { it.copy(isoSource = cached) }
                appendLog("发现本机缓存的最新镜像：${cached.displayName} (${HashUtils.formatBytes(cached.sizeBytes)})")
            }
        }
        refreshUsbDevices(appCtx)
    }

    fun selectExternalIso(context: Context, uri: Uri) {
        val appCtx = context.applicationContext
        try {
            val source = IsoSource.fromExternalUri(appCtx, uri)
            _state.update { it.copy(isoSource = source) }
            appendLog("已选择外部镜像：${source.displayName} (${HashUtils.formatBytes(source.sizeBytes)})")
        } catch (e: Exception) {
            appendLog("选择镜像失败：${e.message}")
            _state.update { it.copy(task = it.task.copy(lastError = e.message)) }
        }
    }

    fun downloadLatestImage(context: Context) {
        val appCtx = context.applicationContext
        launchTask(appCtx, "下载最新 PE 镜像") { updateProgress ->
            updateProgress("正在查询 GitHub 最新版本…", -1L, -1L, true)
            val image = RemoteReleaseClient.getLatest()
            appendLog("发现 ${image.releaseTag}：${image.assetName} (${HashUtils.formatBytes(image.size)})")
            val source = RemoteImageCache.download(
                context = appCtx,
                image = image,
                isCancelled = { cancelFlag.get() },
                onStage = { stage ->
                    appendLog(stage)
                    updateProgress(stage, -1L, -1L, true)
                },
                onProgress = { done, total ->
                    updateProgress("正在下载 ${image.releaseTag} 最新镜像…", done, total, false)
                }
            )
            _state.update { it.copy(isoSource = source) }
            val msg = "已下载并校验 ${image.releaseTag}：${source.displayName}（${HashUtils.formatBytes(source.sizeBytes)}）\nSHA-256：${image.sha256}"
            appendLog("最新镜像已缓存并通过 SHA-256 校验。")
            msg
        }
    }

    fun selectUsbDevice(deviceName: String) {
        _state.update { it.copy(selectedUsbDeviceName = deviceName) }
    }

    fun refreshUsbDevices(context: Context) {
        val appCtx = context.applicationContext
        scope.launch {
            if (usbIoActive.get()) return@launch
            val usbManager = appCtx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return@launch
            val rawList = UsbMassStorageDevice.findMassStorageDevices(usbManager)
            val probed = rawList.map { summary ->
                if (summary.hasPermission) {
                    UsbMassStorageDevice.probeSummary(usbManager, summary)
                } else {
                    summary
                }
            }
            _state.update { prev ->
                val kept = prev.selectedUsbDeviceName?.takeIf { name ->
                    probed.any { it.usbDevice.deviceName == name }
                }
                prev.copy(
                    usbDevices = probed,
                    selectedUsbDeviceName = kept ?: probed.firstOrNull()?.usbDevice?.deviceName
                )
            }
            appendLog("USB OTG 扫描完成：发现 ${probed.size} 个大容量存储设备")
        }
    }

    fun cancelActiveTask() {
        cancelFlag.set(true)
        activeJob?.cancel()
        appendLog("已请求取消当前任务…")
    }

    fun clearOutcomeBanner() {
        _state.update { it.copy(task = it.task.copy(lastOutcome = null, lastError = null)) }
    }

    fun startSafCopy(context: Context, treeUri: Uri) {
        val appCtx = context.applicationContext
        val iso = _state.value.isoSource ?: run {
            _state.update { it.copy(task = it.task.copy(lastError = "请先选择 PE4-pre ISO 镜像文件。")) }
            return
        }
        launchTask(appCtx, "写入 PE4-pre 到目录") { updateProgress ->
            appendLog("开始 SAF 写入：${Pe4Spec.IMAGE_NAME}（来源：${iso.displayName}）")
            val report = SafIsoCopier.copyToDirectory(
                context = appCtx,
                treeUri = treeUri,
                source = iso,
                targetFileName = Pe4Spec.IMAGE_NAME,
                isCancelled = { cancelFlag.get() },
                onStage = { stage ->
                    appendLog(stage)
                    updateProgress(stage, -1L, -1L, true)
                },
                onProgress = { done, total ->
                    updateProgress("正在写入 ${Pe4Spec.IMAGE_NAME}", done, total, false)
                }
            )
            if (report.skippedIdentical) {
                val msg = "目标目录已存在完全一致的 ${report.targetName}（SHA-256 匹配），已跳过重复写入。"
                appendLog(msg)
                msg
            } else {
                val msg = "已完成写入：${report.targetName}（${HashUtils.formatBytes(report.bytesWritten)}）\nSHA-256：${report.sha256}"
                appendLog("SAF 写入完成并校验通过：${report.sha256}")
                msg
            }
        }
    }

    fun startUsbVentoyInstall(context: Context, target: UsbDiskSummary) {
        val appCtx = context.applicationContext
        val iso = _state.value.isoSource ?: run {
            _state.update { it.copy(task = it.task.copy(lastError = "请先选择 PE4-pre ISO 镜像文件。")) }
            return
        }
        val usbManager = appCtx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        if (!usbManager.hasPermission(target.usbDevice)) {
            _state.update { it.copy(task = it.task.copy(lastError = "尚未获得该 USB 设备的 OTG 访问权限。")) }
            return
        }

        launchTask(appCtx, "制作 Ventoy + PE4-pre 启动盘") { updateProgress ->
            appendLog("开始 USB OTG 底层直写：${target.title}")
            val ventoyAssets = VentoyAssetLoader.load(appCtx)
            usbIoActive.set(true)
            val report = try {
                UsbMassStorageDevice.open(usbManager, target.usbDevice, target.interfaceIndex).use { blockDev ->
                    appendLog("已连接块设备：${blockDev.blockCount} 扇区 × ${blockDev.blockSize} B (${HashUtils.formatDecimalCapacity(blockDev.totalBytes)})")
                    iso.openStream(appCtx).use { isoStream ->
                        VentoyDiskWriter.installVentoyAndPe4(
                            device = blockDev,
                            assets = ventoyAssets,
                            isoFileName = Pe4Spec.IMAGE_NAME,
                            isoSize = iso.sizeBytes,
                            isoStream = isoStream,
                            expectedIsoSha256 = iso.expectedSha256,
                            isCancelled = { cancelFlag.get() },
                            onStage = { stage ->
                                appendLog(stage)
                                updateProgress(stage, -1L, -1L, true)
                            },
                            onProgress = { done, total ->
                                updateProgress("正在直写 ${Pe4Spec.IMAGE_NAME} 到 U 盘…", done, total, false)
                            }
                        )
                    }
                }
            } finally {
                usbIoActive.set(false)
            }
            refreshUsbDevices(appCtx)
            val msg = buildString {
                appendLine("Ventoy ${Pe4Spec.VENTOY_VERSION} 启动盘制作并校验完成！")
                appendLine("目标设备：${target.title}")
                appendLine("镜像文件：${Pe4Spec.IMAGE_NAME} (${HashUtils.formatBytes(report.exFat.fileSize)})")
                appendLine("exFAT 簇大小：${report.exFat.clusterSize / 1024} KiB")
                append("SHA-256：${report.exFat.fileSha256}")
            }
            appendLog("USB OTG 制作与回读校验全部通过。")
            msg
        }
    }

    fun startReadOnlySelfCheck(context: Context) {
        val appCtx = context.applicationContext
        launchTask(appCtx, "执行只读自检") { updateProgress ->
            val sb = StringBuilder()
            sb.appendLine("NWTF 社区 PE v4-preview 安卓安装器 自检报告")
            sb.appendLine("应用版本：v${BuildConfig.VERSION_NAME} (${BuildConfig.EDITION_LABEL})")
            sb.appendLine("时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            sb.appendLine()

            updateProgress("正在校验内置 Ventoy ${Pe4Spec.VENTOY_VERSION} 组件…", -1L, -1L, true)
            val ventoyItems = VentoyAssetLoader.verifyAll(appCtx)
            sb.appendLine("[1] 内置 Ventoy ${Pe4Spec.VENTOY_VERSION} 引导组件")
            var allVentoyOk = true
            for (item in ventoyItems) {
                if (!item.matched) allVentoyOk = false
                sb.appendLine("  ${if (item.matched) "OK  " else "FAIL"} ${item.label} (${HashUtils.formatBytes(item.sizeBytes)})")
                sb.appendLine("       SHA-256: ${item.actualHash}")
            }
            sb.appendLine()

            sb.appendLine("[2] PE4-pre ISO 镜像")
            val iso = _state.value.isoSource
            var isoOk = false
            if (iso == null) {
                sb.appendLine("  未选择镜像（可先在“安装”页点击“下载最新镜像”）")
            } else {
                updateProgress("正在计算 ${iso.displayName} 的 SHA-256…", 0L, iso.sizeBytes, false)
                val (bytes, hash) = iso.openStream(appCtx).use { stream ->
                    HashUtils.sha256Stream(
                        input = stream,
                        totalBytes = iso.sizeBytes,
                        isCancelled = { cancelFlag.get() },
                        onProgress = { done, total ->
                            updateProgress("正在校验 ${iso.displayName}…", done, total, false)
                        }
                    )
                }
                val expected = iso.expectedSha256
                val matchesExpected = expected == null || (bytes == iso.sizeBytes && hash.equals(expected, ignoreCase = true))
                isoOk = matchesExpected
                sb.appendLine("  来源：${if (iso.isDownloaded) "云端下载（本机缓存）" else "手机外部文件"} · ${iso.displayName}")
                sb.appendLine("  大小：$bytes bytes (${HashUtils.formatBytes(bytes)})")
                sb.appendLine("  SHA-256：$hash")
                sb.appendLine("  完整性与发布清单校验：${if (expected == null) "本地文件（无远端基准）" else if (matchesExpected) "通过 (MATCH)" else "失败"}")
            }
            sb.appendLine()

            sb.appendLine("[3] USB Host (OTG) 状态")
            val hasUsbHost = appCtx.packageManager.hasSystemFeature("android.hardware.usb.host")
            sb.appendLine("  系统支持 USB Host OTG：${if (hasUsbHost) "是" else "否"}")
            val usbManager = appCtx.getSystemService(Context.USB_SERVICE) as? UsbManager
            val rawDevices = if (usbManager != null) UsbMassStorageDevice.findMassStorageDevices(usbManager) else emptyList()
            if (rawDevices.isEmpty()) {
                sb.appendLine("  当前已连接的 USB 存储设备：0")
            } else {
                for (d in rawDevices) {
                    val probed = if (usbManager != null && d.hasPermission) UsbMassStorageDevice.probeSummary(usbManager, d) else d
                    val cap = probed.totalBytes?.let { HashUtils.formatDecimalCapacity(it) } ?: "需先授予 USB 权限读取容量"
                    sb.appendLine("  - ${probed.title} | $cap | ${probed.probe?.summary ?: probed.probeError ?: "未授权"}")
                }
            }
            sb.appendLine()
            val overall = if (allVentoyOk && (iso == null || isoOk)) {
                "OK (只读自检通过，未写入任何磁盘)"
            } else if (allVentoyOk) {
                "完成 (Ventoy 组件正常，外部 ISO 未与云端发布清单比对)"
            } else {
                "FAIL (检测到内置引导组件异常)"
            }
            sb.appendLine("结论：$overall")

            val reportText = sb.toString()
            _state.update { it.copy(verifyReport = reportText) }
            appendLog("只读自检完成：$overall")
            overall
        }
    }

    private fun launchTask(
        appCtx: Context,
        title: String,
        block: suspend (updateProgress: (stage: String, done: Long, total: Long, indeterminate: Boolean) -> Unit) -> String
    ) {
        if (_state.value.task.busy) return
        cancelFlag.set(false)
        val startTime = System.currentTimeMillis()
        var lastNotifTime = 0L

        _state.update {
            it.copy(
                task = TaskProgressState(
                    busy = true,
                    title = title,
                    stage = "正在准备…",
                    indeterminate = true
                )
            )
        }
        InstallForegroundService.startOrUpdate(appCtx, "NWTF PE4-pre (Beta) · $title", "正在准备…", -1)

        activeJob = scope.launch {
            try {
                val outcome = block { stage, done, total, indeterminate ->
                    val now = System.currentTimeMillis()
                    val elapsedSec = ((now - startTime) / 1000.0).coerceAtLeast(0.1)
                    val speed = if (!indeterminate && done > 0) (done / (1024.0 * 1024.0)) / elapsedSec else 0.0
                    val pct = if (!indeterminate && total > 0) ((done * 100L) / total).toInt().coerceIn(0, 100) else -1

                    _state.update { prev ->
                        prev.copy(
                            task = prev.task.copy(
                                stage = stage,
                                bytesDone = if (done >= 0) done else prev.task.bytesDone,
                                bytesTotal = if (total > 0) total else prev.task.bytesTotal,
                                speedMBps = speed,
                                indeterminate = indeterminate
                            )
                        )
                    }
                    if (now - lastNotifTime >= 800L || pct == 100 || indeterminate) {
                        val notifText = if (pct >= 0) {
                            "$stage ($pct% · ${String.format(Locale.US, "%.1f", speed)} MB/s)"
                        } else {
                            stage
                        }
                        InstallForegroundService.startOrUpdate(appCtx, "NWTF PE4-pre (Beta) · $title", notifText, pct)
                        lastNotifTime = now
                    }
                }
                _state.update { prev ->
                    prev.copy(
                        task = prev.task.copy(
                            busy = false,
                            stage = "已完成",
                            indeterminate = false,
                            bytesDone = prev.task.bytesTotal.coerceAtLeast(prev.task.bytesDone),
                            lastOutcome = outcome,
                            lastError = null
                        )
                    )
                }
            } catch (e: CancellationException) {
                appendLog("任务已取消。")
                _state.update { prev ->
                    prev.copy(
                        task = prev.task.copy(
                            busy = false,
                            stage = "已取消",
                            indeterminate = false,
                            lastError = "操作已取消"
                        )
                    )
                }
            } catch (e: Throwable) {
                val msg = e.message ?: e.javaClass.simpleName
                appendLog("错误：$msg")
                _state.update { prev ->
                    prev.copy(
                        task = prev.task.copy(
                            busy = false,
                            stage = "未完成",
                            indeterminate = false,
                            lastError = msg
                        )
                    )
                }
            } finally {
                InstallForegroundService.stop(appCtx)
                activeJob = null
            }
        }
    }

    fun appendLog(message: String) {
        val line = "[${timeFmt.format(Date())}] $message"
        _state.update { prev ->
            val updated = (prev.logs + line).takeLast(120)
            prev.copy(logs = updated)
        }
    }
}
