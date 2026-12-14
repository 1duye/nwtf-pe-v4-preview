package org.nwtf.pe4installer.beta.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import org.nwtf.pe4installer.beta.BuildConfig
import org.nwtf.pe4installer.beta.R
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
            appendLine("镜像来源：GitHub Releases 最新 PE ISO（安装时下载）")
            append("内置引导：Ventoy ${Pe4Spec.VENTOY_VERSION}")
        }

        binding.btnAboutCopySha.setOnClickListener {
            Toast.makeText(requireContext(), "SHA-256 由最新 Release 清单提供，下载完成后显示", Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
