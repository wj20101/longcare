package com.ytone.longcare.data.repository

import com.ytone.longcare.api.LongCareApiService
import com.ytone.longcare.model.CheckOrderParamModel
import com.ytone.longcare.model.EndOrderParamModel
import com.ytone.longcare.model.OrderListParamModel
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.model.StarOrderParamModel
import com.ytone.longcare.model.ElderBindingResult
import com.ytone.longcare.model.UserSessionSnapshot
import com.ytone.longcare.domain.location.LocationFacade
import com.ytone.longcare.domain.repository.OrderPhotoStore
import com.ytone.longcare.model.OrderImageEntity
import com.ytone.longcare.domain.repository.OrderPhotoCheckout
import com.ytone.longcare.domain.repository.UnconfirmedCheckout
import com.ytone.longcare.domain.repository.CheckoutLocationRejected
import com.ytone.longcare.model.PhotoCheckout
import com.ytone.longcare.model.ImageType
import com.ytone.longcare.model.LocationResult
import com.ytone.longcare.model.CheckoutReceipt
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import com.ytone.longcare.network.interceptor.SinglePostAttempt
import com.ytone.longcare.model.BindLocationParamModel
import com.ytone.longcare.model.CheckEndOrderParamModel
import com.ytone.longcare.model.OrderStateParamModel
import com.ytone.longcare.model.ServiceOrderStateModel
import com.ytone.longcare.model.TodayServiceOrderModel
import com.ytone.longcare.model.ServiceOrderModel
import com.ytone.longcare.model.ServiceOrderInfoModel
import com.ytone.longcare.model.EndOrderResultModel
import com.ytone.longcare.model.result.SessionInvalidationCode
import com.ytone.longcare.model.result.ApiResult
import com.ytone.longcare.domain.order.OrderRepository
import com.ytone.longcare.domain.repository.OrderDetailRepository
import java.net.SocketTimeoutException
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

private const val INVALID_PARAMETERS = 2001

internal fun ApiResult.Failure.definitelyRejected() =
    code == INVALID_PARAMETERS || SessionInvalidationCode.requiresLogout(code)

