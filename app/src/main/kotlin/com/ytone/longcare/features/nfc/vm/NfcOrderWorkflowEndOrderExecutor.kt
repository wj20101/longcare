package com.ytone.longcare.features.nfc.vm

import com.ytone.longcare.model.result.ApiResult
import com.ytone.longcare.domain.order.OrderRepository
import com.ytone.longcare.domain.order.ServiceOrderLifecycle
import com.ytone.longcare.model.LocationResult
import com.ytone.longcare.model.PhotoCheckout
import com.ytone.longcare.domain.location.LocationFailure
import com.ytone.longcare.domain.repository.CheckoutLocationRejected
import com.ytone.longcare.domain.repository.UnconfirmedCheckout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun executeEndOrderRequest(
    serviceOrderLifecycle: ServiceOrderLifecycle,
    orderRepository: OrderRepository,
    completionDelegate: NfcOrderCompletionDelegate,
    uiState: MutableStateFlow<NfcSignInUiState>,
    checkout: PhotoCheckout,
    nfcDeviceId: String,
    projectIdList: List<Int>,
    onLocationRejected: (LocationFailure) -> Unit,
    location: LocationResult,
    endType: Int,
    userMessages: NfcUserMessages,
    diagnostics: EndOrderDiagnostics = EndOrderDiagnostics(checkout.order, "submit"),
) {
    // Capture sample age at dispatch, rather than adding network latency to the evidence.
    diagnostics.captureLocation(location)
    val result = diagnostics.measure("submit") {
        orderRepository.endOrder(
            checkout = checkout, nfcDeviceId = nfcDeviceId, projectIdList = projectIdList,
            location = location, endType = endType,
        )
    }
    currentCoroutineContext().ensureActive()
    if (!completionDelegate.isCurrent(checkout.account)) return
    when (result) {
        is ApiResult.Success -> {
            val cleanedUp = diagnostics.measure("completion") {
                completionDelegate.complete(checkout.order, checkout.account, serviceOrderLifecycle)
            }
            // Local cleanup deliberately finishes non-cancellably, but a detached/changed
            // workflow must not receive this old request's success afterwards.
            currentCoroutineContext().ensureActive()
            if (!completionDelegate.isCurrent(checkout.account)) return
            uiState.value = NfcSignInUiState.Success(
                endOrderSuccessData = EndOrderSuccessData(
                    trueServiceTime = result.data.trueServiceTime
                )
            )
            diagnostics.finish(if (cleanedUp) "success" else "success_cleanup_failed")
        }

        is ApiResult.Exception -> {
            diagnostics.finish("api_exception", throwable = result.exception, isError = true)
            when (val error = result.exception) {
                is CheckoutLocationRejected -> onLocationRejected(error.failure)
                is UnconfirmedCheckout -> uiState.value = reportedNfcError(userMessages.submissionInterrupted)
                else -> uiState.value = reportedNfcError(userMessages.networkError)
            }
        }

        is ApiResult.Failure -> {
            diagnostics.finish("api_failure", failure = result, isError = true)
            uiState.value = reportedNfcError(result.message)
        }
    }
}
