package com.tscm.changedetection.ui.seal

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.navigation.fragment.findNavController
import com.tscm.changedetection.R
import com.tscm.changedetection.collectOnLifecycle
import com.tscm.changedetection.databinding.FragmentSealCheckBinding
import com.tscm.changedetection.seal.MarkerFinder
import com.tscm.changedetection.seal.SealViewModel
import com.tscm.changedetection.seal.SealViewModel.Session
import com.tscm.changedetection.seal.Verdict
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Camera and result screen for seals. In [MODE_ENROL] the photo becomes a new
 * seal's reference; in [MODE_CHECK] it is compared against an existing seal.
 */
class SealCheckFragment : Fragment() {

    private var _binding: FragmentSealCheckBinding? = null
    private val binding get() = _binding!!

    private val viewModel: SealViewModel by activityViewModels()

    private var imageCapture: ImageCapture? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private lateinit var cameraExecutor: ExecutorService

    private var cameraStarting = false
    private var permissionRequested = false

    /** While a check result is on screen: is the reference showing instead of the new photo? */
    private var showingReference = false

    private val mode: String get() = arguments?.getString(ARG_MODE) ?: MODE_CHECK
    private val sealName: String get() = arguments?.getString(ARG_NAME).orEmpty()
    private val sealId: String? get() = arguments?.getString(ARG_SEAL_ID)

    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else Toast.makeText(requireContext(), R.string.msg_seal_camera_denied, Toast.LENGTH_LONG).show()
        }

    private val pickPhoto =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            uri?.let { importPhoto(it) }
        }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentSealCheckBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        cameraExecutor = Executors.newSingleThreadExecutor()

        binding.txtTitle.text = getString(
            if (mode == MODE_ENROL) R.string.title_seal_new else R.string.title_seal_check,
            sealName,
        )

        binding.btnShutter.setOnClickListener { takePhoto() }
        binding.btnImport.setOnClickListener { pickPhoto.launch("image/*") }
        binding.btnRetake.setOnClickListener { viewModel.clearSession() }
        binding.btnDone.setOnClickListener {
            viewModel.clearSession()
            findNavController().popBackStack()
        }
        binding.btnFlip.setOnClickListener {
            showingReference = !showingReference
            (viewModel.session.value as? Session.Checked)?.let { showCheckImage(it) }
        }

        viewModel.session.collectOnLifecycle(viewLifecycleOwner) { render(it) }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        stopCamera()
        cameraExecutor.shutdown()
        _binding = null
    }

    // ── Getting a photo ───────────────────────────────────────────────────────

    private fun submit(photo: ByteArray) {
        if (mode == MODE_ENROL) {
            viewModel.enrol(sealName, photo)
        } else {
            val id = sealId
            if (id == null) findNavController().popBackStack() else viewModel.check(id, photo)
        }
    }

    private fun importPhoto(uri: Uri) {
        try {
            val bytes = requireContext().contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IllegalStateException("could not open the file")
            submit(bytes)
        } catch (e: Exception) {
            Toast.makeText(requireContext(), getString(R.string.detail_unreadable), Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Starts the preview if it is not running. [userAsked] is true when the
     * user tapped the shutter: the permission prompt is raised unprompted only
     * once per visit, so someone who refused the camera and imports photos
     * instead is not asked again every time this screen comes back.
     */
    private fun ensureCamera(userAsked: Boolean = false) {
        if (imageCapture != null || cameraStarting) return
        val granted = ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            startCamera()
        } else if (userAsked || !permissionRequested) {
            permissionRequested = true
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        cameraStarting = true
        val future = ProcessCameraProvider.getInstance(requireContext())
        future.addListener({
            cameraStarting = false
            // The view may be gone by the time the provider is ready.
            if (_binding == null) return@addListener
            // A phone with no usable camera fails here; importing still works.
            val provider = try {
                future.get()
            } catch (e: Exception) {
                Toast.makeText(requireContext(), "Camera failed: ${e.message}", Toast.LENGTH_SHORT).show()
                return@addListener
            }
            cameraProvider = provider

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.viewFinder.surfaceProvider)
            }
            // Bead-level detail matters more than shutter lag here. No flash:
            // it puts a reflection in the middle of the window.
            val capture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setFlashMode(ImageCapture.FLASH_MODE_OFF)
                .build()
            // The screen may have moved on to a result while the camera was starting.
            if (binding.viewFinder.visibility != View.VISIBLE) return@addListener
            try {
                provider.unbindAll()
                provider.bindToLifecycle(viewLifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
                imageCapture = capture
            } catch (e: Exception) {
                Toast.makeText(requireContext(), "Camera failed: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }

    private fun stopCamera() {
        cameraProvider?.unbindAll()
        imageCapture = null
    }

    private fun takePhoto() {
        val capture = imageCapture ?: run {
            ensureCamera(userAsked = true)
            return
        }
        binding.btnShutter.isEnabled = false
        capture.takePicture(
            cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    image.close()
                    activity?.runOnUiThread {
                        if (_binding == null) return@runOnUiThread
                        binding.btnShutter.isEnabled = true
                        submit(bytes)
                    }
                }

                override fun onError(exc: ImageCaptureException) {
                    activity?.runOnUiThread {
                        if (_binding == null) return@runOnUiThread
                        binding.btnShutter.isEnabled = true
                        Toast.makeText(requireContext(), "Capture failed: ${exc.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }

    // ── Showing where things stand ────────────────────────────────────────────

    private fun render(session: Session) {
        when (session) {
            Session.Idle -> showCamera(getString(R.string.instruct_seal_capture))
            Session.Working -> {
                stopCamera()
                binding.viewFinder.visibility = View.GONE
                binding.imgSeal.visibility = View.GONE
                binding.txtShowing.visibility = View.GONE
                binding.progress.visibility = View.VISIBLE
                binding.txtVerdict.visibility = View.GONE
                binding.txtDetail.visibility = View.GONE
                binding.rowCapture.visibility = View.GONE
                binding.rowResult.visibility = View.GONE
                binding.txtInstructions.text = getString(R.string.msg_seal_working)
            }
            is Session.Enrolled -> {
                showResult(
                    verdict = getString(R.string.verdict_reference_saved),
                    colour = R.color.seal_ok,
                    detail = getString(R.string.detail_reference_saved),
                    canRetake = false,
                    canFlip = false,
                )
                binding.imgSeal.setImageBitmap(session.image)
                binding.imgSeal.visibility = View.VISIBLE
            }
            is Session.Checked -> {
                val retake = session.verdict == Verdict.RETAKE_GLARE || session.verdict == Verdict.RETAKE_BLUR
                showResult(
                    verdict = getString(SealsFragment.verdictLabel(session.verdict)),
                    colour = SealsFragment.verdictColour(session.verdict),
                    detail = when (session.verdict) {
                        Verdict.INTACT -> getString(R.string.detail_intact, session.comparedCells)
                        Verdict.SUSPECT ->
                            getString(R.string.detail_suspect, session.changedCells, session.comparedCells)
                        Verdict.CHANGED ->
                            getString(R.string.detail_changed, session.changedCells, session.comparedCells)
                        Verdict.RETAKE_GLARE -> getString(R.string.detail_retake_glare)
                        Verdict.RETAKE_BLUR -> getString(R.string.detail_retake_blur)
                    },
                    // An answer is an answer; a retake verdict is not one yet.
                    canRetake = true,
                    canFlip = !retake,
                )
                showCheckImage(session)
            }
            is Session.NoMarks -> showCamera(
                when (session.problem) {
                    MarkerFinder.Problem.TOO_FEW_MARKS ->
                        getString(R.string.detail_marks_too_few, session.marksSeen.coerceAtMost(3))
                    MarkerFinder.Problem.BAD_GEOMETRY -> getString(R.string.detail_marks_geometry)
                    MarkerFinder.Problem.TOO_FAR_AWAY -> getString(R.string.detail_marks_too_far)
                },
                warning = true,
            )
            Session.Unreadable -> showCamera(getString(R.string.detail_unreadable), warning = true)
            is Session.ReferenceDamaged -> showResult(
                verdict = getString(R.string.verdict_reference_damaged),
                colour = R.color.seal_bad,
                detail = getString(R.string.detail_reference_damaged, session.reason),
                canRetake = false,
                canFlip = false,
            )
            is Session.Failed -> showResult(
                verdict = getString(R.string.verdict_failed),
                colour = R.color.seal_warn,
                detail = session.message,
                canRetake = true,
                canFlip = false,
            )
        }
    }

    /** Live preview with the shutter, and a line of guidance above it. */
    private fun showCamera(guidance: String, warning: Boolean = false) {
        showingReference = false
        binding.txtInstructions.text = guidance
        binding.txtInstructions.setTextColor(
            ContextCompat.getColor(requireContext(), if (warning) R.color.seal_warn else R.color.white)
        )
        binding.viewFinder.visibility = View.VISIBLE
        binding.imgSeal.visibility = View.GONE
        binding.imgSeal.setImageBitmap(null)
        binding.txtShowing.visibility = View.GONE
        binding.progress.visibility = View.GONE
        binding.txtVerdict.visibility = View.GONE
        binding.txtDetail.visibility = View.GONE
        binding.rowCapture.visibility = View.VISIBLE
        binding.rowResult.visibility = View.GONE
        ensureCamera()
    }

    private fun showResult(verdict: String, colour: Int, detail: String, canRetake: Boolean, canFlip: Boolean) {
        stopCamera()
        binding.txtInstructions.text = ""
        binding.viewFinder.visibility = View.GONE
        binding.imgSeal.visibility = View.GONE
        binding.txtShowing.visibility = View.GONE
        binding.progress.visibility = View.GONE
        binding.txtVerdict.text = verdict
        binding.txtVerdict.setTextColor(ContextCompat.getColor(requireContext(), colour))
        binding.txtVerdict.visibility = View.VISIBLE
        binding.txtDetail.text = detail
        binding.txtDetail.visibility = View.VISIBLE
        binding.rowCapture.visibility = View.GONE
        binding.rowResult.visibility = View.VISIBLE
        binding.btnRetake.visibility = if (canRetake) View.VISIBLE else View.GONE
        binding.btnFlip.visibility = if (canFlip) View.VISIBLE else View.GONE
    }

    /** Flips between the new photo and the reference so the eye can catch what moved. */
    private fun showCheckImage(session: Session.Checked) {
        binding.imgSeal.setImageBitmap(if (showingReference) session.reference else session.marked)
        binding.imgSeal.visibility = View.VISIBLE
        binding.txtShowing.text = getString(
            if (showingReference) R.string.label_seal_showing_reference else R.string.label_seal_showing_current
        )
        binding.txtShowing.visibility = View.VISIBLE
        binding.btnFlip.text = getString(
            if (showingReference) R.string.btn_seal_show_current else R.string.btn_seal_show_reference
        )
    }

    companion object {
        const val ARG_MODE = "mode"
        const val ARG_NAME = "name"
        const val ARG_SEAL_ID = "sealId"
        const val MODE_ENROL = "enrol"
        const val MODE_CHECK = "check"
    }
}
