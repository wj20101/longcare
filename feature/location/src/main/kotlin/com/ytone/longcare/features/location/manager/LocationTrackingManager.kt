package com.ytone.longcare.features.location.manager

import com.ytone.longcare.features.location.reporting.LocationReportingManager
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.model.UserSessionSnapshot
import javax.inject.Inject
import javax.inject.Singleton

/** 页面及登录态的适配入口；授权、会话与启停串行化统一由上报管理器负责。 */
@Singleton
class LocationTrackingManager @Inject constructor(
    private val locationReportingManager: LocationReportingManager,
) {
    val pendingRecovery = locationReportingManager.pendingRecovery
    val status = locationReportingManager.status
    fun onAppVisible() = locationReportingManager.onAppVisible()
    fun resumePendingRecovery() = locationReportingManager.resumePendingRecovery()
    fun startTracking(orderKey: OrderKey) = locationReportingManager.startReporting(orderKey)

    fun onSessionStateChanged(snapshot: UserSessionSnapshot) {
        if (snapshot.isResolved) locationReportingManager.setAccount(snapshot.accountSession)
        else locationReportingManager.pauseAuthorization()
    }
}
