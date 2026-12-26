package com.ytone.longcare.features.nfc.ui

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ytone.longcare.common.utils.CustomBackHandler
import com.ytone.longcare.common.utils.singleClick
import com.ytone.longcare.features.nfc.api.NfcWorkflowActions
import com.ytone.longcare.features.nfc.vm.NfcSignInUiState
import com.ytone.longcare.features.nfc.vm.NfcWorkflowViewModel
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.navigation.EndOderInfo
import com.ytone.longcare.navigation.SignInMode
import com.ytone.longcare.theme.bgGradientBrush

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NfcWorkflowScreen(
    actions: NfcWorkflowActions,
    orderKey: OrderKey,
    signInMode: SignInMode,
    endOderInfo: EndOderInfo? = null,
    nfcViewModel: NfcWorkflowViewModel = hiltViewModel(),
) {
    val uiState by nfcViewModel.uiState.collectAsStateWithLifecycle()
    val pendingNfcData by nfcViewModel.pendingNfcData.collectAsStateWithLifecycle()
    val scanMode by nfcViewModel.scanMode.collectAsStateWithLifecycle()
    val readerUiState by nfcViewModel.readerUiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = context as? Activity

    val signInState = mapNfcSignInState(uiState)
    val loadingReason = (uiState as? NfcSignInUiState.Loading)?.reason
    val failureStatusText = (uiState as? NfcSignInUiState.Error)
        ?.message
        ?.takeIf { it.isNotBlank() }

    val onBack = buildNfcWorkflowBackAction(signInMode, signInState, actions)
    CustomBackHandler(customAction = onBack)

    val requestLocation = rememberNfcLocationRequest(
        context = context,
        nfcViewModel = nfcViewModel,
    )

    NfcWorkflowEffects(
        activity = activity,
        orderKey = orderKey,
        signInMode = signInMode,
        endOderInfo = endOderInfo,
        scanMode = scanMode,
        nfcViewModel = nfcViewModel,
        onLocationRequest = requestLocation,
    )

    val titleRes = resolveNfcWorkflowTitleRes(signInMode)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgGradientBrush)
    ) {
        Scaffold(
            topBar = {
                NfcWorkflowTopBar(
                    titleRes = titleRes,
                    onBack = onBack
                )
            },
            bottomBar = {
                NfcWorkflowBottomBar(
                    signInState = signInState,
                    signInMode = signInMode,
                    scanMode = scanMode,
                    readerUiState = readerUiState,
                    loadingReason = loadingReason,
                    onSuccessClick = singleClick {
                        handleNfcSuccessAction(
                            signInMode = signInMode,
                            orderKey = orderKey,
                            endOderInfo = endOderInfo,
                            uiState = uiState,
                            nfcViewModel = nfcViewModel,
                            actions = actions,
                        )
                    },
                    onRetryClick = {
                        if ((uiState as? NfcSignInUiState.Error)?.needsPhotoUpload == true) {
                            nfcViewModel.resetState()
                            actions.onNavigateToPhotoUpload(orderKey)
                        } else {
                            nfcViewModel.retryLocation(requestLocation)
                        }
                    }
                )
            },
            containerColor = Color.Transparent
        ) { paddingValues ->
            NfcWorkflowBodyContent(
                paddingValues = paddingValues,
                orderKey = orderKey,
                signInMode = signInMode,
                endOderInfo = endOderInfo,
                nfcViewModel = nfcViewModel,
                signInState = signInState,
                loadingReason = loadingReason,
                failureStatusText = failureStatusText,
                scanMode = scanMode,
                readerUiState = readerUiState,
            )
        }

        NfcWorkflowDialogs(
            pendingNfcData = pendingNfcData,
            uiState = uiState,
            onConfirmLocationActivation = { nfcViewModel.confirmLocationActivation(it, requestLocation) },
            onCancelLocationActivation = nfcViewModel::cancelLocationActivation,
            onConfirmEndOrder = { nfcViewModel.confirmEndOrder(it, requestLocation) },
            onCancelEndOrder = nfcViewModel::cancelEndOrder
        )
    }
}
