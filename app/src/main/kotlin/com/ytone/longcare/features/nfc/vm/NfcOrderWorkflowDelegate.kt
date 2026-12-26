package com.ytone.longcare.features.nfc.vm

import com.ytone.longcare.domain.order.OrderRepository
import com.ytone.longcare.domain.order.ServiceOrderLifecycle
import com.ytone.longcare.R
import com.ytone.longcare.domain.repository.OrderDetailRepository
import com.ytone.longcare.domain.repository.OrderPhotoCheckout
import com.ytone.longcare.domain.repository.UnconfirmedCheckout
import com.ytone.longcare.model.CheckoutPreparation
import com.ytone.longcare.model.PhotoAccount
import com.ytone.longcare.model.PhotoEntryAccount
import com.ytone.longcare.model.PhotoCheckout
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import com.ytone.longcare.features.servicecountdown.domain.ServiceCountdownSystemGateway
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.model.LocationResult
import com.ytone.longcare.domain.location.LocationFacade
import com.ytone.longcare.domain.location.LocationFailure
import com.ytone.longcare.common.text.ResourceTextResolver
import com.ytone.longcare.common.utils.messageRes
import com.ytone.longcare.navigation.EndOderInfo
import com.ytone.longcare.navigation.ServiceCompleteData
import com.ytone.longcare.navigation.SignInMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun applyUserVisibleNfcError(
    uiState: MutableStateFlow<NfcSignInUiState>,
    message: String,
    source: String,
    orderKey: OrderKey? = null,
    signInMode: SignInMode? = null,
    nfcDeviceId: String? = null,
    buglyAlreadyReported: Boolean = false,
    extras: Map<String, Any?> = emptyMap(),
    reporter: (NfcUserVisibleErrorReport) -> Unit = ::sendNfcUserVisibleErrorReport,
) {
    uiState.value = if (buglyAlreadyReported) {
        reportedNfcError(message)
    } else {
        reportUserVisibleNfcError(
            message = message,
            source = source,
            orderKey = orderKey,
            signInMode = signInMode,
            nfcDeviceId = nfcDeviceId,
            extras = extras,
            reporter = reporter,
        )
    }
}

