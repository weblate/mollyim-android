package im.molly.unifiedpush.components.settings.app.notifications

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.kotlin.plusAssign
import io.reactivex.rxjava3.kotlin.subscribeBy

class MollySocketQrScannerViewModel : ViewModel() {

  private val _state = mutableStateOf(ScannerState(qrScanResult = null, indeterminateProgress = false))
  val state: State<ScannerState> = _state

  private val disposables = CompositeDisposable()
  /** Set when the scanner was opened to pair remote lock and erase. */
  var remoteControlKey = false

  private var requestGeneration = 0L
  private var manualEntryOwnsScanner = false
  private var manualLookupDisposable: Disposable? = null

  fun onManualEntryStarted() {
    if (manualEntryOwnsScanner) return
    cancelManualLookup()
    manualEntryOwnsScanner = true
    requestGeneration += 1
    _state.value = state.value.copy(
      qrScanResult = null,
      indeterminateProgress = false,
      manualLookupError = null,
      manualLookupInProgress = false
    )
  }

  fun onManualInputChanged() {
    if (state.value.manualLookupError != null) {
      _state.value = state.value.copy(manualLookupError = null)
    }
  }

  fun onManualEntryDismissed() {
    cancelManualLookup()
    manualEntryOwnsScanner = false
    requestGeneration += 1
    _state.value = state.value.copy(
      indeterminateProgress = false,
      manualLookupError = null,
      manualLookupInProgress = false
    )
  }

  fun onQrScanned(data: String) {
    if (manualEntryOwnsScanner) return
    val generation = ++requestGeneration
    _state.value = state.value.copy(indeterminateProgress = true)

    disposables += lookup(data)
      .observeOn(AndroidSchedulers.mainThread())
      .subscribe { result ->
        if (generation != requestGeneration || manualEntryOwnsScanner) return@subscribe
        _state.value = state.value.copy(qrScanResult = result, indeterminateProgress = false)
      }
  }

  fun onManualLinkSubmitted(data: String) {
    cancelManualLookup()
    manualEntryOwnsScanner = true
    val generation = ++requestGeneration
    _state.value = state.value.copy(
      qrScanResult = null,
      indeterminateProgress = true,
      manualLookupError = null,
      manualLookupInProgress = true
    )

    manualLookupDisposable = lookup(data, allowExpiredForRouting = false)
      .observeOn(AndroidSchedulers.mainThread())
      .subscribe { result ->
        if (generation != requestGeneration || !manualEntryOwnsScanner) return@subscribe
        manualLookupDisposable = null
        _state.value = if (result is QrScanResult.Success) {
          state.value.copy(qrScanResult = result, indeterminateProgress = false, manualLookupInProgress = false)
        } else {
          state.value.copy(qrScanResult = null, indeterminateProgress = false, manualLookupError = result, manualLookupInProgress = false)
        }
      }
    disposables += checkNotNull(manualLookupDisposable)
  }

  private fun lookup(data: String): Single<QrScanResult> = lookup(data, allowExpiredForRouting = true)

  private fun lookup(data: String, allowExpiredForRouting: Boolean): Single<QrScanResult> =
    if (remoteControlKey) {
      MollySocketQrScanRepository.lookupRemoteControlKey(data)
    } else {
      MollySocketQrScanRepository.lookupQrLink(data, allowExpiredForRouting)
    }

  private fun cancelManualLookup() {
    manualLookupDisposable?.dispose()
    manualLookupDisposable = null
  }

  fun onQrImageSelected(context: Context, uri: Uri) {
    if (manualEntryOwnsScanner) return
    val generation = ++requestGeneration
    _state.value = state.value.copy(indeterminateProgress = true)

    disposables += MollySocketQrScanRepository.scanImageUriForQrCode(context, uri, ::lookup)
      .observeOn(AndroidSchedulers.mainThread())
      .subscribeBy { result ->
        if (generation != requestGeneration || manualEntryOwnsScanner) return@subscribeBy
        _state.value = state.value.copy(qrScanResult = result, indeterminateProgress = false)
      }
  }

  override fun onCleared() {
    cancelManualLookup()
    disposables.clear()
  }

  data class ScannerState(
    val qrScanResult: QrScanResult?,
    val indeterminateProgress: Boolean,
    val manualLookupError: QrScanResult? = null,
    val manualLookupInProgress: Boolean = false
  )
}
