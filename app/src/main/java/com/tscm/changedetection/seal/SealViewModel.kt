package com.tscm.changedetection.seal

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tscm.changedetection.pairing.ManifestSigner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Signs seal records with the same Keystore key that signs Evidence Packs. */
object KeystoreSealSigner : SealSigner {
    override fun sign(payload: ByteArray): ByteArray = ManifestSigner.sign(payload)
    override fun verify(payload: ByteArray, signature: ByteArray): Boolean = ManifestSigner.verify(payload, signature)
    override fun fingerprint(): String = ManifestSigner.fingerprint()
}

class SealViewModel(app: Application) : AndroidViewModel(app) {

    private val store = SealStore(File(app.filesDir, "seals"), KeystoreSealSigner)

    private val _seals = MutableStateFlow<List<Seal>>(emptyList())
    val seals: StateFlow<List<Seal>> = _seals.asStateFlow()

    /** Where the current "make a seal" or "check a seal" attempt has got to. */
    sealed class Session {
        object Idle : Session()
        object Working : Session()
        class Enrolled(val seal: Seal, val image: Bitmap) : Session()
        class Checked(
            val seal: Seal,
            val verdict: Verdict,
            val changedCells: Int,
            val comparedCells: Int,
            /** The check photo, straightened, with differing cells outlined. */
            val marked: Bitmap,
            val reference: Bitmap,
        ) : Session()
        class NoMarks(val problem: MarkerFinder.Problem, val marksSeen: Int) : Session()
        object Unreadable : Session()
        class ReferenceDamaged(val reason: String) : Session()
        class Failed(val message: String) : Session()
    }

    private val _session = MutableStateFlow<Session>(Session.Idle)
    val session: StateFlow<Session> = _session.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _seals.value = withContext(Dispatchers.IO) { store.list() }
        }
    }

    fun clearSession() {
        if (_session.value !is Session.Working) _session.value = Session.Idle
    }

    fun canonicalFile(seal: Seal): File = store.canonicalFile(seal)

    fun enrol(name: String, photo: ByteArray) {
        if (_session.value is Session.Working) return
        _session.value = Session.Working
        viewModelScope.launch {
            _session.value = withContext(Dispatchers.Default) {
                try {
                    when (val r = SealEngine.enrol(store, name, photo)) {
                        is SealEngine.Enrolment.Saved ->
                            Session.Enrolled(r.seal, SealPhoto.forDisplay(r.canonical, r.seal.aspect))
                        is SealEngine.Enrolment.NoMarks -> Session.NoMarks(r.problem, r.marksSeen)
                        SealEngine.Enrolment.Unreadable -> Session.Unreadable
                    }
                } catch (e: Throwable) {
                    Session.Failed(e.message ?: e.javaClass.simpleName)
                }
            }
            refresh()
        }
    }

    fun check(sealId: String, photo: ByteArray) {
        if (_session.value is Session.Working) return
        _session.value = Session.Working
        viewModelScope.launch {
            _session.value = withContext(Dispatchers.Default) {
                try {
                    val seal = store.get(sealId)
                    if (seal == null) {
                        Session.Failed("This seal no longer exists.")
                    } else when (val r = SealEngine.check(store, seal, photo)) {
                        is SealEngine.Check.Done -> Session.Checked(
                            seal = r.seal,
                            verdict = r.result.verdict,
                            changedCells = r.result.changedCells,
                            comparedCells = r.result.comparedCells,
                            marked = SealPhoto.forDisplay(SealCompare.overlay(r.result), r.seal.aspect),
                            reference = SealPhoto.forDisplay(r.reference, r.seal.aspect),
                        )
                        is SealEngine.Check.NoMarks -> Session.NoMarks(r.problem, r.marksSeen)
                        SealEngine.Check.Unreadable -> Session.Unreadable
                        is SealEngine.Check.ReferenceDamaged -> Session.ReferenceDamaged(r.reason)
                    }
                } catch (e: Throwable) {
                    Session.Failed(e.message ?: e.javaClass.simpleName)
                }
            }
            refresh()
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.delete(id) }
            refresh()
        }
    }
}
