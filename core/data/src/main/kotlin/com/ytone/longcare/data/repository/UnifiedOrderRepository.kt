package com.ytone.longcare.data.repository

import androidx.room.withTransaction
import com.ytone.longcare.data.database.LongCareDatabase
import com.ytone.longcare.model.PhotoAccount
import com.ytone.longcare.model.photoAccount
import com.ytone.longcare.api.LongCareApiService
import com.ytone.longcare.common.config.RuntimeConfigProvider
import com.ytone.longcare.model.result.ApiResult
import com.ytone.longcare.common.utils.logE
import com.ytone.longcare.common.utils.logI
import com.ytone.longcare.data.database.dao.OrderDao
import com.ytone.longcare.data.database.dao.OrderElderInfoDao
import com.ytone.longcare.data.database.dao.OrderLocalStateDao
import com.ytone.longcare.data.database.dao.OrderProjectDao
import com.ytone.longcare.data.database.entity.toDb
import com.ytone.longcare.data.database.entity.toModel
import com.ytone.longcare.domain.repository.OrderDetailRepository
import com.ytone.longcare.model.OrderInfoParamModel
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.model.OrderLocalStateEntity
import com.ytone.longcare.model.ServiceOrderInfoModel
import com.ytone.longcare.model.ServiceTimeSnapshot
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import java.io.IOException

@Singleton
class UnifiedOrderRepository @Inject constructor(
    private val apiService: LongCareApiService,
    private val runtimeConfigProvider: RuntimeConfigProvider,
    private val orderDao: OrderDao,
    private val orderElderInfoDao: OrderElderInfoDao,
    private val orderLocalStateDao: OrderLocalStateDao,
    private val orderProjectDao: OrderProjectDao,
    private val session: UserSessionTracker,
    private val database: LongCareDatabase,
) : OrderDetailRepository {
    private val memoryCache get() = session.orderInfo
    private val roomSyncDelegate = OrderRoomSyncDelegate(
        orderDao = orderDao,
        orderElderInfoDao = orderElderInfoDao,
        orderLocalStateDao = orderLocalStateDao,
        orderProjectDao = orderProjectDao
    )

    override suspend fun getOrderInfo(orderKey: OrderKey, forceRefresh: Boolean): ApiResult<ServiceOrderInfoModel> {
        val generation = session.sessionGeneration.value ?: throw CancellationException("No active user session")
        if (!forceRefresh) {
            memoryCache.get(orderKey)?.let { return ApiResult.Success(it) }
        }
        return memoryCache.withOrderLock(orderKey) {
            session.requireCurrent(generation)
            if (!forceRefresh) {
                memoryCache.get(orderKey)?.let { return@withOrderLock ApiResult.Success(it) }
            }
            val revision = memoryCache.revision(orderKey.orderId)
            val apiResult =
                apiService.getOrderInfo(OrderInfoParamModel(orderKey.orderId, orderKey.planId))
            session.requireCurrent(generation)
            if (memoryCache.revision(orderKey.orderId) != revision) {
                return@withOrderLock ApiResult.Exception(IOException("Order detail changed during request; reload required"))
            }
            if (apiResult is ApiResult.Success) {
                logOrderIdConsistencyIfDebug(
                    source = "getOrderInfo",
                    requestOrderId = orderKey.orderId,
                    payloadOrderId = apiResult.data.orderId
                )
                roomSyncDelegate.syncOrderInfoToRoom(orderKey.orderId, apiResult.data)
                if (!memoryCache.put(orderKey, apiResult.data, revision) { session.isCurrent(generation) }) {
                    return@withOrderLock ApiResult.Exception(IOException("Order detail changed during persistence; reload required"))
                }
            }
            apiResult
        }
    }

    override fun getCachedOrderInfo(orderKey: OrderKey): ServiceOrderInfoModel? =
        if (session.sessionGeneration.value != null) memoryCache.get(orderKey) else null

    override suspend fun finishCheckoutLocally(orderKey: OrderKey, account: PhotoAccount) {
        fun requireAccount() {
            if (session.sessionSnapshot.value.photoAccount() != account) throw CancellationException("Checkout account changed")
        }
        database.withTransaction {
            requireAccount()
            endLocalService(orderKey)
            updateSelectedProjects(orderKey, emptyList())
            requireAccount()
        }
    }

    override suspend fun updateSelectedProjects(orderKey: OrderKey, selectedProjectIds: List<Int>) {
        val orderId = orderKey.orderId
        orderProjectDao.updateSelectedProjects(orderId, selectedProjectIds)
        orderLocalStateDao.updateNeedsSync(orderId, true)
    }

    override suspend fun getSelectedProjectIds(orderKey: OrderKey): List<Int> {
        return orderProjectDao.getSelectedProjectIds(orderKey.orderId)
    }

    override suspend fun startLocalService(orderKey: OrderKey, startedAt: ServiceTimeSnapshot) {
        val orderId = orderKey.orderId
        orderLocalStateDao.insertIfAbsent(OrderLocalStateEntity(orderId = orderId).toDb())
        orderLocalStateDao.startService(
            orderId = orderId,
            timestamp = startedAt.wallTimeMillis,
            elapsedRealtime = startedAt.elapsedRealtimeMillis,
            bootCount = startedAt.bootCount,
        )
    }

    override suspend fun endLocalService(orderKey: OrderKey) {
        orderLocalStateDao.endService(orderKey.orderId, System.currentTimeMillis())
    }

    override suspend fun updateFaceVerification(orderKey: OrderKey, completed: Boolean) {
        orderLocalStateDao.updateFaceVerification(orderKey.orderId, completed)
    }

    override suspend fun getLocalState(orderKey: OrderKey): OrderLocalStateEntity? {
        return orderLocalStateDao.getByOrderId(orderKey.orderId)?.toModel()
    }

    private fun logOrderIdConsistencyIfDebug(
        source: String,
        requestOrderId: Long,
        payloadOrderId: Long
    ) {
        if (!runtimeConfigProvider.isDebug) return
        val message = "OrderIdConsistency[$source]: requestOrderId=$requestOrderId, payloadOrderId=$payloadOrderId"
        if (payloadOrderId <= 0L || payloadOrderId != requestOrderId) {
            logE("$message, mismatch=true")
        } else {
            logI("$message, mismatch=false")
        }
    }
}
