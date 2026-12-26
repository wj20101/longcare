package com.ytone.longcare.navigation

import com.ytone.longcare.model.OrderPhotoTarget
import androidx.annotation.Keep
import com.ytone.longcare.model.WatermarkData
import kotlinx.serialization.Serializable

/**
 * 类型安全的导航路由定义
 * 使用 Kotlin Serialization 来确保参数传递的安全性
 * 
 * 设计原则：只传递orderId，通过UnifiedOrderRepository获取完整数据
 */

/**
 * 登录页面路由
 */
@Keep
@Serializable
object LoginRoute : AppRoute

@Keep
@Serializable
object CardDiagnosticsRoute : AppRoute

/**
 * 主页路由
 */
@Keep
@Serializable
object HomeRoute : AppRoute

/**
 * 服务详情页面路由
 * @param orderParams 订单导航参数
 */
@Keep
@Serializable
data class ServiceRoute(val orderParams: OrderNavParams) : AppRoute

/**
 * 护理执行页面路由
 * @param orderParams 订单导航参数
 */
@Keep
@Serializable
data class NursingExecutionRoute(val orderParams: OrderNavParams) : AppRoute


/**
 * WebView页面路由
 * @param url 要加载的网页URL
 * @param title 页面标题
 */
@Keep
@Serializable
data class WebViewRoute(
    val url: String,
    val title: String,
    val isEvaluation: Boolean = false,
    val showNativeToolbar: Boolean = true,
    val canOpenCustomerDetails: Boolean = false,
    val evaluationCustomerId: Int = 0,
) : AppRoute

/**
 * 选择服务页面路由
 * @param orderParams 订单导航参数
 */
@Keep
@Serializable
data class SelectServiceRoute(val orderParams: OrderNavParams) : AppRoute

/**
 * 照片上传页面路由
 * @param orderParams 订单导航参数
 */
@Keep
@Serializable
data class PhotoUploadRoute(val orderParams: OrderNavParams) : AppRoute

/**
 * 护理计划列表页面路由
 */
@Keep
@Serializable
object CarePlansListRoute : AppRoute

/**
 * 服务记录列表页面路由
 */
@Keep
@Serializable
object ServiceRecordsListRoute : AppRoute

/**
 * 身份认证页面路由
 * @param orderParams 订单导航参数
 */
@Keep
@Serializable
data class IdentificationRoute(val orderParams: OrderNavParams) : AppRoute

/**
 * 订单默认人脸检测与服务端比对页面路由。
 * @param orderParams 订单导航参数
 */
@Keep
@Serializable
data class DefaultFaceVerificationRoute(val orderParams: OrderNavParams) : AppRoute

/**
 * 用户列表页面路由
 * @param listType 列表类型：HAVE_SERVICE(已服务工时)、NO_SERVICE(未服务工时)、SERVICE_COUNT(服务次数)
 */
@Keep
@Serializable
data class UserListRoute(val listType: String) : AppRoute

/**
 * 用户服务记录页面路由
 * @param userId 用户ID
 * @param userName 用户昵称
 * @param userAddress 用户地址
 */
@Keep
@Serializable
data class UserServiceRecordRoute(val userId: Long, val userName: String, val userAddress: String) : AppRoute

/**
 * 相机页面路由
 * @param watermarkData 水印数据
 */
@Keep
@Serializable
data class CameraRoute(val watermarkData: WatermarkData, val target: OrderPhotoTarget? = null) : AppRoute

/**
 * 手动人脸捕获页面路由
 */
@Serializable
object ManualFaceCaptureRoute : AppRoute
