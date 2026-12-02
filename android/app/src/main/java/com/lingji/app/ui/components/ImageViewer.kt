package com.lingji.app.ui.components

import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lingji.app.R
import com.lingji.app.domain.model.NotebookPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.exp

data class ViewerRequest(val pageId: String, val imageOrdinal: Int)

class ImageViewerState internal constructor(
    initialRequest: ViewerRequest?,
    initialScale: Float,
    initialOffset: Offset
) {
    var request by mutableStateOf(initialRequest)
        internal set
    var scale by mutableFloatStateOf(initialScale.coerceIn(1f, 6f))
        internal set
    var offset by mutableStateOf(initialOffset)
        internal set

    fun open(pageId: String, imageOrdinal: Int) {
        request = ViewerRequest(pageId, imageOrdinal)
        scale = 1f
        offset = Offset.Zero
    }

    fun close() {
        request = null
        scale = 1f
        offset = Offset.Zero
    }
}

@Composable
fun rememberImageViewerState(): ImageViewerState =
    rememberSaveable(saver = ImageViewerStateSaver) { ImageViewerState(null, 1f, Offset.Zero) }

@Composable
fun ImageViewerHost(state: ImageViewerState, pages: List<NotebookPage>) {
    val request = state.request ?: return
    val focusManager = LocalFocusManager.current
    val imageUrl = pages.firstOrNull { it.id == request.pageId }
        ?.let { notebookPageImageUrls(it).getOrNull(request.imageOrdinal) }

    LaunchedEffect(request.pageId, request.imageOrdinal, focusManager) {
        focusManager.clearFocus()
    }
    LaunchedEffect(imageUrl, pages.size) {
        if (imageUrl == null) state.close()
    }

    Dialog(
        onDismissRequest = state::close,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnClickOutside = false
        )
    ) {
        Surface(color = Color.Black, modifier = Modifier.fillMaxSize()) {
            if (imageUrl != null) {
                ImageViewerContent(
                    imageUrl = imageUrl,
                    state = state,
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                )
            }
        }
    }
}

@Composable
private fun ImageViewerContent(
    imageUrl: String,
    state: ImageViewerState,
    modifier: Modifier = Modifier
) {
    val bitmapState = produceState<Bitmap?>(initialValue = null, imageUrl) {
        value = null
        value = withContext(Dispatchers.IO) { decodeBase64Image(imageUrl, maxDimension = 1920) }
    }
    val bitmap = bitmapState.value
    DisposableEffect(bitmap) {
        onDispose { bitmap?.takeIf { !it.isRecycled }?.recycle() }
    }

    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val scaleAnimation = remember { Animatable(1f) }
    val offsetXAnimation = remember { Animatable(0f) }
    val offsetYAnimation = remember { Animatable(0f) }
    var resetJob by remember { mutableStateOf<Job?>(null) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var controlsVisible by remember { mutableStateOf(true) }

    BoxWithConstraints(
        modifier = modifier.onSizeChanged { containerSize = it },
        contentAlignment = Alignment.Center
    ) {
        val baseSize = bitmap?.let { containSize(containerSize, it.width, it.height) } ?: IntSize.Zero
        val baseWidth = with(density) { baseSize.width.toDp() }
        val baseHeight = with(density) { baseSize.height.toDp() }

        LaunchedEffect(containerSize, baseSize) {
            state.offset = clampOffset(state.scale, state.offset, containerSize, baseSize)
        }

        if (bitmap != null && !bitmap.isRecycled && baseSize != IntSize.Zero) {
            val transformableState = rememberTransformableState { zoomChange, panChange, _ ->
                resetJob?.cancel()
                state.scale = (state.scale * zoomChange).coerceIn(1f, 6f)
                state.offset = clampOffset(
                    scale = state.scale,
                    offset = state.offset + panChange,
                    containerSize = containerSize,
                    baseSize = baseSize
                )
            }
            val center = Offset(containerSize.width / 2f, containerSize.height / 2f)
            val currentState = rememberUpdatedState(state)

            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = stringResource(R.string.cd_view_image),
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .size(baseWidth, baseHeight)
                    .graphicsLayer {
                        scaleX = state.scale
                        scaleY = state.scale
                        translationX = state.offset.x
                        translationY = state.offset.y
                    }
                    .pointerInput(containerSize, baseSize) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (event.type != PointerEventType.Scroll) continue
                                val change = event.changes.firstOrNull() ?: continue
                                val deltaY = event.changes.fold(0f) { total, item ->
                                    total + item.scrollDelta.y
                                }
                                if (deltaY == 0f) continue

                                val anchor = change.position - center
                                val factor = exp(-deltaY * 0.002f)
                                val result = zoomAt(
                                    scale = currentState.value.scale,
                                    offset = currentState.value.offset,
                                    anchorPx = anchor,
                                    zoomFactor = factor,
                                    containerSize = containerSize,
                                    baseSize = baseSize
                                )
                                resetJob?.cancel()
                                currentState.value.scale = result.scale
                                currentState.value.offset = result.offset
                                event.changes.forEach { it.consume() }
                            }
                        }
                    }
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { controlsVisible = !controlsVisible },
                            onDoubleTap = {
                                resetJob?.cancel()
                                resetJob = scope.launch {
                                    scaleAnimation.snapTo(state.scale)
                                    offsetXAnimation.snapTo(state.offset.x)
                                    offsetYAnimation.snapTo(state.offset.y)
                                    coroutineScope {
                                        launch {
                                            scaleAnimation.animateTo(1f, tween(220)) {
                                                state.scale = value
                                                state.offset = clampOffset(
                                                    state.scale, state.offset, containerSize, baseSize
                                                )
                                            }
                                        }
                                        launch {
                                            offsetXAnimation.animateTo(0f, tween(220)) {
                                                state.offset = clampOffset(
                                                    state.scale,
                                                    state.offset.copy(x = value),
                                                    containerSize,
                                                    baseSize
                                                )
                                            }
                                        }
                                        launch {
                                            offsetYAnimation.animateTo(0f, tween(220)) {
                                                state.offset = clampOffset(
                                                    state.scale,
                                                    state.offset.copy(y = value),
                                                    containerSize,
                                                    baseSize
                                                )
                                            }
                                        }
                                    }
                                    state.scale = 1f
                                    state.offset = Offset.Zero
                                }
                            }
                        )
                    }
                    .transformable(state = transformableState)
            )
        }

        if (controlsVisible) {
            IconButton(
                onClick = state::close,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.cd_close_image_viewer),
                    tint = Color.White
                )
            }
        }
    }
}
