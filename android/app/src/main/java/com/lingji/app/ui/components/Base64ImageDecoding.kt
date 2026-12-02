package com.lingji.app.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64

internal fun decodeBase64Image(
    imageUrl: String,
    maxDimension: Int = 720
): Bitmap? {
    return try {
        val base64Part = imageUrl.substringAfter(",", "")
        if (base64Part.isEmpty() || maxDimension <= 0) return null
        val bytes = Base64.decode(base64Part, Base64.DEFAULT)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateBase64InSampleSize(
                bounds.outWidth,
                bounds.outHeight,
                maxDimension
            )
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    } catch (_: Throwable) {
        null
    }
}

internal fun calculateBase64InSampleSize(
    width: Int,
    height: Int,
    maxDimension: Int
): Int {
    if (maxDimension <= 0) return 1
    var inSampleSize = 1
    var halfWidth = width / 2
    var halfHeight = height / 2
    while (halfWidth / inSampleSize >= maxDimension || halfHeight / inSampleSize >= maxDimension) {
        inSampleSize *= 2
    }
    return inSampleSize.coerceAtLeast(1)
}
