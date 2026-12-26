package com.ytone.longcare.features.location.manager

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.amap.api.location.AMapLocation
import com.ytone.longcare.common.utils.PrivacyConsentManager
import com.ytone.longcare.domain.location.LocationFailure
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class AmapLocationClientFactoryTest {
    @After
    fun tearDown() = unmockkAll()

    @Test
    fun `create updates AMap privacy compliance before setting protocol api key or constructing client`() {
        val context = mockk<Context>(relaxed = true)
        val locationManager = mockk<LocationManager>()
        val privacyConsent = mockk<PrivacyConsentManager> {
            every { isPrivacyConsented } returns true
        }
        every { context.getSystemService(Context.LOCATION_SERVICE) } returns locationManager
        mockkStatic(ContextCompat::class)
        mockkStatic(LocationManagerCompat::class)
        every {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
        } returns PackageManager.PERMISSION_GRANTED
        every { LocationManagerCompat.isLocationEnabled(locationManager) } returns true

        val expectedHandle = mockk<AmapClientHandle>(relaxed = true)
        val calls = mutableListOf<String>()
        val initializer = object : AmapSdkInitializer {
            override fun updatePrivacyShow(context: Context, isContains: Boolean, isShow: Boolean) {
                calls += "updatePrivacyShow($isContains,$isShow)"
            }

            override fun updatePrivacyAgree(context: Context, isAgree: Boolean) {
                calls += "updatePrivacyAgree($isAgree)"
            }

            override fun setLocationProtocolHttps() {
                calls += "setLocationProtocolHttps"
            }

            override fun setApiKey(apiKey: String) {
                calls += "setApiKey($apiKey)"
            }

            override fun createClient(context: Context): AmapClientHandle {
                calls += "createClient"
                return expectedHandle
            }
        }

        val handle = AmapLocationClientFactory(context, privacyConsent, initializer).create("valid-key")

        assertSame(expectedHandle, handle)
        assertEquals(
            listOf(
                "updatePrivacyShow(true,true)",
                "updatePrivacyAgree(true)",
                "setLocationProtocolHttps",
                "setApiKey(valid-key)",
                "createClient",
            ),
            calls,
        )
    }

    @Test
    fun `create rejects before calling any AMap SDK initializer when privacy consent is missing`() {
        val context = mockk<Context>(relaxed = true)
        val privacyConsent = mockk<PrivacyConsentManager> {
            every { isPrivacyConsented } returns false
        }
        val calls = mutableListOf<String>()
        val initializer = object : AmapSdkInitializer {
            override fun updatePrivacyShow(context: Context, isContains: Boolean, isShow: Boolean) { calls += "show" }
            override fun updatePrivacyAgree(context: Context, isAgree: Boolean) { calls += "agree" }
            override fun setLocationProtocolHttps() { calls += "protocol" }
            override fun setApiKey(apiKey: String) { calls += "key" }
            override fun createClient(context: Context): AmapClientHandle = error("unexpected")
        }

        assertThrows(IllegalStateException::class.java) {
            AmapLocationClientFactory(context, privacyConsent, initializer).create("valid-key")
        }
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun `error code 8 with documented AMap auth info maps to configuration failure`() {
        val authInfos = listOf(
            "USER_KEY_RECYCLED",
            "INVALID_USER_KEY",
            "INVALID_USER_SCODE",
            "USERKEY_PLAT_NOMATCH",
            "INSUFFICIENT_PRIVILEGES",
            "SERVICE_NOT_AVAILABLE",
        )
        authInfos.forEach { info ->
            val raw = mockk<AMapLocation> {
                every { errorCode } returns AMapLocation.ERROR_CODE_UNKNOWN
                every { errorInfo } returns "Android exception"
                every { locationDetail } returns "auth fail:$info#gsid#abc#csid#def#0701"
            }
            assertEquals("Expected CONFIGURATION for $info", LocationFailure.CONFIGURATION, locationFailure(raw))
            assertEquals(info, amapAuthFailureKind(raw.errorInfo, raw.locationDetail))
        }
    }

    @Test
    fun `error code 8 without documented auth info stays unavailable even with detail suffix 0701`() {
        val nonConfigDetails = listOf(
            "auth fail:UNKNOWN_ERROR#0701",
            "auth fail:ACCESS_TOO_FREQUENT#0701",
            "auth fail:DAILY_QUERY_OVER_LIMIT#0701",
            "CUSTOM_USER_KEY_RECYCLED_TOKEN#0701",
            "java.lang.NullPointerException",
            "",
        )
        nonConfigDetails.forEach { detail ->
            val raw = mockk<AMapLocation> {
                every { errorCode } returns AMapLocation.ERROR_CODE_UNKNOWN
                every { errorInfo } returns "Android exception"
                every { locationDetail } returns detail
            }
            assertEquals("Expected UNAVAILABLE for $detail", LocationFailure.UNAVAILABLE, locationFailure(raw))
            assertNull(amapAuthFailureKind(raw.errorInfo, raw.locationDetail))
        }
    }

    @Test
    fun `locationFailure tolerates throwing detail getters on error code 8`() {
        val raw = mockk<AMapLocation> {
            every { errorCode } returns AMapLocation.ERROR_CODE_UNKNOWN
            every { errorInfo } throws IllegalStateException("broken getter")
            every { locationDetail } throws IllegalStateException("broken getter")
        }
        assertEquals(LocationFailure.UNAVAILABLE, locationFailure(raw))
        assertEquals(LocationFailure.UNAVAILABLE, locationFailure(null as AMapLocation?))
    }
}
