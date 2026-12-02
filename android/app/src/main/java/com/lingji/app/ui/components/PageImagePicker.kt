package com.lingji.app.ui.components

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.lingji.app.R
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.lingji.app.util.ImageDataUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class ImagePickerState {
    var pendingCameraUri: Uri? by mutableStateOf(null)
}

@Composable
fun rememberImagePickerState(): ImagePickerState = remember { ImagePickerState() }

@Composable
fun PageImagePicker(
    state: ImagePickerState,
    onImagePicked: (base64: String) -> Unit,
    onDismiss: () -> Unit,
    /** 压缩后的目标体积上限（二进制字节）；页面剩余空间不足时由调用方调小。 */
    maxImageBytes: Int = ImageDataUri.DEFAULT_MAX_BYTES
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showSourceChooser by remember { mutableStateOf(true) }
    var isProcessing by remember { mutableStateOf(false) }

    fun handleImage(uri: Uri, onComplete: () -> Unit = {}) {
        isProcessing = true
        scope.launch {
            val base64 = withContext(Dispatchers.IO) { uriToBase64(context, uri, maxImageBytes) }
            if (base64 != null) {
                onImagePicked(base64)
            }
            isProcessing = false
            onComplete()
            onDismiss()
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            handleImage(uri)
        } else {
            onDismiss()
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = state.pendingCameraUri
        if (success && uri != null) {
            handleImage(uri) { state.pendingCameraUri = null }
        } else {
            state.pendingCameraUri = null
            onDismiss()
        }
    }

    val launchCamera: () -> Unit = {
        val uri = createTempImageUri(context)
        state.pendingCameraUri = uri
        try {
            cameraLauncher.launch(uri)
        } catch (e: SecurityException) {
            Toast.makeText(
                context,
                context.getString(R.string.camera_permission_denied),
                Toast.LENGTH_SHORT
            ).show()
            state.pendingCameraUri = null
            onDismiss()
        }
        showSourceChooser = false
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchCamera()
        } else {
            Toast.makeText(
                context,
                context.getString(R.string.camera_permission_denied),
                Toast.LENGTH_SHORT
            ).show()
            onDismiss()
        }
    }

    if (isProcessing) {
        LingjiDialog(
            onDismissRequest = { },
            title = { Text(stringResource(R.string.add_image_title)) },
            text = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    Text(
                        text = stringResource(R.string.processing_image),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(start = 12.dp)
                    )
                }
            }
        )
    } else if (showSourceChooser) {
        LingjiDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.add_image_title)) },
            text = {
                Column {
                    Text(
                        stringResource(R.string.choose_image_source),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = {
                                if (ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.CAMERA
                                    ) == PackageManager.PERMISSION_GRANTED
                                ) {
                                    launchCamera()
                                } else {
                                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                }
                            },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        ) {
                            Icon(Icons.Default.CameraAlt, contentDescription = null)
                            Text(stringResource(R.string.camera), modifier = Modifier.padding(start = 8.dp))
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = {
                                galleryLauncher.launch("image/*")
                                showSourceChooser = false
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.PhotoLibrary, contentDescription = null)
                            Text(stringResource(R.string.gallery), modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
            },
            dismissButton = {
                LingjiDialogDismissButton(
                    text = stringResource(R.string.cancel),
                    onClick = onDismiss
                )
            }
        )
    }
}

private fun createTempImageUri(context: Context): Uri {
    val file = File.createTempFile("page_img_", ".jpg", context.cacheDir)
    return FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        file
    )
}

/**
 * 信息岛：图片统一走 [ImageDataUri] 编码。
 * 旧实现在这里输出无损 PNG，单张照片 base64 可达数 MB：插进聊天会让消息整行超过
 * SQLite CursorWindow 上限，插进笔记页会直接触发「页内图片太多」而无法插入。
 */
internal fun uriToBase64(
    context: Context,
    uri: Uri,
    maxBytes: Int = ImageDataUri.DEFAULT_MAX_BYTES
): String? = ImageDataUri.fromUri(context, uri, maxBytes)
