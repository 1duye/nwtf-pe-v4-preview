package org.nwtf.pe4installer.beta.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import org.nwtf.pe4installer.beta.R
import org.nwtf.pe4installer.beta.core.HashUtils
import org.nwtf.pe4installer.beta.core.InstallerController
import org.nwtf.pe4installer.beta.core.Pe4Spec
import org.nwtf.pe4installer.beta.databinding.FragmentVerifyBinding

class VerifyFragment : Fragment() {
    private var _binding: FragmentVerifyBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentVerifyBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.tvSpecSummary.text = buildString {
            appendLine("镜像来源：GitHub Releases 最新 PE ISO（安装时联网下载）")
            appendLine("当前镜像：${InstallerController.state.value.isoSource?.displayName ?: "尚未下载"}")
            appendLine("内置引导：Ventoy ${Pe4Spec.VENTOY_VERSION}")
            append("SHA-256：以 Release 随镜像发布的清单为准")
        }

        binding.btnRunVerify.setOnClickListener {
            InstallerController.startReadOnlySelfCheck(requireContext())
        }

        binding.btnCancelVerify.setOnClickListener {
            InstallerController.cancelActiveTask()
        }

        binding.btnCopyPinSha.setOnClickListener {
            val sha = InstallerController.state.value.isoSource?.expectedSha256
            if (sha == null) {
                Toast.makeText(requireContext(), "请先下载云端镜像", Toast.LENGTH_SHORT).show()
            } else {
                copyToClipboard("PE4-pre SHA-256", sha)
            }
        }

        binding.btnCopyReport.setOnClickListener {
            val report = InstallerController.state.value.verifyReport
            val content = report.ifBlank { getString(R.string.verify_report_empty) }
            copyToClipboard("PE4-pre 自检报告", content)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                InstallerController.state.collect { state ->
                    val task = state.task
                    binding.btnRunVerify.isEnabled = !task.busy
                    binding.btnCancelVerify.visibility = if (task.busy) View.VISIBLE else View.GONE
                    binding.tvVerifyProgress.visibility = if (task.busy) View.VISIBLE else View.GONE
                    binding.progressVerify.visibility = if (task.busy) View.VISIBLE else View.GONE

                    if (task.busy) {
                        binding.tvVerifyProgress.text = if (!task.indeterminate && task.bytesTotal > 0L) {
                            "${task.stage} (${task.percent}%)"
                        } else {
                            task.stage
                        }
                        if (task.indeterminate) {
                            if (!binding.progressVerify.isIndeterminate) {
                                binding.progressVerify.visibility = View.INVISIBLE
                                binding.progressVerify.isIndeterminate = true
                                binding.progressVerify.visibility = View.VISIBLE
                            }
                        } else {
                            if (binding.progressVerify.isIndeterminate) {
                                binding.progressVerify.visibility = View.INVISIBLE
                                binding.progressVerify.isIndeterminate = false
                                binding.progressVerify.visibility = View.VISIBLE
                            }
                            binding.progressVerify.progress = task.percent
                        }
                    }

                    binding.tvVerifyReport.text = state.verifyReport.ifBlank {
                        getString(R.string.verify_report_empty)
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(requireContext(), R.string.toast_copied, Toast.LENGTH_SHORT).show()
    }
}
