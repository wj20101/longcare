package com.ytone.longcare.features.identification.ui

import kotlinx.coroutines.flow.first
import com.ytone.longcare.features.identification.vm.IdentificationState
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import android.content.Context
import android.widget.Toast
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.ytone.longcare.features.identification.api.IdentificationActions
import com.ytone.longcare.features.identification.vm.FaceVerificationState
import com.ytone.longcare.features.identification.vm.IdentificationUiAction
import com.ytone.longcare.features.identification.vm.IdentificationUiEffect
import com.ytone.longcare.features.identification.vm.IdentificationViewModel
import com.ytone.longcare.features.identification.vm.PhotoUploadState
import com.ytone.longcare.features.identification.vm.VerificationType
import com.ytone.longcare.model.OrderKey
import com.ytone.longcare.shared.vm.SharedOrderDetailViewModel

@Composable
internal fun IdentificationScreenEffects(
    actions: IdentificationActions,
    orderKey: OrderKey,
    sharedOrderDetailViewModel: SharedOrderDetailViewModel,
    identificationViewModel: IdentificationViewModel,
    faceImagePath: String?,
    faceVerificationState: FaceVerificationState,
    currentVerificationType: VerificationType?,
    pendingUiActions: List<IdentificationUiAction>,
    context: Context,
) {
    val currentActions = rememberUpdatedState(actions)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(orderKey, identificationViewModel, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            identificationViewModel.identificationState.first { it != IdentificationState.INITIAL }
            identificationViewModel.resumeElderPhoto(orderKey)
            identificationViewModel.photoUploadState.collect { state ->
                when (state) {
                    is PhotoUploadState.Success -> if (state.order == orderKey &&
                        identificationViewModel.canNavigateWithPhoto(state) &&
                        currentActions.value.onNavigateToSelectService(orderKey)
                    ) identificationViewModel.acknowledgePhotoNavigation(state)
                    is PhotoUploadState.Error -> identificationViewModel.resetPhotoUploadState()
                    else -> Unit
                }
            }
        }
    }

    LaunchedEffect(orderKey) {
        sharedOrderDetailViewModel.getOrderInfo(orderKey)
    }

    LaunchedEffect(faceVerificationState, currentVerificationType) {
        when (faceVerificationState) {
            is FaceVerificationState.Success -> {
                when (currentVerificationType) {
                    VerificationType.SERVICE_PERSON -> {
                        identificationViewModel.setServicePersonVerified()
                    }

                    VerificationType.ELDER -> {
                        identificationViewModel.setElderVerified()
                        if (orderKey.orderId > 0) {
                            identificationViewModel.updateFaceVerificationStatus(
                                orderKey = orderKey,
                                verified = true
                            )
                        }
                    }

                    null -> {}
                }
            }

            is FaceVerificationState.Error -> {}
            is FaceVerificationState.Cancelled -> {}
            else -> {}
        }
    }

    val pendingAction = pendingUiActions.firstOrNull()
    LaunchedEffect(pendingAction?.id) {
        pendingAction?.let { action ->
            when (val effect = action.effect) {
                is IdentificationUiEffect.NavigateToDefaultFaceVerification -> {
                    actions.onNavigateToDefaultFaceVerification(effect.orderKey)
                }

                is IdentificationUiEffect.NavigateToFaceCapture -> {
                    Toast.makeText(
                        context,
                        context.getString(effect.messageRes),
                        Toast.LENGTH_SHORT,
                    ).show()
                    actions.onNavigateToManualFaceCapture()
                }

                is IdentificationUiEffect.ShowMessage -> {
                    val duration = if (effect.long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                    Toast.makeText(context, effect.message, duration).show()
                }
            }
            identificationViewModel.consumeUiAction(action.id)
        }
    }

    LaunchedEffect(faceImagePath) {
        faceImagePath?.let { imagePath ->
            identificationViewModel.handleFaceCaptureResult(imagePath)
            actions.clearFaceImagePath()
        }
    }
}
