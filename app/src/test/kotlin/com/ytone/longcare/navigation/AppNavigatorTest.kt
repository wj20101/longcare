package com.ytone.longcare.navigation

import androidx.navigation3.runtime.NavKey
import com.ytone.longcare.core.navigation.NavigationConstants
import com.ytone.longcare.model.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class AppNavigatorTest {
    @Test fun devicePagesUseFullscreenWithoutCustomerBridgeAndReturnToCaller() {
        val nav = navigator()
        val home = nav.top()
        for (url in listOf("https://device.invalid/install?source=app", "https://device.invalid/preview?sn=test", "HTTPS://device.invalid/install")) {
            nav.navigateToDevicePage(url, "设备")
            val page = nav.top()
            val route = page.route as WebViewRoute
            assertEquals(url, route.url)
            assertFalse(route.showNativeToolbar)
            assertFalse(route.isEvaluation)
            assertFalse(route.canOpenCustomerDetails)
            assertTrue(nav.forEntry(page.id).popBackStack())
            assertEquals(home, nav.top())
        }
        for (invalid in listOf("", "javascript:alert(1)", "file:///sdcard/test.html", "http://zcclient.ytone.cn/zhichi/install", "http://device.invalid/preview", "https://", "not a url")) {
            nav.navigateToDevicePage(invalid, "设备")
            assertEquals(home, nav.top())
        }
    }

    @Test fun `registration route preserves location metadata without refreshing timestamps`() {
        val sample = com.ytone.longcare.model.LocationResult(31.0, 121.0, "network", 8f, "GCJ02", 5, 1,
            locationTime = 100_000, receivedAt = 100_000, receivedElapsedRealtime = 1_000)
        val route = SalesRoute(com.ytone.longcare.presentation.sales.SalesPage.REGISTRATION_CONFIRM,
            registrationLocation = sample)
        val restored = Json.decodeFromString<SalesRoute>(Json.encodeToString(route))
        assertEquals(sample, restored.registrationLocation)
        assertEquals(com.ytone.longcare.domain.location.LocationQuality.Rejection.STALE,
            com.ytone.longcare.domain.location.LocationQuality.rejection(requireNotNull(restored.registrationLocation),
                120_000, 21_000))
    }
    @Test fun evaluationPresentationIsExplicitAndIndependentFromClosePurpose() {
        val nav = navigator()
        nav.navigateToEvaluationForm("https://evaluation.invalid/form", "任意标题")
        val form = nav.top().route as WebViewRoute
        assertTrue(form.isEvaluation)
        assertFalse(form.showNativeToolbar)
        assertTrue(form.canOpenCustomerDetails)
        nav.popBackStack()
        nav.navigateToEvaluationReport("https://evaluation.invalid/report", "任意标题")
        val report = nav.top().route as WebViewRoute
        assertFalse(report.isEvaluation)
        assertFalse(report.showNativeToolbar)
        assertTrue(report.canOpenCustomerDetails)
        nav.popBackStack()
        nav.navigateToWebView("https://evaluation.invalid/form", "任意标题")
        val ordinary = nav.top().route as WebViewRoute
        assertFalse(ordinary.isEvaluation)
        assertTrue(ordinary.showNativeToolbar)
        assertFalse(ordinary.canOpenCustomerDetails)
        assertFalse(WebViewRoute("https://evaluation.invalid/report", "评估报告",
            showNativeToolbar = false).canOpenCustomerDetails)
        listOf(form, report, ordinary).forEach { route ->
            assertEquals(route, Json.decodeFromString<WebViewRoute>(Json.encodeToString(route)))
        }
    }

    @Test fun restoredOrderCameraRetainsOriginalOwnerCategoryAndCaptureId() {
        val target = com.ytone.longcare.model.OrderPhotoTarget(
            com.ytone.longcare.model.OrderKey(42, 9), com.ytone.longcare.model.ImageType.CENTER_CARE, "2:4:7",
        )
        val entry = AppNavEntry(CameraRoute(WatermarkData("服务中", "老人", "护理员", "地址"), target))
        val restored = Json.decodeFromString<AppNavEntry>(Json.encodeToString(entry))
        assertEquals(target, (restored.route as CameraRoute).target)
    }

    @Test fun evaluationCloseReturnsToCallerAndLateCloseCannotPopNewPage() {
        val navigator = navigator()
        val homeId = navigator.top().id
        val route = WebViewRoute("https://evaluation.invalid/form", "表单评估", isEvaluation = true)
        assertEquals(route, Json.decodeFromString<WebViewRoute>(Json.encodeToString(route)))
        navigator.navigate(route)
        val form = navigator.page()
        assertTrue(form.canHandleCallback())
        assertTrue(form.popBackStack())
        assertEquals(homeId, navigator.top().id)
        navigator.navigate(WebViewRoute("https://evaluation.invalid/report", "报告"))
        assertFalse(form.canHandleCallback())
        assertFalse(form.popBackStack())
        assertEquals("报告", (navigator.top().route as WebViewRoute).title)
    }

    private val order = OrderNavParams(Long.MAX_VALUE, 7)
    private val camera = CameraRoute(WatermarkData("长护盾 & ? / 中文", "客户", "护理员", "a/b?x=中文#1"))
    private fun navigator(root: AppRoute = HomeRoute) = AppNavigator(mutableListOf(AppNavEntry(root)), NavigationResults())
    private fun AppNavigator.top() = backStack.last() as AppNavEntry
    private fun AppNavigator.page() = forEntry(top().id)

    @Test fun allRoutesRoundTripWithStableEntryAndCallerIds() {
        val routes = listOf(LoginRoute, CardDiagnosticsRoute, HomeRoute,
            SalesRoute(com.ytone.longcare.presentation.sales.SalesPage.CUSTOMER_DETAIL, 7),
            ServiceRoute(order), NursingExecutionRoute(order),
            WebViewRoute("https://example.test/a?b=中文&c=%2F#1", "条款 / ?"), SelectServiceRoute(order),
            WebViewRoute("https://evaluation.invalid/form", "评估", isEvaluation = true),
            PhotoUploadRoute(order), CarePlansListRoute, ServiceRecordsListRoute,
            IdentificationRoute(order),
            DefaultFaceVerificationRoute(order), UserListRoute("HAVE_SERVICE"),
            UserServiceRecordRoute(Long.MAX_VALUE, "测试", "中国 / \"街道\""), camera, ManualFaceCaptureRoute,
            NfcSignInRoute(order, SignInMode.START_ORDER),
            NfcSignInRoute(order, SignInMode.END_ORDER, EndOderInfo(listOf(1), "2:3:7", endType = 2)),
            ServiceCountdownRoute(order), ServiceCountdownRoute(order, listOf(1, 2)),
            ServiceCompleteRoute(order, ServiceCompleteData(clientName = "用户", clientAge = 90)),
            EndServiceSelectionRoute(order, 2))
        val registry = AppEntryProviderBuilder().apply { registerAppNavGraphs(navigator()) }
        assertEquals(routes.map { it::class }.toSet(), registry.destinations.keys)
        routes.forEach { route ->
            val entry = AppNavEntry(route, callerId = "caller", homeId = "home")
            assertEquals(entry, Json.decodeFromString<AppNavEntry>(Json.encodeToString(entry)))
            assertNotEquals(entry.id, AppNavEntry(route).id)
        }
    }

    @Test fun rootAndEmptyStackCannotPop() {
        assertFalse(navigator().popBackStack())
        assertFalse(AppNavigator(mutableListOf(), NavigationResults()).popBackStack())
    }

    @Test fun diagnosticsReturnsToOriginalLoginAndIgnoresDuplicateConfirmation() {
        val nav = navigator(LoginRoute)
        val original = nav.top()
        val login = nav.page()
        login.navigateWhenResumed(CardDiagnosticsRoute)
        login.navigateWhenResumed(CardDiagnosticsRoute)
        assertEquals(2, nav.backStack.size)
        val diagnostics = nav.page()
        assertTrue(diagnostics.popBackStack())
        assertEquals(original, nav.top())
        assertFalse(diagnostics.popBackStack())
        login.navigateToHomeFromLogin()
        login.navigateWhenResumed(CardDiagnosticsRoute)
        assertEquals(listOf(HomeRoute), nav.backStack.map { (it as AppNavEntry).route })
    }

    @Test fun loginDropsAnonymousHistoryAndStaleLoginCannotRepeat() {
        val nav = navigator(LoginRoute)
        val login = nav.page()
        login.navigateToHomeFromLogin()
        val home = nav.top()
        login.navigateToHomeFromLogin()
        assertEquals(listOf(home), nav.backStack)
        assertEquals(HomeRoute, home.route)
    }

    @Test fun sameArgumentsCreateDistinctEntries() {
        val nav = navigator()
        nav.navigate(camera)
        val first = nav.top()
        nav.navigate(camera)
        assertNotEquals(first.id, nav.top().id)
        assertEquals(first.id, nav.top().callerId)
    }

    @Test fun identificationReplacesSourceAndKeepsEarlierCaller() {
        val nav = navigator()
        val home = nav.top()
        nav.navigate(ServiceRoute(order))
        val source = nav.page()
        source.navigateToIdentification(order)
        assertEquals(listOf(HomeRoute, IdentificationRoute(order)), nav.backStack.map { (it as AppNavEntry).route })
        assertEquals(home.id, nav.top().callerId)
        source.popBackStack()
        assertEquals(2, nav.backStack.size)
    }

    @Test fun completionPreservesHomeAndBackReturnsHomeAsConfirmed() {
        val nav = navigator()
        val home = nav.top()
        nav.navigate(ServiceRoute(order))
        nav.navigate(IdentificationRoute(order))
        nav.page().navigateToServiceComplete(order, ServiceCompleteData())
        assertEquals(2, nav.backStack.size)
        assertEquals(home, nav.backStack.first())
        assertTrue(nav.popBackStack())
        assertEquals(home, nav.top())
    }

    @Test fun homeResetCreatesNewScopeAndClearsResults() {
        val nav = navigator()
        val old = nav.top()
        nav.results.handle(old.id).set(NavigationConstants.CAPTURED_IMAGE_URI_KEY, "file://old")
        nav.navigate(camera)
        nav.page().resetToHome()
        assertNotEquals(old.id, nav.top().id)
        assertEquals("{}", nav.results.snapshot())
    }

    @Test fun nestedCameraResultSurvivesRestoreAndUploadReturnsToItsOriginalCaller() {
        val nav = navigator(ServiceCountdownRoute(order))
        val countdown = nav.top()
        nav.navigate(PhotoUploadRoute(order))
        val upload = nav.top()
        nav.navigate(camera)
        val cameraPage = nav.page()
        assertTrue(cameraPage.returnResult(NavigationConstants.CAPTURED_IMAGE_URI_KEY, "content://camera"))
        assertFalse(cameraPage.returnResult(NavigationConstants.CAPTURED_IMAGE_URI_KEY, "duplicate"))
        val restoredStack = Json.decodeFromString<List<AppNavEntry>>(Json.encodeToString(nav.backStack.map { it as AppNavEntry }))
        val restored = AppNavigator(restoredStack.toMutableList<NavKey>(), NavigationResults.restore(nav.results.snapshot()))
        val uploadPage = restored.page()
        assertEquals(upload.id, restored.top().id)
        assertEquals(PhotoUploadRoute(order), restored.top().route)
        assertEquals(countdown.id, uploadPage.previousBackStackEntry!!.id)
        assertEquals("content://camera", uploadPage.handle(upload).results.getStateFlow<String>(NavigationConstants.CAPTURED_IMAGE_URI_KEY, null).value)
        uploadPage.popBackStack()
        assertEquals(countdown.id, restored.top().id)
    }

    @Test fun restoringAnOlderStackKeepsTheCameraResultAndDropsTheRedundantUploadList() {
        val key = NavigationConstants.CAPTURED_IMAGE_URI_KEY
        val oldList = "photo_upload_result"
        val serialized = Json.encodeToString(mapOf("caller" to mapOf(
            oldList to "obsolete", key to Json.encodeToString("content://camera"),
        )))
        val restored = NavigationResults.restore(serialized)
        assertEquals("content://camera", restored.handle("caller").getStateFlow<String>(key, null).value)
        assertFalse(restored.snapshot().contains(oldList))
    }

    @Test fun consumingEmitsNullAndSameValueCanBeDeliveredAgain() {
        val store = NavigationResults()
        val handle = store.handle("caller")
        val key = NavigationConstants.CAPTURED_IMAGE_URI_KEY
        val flow = handle.getStateFlow<String>(key, null)
        handle.set(key, "content://same")
        assertEquals("content://same", flow.value)
        handle.remove<String>(key)
        assertNull(flow.value)
        assertNull(NavigationResults.restore(store.snapshot()).handle("caller").getStateFlow<String>(key, null).value)
        handle.set(key, "content://same")
        assertEquals("content://same", flow.value)
    }

    @Test fun lateProducerCannotWriteIntoANewCallerOrPopItsPage() {
        val nav = navigator()
        nav.navigate(camera)
        val old = nav.page()
        val oldCaller = old.previousBackStackEntry!!
        old.popBackStack()
        nav.navigate(camera)
        assertFalse(oldCaller.results.set(NavigationConstants.CAPTURED_IMAGE_URI_KEY, "late"))
        assertFalse(old.returnResult(NavigationConstants.CAPTURED_IMAGE_URI_KEY, "late"))
        assertFalse(old.popBackStack())
        assertNull(oldCaller.results.getStateFlow<String>(NavigationConstants.CAPTURED_IMAGE_URI_KEY, null).value)
        assertEquals(2, nav.backStack.size)
    }

    @Test fun cameraWithoutACallerDoesNotAcknowledgeAPhoto() {
        val nav = navigator(camera)
        assertFalse(nav.page().returnResult(NavigationConstants.CAPTURED_IMAGE_URI_KEY, "file://unclaimed"))
        assertEquals(camera, nav.top().route)
    }

    @Test fun cameraWithMissingCallerClosesWithoutDeliveringToAnotherPage() {
        val nav = navigator()
        val home = nav.top()
        nav.backStack.add(AppNavEntry(camera, callerId = "removed"))
        val key = NavigationConstants.CAPTURED_IMAGE_URI_KEY
        assertFalse(nav.page().returnResult(key, "late"))
        assertEquals(home.id, nav.top().id)
        assertNull(nav.handle(home).results.getStateFlow<String>(key, null).value)
    }

    @Test fun differentEntryMailboxesNeverShareAndDropClearsSubscribers() {
        val store = NavigationResults()
        val a = store.handle("a")
        val b = store.handle("b")
        val key = NavigationConstants.DEFAULT_FACE_VERIFICATION_RESULT_KEY
        val flow = a.getStateFlow<Boolean>(key, null)
        a.set(key, false)
        assertEquals(false, flow.value)
        assertNull(b.getStateFlow<Boolean>(key, null).value)
        store.drop("a")
        assertNull(flow.value)
    }
}
