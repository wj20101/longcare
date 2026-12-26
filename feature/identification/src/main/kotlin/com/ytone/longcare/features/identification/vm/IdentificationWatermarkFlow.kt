package com.ytone.longcare.features.identification.vm

import com.ytone.longcare.common.text.ResourceTextResolver
import com.ytone.longcare.domain.repository.OrderDetailRepository
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.feature.identification.R
import com.ytone.longcare.model.ImageType
import com.ytone.longcare.model.OrderCameraRequest
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.model.OrderPhotoTarget
import com.ytone.longcare.model.WatermarkData
import com.ytone.longcare.model.photoOwner
import com.ytone.longcare.model.result.ApiResult

internal suspend fun elderPhotoCameraRequest(
    order: OrderKey,
    orders: OrderDetailRepository,
    sessions: UserSessionRepository,
    text: ResourceTextResolver,
): OrderCameraRequest? {
    val session = sessions.sessionSnapshot.value
    val caregiver = session.user ?: return null
    val detail = orders.getCachedOrderInfo(order) ?: (orders.getOrderInfo(order) as? ApiResult.Success)?.data ?: return null
    if (session.generation != sessions.sessionSnapshot.value.generation) return null
    val data = WatermarkData(
        title = text.text(R.string.identification_watermark_elder_photo),
        insuredPerson = detail.userInfo?.name ?: text.text(R.string.identification_watermark_unknown_elder),
        caregiver = caregiver.userName,
        address = detail.userInfo?.address.orEmpty(),
    )
    return OrderCameraRequest(data, OrderPhotoTarget(order, ImageType.ELDER_VERIFICATION, caregiver.photoOwner()))
}