@Singleton
class OrderRepositoryImpl internal constructor(
    private val apiService: LongCareApiService,
    private val orderDetails: OrderDetailRepository,
    private val checkouts: OrderPhotoCheckout,
    private val locations: LocationFacade,
    private val photos: OrderPhotoStore,
    private val checkoutTimeoutMillis: Long,
    private val session: UserSessionTracker,
) : OrderRepository {
    @Inject constructor(
        apiService: LongCareApiService,
        orderDetails: OrderDetailRepository,
        checkouts: OrderPhotoCheckout,
        locations: LocationFacade,
        photos: OrderPhotoStore,
        session: UserSessionTracker,
    ) : this(apiService, orderDetails, checkouts, locations, photos, 30_000L, session)

    // Only our own deadline is mapped; parent cancellation still cancels Retrofit and propagates.
    // An EndOrder timeout has an unknown server outcome: never replay it or report success here.
    private suspend fun <T> checkoutRequest(block: suspend () -> ApiResult<T>): ApiResult<T> =
        withTimeoutOrNull(checkoutTimeoutMillis) { block() }
            ?: ApiResult.Exception(SocketTimeoutException("checkout_request_timeout"))

    override suspend fun getTodayOrderList(): ApiResult<List<TodayServiceOrderModel>> =
        apiService.getTodayOrderList()

    override suspend fun getInOrderList(): ApiResult<List<ServiceOrderModel>> =
        apiService.getInOrderList()

    override suspend fun getOrderList(daytime: String): ApiResult<List<ServiceOrderModel>> =
        apiService.getOrderList(OrderListParamModel(daytime = daytime))

    override suspend fun getOrderInfo(orderKey: OrderKey): ApiResult<ServiceOrderInfoModel> =
        orderDetails.getOrderInfo(orderKey, forceRefresh = true)

    override suspend fun checkOrder(
        orderId: Long,
        nfcDeviceId: String,
        longitude: String,
        latitude: String
    ): ApiResult<Unit> =
        apiService.checkOrder(
            CheckOrderParamModel(
                orderId = orderId,
                nfc = nfcDeviceId,
                longitude = longitude,
                latitude = latitude,
            )
        )

    override suspend fun starOrder(
        orderId: Long, 
        selectedProjectIds: List<Long>,
        longitude: String,
        latitude: String
    ): ApiResult<Unit> =
        apiService.starOrder(
            StarOrderParamModel(
                orderId = orderId,
                porjectIdList = selectedProjectIds.map { it.toInt() },
                longitude = longitude,
                latitude = latitude,
            )
        )

    private val elderSubmission = ElderPhotoSubmission(apiService, photos)

    override suspend fun upUserStartImg(
        photo: OrderImageEntity, key: String, session: UserSessionSnapshot, retryRejected: Boolean,
    ): ElderBindingResult = elderSubmission.submit(photo, key, session, retryRejected)

    override suspend fun endOrder(
        checkout: PhotoCheckout, nfcDeviceId: String, projectIdList: List<Int>,
        location: LocationResult, endType: Int,
    ): ApiResult<EndOrderResultModel> {
        val attempt = SinglePostAttempt(checkout.account.owner, checkout.account.generation,
            validateBeforeBytes = {
                locations.serviceOrderLocationFailure(location)?.let { throw CheckoutLocationRejected(it) }
            },
            recordSending = { checkouts.startSending(checkout) },
        )
        var receipt: CheckoutReceipt? = null
        try {
            currentCoroutineContext().ensureActive()
            locations.serviceOrderLocationFailure(location)?.let {
                return ApiResult.Exception(CheckoutLocationRejected(it))
            }
            val result = checkoutRequest {
                apiService.endOrder(EndOrderParamModel(
                    orderId = checkout.order.orderId, nfc = nfcDeviceId, porjectIdList = projectIdList,
                    longitude = location.longitude.toString(), latitude = location.latitude.toString(),
                    beginImgList = checkout.keys(ImageType.BEFORE_CARE),
                    centerImgList = checkout.keys(ImageType.CENTER_CARE),
                    endImgList = checkout.keys(ImageType.AFTER_CARE), endType = endType,
                ), attempt)
            }
            val sent = attempt.closeForWrites()
            if (!sent) {
                val failure = attempt.writeFailure
                return when {
                    failure != null -> ApiResult.Exception(failure)
                    result is ApiResult.Success -> ApiResult.Exception(IllegalStateException("Checkout body was not written"))
                    else -> result
                }
            }
            receipt = when {
                result is ApiResult.Success -> CheckoutReceipt.Confirmed(result.data.trueServiceTime)
                result is ApiResult.Failure && result.definitelyRejected() -> CheckoutReceipt.UnsentOrRejected
                else -> CheckoutReceipt.Unknown
            }
            return if (receipt == CheckoutReceipt.Unknown) {
                ApiResult.Exception(UnconfirmedCheckout((result as? ApiResult.Exception)?.exception))
            } else result
        } finally {
            withContext(NonCancellable) {
                val sent = attempt.closeForWrites()
                if (attempt.recordedSending) {
                    val outcome = receipt ?: if (sent) CheckoutReceipt.Unknown else CheckoutReceipt.UnsentOrRejected
                    checkouts.settle(checkout, outcome)
                } else {
                    // A losing or cancelled writer may only release its still-unwritten preparation.
                    checkouts.releasePreparation(checkout)
                }
            }
        }
    }

    override suspend fun bindLocation(
        orderId: Long,
        nfc: String,
        longitude: String,
        latitude: String
    ): ApiResult<Unit> {
        val generation = session.sessionGeneration.value
        try {
            return apiService.bindLocation(
                BindLocationParamModel(
                    orderId = orderId,
                    nfc = nfc,
                    longitude = longitude,
                    latitude = latitude,
                )
            )
        } finally {
            // Cancellation / a lost response does not prove the server rejected the binding.
            session.invalidateOrderInfo(orderId, generation)
        }
    }

    override suspend fun checkEndOrder(
        orderId: Long,
        projectIdList: List<Int>
    ): ApiResult<Unit> = checkoutRequest {
        apiService.checkEndOrder(
            CheckEndOrderParamModel(
                orderid = orderId,
                porjectIdList = projectIdList,
            )
        )
    }

    override suspend fun getOrderState(orderId: Long): ApiResult<ServiceOrderStateModel> =
        apiService.getOrderState(OrderStateParamModel(orderId = orderId))
}
