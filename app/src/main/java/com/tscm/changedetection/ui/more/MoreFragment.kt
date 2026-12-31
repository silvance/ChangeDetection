package com.tscm.changedetection.ui.more

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import com.tscm.changedetection.R
import com.tscm.changedetection.databinding.FragmentMoreBinding

/**
 * Holds the screens that do not fit in the bottom bar, which takes five items
 * at most.
 */
class MoreFragment : Fragment() {

    private var _binding: FragmentMoreBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentMoreBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.btnMoreHistory.setOnClickListener { findNavController().navigate(R.id.historyFragment) }
        binding.btnMoreDiagnostics.setOnClickListener { findNavController().navigate(R.id.alternateAnalysisFragment) }
        binding.btnMoreSettings.setOnClickListener { findNavController().navigate(R.id.settingsFragment) }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
