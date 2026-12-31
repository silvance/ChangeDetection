package com.tscm.changedetection.ui.seal

import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.textfield.TextInputEditText
import com.tscm.changedetection.R
import com.tscm.changedetection.collectOnLifecycle
import com.tscm.changedetection.databinding.FragmentSealsBinding
import com.tscm.changedetection.databinding.ItemSealCardBinding
import com.tscm.changedetection.seal.Seal
import com.tscm.changedetection.seal.SealViewModel
import com.tscm.changedetection.seal.Verdict
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The list of seals: make a new one, check one, read its log, delete it. */
class SealsFragment : Fragment() {

    private var _binding: FragmentSealsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: SealViewModel by activityViewModels()
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentSealsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val adapter = SealAdapter(
            scope = viewLifecycleOwner.lifecycleScope,
            dateFormat = dateFormat,
            thumbnail = { viewModel.canonicalFile(it) },
            onCheck = { seal -> openCheck(SealCheckFragment.MODE_CHECK, seal.name, seal.id) },
            onLog = { seal -> showLog(seal) },
            onDelete = { seal -> confirmDelete(seal) },
        )
        binding.recyclerSeals.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerSeals.adapter = adapter

        viewModel.seals.collectOnLifecycle(viewLifecycleOwner) { seals ->
            adapter.submitList(seals)
            binding.txtEmpty.visibility = if (seals.isEmpty()) View.VISIBLE else View.GONE
        }

        binding.btnNewSeal.setOnClickListener { askForName() }
        binding.btnSealHelp.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.dlg_seal_help_title)
                .setMessage(R.string.msg_seal_help)
                .setPositiveButton(R.string.dlg_close, null)
                .show()
        }

        viewModel.refresh()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun askForName() {
        val input = TextInputEditText(requireContext()).apply {
            hint = getString(R.string.hint_seal_name)
            setSingleLine()
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val holder = android.widget.FrameLayout(requireContext()).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.dlg_new_seal_title)
            .setView(holder)
            .setPositiveButton(R.string.dlg_next) { _, _ ->
                val typed = input.text?.toString()?.trim().orEmpty()
                val name = typed.ifEmpty { getString(R.string.label_seal_default, dateFormat.format(Date())) }
                openCheck(SealCheckFragment.MODE_ENROL, name.take(80), null)
            }
            .setNegativeButton(R.string.label_cancel, null)
            .show()
    }

    private fun openCheck(mode: String, name: String, sealId: String?) {
        viewModel.clearSession()
        findNavController().navigate(
            R.id.sealCheckFragment,
            bundleOf(
                SealCheckFragment.ARG_MODE to mode,
                SealCheckFragment.ARG_NAME to name,
                SealCheckFragment.ARG_SEAL_ID to sealId,
            )
        )
    }

    private fun showLog(seal: Seal) {
        val lines = seal.checks.asReversed().map { check ->
            getString(
                R.string.label_seal_log_line,
                dateFormat.format(Date(check.at)),
                getString(verdictLabel(check.verdict)),
                check.changedCells,
                check.comparedCells,
            )
        }
        val message = if (lines.isEmpty()) getString(R.string.msg_seal_log_empty) else lines.joinToString("\n\n")
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.dlg_seal_log_title, seal.name))
            .setMessage(message)
            .setPositiveButton(R.string.dlg_close, null)
            .show()
    }

    private fun confirmDelete(seal: Seal) {
        // A seal is the only record of what the pattern looked like: make
        // deleting it a deliberate act.
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.dlg_delete_seal_title)
            .setMessage(getString(R.string.dlg_delete_seal_msg, seal.name))
            .setPositiveButton(R.string.dlg_delete) { _, _ -> viewModel.delete(seal.id) }
            .setNegativeButton(R.string.label_cancel, null)
            .show()
    }

    companion object {
        fun verdictLabel(verdict: Verdict): Int = when (verdict) {
            Verdict.INTACT -> R.string.verdict_intact
            Verdict.SUSPECT -> R.string.verdict_suspect
            Verdict.CHANGED -> R.string.verdict_changed
            Verdict.RETAKE_GLARE, Verdict.RETAKE_BLUR -> R.string.verdict_retake
        }

        fun verdictColour(verdict: Verdict): Int = when (verdict) {
            Verdict.INTACT -> R.color.seal_ok
            Verdict.SUSPECT -> R.color.seal_warn
            Verdict.CHANGED -> R.color.seal_bad
            Verdict.RETAKE_GLARE, Verdict.RETAKE_BLUR -> R.color.seal_warn
        }
    }
}

private class SealAdapter(
    private val scope: LifecycleCoroutineScope,
    private val dateFormat: SimpleDateFormat,
    private val thumbnail: (Seal) -> File,
    private val onCheck: (Seal) -> Unit,
    private val onLog: (Seal) -> Unit,
    private val onDelete: (Seal) -> Unit,
) : ListAdapter<Seal, SealAdapter.Holder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemSealCardBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    inner class Holder(private val item: ItemSealCardBinding) : RecyclerView.ViewHolder(item.root) {
        private var loading: Job? = null

        fun bind(seal: Seal) {
            val context = item.root.context
            item.txtSealName.text = seal.name
            item.txtSealCreated.text =
                context.getString(R.string.label_seal_created, dateFormat.format(Date(seal.createdAt)))

            val last = seal.lastCheck
            if (last == null) {
                item.txtSealStatus.text = context.getString(R.string.label_seal_never_checked)
                item.txtSealStatus.setTextColor(ContextCompat.getColor(context, R.color.tscm_primary))
            } else {
                item.txtSealStatus.text = context.getString(
                    R.string.label_seal_last_check,
                    context.getString(SealsFragment.verdictLabel(last.verdict)),
                    dateFormat.format(Date(last.at)),
                    seal.checks.size,
                )
                item.txtSealStatus.setTextColor(
                    ContextCompat.getColor(context, SealsFragment.verdictColour(last.verdict))
                )
            }

            loading?.cancel()
            item.imgSealThumb.setImageBitmap(null)
            val file = thumbnail(seal)
            loading = scope.launch {
                val bitmap = withContext(Dispatchers.IO) {
                    // The canonical image is 640 px square; a quarter of that is
                    // plenty for an 80 dp thumbnail.
                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                    if (file.isFile) BitmapFactory.decodeFile(file.absolutePath, opts) else null
                }
                item.imgSealThumb.setImageBitmap(bitmap)
            }

            item.btnSealCheck.setOnClickListener { onCheck(seal) }
            item.btnSealLog.setOnClickListener { onLog(seal) }
            item.btnSealDelete.setOnClickListener { onDelete(seal) }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<Seal>() {
            override fun areItemsTheSame(a: Seal, b: Seal) = a.id == b.id
            override fun areContentsTheSame(a: Seal, b: Seal) = a == b
        }
    }
}
