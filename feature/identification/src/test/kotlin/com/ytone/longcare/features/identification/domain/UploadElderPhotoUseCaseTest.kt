package com.ytone.longcare.features.identification.domain

import com.ytone.longcare.domain.order.OrderRepository
import com.ytone.longcare.domain.repository.OrderPhotoStore
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.model.*
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

class UploadElderPhotoUseCaseTest {
    private val order = OrderKey(42, 7)
    private val photo = OrderImageEntity(1,42,ImageType.ELDER_VERIFICATION.value,"file:///elder.jpg",captureOwner="0:0:7")
    private val session = MutableStateFlow(UserSessionSnapshot(1, User(userId=7)))
    private val store = mockk<OrderPhotoStore>()
    private val orders = mockk<OrderRepository>()
    private val sessions = mockk<UserSessionRepository> { every { sessionSnapshot } returns session }
    private val useCase = UploadElderPhotoUseCase(store,orders,sessions)
    private var state = ElderPhotoBinding.READY

    private fun prepare() {
        coEvery { store.elderPhoto(order) } coAnswers { photo.copy(binding=state, cloudKey="cloud/key.jpg") }
        coEvery { store.upload(any()) } returns "cloud/key.jpg"
    }

    @Test fun successIsRecoveredWithoutAnotherPost() = runTest {
        prepare()
        coEvery { orders.upUserStartImg(any(),"cloud/key.jpg",session.value,false) } coAnswers { state=ElderPhotoBinding.BOUND; ElderBindingResult.Success }
        repeat(2) { assertEquals(UploadElderPhotoResult.Success(1L),useCase.execute(order,false)) }
        assertEquals(ElderPhotoBinding.BOUND,state)
        coVerify(exactly=1) { orders.upUserStartImg(any(),any(),any(),any()) }
    }

    @Test fun lostResponseIsRetainedAndNeitherReentryNorRepeatedTapSendsAgain() = runTest {
        prepare()
        coEvery { orders.upUserStartImg(any(),any(),any(),any()) } coAnswers { state=ElderPhotoBinding.UNKNOWN; ElderBindingResult.Unknown }
        assertEquals(UploadElderPhotoResult.NeedsReview,useCase.execute(order,false))
        assertEquals(ElderPhotoBinding.UNKNOWN,state)
        assertEquals(UploadElderPhotoResult.NeedsReview,useCase.execute(order,true))
        coVerify(exactly=1) { orders.upUserStartImg(any(),any(),any(),any()) }
    }

    @Test fun reentryDuringQueueOrSendWaitsForTheSameReceipt() = runTest {
        prepare()
        for (inFlight in listOf(ElderPhotoBinding.QUEUED, ElderPhotoBinding.SENDING)) {
            state = inFlight
            val receipt = CompletableDeferred<ElderBindingResult>()
            coEvery { orders.upUserStartImg(any(), "cloud/key.jpg", session.value, false) } coAnswers { receipt.await() }
            val observer = async(start = CoroutineStart.UNDISPATCHED) { useCase.execute(order, true) }
            assertFalse(observer.isCompleted)
            receipt.complete(ElderBindingResult.Success)
            assertEquals(UploadElderPhotoResult.Success(photo.id), observer.await())
        }
        coVerify(exactly = 0) { store.upload(any()) }
        coVerify(exactly = 2) { orders.upUserStartImg(any(),any(),any(),false) }
    }

    @Test fun onlyExplicitRetryCanSubmitAfterRejectionOrProvenUnsentRequest() = runTest {
        for (first in listOf(ElderBindingResult.Rejected("rejected"),ElderBindingResult.NotSent)) {
            state=ElderPhotoBinding.READY
            prepare()
            coEvery { orders.upUserStartImg(any(),"cloud/key.jpg",any(),false) } coAnswers {
                state=ElderPhotoBinding.REJECTED
                first
            }
            coEvery { orders.upUserStartImg(any(),"cloud/key.jpg",any(),true) } coAnswers {
                state=ElderPhotoBinding.BOUND
                ElderBindingResult.Success
            }
            assertTrue(useCase.execute(order,false) is UploadElderPhotoResult.Error)
            assertEquals(ElderPhotoBinding.REJECTED,state)
            assertTrue(useCase.execute(order,false) is UploadElderPhotoResult.Error)
            assertEquals(UploadElderPhotoResult.Success(1),useCase.execute(order,true))
        }
        coVerify(exactly=4) { orders.upUserStartImg(any(),any(),any(),any()) }
    }

    @Test fun cancellationDuringPostAndAccountChangeCannotReplayOrApprove() = runTest {
        prepare()
        val sent=CompletableDeferred<Unit>()
        coEvery { orders.upUserStartImg(any(),any(),any(),any()) } coAnswers { try { sent.complete(Unit); awaitCancellation() } finally { state=ElderPhotoBinding.UNKNOWN } }
        val job=launch { useCase.execute(order,false) }
        sent.await()
        job.cancelAndJoin()
        assertEquals(ElderPhotoBinding.UNKNOWN,state)
        session.value=UserSessionSnapshot(2,User(userId=8))
        assertTrue(runCatching { useCase.execute(order,true) }.exceptionOrNull() is CancellationException)
        coVerify(exactly=1) { orders.upUserStartImg(any(),any(),any(),any()) }
    }
}
