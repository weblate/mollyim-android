package im.molly.unifiedpush.components.settings.app.notifications

import android.content.Context
import android.net.Uri
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DecodeFormat
import im.molly.unifiedpush.MollySocketRepository
import im.molly.unifiedpush.enrollment.CompactPairingOffer
import im.molly.unifiedpush.enrollment.PairingTransport
import im.molly.unifiedpush.enrollment.EnrollmentFile
import im.molly.unifiedpush.model.MollySocket
import im.molly.unifiedpush.recovery.RemoteRecoveryProtocol
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.schedulers.Schedulers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.signal.core.util.logging.Log
import org.signal.core.util.toOptional
import org.signal.qr.QrProcessor

/**
 * A collection of functions to help with scanning QR codes for MollySocket.
 */
object MollySocketQrScanRepository {
  private const val TAG = "MollySocketQrScanRepository"

  /**
   * Resolves QR data to a MollySocket link URI, coercing it to a standard set of [QrScanResult]s.
   */
  fun lookupQrLink(data: String, allowExpiredForRouting: Boolean = true): Single<QrScanResult> {
    // Pairing offers are strict JSON and need no network lookup. Keep add_receiver parseable so
    // the settings flow can reject the reserved intent with specific copy before any mutation.
    val trimmed = data.trim()
    if (trimmed.startsWith("{") || CompactPairingOffer.isCompactOffer(trimmed)) {
      return Single.fromCallable {
        parsePairingOffer(trimmed, allowExpiredForRouting = allowExpiredForRouting)
      }.subscribeOn(Schedulers.computation())
    }
    if (data.startsWith('\uFEFF')) {
      return Single.just(QrScanResult.InvalidData)
    }
    val uri = Uri.parse(data)
    return when (val mollySocket = MollySocket.parseLink(uri)) {
      is MollySocket.AirGapped -> {
        Single.just(QrScanResult.Success(data))
      }

      is MollySocket.WebServer -> {
        checkMollySocketServer(mollySocket.url).map { found ->
          if (found) {
            QrScanResult.Success(data)
          } else {
            // TODO add network check
            QrScanResult.NotFound(mollySocket.url)
          }
        }.subscribeOn(Schedulers.io())
      }

      else -> Single.just(QrScanResult.InvalidData)
    }
  }

  /** Accepts only the public key that Collie Pack shows for remote lock and erase. */
  fun lookupRemoteControlKey(data: String): Single<QrScanResult> {
    val key = data.trim()
    return Single.just(if (RemoteRecoveryProtocol.parseCanonicalPublicKey(key) != null) QrScanResult.Success(key) else QrScanResult.InvalidData)
  }

  internal fun parsePairingOffer(
    data: String,
    nowSeconds: Long = System.currentTimeMillis() / 1000,
    allowExpiredForRouting: Boolean = true,
  ): QrScanResult = runCatching {
    val normalized = if (CompactPairingOffer.isCompactOffer(data)) {
      CompactPairingOffer.decodeToTransportJson(data)
    } else {
      data
    }
    PairingTransport.parse(normalized, nowSeconds, allowExpiredForRouting = allowExpiredForRouting)
    normalized
  }.fold(
    onSuccess = { normalized -> QrScanResult.Success(normalized) },
    onFailure = { error ->
      when ((error as? EnrollmentFile.Invalid)?.code) {
        "invalid_submit_url" -> QrScanResult.InvalidPairingDestination
        "session_expired" -> QrScanResult.ExpiredPairingOffer
        else -> QrScanResult.InvalidData
      }
    },
  )

  private fun checkMollySocketServer(url: String): Single<Boolean> {
    return Single
      .fromCallable {
        runCatching {
          MollySocketRepository.discoverMollySocketServer(url.toHttpUrl())
        }.getOrElse { e ->
          Log.e(TAG, "Cannot discover MollySocket", e)
          false
        }
      }.subscribeOn(Schedulers.io())
  }

  fun scanImageUriForQrCode(context: Context, uri: Uri, lookup: (String) -> Single<QrScanResult>): Single<QrScanResult> {
    val loadBitmap = Glide.with(context)
      .asBitmap()
      .format(DecodeFormat.PREFER_ARGB_8888)
      .load(uri)
      .submit()

    return Single.fromFuture(loadBitmap)
      .map { QrProcessor().getScannedData(it).toOptional() }
      .flatMap {
        if (it.isPresent) {
          lookup(it.get())
        } else {
          Single.just(QrScanResult.QrNotFound)
        }
      }
      .subscribeOn(Schedulers.io())
  }
}
