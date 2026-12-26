package com.ytone.longcare.features.nfc.vm

import com.ytone.longcare.common.utils.logE
import com.ytone.longcare.domain.repository.OrderDetailRepository
import com.ytone.longcare.domain.repository.OrderPhotoCheckout
import com.ytone.longcare.domain.order.ServiceOrderLifecycle
import com.ytone.longcare.model.PhotoAccount
import com.ytone.longcare.features.servicecountdown.domain.ServiceCountdownSystemGateway
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.navigation.EndOderInfo
import com.ytone.longcare.navigation.ServiceCompleteData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal class NfcOrderCompletionDelegate(
    private val unifiedOrderRepository: OrderDetailRepository,
    private val checkouts: OrderPhotoCheckout,
    private val serviceCountdownSystemGateway: ServiceCountdownSystemGateway,
) {

    fun buildServiceCompleteDataFromCache(
        orderKey: OrderKey,
        endOderInfo: EndOderInfo?,
        trueServiceTime: Int
    ): ServiceCompleteData {
        val cachedOrderInfo = unifiedOrderRepository.getCachedOrderInfo(orderKey)
        val userInfo = cachedOrderInfo?.userInfo
        val projectList = cachedOrderInfo?.projectList.orEmpty()
        val selectedProjectIds = endOderInfo?.projectIdList.orEmpty()
        val serviceContent = if (selectedProjectIds.isNotEmpty()) {
            projectList
                .filter { selectedProjectIds.contains(it.projectId) }
                .joinToString(", ") { it.projectName.orEmpty() }
        } else {
            projectList.joinToString(", ") { it.projectName.orEmpty() }
        }

        return ServiceCompleteData(
            clientName = userInfo?.name.orEmpty(),
            clientAge = userInfo?.age ?: 0,
            clientIdNumber = userInfo?.identityCardNumber.orEmpty(),
            clientAddress = userInfo?.address.orEmpty(),
            serviceContent = serviceContent,
            trueServiceTime = trueServiceTime
        )
    }

    fun isCurrent(account: PhotoAccount) = checkouts.currentAccount() == account

    suspend fun complete(orderKey: OrderKey, account: PhotoAccount, lifecycle: ServiceOrderLifecycle): Boolean = withContext(NonCancellable) {
        try {
            if (!isCurrent(account)) return@withContext false
            lifecycle.onOrderEnded(orderKey.orderId, account.owner)
            serviceCountdownSystemGateway.cancelCountdownAlarmForOrder(orderKey, account.owner)
            unifiedOrderRepository.finishCheckoutLocally(orderKey, account)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logE("清理服务相关资源失败: ${e.message}", tag = "NfcWorkflowViewModel", throwable = e)
            false
        }
    }
}
