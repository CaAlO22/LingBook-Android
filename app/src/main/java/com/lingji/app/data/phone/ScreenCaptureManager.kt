package com.lingji.app.data.phone

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 屏幕捕获的授权与状态管理。MediaProjection 需要用户在系统弹窗里同意，
 * 工具层不能直接拉起授权——screenshot 工具置位 requestPending，
 * MainActivity 观察后弹说明框，用户确认再走系统授权流程。
 */
@Singleton
class ScreenCaptureManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val _requestPending = MutableStateFlow(false)
    val requestPending: StateFlow<Boolean> = _requestPending

    val isCapturing: Boolean get() = ScreenCaptureService.isActive

    fun requestConsent() {
        _requestPending.value = true
    }

    fun dismissRequest() {
        _requestPending.value = false
    }

    fun consentIntent(): Intent {
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        return mpm.createScreenCaptureIntent()
    }

    fun startCapture(resultCode: Int, data: Intent) {
        ScreenCaptureService.start(context, resultCode, data)
        dismissRequest()
    }

    suspend fun capture(): String? = ScreenCaptureService.capture()
}