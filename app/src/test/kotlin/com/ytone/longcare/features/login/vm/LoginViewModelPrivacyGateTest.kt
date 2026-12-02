package com.ytone.longcare.features.login.vm

import com.ytone.longcare.model.result.ApiResult
import com.ytone.longcare.common.utils.LoginPreferencesManager
import com.ytone.longcare.domain.login.LoginRepository
import com.ytone.longcare.domain.repository.UserSessionRepository
import com.ytone.longcare.model.LoginResultModel
import com.ytone.longcare.model.StartConfigResultModel
import com.ytone.longcare.util.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import androidx.test.core.app.ApplicationProvider
import com.ytone.longcare.common.text.ResourceTextResolver

@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class LoginViewModelPrivacyGateTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `init loads startup config immediately`() = runTest {
        val repository = mockk<LoginRepository>(relaxed = true)
        coEvery { repository.getStartConfig() } returns ApiResult.Success(
            StartConfigResultModel(
                userXieYiUrl = "https://example.com/user",
                yinSiXieYiUrl = "https://example.com/privacy"
            )
        )

        val viewModel = createViewModel(repository)

        assertTrue(viewModel.startConfigState.value is StartConfigUiState.Success)
        coVerify(exactly = 1) { repository.getStartConfig() }
    }

    @Test
    fun `startup config is loaded only once regardless of privacy confirmation`() = runTest {
        val repository = mockk<LoginRepository>(relaxed = true)
        coEvery { repository.getStartConfig() } returns ApiResult.Success(
            StartConfigResultModel(
                userXieYiUrl = "https://example.com/user",
                yinSiXieYiUrl = "https://example.com/privacy"
            )
        )

        val viewModel = createViewModel(repository)

        viewModel.onPrivacyAgreementConfirmed()
        viewModel.onPrivacyAgreementConfirmed()

        assertTrue(viewModel.startConfigState.value is StartConfigUiState.Success)
        coVerify(exactly = 1) { repository.getStartConfig() }
    }

    @Test
    fun `send code and login are blocked before privacy confirmation`() = runTest {
        val repository = mockk<LoginRepository>(relaxed = true)
        coEvery { repository.getStartConfig() } returns ApiResult.Success(
            StartConfigResultModel(
                userXieYiUrl = "https://example.com/user",
                yinSiXieYiUrl = "https://example.com/privacy"
            )
        )
        val viewModel = createViewModel(repository)

        viewModel.sendSmsCode("13800138000")
        viewModel.login("13800138000", "123456")

        coVerify(exactly = 0) { repository.sendSmsCode(any()) }
        coVerify(exactly = 0) { repository.login(any(), any()) }
        assertEquals(
            "请先阅读并同意用户协议和隐私政策",
            viewModel.feedback.value?.message
        )
    }

    @Test
    fun `feedback remains until UI consumes the matching event`() = runTest {
        val repository = mockk<LoginRepository>(relaxed = true)
        coEvery { repository.getStartConfig() } returns ApiResult.Success(
            StartConfigResultModel(
                userXieYiUrl = "https://example.com/user",
                yinSiXieYiUrl = "https://example.com/privacy"
            )
        )
        val viewModel = createViewModel(repository)

        viewModel.sendSmsCode("invalid")
        val feedback = requireNotNull(viewModel.feedback.value)

        viewModel.consumeFeedback(feedback.id + 1)
        assertEquals(feedback, viewModel.feedback.value)

        viewModel.consumeFeedback(feedback.id)
        assertNull(viewModel.feedback.value)
    }

    @Test
    fun `failed session write offers retry and does not save the phone until login succeeds`() = runTest {
        val session = mockk<UserSessionRepository>(relaxed = true)
        val preferences = mockk<LoginPreferencesManager>(relaxed = true)
        coEvery { session.login(any()) } throws IOException("storage unavailable")
        val vm = createViewModel(acceptedLogin(), session, preferences)
        vm.onPrivacyAgreementConfirmed()
        vm.login("13800138000", "123456")
        assertEquals(LoginUiState.Error("登录状态保存失败，请重试"), vm.loginState.value)
        assertEquals("登录状态保存失败，请重试", vm.feedback.value?.message)
        verify(exactly = 0) { preferences.saveLastLoginPhoneNumber(any()) }

        coEvery { session.login(any()) } returns Unit
        vm.login("13800138000", "123456")
        assertTrue(vm.loginState.value is LoginUiState.Success)
        verify(exactly = 1) { preferences.saveLastLoginPhoneNumber(any()) }
    }

    @Test
    fun `remembering a phone number cannot undo a persisted login`() = runTest {
        val preferences = mockk<LoginPreferencesManager>(relaxed = true)
        every { preferences.saveLastLoginPhoneNumber(any()) } throws IllegalStateException("preferences unavailable")
        val vm = createViewModel(acceptedLogin(), preferences = preferences)
        vm.onPrivacyAgreementConfirmed()
        vm.login("13800138000", "123456")
        assertTrue(vm.loginState.value is LoginUiState.Success)
        assertNull(vm.feedback.value)
    }

    private fun acceptedLogin(): LoginRepository = mockk {
        coEvery { getStartConfig() } returns ApiResult.Success(StartConfigResultModel())
        coEvery { login(any(), any()) } returns ApiResult.Success(LoginResultModel(userId = 42))
    }

    private fun createViewModel(
        repository: LoginRepository,
        session: UserSessionRepository = mockk(relaxed = true),
        preferences: LoginPreferencesManager = mockk(relaxed = true),
    ): LoginViewModel {
        return LoginViewModel(
            loginRepository = repository,
            userSessionRepository = session,
            loginPreferencesManager = preferences,
            textResolver = ResourceTextResolver(ApplicationProvider.getApplicationContext()),
        )
    }
}
