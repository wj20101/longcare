package com.ytone.longcare.di

import com.ytone.longcare.domain.repository.OrderPhotoCheckout
import com.ytone.longcare.domain.repository.OrderPhotoStore
import com.ytone.longcare.common.network.SessionInvalidationHandler
import com.ytone.longcare.data.repository.DefaultSessionInvalidationHandler
import com.ytone.longcare.data.repository.DefaultUserSessionRepository
import com.ytone.longcare.data.repository.HomeDeviceRepositoryImpl
import com.ytone.longcare.data.repository.IdentificationRepositoryImpl
import com.ytone.longcare.data.repository.ImageRepository
import com.ytone.longcare.data.repository.LocationRepositoryImpl
import com.ytone.longcare.data.repository.LoginRepositoryImpl
import com.ytone.longcare.data.repository.OrderRepositoryImpl
import com.ytone.longcare.data.repository.ProfileRepositoryImpl
import com.ytone.longcare.data.repository.SaleRepositoryImpl
import com.ytone.longcare.data.repository.SystemRepositoryImpl
import com.ytone.longcare.data.repository.TencentFaceRepositoryImpl
import com.ytone.longcare.data.repository.UnifiedOrderRepository
import com.ytone.longcare.data.repository.UserListRepositoryImpl
import com.ytone.longcare.domain.faceauth.TencentFaceRepository
import com.ytone.longcare.domain.faceauth.FaceVerificationSession
import com.ytone.longcare.data.repository.UserSessionTracker
import com.ytone.longcare.domain.identification.IdentificationRepository
import com.ytone.longcare.domain.home.HomeDeviceRepository
import com.ytone.longcare.domain.login.LoginRepository
import com.ytone.longcare.domain.location.LocationRepository
import com.ytone.longcare.domain.order.OrderRepository
import com.ytone.longcare.domain.profile.ProfileRepository
import com.ytone.longcare.domain.repository.OrderDetailRepository
import com.ytone.longcare.domain.repository.OrderImageRepository
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.domain.sale.SaleRepository
import com.ytone.longcare.domain.system.SystemRepository
import com.ytone.longcare.domain.userlist.UserListRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {

    @Binds
    abstract fun bindFaceVerificationSession(impl: UserSessionTracker): FaceVerificationSession

    @Binds
    @Singleton
    abstract fun bindUserSessionRepository(impl: DefaultUserSessionRepository): UserSessionRepository

    @Binds
    @Singleton
    abstract fun bindSessionInvalidationHandler(
        impl: DefaultSessionInvalidationHandler,
    ): SessionInvalidationHandler

    @Binds
    @Singleton
    abstract fun bindLoginRepository(impl: LoginRepositoryImpl): LoginRepository

    @Binds
    @Singleton
    abstract fun bindProfileRepository(impl: ProfileRepositoryImpl): ProfileRepository

    @Binds
    @Singleton
    abstract fun bindHomeDeviceRepository(impl: HomeDeviceRepositoryImpl): HomeDeviceRepository

    @Binds
    @Singleton
    abstract fun bindOrderRepository(impl: OrderRepositoryImpl): OrderRepository
    
    @Binds
    @Singleton
    abstract fun bindTencentFaceRepository(impl: TencentFaceRepositoryImpl): TencentFaceRepository

    @Binds
    @Singleton
    abstract fun bindLocationRepository(impl: LocationRepositoryImpl): LocationRepository

    @Binds
    @Singleton
    abstract fun bindUserListRepository(impl: UserListRepositoryImpl): UserListRepository

    @Binds
    @Singleton
    abstract fun bindSaleRepository(impl: SaleRepositoryImpl): SaleRepository

    @Binds
    @Singleton
    abstract fun bindSystemRepository(impl: SystemRepositoryImpl): SystemRepository

    @Binds
    @Singleton
    abstract fun bindIdentificationRepository(impl: IdentificationRepositoryImpl): IdentificationRepository

    @Binds
    @Singleton
    abstract fun bindOrderDetailRepository(impl: UnifiedOrderRepository): OrderDetailRepository

    @Binds
    @Singleton
    abstract fun bindOrderImageRepository(impl: ImageRepository): OrderImageRepository

    @Binds
    abstract fun bindOrderPhotoCheckout(impl: ImageRepository): OrderPhotoCheckout

    @Binds
    abstract fun bindOrderPhotoStore(impl: ImageRepository): OrderPhotoStore
}
