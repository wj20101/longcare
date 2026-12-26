package com.ytone.longcare.features.nfc.vm

import com.ytone.longcare.model.PhotoAccount
import com.ytone.longcare.R
import com.ytone.longcare.common.text.ResourceTextResolver
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.model.LocationResult
import com.ytone.longcare.domain.location.LocationFailure
import com.ytone.longcare.navigation.EndOderInfo
import com.ytone.longcare.navigation.SignInMode
import com.ytone.longcare.core.ui.R as CoreUiR

enum class ScanMode {
    SYSTEM_NFC,
    EXTERNAL_RFID,
}

sealed class ReaderUiState {
    data object NotRequired : ReaderUiState()
    data object Disconnected : ReaderUiState()
    data object Ready : ReaderUiState()
    data object Reading : ReaderUiState()
    data class DeviceError(val message: String) : ReaderUiState()
}

internal fun selectScanMode(isNfcSupported: Boolean): ScanMode =
    if (isNfcSupported) ScanMode.SYSTEM_NFC else ScanMode.EXTERNAL_RFID

data class PendingNfcData(
    val orderKey: OrderKey,
    val signInMode: SignInMode,
    val endOderInfo: EndOderInfo?,
    val tagId: String,
)

data class PendingNfcScan(
    val orderKey: OrderKey,
    val signInMode: SignInMode,
    val endOderInfo: EndOderInfo?,
    val tagId: String,
)

internal data class NfcWorkflowIdentity(
    val orderKey: OrderKey,
    val signInMode: SignInMode,
    val endOderInfo: EndOderInfo?,
)

enum class NfcLoadingReason {
    CHECKING_INFORMATION,
    CARD_RECOGNIZED_FETCHING_LOCATION,
    WAITING_FOR_LOCATION_PERMISSION,
    FETCHING_LOCATION,
    SUBMITTING,
}

sealed class NfcSignInUiState {
    data class Loading(
        val reason: NfcLoadingReason = NfcLoadingReason.SUBMITTING
    ) : NfcSignInUiState()
    data class Success(val endOrderSuccessData: EndOrderSuccessData? = null) : NfcSignInUiState()
    data class Error(
        val message: String,
        val occurrenceId: Long = System.nanoTime(),
        val buglyReported: Boolean = false,
        val needsPhotoUpload: Boolean = false,
    ) : NfcSignInUiState()
    data object Initial : NfcSignInUiState()
    data class ShowConfirmDialog(
        val message: String,
        val endOrderParams: EndOrderParams,
    ) : NfcSignInUiState()
}

data class EndOrderSuccessData(
    val trueServiceTime: Int
)

data class EndOrderParams(
    val orderKey: OrderKey,
    val nfcDeviceId: String,
    val porjectIdList: List<Int>,
    val photoAccount: PhotoAccount,
    val endType: Int
)

sealed class LocationRequestResult {
    data class Coordinates(val location: LocationResult) : LocationRequestResult()
    data class Error(
        val message: String,
        val buglyReported: Boolean = false,
        val reason: LocationFailure? = null,
        val location: LocationResult? = null,
    ) : LocationRequestResult()
    data object PermissionRequired : LocationRequestResult()
}

internal data class NfcUserMessages(
    val networkError: String,
    val orderDetailLoadFailed: String,
    val bindLocationFailed: String,
    val locationUnavailable: String,
    val workflowInterrupted: String = locationUnavailable,
    val submissionInterrupted: String = networkError,
    val photosRequired: String = networkError,
)

internal fun ResourceTextResolver.nfcUserMessages(): NfcUserMessages = NfcUserMessages(
    networkError = text(CoreUiR.string.common_network_error_retry),
    orderDetailLoadFailed = text(R.string.nfc_order_detail_load_failed),
    bindLocationFailed = text(R.string.nfc_bind_location_failed),
    locationUnavailable = text(R.string.nfc_location_unavailable),
    workflowInterrupted = text(R.string.nfc_workflow_interrupted),
    submissionInterrupted = text(R.string.nfc_submission_interrupted),
    photosRequired = text(R.string.service_checkout_photos_incomplete),
)
