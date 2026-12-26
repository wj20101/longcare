package com.ytone.longcare.network

import com.ytone.longcare.data.repository.UserSessionTracker
import android.app.Application
import com.squareup.moshi.Moshi
import com.ytone.longcare.api.LongCareApiService
import com.ytone.longcare.common.config.RuntimeConfigProvider
import com.ytone.longcare.common.json.UnitJsonAdapter
import com.ytone.longcare.common.utils.PrivacyConsentManager
import com.ytone.longcare.data.repository.OrderRepositoryImpl
import com.ytone.longcare.di.NetworkDataModule
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.model.*
import com.ytone.longcare.network.interceptor.RequestCryptoProvider
import com.ytone.longcare.network.interceptor.RequestDeviceInfoProvider
import com.ytone.longcare.network.interceptor.RequestInterceptor
import com.ytone.longcare.network.interceptor.ResponseDecryptInterceptor
import io.mockk.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class)
class ElderBindingTransportTest {
    private val session = UserSessionSnapshot(3,User(userId=7,companyId=2))
    private val active = MutableStateFlow(session)
    private val server = MockWebServer()
    private lateinit var repository: OrderRepositoryImpl
    private lateinit var client: OkHttpClient
    private lateinit var crypto: RequestCryptoProvider
    private val bindingPayload = java.util.concurrent.atomic.AtomicReference<String?>()

    @Before fun setup() {
        server.start()
        val config = mockk<RuntimeConfigProvider> {
            every { baseUrl } returns server.url("/").toString()
            every { publicKey } returns "local"
            every { isDebug } returns false
        }
        val sessions = mockk<UserSessionRepository> { every { sessionSnapshot } returns active }
        crypto = mockk<RequestCryptoProvider> {
            every { encryptRsaToHex(any(),any()) } returns "local-key"
            every { encryptAesToHex(any(),any()) } answers {
                val json = firstArg<ByteArray>().decodeToString()
                if ("userImgList" in json) bindingPayload.set(json)
                "local-ciphertext"
            }
        }
        val device = mockk<RequestDeviceInfoProvider>(relaxed=true)
        val consent = mockk<PrivacyConsentManager> { every { isPrivacyConsented } returns false }
        client = OkHttpClient.Builder().callTimeout(3,TimeUnit.SECONDS)
            .addInterceptor(RequestInterceptor(sessions,config,device,crypto,consent))
            .addInterceptor(ResponseDecryptInterceptor(emptySet())).build()
        val api = NetworkDataModule.provideRetrofit(client,Moshi.Builder().add(Unit::class.java,UnitJsonAdapter).build(),
            config,mockk(relaxed=true)).create(LongCareApiService::class.java)
        val photos = mockk<com.ytone.longcare.domain.repository.OrderPhotoStore>(relaxed = true) {
            coEvery { queueBinding(any(), any(), any(), any()) } returns true
        }
        repository=OrderRepositoryImpl(api, mockk(), mockk(relaxed = true), mockk(relaxed = true), photos, UserSessionTracker())
    }

    @After fun cleanup() {
        client.dispatcher.cancelAll(); client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown(); server.close()
    }

    private fun submit() = runBlocking { repository.upUserStartImg(OrderImageEntity(1, 17, ImageType.ELDER_VERIFICATION.value, "file:///elder.jpg",
            captureOwner = session.user!!.photoOwner(), capturePlanId = 7), "local/key.jpg", session, true) }
    private fun ok(code:Int=1000) = MockResponse.Builder().body("""{"resultCode":$code,"resultMsg":"sample","data":{}}""").build()
    private fun verifyOnePost() {
        assertEquals(1,server.requestCount)
        val request = requireNotNull(server.takeRequest(1,TimeUnit.SECONDS))
        assertEquals("/V1/Service/UpUserStartImg",request.url.encodedPath)
        assertEquals("POST",request.method)
        assertTrue(requireNotNull(request.body).utf8().contains("ParamJsonString"))
        val payload = org.json.JSONObject(requireNotNull(bindingPayload.get()))
        assertEquals(setOf("orderid", "userImgList"), payload.keys().asSequence().toSet())
        assertEquals(17, payload.getInt("orderid"))
        assertEquals("local/key.jpg", payload.getJSONArray("userImgList").getString(0))
    }

    @Test fun retryAfterCannotCauseAutomaticSecondPost() {
        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After","0").build())
        server.enqueue(ok())
        assertEquals(ElderBindingResult.Unknown,submit())
        verifyOnePost()
    }

    @Test fun lostResponseAfterServerReceivedPostIsUnknown() {
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
        assertEquals(ElderBindingResult.Unknown,submit())
        verifyOnePost()
    }

    @Test fun redirectCannotSubstituteAnotherEndpointsSuccess() {
        server.enqueue(MockResponse.Builder().code(307).addHeader("Location","/other").build())
        server.enqueue(ok())
        assertEquals(ElderBindingResult.Unknown,submit())
        verifyOnePost()
    }

    @Test fun positiveBusinessReceiptCanOmitDataButHttp200AloneCannotApprove() {
        server.enqueue(MockResponse.Builder().body("""{"resultCode":1000,"resultMsg":"sample"}""").build())
        server.enqueue(MockResponse.Builder().body("""{"resultCode":1000,"resultMsg":"sample","data":null}""").build())
        server.enqueue(MockResponse.Builder().code(200).build())
        assertEquals(ElderBindingResult.Success,submit())
        assertEquals(ElderBindingResult.Success,submit())
        assertEquals(ElderBindingResult.Unknown,submit())
        assertEquals(3,server.requestCount)
    }

    @Test fun headerPreparationFailureNeverSendsOrReplays() {
        every { crypto.encryptRsaToHex(any(),any()) } throws IllegalStateException("local signing error")
        assertEquals(ElderBindingResult.NotSent,submit())
        assertEquals(0,server.requestCount)
    }

    @Test fun originalAccountMustMatchBeforeAnyBytesAreSent() {
        active.value=UserSessionSnapshot(4,User(userId=8))
        assertEquals(ElderBindingResult.NotSent,submit())
        assertEquals(0,server.requestCount)
    }

    @Test fun businessSuccessAndExplicitRejectionAreDistinct() {
        server.enqueue(ok())
        server.enqueue(ok(2001))
        server.enqueue(ok(500))
        assertEquals(ElderBindingResult.Success,submit())
        assertTrue(submit() is ElderBindingResult.Rejected)
        assertEquals(ElderBindingResult.Unknown,submit())
        assertEquals(3,server.requestCount)
    }
}