internal class NfcOrderWorkflowDelegate(
    private val locationFacade: LocationFacade,
    private val textResolver: ResourceTextResolver,
    private val serviceOrderLifecycle: ServiceOrderLifecycle,
    private val orderRepository: OrderRepository,
    private val unifiedOrderRepository: OrderDetailRepository,
    private val checkouts: OrderPhotoCheckout,
    private val serviceCountdownSystemGateway: ServiceCountdownSystemGateway,
    private val uiState: MutableStateFlow<NfcSignInUiState>,
    private val userMessages: NfcUserMessages,
    private val submissionScope: CoroutineScope,
) {
    private val completionDelegate = NfcOrderCompletionDelegate(
        unifiedOrderRepository = unifiedOrderRepository,
        checkouts = checkouts,
        serviceCountdownSystemGateway = serviceCountdownSystemGateway,
    )
    private val entryAccount = PhotoEntryAccount(checkouts.currentAccount())
    fun accountForRoute(owner: String?) = entryAccount.current(owner, checkouts.currentAccount())

    private var pendingEndOrder: EndOrderParams? = null
    private var submission: Deferred<Unit>? = null
    val hasLiveSubmission: Boolean get() = submission?.isActive == true
    fun cancelSubmission() { submission?.cancel() }
    val hasPendingEndLocation: Boolean get() = pendingEndOrder != null

    suspend fun startOrder(
        orderKey: OrderKey,
        nfcDeviceId: String,
        location: LocationResult
    ): Boolean {
        if (!validateLocation(location, orderKey, SignInMode.START_ORDER, "start_check")) return false
        performStartOrderWorkflow(
            orderRepository = orderRepository,
            orderKey = orderKey,
            nfcDeviceId = nfcDeviceId,
            location = location,
            uiState = uiState,
            userMessages = userMessages,
        )
        return true
    }

    suspend fun endOrder(
        orderKey: OrderKey,
        nfcDeviceId: String,
        projectIdList: List<Int>,
        account: PhotoAccount,
        endType: Int = 1,
        onPrecheckFinished: () -> Unit = {},
        requestLocation: suspend () -> LocationRequestResult = ::acquireLocation,
    ) {
        pendingEndOrder = null
        if (projectIdList.isEmpty()) {
            onPrecheckFinished()
            uiState.value = reportedNfcError(textResolver.text(R.string.end_service_selection_required))
            return
        }
        uiState.value = NfcSignInUiState.Loading(NfcLoadingReason.CHECKING_INFORMATION)
        // CheckEndOrder 不接收坐标。预检和确认完成后才采集本次提交的位置。
        withEndOrderDiagnostics(orderKey, "scan") { diagnostics ->
            if (!hasAccount(account) || handleExisting(checkouts.existing(orderKey, account), orderKey, account)) return@withEndOrderDiagnostics
            val params = EndOrderParams(orderKey, nfcDeviceId, projectIdList, account, endType)
            performEndOrderWorkflow(
                orderRepository, params, uiState, onPrecheckFinished,
                onCheckSuccess = { executeEndOrder(params, requestLocation, diagnostics) },
                userMessages = userMessages, diagnostics = diagnostics,
            )
        }
    }

    suspend fun confirmEndOrder(
        params: EndOrderParams,
        requestLocation: suspend () -> LocationRequestResult = ::acquireLocation,
    ) {
        withEndOrderDiagnostics(params.orderKey, "confirmation") { diagnostics ->
            executeEndOrder(params, requestLocation, diagnostics)
        }
    }

    suspend fun retryEndLocation(requestLocation: suspend () -> LocationRequestResult) {
        pendingEndOrder?.let { params ->
            withEndOrderDiagnostics(params.orderKey, "location_retry") { diagnostics ->
                executeEndOrder(params, requestLocation, diagnostics)
            }
        }
    }

    fun locationPermissionDenied() {
        if (pendingEndOrder != null) uiState.value = reportedNfcError(textResolver.text(LocationFailure.PERMISSION.messageRes()))
    }

    fun cancelEndOrder() {
        pendingEndOrder = null
        uiState.value = NfcSignInUiState.Initial
    }

    fun resetState() {
        pendingEndOrder = null
        uiState.value = NfcSignInUiState.Initial
    }

    fun showError(
        message: String,
        source: String = "nfc_order_workflow_show_error",
        orderKey: OrderKey? = null,
        signInMode: SignInMode? = null,
        nfcDeviceId: String? = null,
        buglyAlreadyReported: Boolean = false,
        extras: Map<String, Any?> = emptyMap(),
    ) {
        applyUserVisibleNfcError(
            uiState = uiState,
            message = message,
            source = source,
            orderKey = orderKey,
            signInMode = signInMode,
            nfcDeviceId = nfcDeviceId,
            buglyAlreadyReported = buglyAlreadyReported,
            extras = extras,
        )
    }

    fun showLocationFailure(failure: LocationFailure) = showError(textResolver.text(failure.messageRes()))

    fun buildServiceCompleteDataFromCache(
        orderKey: OrderKey,
        endOderInfo: EndOderInfo?,
        trueServiceTime: Int
    ): ServiceCompleteData = completionDelegate.buildServiceCompleteDataFromCache(
        orderKey = orderKey,
        endOderInfo = endOderInfo,
        trueServiceTime = trueServiceTime
    )

    private suspend fun executeEndOrder(
        params: EndOrderParams,
        requestLocation: suspend () -> LocationRequestResult,
        diagnostics: EndOrderDiagnostics,
    ) {
        if (!hasAccount(params.photoAccount)) return
        pendingEndOrder = params
        uiState.value = NfcSignInUiState.Loading(NfcLoadingReason.CHECKING_INFORMATION)
        val preparation = withContext(NonCancellable) { checkouts.prepare(params.orderKey, params.photoAccount) }
        if (preparation !is CheckoutPreparation.Ready) {
            pendingEndOrder = null
            handleExisting(preparation, params.orderKey, params.photoAccount)
            return
        }
        try {
            currentCoroutineContext().ensureActive()
            submitWithLocation(params, preparation.checkout, requestLocation, diagnostics)
        } finally {
            // Only PREPARED can be released here. The transport settles every started submission.
            withContext(NonCancellable) { checkouts.releasePreparation(preparation.checkout) }
        }
    }

    suspend fun runFromUi(action: suspend () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // The diagnostics boundary has already recorded the failure. Keep the NFC collector alive.
            val message = if (error is UnconfirmedCheckout) userMessages.submissionInterrupted else userMessages.networkError
            uiState.value = reportedNfcError(message)
        }
    }

    private fun hasAccount(account: PhotoAccount): Boolean {
        if (account == checkouts.currentAccount()) return true
        uiState.value = reportedNfcError(userMessages.workflowInterrupted)
        return false
    }

    private suspend fun handleExisting(result: CheckoutPreparation?, order: OrderKey, account: PhotoAccount): Boolean {
        if (!hasAccount(account)) return true
        var state = result
        while (state is CheckoutPreparation.Pending) {
            uiState.value = NfcSignInUiState.Loading(NfcLoadingReason.SUBMITTING)
            state = checkouts.awaitReceipt(order, account, state.attemptId)
            if (!hasAccount(account)) return true
        }
        when (state) {
            null -> {
                if (result == null) return false
                uiState.value = NfcSignInUiState.Initial
            }
            CheckoutPreparation.PhotosRequired -> uiState.value = NfcSignInUiState.Error(
                userMessages.photosRequired, buglyReported = true, needsPhotoUpload = true,
            )
            CheckoutPreparation.Unknown -> uiState.value = reportedNfcError(userMessages.submissionInterrupted)
            CheckoutPreparation.PlanConflict -> uiState.value = reportedNfcError(userMessages.workflowInterrupted)
            is CheckoutPreparation.Confirmed -> {
                completionDelegate.complete(order, account, serviceOrderLifecycle)
                if (hasAccount(account)) uiState.value = NfcSignInUiState.Success(EndOrderSuccessData(state.minutes))
            }
            is CheckoutPreparation.Pending, is CheckoutPreparation.Ready -> error("Unexpected active preparation")
        }
        return true
    }

    private suspend fun submitWithLocation(
        params: EndOrderParams, checkout: PhotoCheckout,
        requestLocation: suspend () -> LocationRequestResult, diagnostics: EndOrderDiagnostics,
    ) {
        uiState.value = NfcSignInUiState.Loading(NfcLoadingReason.FETCHING_LOCATION)
        var locationException: Exception? = null
        val result = diagnostics.measure("location") {
            requestNfcLocation(
                params.orderKey, SignInMode.END_ORDER, "end_submit_acquire", userMessages.locationUnavailable,
                userId = diagnostics.userId, reportToServer = false, attemptId = diagnostics.attemptId,
                request = {
                    try {
                        requestLocation()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        locationException = error
                        throw error
                    }
                },
            )
        }
        currentCoroutineContext().ensureActive()
        val location = when (result) {
            is LocationRequestResult.Coordinates -> result.location
            is LocationRequestResult.Error -> {
                diagnostics.captureLocation(result.location)
                diagnostics.finish("location_failure", reason = (result.reason ?: LocationFailure.UNAVAILABLE).name,
                    throwable = locationException, isError = true)
                showError(result.message, buglyAlreadyReported = true)
                return
            }
            LocationRequestResult.PermissionRequired -> {
                diagnostics.finish("permission_required")
                uiState.value = NfcSignInUiState.Loading(NfcLoadingReason.WAITING_FOR_LOCATION_PERMISSION)
                return
            }
        }
        diagnostics.captureLocation(location)
        if (!hasAccount(params.photoAccount)) return
        val failure = locationFacade.serviceOrderLocationFailure(location)
        if (failure != null) {
            diagnostics.finish("location_rejected", reason = failure.name, isError = true)
            uiState.value = reportedNfcError(textResolver.text(failure.messageRes()))
            return
        }
        // 位置错误可只重试采集；请求发出后清除动作，避免网络结果未知时重复签退。
        pendingEndOrder = null
        uiState.value = NfcSignInUiState.Loading(NfcLoadingReason.SUBMITTING)
        val task = submissionScope.async(start = CoroutineStart.UNDISPATCHED) {
            runFromUi {
                executeEndOrderRequest(
                    serviceOrderLifecycle = serviceOrderLifecycle,
                    orderRepository = orderRepository,
                    completionDelegate = completionDelegate,
                    uiState = uiState,
                    checkout = checkout,
                    nfcDeviceId = params.nfcDeviceId,
                    projectIdList = params.porjectIdList,
                    onLocationRejected = { pendingEndOrder = params; showLocationFailure(it) },
                    location = location,
                    endType = params.endType,
                    userMessages = userMessages,
                    diagnostics = diagnostics,
                )
            }
        }
        submission = task
        try {
            task.await()
        } finally {
            // Detaching the reader may cancel this await. Keep its manifest frozen until the writer finishes.
            withContext(NonCancellable) { task.join() }
            if (submission === task) submission = null
        }
    }

    private fun validateLocation(location: LocationResult, orderKey: OrderKey, mode: SignInMode, stage: String): Boolean {
        val failure = locationFacade.serviceOrderLocationFailure(location)
        val usable = failure == null
        trackNfcLocation(
            if (usable) "nfc_location_validated" else "nfc_location_rejected",
            orderKey, mode, stage, location = location, isError = !usable,
            reason = failure?.name,
        )
        if (failure != null) uiState.value = reportedNfcError(textResolver.text(failure.messageRes()))
        return usable
    }

    private suspend fun acquireLocation(): LocationRequestResult =
        NfcLocationDelegate(locationFacade, textResolver).acquireLocation()
}
