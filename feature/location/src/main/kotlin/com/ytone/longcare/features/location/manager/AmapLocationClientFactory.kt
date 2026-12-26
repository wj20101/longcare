package com.ytone.longcare.features.location.manager

import android.Manifest
import android.app.Notification
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.amap.api.location.AMapLocation
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import com.amap.api.location.AMapLocationListener
import com.amap.api.location.ILogCallback
import com.ytone.longcare.common.utils.PrivacyConsentManager
import com.ytone.longcare.domain.location.LocationFailure
import com.ytone.longcare.model.LocationResult
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/** SDK 初始化只有这一处；每次创建独立客户端，不保存业务位置。 */
open class AmapLocationClientFactory internal constructor(
    private val context: Context,
    private val privacyConsent: PrivacyConsentManager,
    private val sdkInitializer: AmapSdkInitializer,
) : AmapClientProvider {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        privacyConsent: PrivacyConsentManager,
    ) : this(context, privacyConsent, LiveAmapSdkInitializer)

    /** Rechecked before every shared SDK request, including requests on a retained client. */
    open fun checkStartAllowed() {
        check(privacyConsent.isPrivacyConsented) { "location_privacy_not_consented" }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED) throw SecurityException("location_permission_unavailable")
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        check(LocationManagerCompat.isLocationEnabled(locationManager)) { "location_service_unavailable" }
    }

    override fun create(apiKey: String): AmapClientHandle {
        checkStartAllowed()
        // 高德 5.6.0+ 要求在调用任何 SDK 设置接口与构造客户端前先完成隐私合规声明。
        sdkInitializer.updatePrivacyShow(context, true, true)
        sdkInitializer.updatePrivacyAgree(context, true)
        sdkInitializer.setLocationProtocolHttps()
        sdkInitializer.setApiKey(apiKey)
        return sdkInitializer.createClient(context)
    }
}

internal interface AmapSdkInitializer {
    fun updatePrivacyShow(context: Context, isContains: Boolean, isShow: Boolean)
    fun updatePrivacyAgree(context: Context, isAgree: Boolean)
    fun setLocationProtocolHttps()
    fun setApiKey(apiKey: String)
    fun createClient(context: Context): AmapClientHandle
}

private object LiveAmapSdkInitializer : AmapSdkInitializer {
    override fun updatePrivacyShow(context: Context, isContains: Boolean, isShow: Boolean) =
        AMapLocationClient.updatePrivacyShow(context, isContains, isShow)

    override fun updatePrivacyAgree(context: Context, isAgree: Boolean) =
        AMapLocationClient.updatePrivacyAgree(context, isAgree)

    override fun setLocationProtocolHttps() =
        AMapLocationClientOption.setLocationProtocol(AMapLocationClientOption.AMapLocationProtocol.HTTPS)

    override fun setApiKey(apiKey: String) = AMapLocationClient.setApiKey(apiKey)

    override fun createClient(context: Context): AmapClientHandle =
        SdkAmapClientHandle(AMapLocationClient(context))
}

/** Narrow SDK boundary, allowing device lifecycle tests to use an isolated location source. */
interface AmapClientHandle {
    /** Version of this live SDK client; isolated test clients may omit it. */
    fun sdkVersion(): String? = null
    fun notifyAppEnterForeBack(foreground: Boolean) = Unit
    fun setLocationOption(option: AMapLocationClientOption)
    fun setLocationListener(listener: AMapLocationListener)
    fun unRegisterLocationListener(listener: AMapLocationListener)
    fun startLocation()
    /** Optional caller deadline; raw/test handles retain the existing start contract. */
    fun startLocation(deadlineElapsedRealtime: Long) = startLocation()
    fun stopLocation()
    fun onDestroy()
}

class SdkAmapClientHandle(private val client: AMapLocationClient) : AmapClientHandle {
    // Debug trials use the same live client; these do not change normal service ownership.
    internal fun enableBackgroundLocation(notificationId: Int, notification: Notification) =
        client.enableBackgroundLocation(notificationId, notification)
    internal fun disableBackgroundLocation() = client.disableBackgroundLocation(true)
    internal fun addLogCallback(callback: ILogCallback) = client.addLogCallback(callback)
    internal fun removeLogCallback(callback: ILogCallback) = client.removeLogCallback(callback)

    override fun sdkVersion(): String = client.version
    override fun notifyAppEnterForeBack(foreground: Boolean) = client.notifyAppEnterForeBack(foreground)
    override fun setLocationOption(option: AMapLocationClientOption) = client.setLocationOption(option)
    override fun setLocationListener(listener: AMapLocationListener) = client.setLocationListener(listener)
    override fun unRegisterLocationListener(listener: AMapLocationListener) = client.unRegisterLocationListener(listener)
    override fun startLocation() = client.startLocation()
    override fun stopLocation() = client.stopLocation()
    override fun onDestroy() = client.onDestroy()
}

