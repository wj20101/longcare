package com.ytone.longcare.domain.repository

import com.ytone.longcare.model.PhotoAccount
import com.ytone.longcare.model.OrderKey
import kotlinx.coroutines.flow.Flow
import com.ytone.longcare.model.OrderImageEntity

interface OrderImageRepository {
    suspend fun resumePendingRemovals()
    fun observeImagesByOrderId(orderKey: OrderKey): Flow<List<OrderImageEntity>>
    suspend fun getImagesByOrderId(orderKey: OrderKey): List<OrderImageEntity>
    suspend fun recordedPhotoOrder(orderId: Long): OrderKey?
    suspend fun checkoutAccountIfReady(order: OrderKey): PhotoAccount?
    suspend fun deleteImage(order: OrderKey, imageId: Long)
}
