package com.ytone.longcare.app

import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import com.ytone.longcare.model.photoAccount
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.domain.repository.OrderImageRepository
import com.ytone.longcare.core.common.di.ApplicationScope
import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.WorkManager
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import com.ytone.longcare.BuildConfig
import com.ytone.longcare.common.diagnostics.CrashReportGateway
import com.ytone.longcare.common.utils.KLogger
import com.ytone.longcare.common.utils.LogConfig
import com.ytone.longcare.common.utils.LogFileConfig
import com.ytone.longcare.common.utils.PrivacyConsentManager
import com.ytone.longcare.features.countdown.manager.CountdownNotificationManager
import com.ytone.longcare.features.location.session.LocationSessionLifecycleObserver
import com.ytone.longcare.worker.UpdateWorker
import dagger.hilt.android.HiltAndroidApp
import java.io.File
import javax.inject.Inject
import javax.inject.Provider
import java.util.concurrent.atomic.AtomicBoolean

@HiltAndroidApp
class MainApplication : Application(), SingletonImageLoader.Factory, Configuration.Provider {
    @Inject
    lateinit var imageLoaderProvider: Provider<ImageLoader>

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var privacyConsentManager: PrivacyConsentManager

    @Inject
    lateinit var locationSessionLifecycleObserver: LocationSessionLifecycleObserver

    @Inject
    lateinit var countdownNotificationManager: CountdownNotificationManager

    @Inject @ApplicationScope lateinit var applicationScope: CoroutineScope
    @Inject lateinit var sessions: UserSessionRepository
    @Inject lateinit var photos: Provider<OrderImageRepository>

    private val postConsentInitDone = AtomicBoolean(false)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()

        initLogger()
        locationSessionLifecycleObserver.start()
        countdownNotificationManager.startSessionObservation { privacyConsentManager.isPrivacyConsented }

        // 只有用户已同意隐私政策才初始化 SDK。
        if (privacyConsentManager.isPrivacyConsented) {
            performPostConsentInit()
        }
    }

    /**
     * 隐私同意后调用，初始化需要设备标识符的 SDK，并清除旧版更新检查任务。
     * 首次同意时由 UI 层调用，后续启动由 onCreate 直接调用。
     */
    fun performPostConsentInit() {
        if (!postConsentInitDone.compareAndSet(false, true)) return
        initCrashReportingIfNeeded()
        applicationScope.launch {
            sessions.sessionSnapshot.map { it.photoAccount() }.distinctUntilChanged().collect { account ->
                if (account != null) photos.get().resumePendingRemovals()
            }
        }
        WorkManager.getInstance(this).cancelUniqueWork(UpdateWorker.LEGACY_WORK_NAME)
    }

    private fun initCrashReportingIfNeeded() {
        CrashReportGateway.initialize(this, enabled = !BuildConfig.DEBUG)
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader = imageLoaderProvider.get()

    private fun initLogger() {
        val logDirectory = File(filesDir, "logs")
        KLogger.init(
            LogConfig(
                enabled = BuildConfig.DEBUG,
                globalTag = "LongCare",
                logToFileEnabled = BuildConfig.DEBUG,
                logFileConfig = LogFileConfig(directoryPath = logDirectory.absolutePath),
                maskSensitiveInfo = true
            )
        )
    }
}
