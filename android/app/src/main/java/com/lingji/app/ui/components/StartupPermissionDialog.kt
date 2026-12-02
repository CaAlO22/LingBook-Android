package com.lingji.app.ui.components

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.lingji.app.R
import com.lingji.app.data.permissions.StartupPermissionGuide

/**
 * 信息岛：3.0 更新后的权限体检引导。
 * 逐项列出缺失权限并跳转对应系统页面；从设置返回后自动复检，全部开启时自动关闭。
 */
@Composable
fun StartupPermissionDialog(
    items: List<StartupPermissionGuide.Item>,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    // 信息岛：点「去开启」先展示具体开启步骤，用户确认后再跳转，避免还没看完说明就被带走。
    var detailKind by remember { mutableStateOf<StartupPermissionGuide.Kind?>(null) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { onRefresh() }

    // 从系统设置页返回应用时重新体检，已开启的条目实时移除。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) onRefresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun open(kind: StartupPermissionGuide.Kind) {
        when (kind) {
            StartupPermissionGuide.Kind.NOTIFICATIONS -> {
                val needsRuntimePermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
                val canAskAgain = needsRuntimePermission && (
                    activity?.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) == true ||
                        !StartupPermissionGuide.notificationPermissionAsked(context)
                    )
                if (canAskAgain) {
                    StartupPermissionGuide.markNotificationPermissionAsked(context)
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    runCatching {
                        context.startActivity(StartupPermissionGuide.notificationSettingsIntent(context))
                    }.onFailure { context.openAppDetails() }
                }
            }

            StartupPermissionGuide.Kind.EXACT_ALARM -> runCatching {
                context.startActivity(StartupPermissionGuide.exactAlarmSettingsIntent(context))
            }.onFailure { context.openAppDetails() }

            StartupPermissionGuide.Kind.ACCESSIBILITY -> runCatching {
                context.startActivity(StartupPermissionGuide.accessibilitySettingsIntent())
            }.onFailure { context.openAppDetails() }

            StartupPermissionGuide.Kind.BATTERY -> runCatching {
                context.startActivity(StartupPermissionGuide.batteryOptimizationSettingsIntent(context))
            }.onFailure { context.openAppDetails() }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.permission_guide_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    stringResource(R.string.permission_guide_intro),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                items.forEach { item ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(vertical = 8.dp)
                        ) {
                            Text(
                                stringResource(item.titleRes),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                stringResource(item.descRes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = { detailKind = item.kind }) {
                            Text(stringResource(R.string.permission_guide_open))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.permission_guide_done))
            }
        }
    )

    // 单项开启说明：先讲清楚去哪、点什么，用户确认后才离开灵记。
    items.find { it.kind == detailKind }?.let { detail ->
        AlertDialog(
            onDismissRequest = { detailKind = null },
            title = { Text(stringResource(detail.titleRes)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(detail.howToRes),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        stringResource(R.string.permission_guide_return_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        detailKind = null
                        open(detail.kind)
                    }
                ) {
                    Text(stringResource(R.string.permission_guide_go_now))
                }
            },
            dismissButton = {
                TextButton(onClick = { detailKind = null }) {
                    Text(stringResource(R.string.permission_guide_not_now))
                }
            }
        )
    }
}

private fun Context.openAppDetails() {
    runCatching { startActivity(StartupPermissionGuide.appDetailsSettingsIntent(this)) }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
