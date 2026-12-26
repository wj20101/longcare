package com.ytone.longcare.data.repository

import android.net.Uri
import com.ytone.longcare.common.image.UnifiedImagePipeline
import com.ytone.longcare.data.database.dao.OrderImageDao
import com.ytone.longcare.data.database.entity.OrderImageEntityDb
import com.ytone.longcare.model.ImageType
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.model.UserSessionSnapshot
import com.ytone.longcare.model.User
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import io.mockk.every
import io.mockk.coEvery
import io.mockk.coVerifyOrder
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.Assert.fail
import org.junit.Assert.assertEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ImageRepositoryManagedFileTest {
    private val orderImageDao = mockk<OrderImageDao>(relaxed = true)
    private val imagePipeline = mockk<UnifiedImagePipeline>(relaxed = true)
    init { coEvery { imagePipeline.releaseManagedImage(any()) } returns true }
    private val repository =
        ImageRepository(
            orderImageDao = orderImageDao,
            imagePipeline = imagePipeline,
            sessions = mockk { every { sessionSnapshot } returns MutableStateFlow(UserSessionSnapshot(1, User(userId = 7))) },
            config = mockk(), cos = mockk(), io = Dispatchers.IO,
        )

    @Test
    fun deletingOneOwnedImageSettlesOnlyItsManagedFile() = runTest {
        val order = OrderKey(42L, 7)
        val row = OrderImageEntityDb(id = 7L, orderId = 42L, captureOwner = "0:0:7", capturePlanId = 7,
            imageType = ImageType.CENTER_CARE.value, localUri = "file:///managed/single.jpg")
        coEvery { orderImageDao.ownedPhoto(42L, 7, "0:0:7", 7L) } returns row
        coEvery { orderImageDao.removeCarePhoto(42L, 7, "0:0:7", 7L) } returns 1
        repository.deleteImage(order, 7L)
        coVerifyOrder {
            orderImageDao.removeCarePhoto(42L, 7, "0:0:7", 7L)
            imagePipeline.releaseManagedImage(match { it.path == "/managed/single.jpg" })
            orderImageDao.deleteRemoved(7L, 42L, 7, "0:0:7")
        }
    }
}
