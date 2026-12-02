package com.lingji.app.data.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer

/** 文件导入与系统分享共用的 PDF 页面渲染器。 */
object PdfPageRenderer {
    fun render(page: PdfRenderer.Page): Bitmap {
        val size = PdfImportSupport.renderSize(page.width, page.height)
        val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        }
    }
}