internal fun newAmapLocationOption() = AMapLocationClientOption().apply {
    locationMode = AMapLocationClientOption.AMapLocationMode.Hight_Accuracy
    isNeedAddress = false
    isWifiScan = true
    isMockEnable = false
    isLocationCacheEnable = false
    isOffset = true
}

internal fun AMapLocation.toSample(requestId: String): LocationResult {
    val receivedAt = System.currentTimeMillis()
    val receivedElapsedRealtime = SystemClock.elapsedRealtime()
    val sourceElapsedRealtime = TimeUnit.NANOSECONDS.toMillis(locationTickTime.coerceAtLeast(0L))
    return LocationResult(
        latitude = latitude,
        longitude = longitude,
        provider = provider.orEmpty(),
        accuracy = accuracy,
        coordType = coordType.orEmpty(),
        locationType = locationType,
        trustedLevel = trustedLevel,
        // 复用/缓存结果的 time 可能刷新；保留有效源 UTC，并另用源 tick 校验年龄与重复。
        // 其他来源保留 SDK 处理后的 time，尤其不能绕过 GPS 时间校正。
        locationTime = when (locationType) {
            AMapLocation.LOCATION_TYPE_SAME_REQ,
            AMapLocation.LOCATION_TYPE_FIX_CACHE -> locationUtcTime.takeIf { it > 0L }
                ?: time.takeIf { sourceElapsedRealtime > 0L } ?: 0L
            else -> time
        },
        receivedAt = receivedAt,
        receivedElapsedRealtime = receivedElapsedRealtime,
        // SDK tick 使用开机后的纳秒时间；0 表示来源时钟未知，不能用接收时钟伪造新点。
        sourceElapsedRealtime = sourceElapsedRealtime,
        isMock = isMock,
        isLastLocation = isFixLastLocation,
        errorCode = errorCode,
        errorInfo = errorInfo.orEmpty(),
        requestId = requestId,
    )
}

private const val MAX_AMAP_DETAIL_LENGTH = 4_096

// 高德开放平台公开的 Key/鉴权配置类 info 值（lbs.amap.com/api/webservice/guide/tools/info）。
// 11.3.101 SDK 对非 INVALID_USER_KEY 的鉴权失败（如 USER_KEY_RECYCLED）会回调 errorCode=8。
private val AMAP_AUTH_FAILURE_KIND = Regex(
    "(?<![A-Za-z0-9_])(USER_KEY_RECYCLED|INVALID_USER_KEY|INVALID_USER_SCODE|" +
        "USERKEY_PLAT_NOMATCH|INSUFFICIENT_PRIVILEGES|SERVICE_NOT_AVAILABLE)(?![A-Za-z0-9_])",
)

internal fun amapAuthFailureKind(errorInfo: String?, locationDetail: String?): String? {
    val detail = listOfNotNull(errorInfo, locationDetail)
        .joinToString("\n") { it.take(MAX_AMAP_DETAIL_LENGTH) }
    return AMAP_AUTH_FAILURE_KIND.find(detail)?.groupValues?.get(1)
}

internal fun locationFailure(location: AMapLocation?): LocationFailure {
    val code = location?.let { runCatching { it.errorCode }.getOrNull() }
    val base = locationFailure(code)
    if (base == LocationFailure.UNAVAILABLE && code == AMapLocation.ERROR_CODE_UNKNOWN) {
        val info = runCatching { location.errorInfo }.getOrNull()
        val detail = runCatching { location.locationDetail }.getOrNull()
        if (amapAuthFailureKind(info, detail) != null) return LocationFailure.CONFIGURATION
    }
    return base
}

internal fun locationFailure(code: Int?): LocationFailure = when (code) {
    AMapLocation.ERROR_CODE_FAILURE_LOCATION_PERMISSION,
    AMapLocation.ERROR_CODE_FAILURE_COARSE_LOCATION -> LocationFailure.PERMISSION
    AMapLocation.ERROR_CODE_FAILURE_AUTH,
    AMapLocation.ERROR_CODE_FAILURE_INIT,
    AMapLocation.ERROR_CODE_SERVICE_FAIL,
    AMapLocation.ERROR_CODE_INVALID_PARAMETER -> LocationFailure.CONFIGURATION
    AMapLocation.ERROR_CODE_FAILURE_CONNECTION -> LocationFailure.NETWORK
    AMapLocation.ERROR_CODE_FAILURE_SIMULATION_LOCATION,
    AMapLocation.ERROR_CODE_FAILURE_WIFI_INFO -> LocationFailure.QUALITY
    else -> LocationFailure.UNAVAILABLE
}
