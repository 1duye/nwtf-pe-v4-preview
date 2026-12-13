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
import org.nwtf.pe4installer.beta.BuildConfig
import org.nwtf.pe4installer.beta.R
import org.nwtf.pe4installer.beta.core.HashUtils
import org.nwtf.pe4installer.beta.core.Pe4Spec
import org.nwtf.pe4installer.beta.databinding.FragmentAboutBinding

class AboutFragment : Fragment() {
    private var _binding: FragmentAboutBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAboutBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.tvAboutAppTitle.text = Pe4Spec.APP_TITLE
        binding.tvAboutVersionLine.text =
            "版本 v${BuildConfig.VERSION_NAME} · ${BuildConfig.EDITION_LABEL} (${Pe4Spec.APP_STAGE})"
        binding.tvAboutPackageLine.text = "包名：${BuildConfig.APPLICATION_ID}"

        binding.tvAboutSpecDetails.text = buildString {
            appendLine("发行阶段：${Pe4Spec.APP_STAGE} 测试版")
            appendLine("当前版本：v${BuildConfig.VERSION_NAME} (Code ${BuildConfig.VERSION_CODE})")
            appendLine("版本形态：${BuildConfig.EDITION_LABEL}（${BuildConfig.EDITION_DESC}）")
            appendLine("目标镜像：${Pe4Spec.IMAGE_NAME}")
            appendLine("镜像内核：${Pe4Spec.IMAGE_EDITION}")
            appendLine("基准大小：${HashUtils.formatBytes(Pe4Spec.IMAGE_SIZE)} (${Pe4Spec.IMAGE_SIZE} B)")
            appendLine("内置引导：Ventoy ${Pe4Spec.VENTOY_VERSION}")
            append("官方 SHA-256：${Pe4Spec.IMAGE_SHA256}")
        }

        binding.btnAboutCopySha.setOnClickListener {
            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return@setOnClickListener
            cm.setPrimaryClip(ClipData.newPlainText("PE4-pre SHA-256", Pe4Spec.IMAGE_SHA256))
            Toast.makeText(requireContext(), R.string.toast_copied, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
