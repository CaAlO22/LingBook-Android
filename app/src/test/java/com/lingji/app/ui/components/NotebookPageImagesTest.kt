package com.lingji.app.ui.components

import com.lingji.app.domain.model.NotebookPage
import org.junit.Assert.assertEquals
import org.junit.Test

class NotebookPageImagesTest {

    @Test
    fun image_urls_keep_markdown_order_for_viewer_restore() {
        val page = NotebookPage(
            content = "before ![first](data:image/png;base64,AAA) middle " +
                "![second](data:image/jpeg;base64,BBB) after"
        )
        assertEquals(
            listOf("data:image/png;base64,AAA", "data:image/jpeg;base64,BBB"),
            notebookPageImageUrls(page)
        )
    }

    @Test
    fun remote_images_are_not_treated_as_notebook_data_uri_images() {
        val page = NotebookPage(content = "![remote](https://example.com/image.png)")
        assertEquals(emptyList<String>(), notebookPageImageUrls(page))
    }

    @Test
    fun sampling_size_is_power_of_two_and_respects_max_dimension() {
        assertEquals(1, calculateBase64InSampleSize(100, 100, 720))
        assertEquals(2, calculateBase64InSampleSize(1600, 900, 720))
        assertEquals(4, calculateBase64InSampleSize(3000, 2000, 720))
        assertEquals(1, calculateBase64InSampleSize(1600, 900, 0))
    }
}
