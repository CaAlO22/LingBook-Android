package com.lingji.app.ui.components

import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowMarkdownVisualTransformationTest {

    private val placeholder = "〔图示〕"
    private val transformation = WorkflowMarkdownVisualTransformation(placeholder)

    @Test
    fun dataUriImage_isCollapsedWithoutChangingSourceText() {
        val source = "before\n![step](data:image/png;base64,QUJDREVGRw==)\nafter"

        val transformed = transformation.filter(AnnotatedString(source))

        assertEquals("before\n$placeholder\nafter", transformed.text.text)
        assertFalse(transformed.text.text.contains("QUJDREVGRw=="))
        assertTrue(source.contains("data:image/png;base64,QUJDREVGRw=="))
    }

    @Test
    fun legacyDataUri_isCollapsedWhenOpened() {
        val source = "#操作与结束条件\n![旧图](data:image/jpeg;base64,/9j/4AAQSkZJRg==)\n#下个节点名称\n结束"

        val transformed = transformation.filter(AnnotatedString(source))

        assertEquals("#操作与结束条件\n$placeholder\n#下个节点名称\n结束", transformed.text.text)
        assertFalse(transformed.text.text.contains("/9j/4AAQSkZJRg=="))
    }

    @Test
    fun cursorBeforeInsideAndAfterImage_usesStableBoundaryMapping() {
        val prefix = "before\n"
        val image = "![step](data:image/png;base64,QUJDREVGRw==)"
        val source = prefix + image + "\nafter"
        val transformed = transformation.filter(AnnotatedString(source))
        val mapping = transformed.offsetMapping

        val originalStart = prefix.length
        val originalEnd = originalStart + image.length
        val transformedStart = prefix.length
        val transformedEnd = transformedStart + placeholder.length

        assertEquals(transformedStart, mapping.originalToTransformed(originalStart))
        assertEquals(transformedStart, mapping.originalToTransformed(originalStart + 1))
        assertEquals(transformedStart, mapping.originalToTransformed(originalEnd - 1))
        assertEquals(transformedEnd, mapping.originalToTransformed(originalEnd))

        assertEquals(originalStart, mapping.transformedToOriginal(transformedStart))
        assertEquals(originalStart, mapping.transformedToOriginal(transformedStart + 1))
        assertEquals(originalStart, mapping.transformedToOriginal(transformedEnd - 1))
        assertEquals(originalEnd, mapping.transformedToOriginal(transformedEnd))
    }

    @Test
    fun cursorOutsideImage_keepsOffsetsAligned() {
        val prefix = "abc"
        val image = "![step](data:image/png;base64,QUJDREVGRw==)"
        val source = prefix + image + "def"
        val transformed = transformation.filter(AnnotatedString(source))
        val mapping = transformed.offsetMapping

        assertEquals(2, mapping.originalToTransformed(2))
        assertEquals(2, mapping.transformedToOriginal(2))
        assertEquals(transformed.text.length, mapping.originalToTransformed(source.length))
        assertEquals(source.length, mapping.transformedToOriginal(transformed.text.length))
    }

    @Test
    fun placeholderSelection_mapsBackToWholeImage() {
        val prefix = "lead:"
        val image = "![step](data:image/png;base64,QUJDREVGRw==)"
        val source = prefix + image + ":tail"
        val transformed = transformation.filter(AnnotatedString(source))
        val mapping = transformed.offsetMapping
        val transformedStart = prefix.length
        val transformedEnd = transformedStart + placeholder.length

        assertEquals(prefix.length, mapping.transformedToOriginal(transformedStart))
        assertEquals(prefix.length + image.length, mapping.transformedToOriginal(transformedEnd))
    }

    @Test
    fun multipleImages_keepBothMappingsMonotonic() {
        val firstImage = "![one](data:image/png;base64,QUJD)"
        val secondImage = "![two](data:image/jpeg;base64,REVG)"
        val source = "a${firstImage}b${secondImage}c"
        val transformed = transformation.filter(AnnotatedString(source))
        val mapping = transformed.offsetMapping

        assertEquals("a${placeholder}b${placeholder}c", transformed.text.text)
        val transformedSecondStart = 1 + placeholder.length + 1
        assertEquals(source.indexOf(secondImage), mapping.transformedToOriginal(transformedSecondStart))

        var previousOriginal = 0
        for (offset in 0..source.length) {
            val mapped = mapping.originalToTransformed(offset)
            assertTrue("original mapping decreased at $offset", mapped >= previousOriginal)
            assertTrue(mapped in 0..transformed.text.length)
            previousOriginal = mapped
        }

        var previousTransformed = 0
        for (offset in 0..transformed.text.length) {
            val mapped = mapping.transformedToOriginal(offset)
            assertTrue("transformed mapping decreased at $offset", mapped >= previousTransformed)
            assertTrue(mapped in 0..source.length)
            previousTransformed = mapped
        }
    }

    @Test
    fun adjacentImages_shareAConsistentBoundary() {
        val firstImage = "![one](data:image/png;base64,QUJD)"
        val secondImage = "![two](data:image/png;base64,REVG)"
        val source = firstImage + secondImage
        val transformed = transformation.filter(AnnotatedString(source))
        val mapping = transformed.offsetMapping
        val boundary = placeholder.length

        assertEquals(placeholder + placeholder, transformed.text.text)
        assertEquals(boundary, mapping.originalToTransformed(firstImage.length))
        assertEquals(firstImage.length, mapping.transformedToOriginal(boundary))
    }

    @Test
    fun nonDataImageAndPlainText_areNotChanged() {
        val source = "plain text\n![remote](https://example.com/image.png)"

        val transformed = transformation.filter(AnnotatedString(source))

        assertEquals(source, transformed.text.text)
        for (offset in 0..source.length) {
            assertEquals(offset, transformed.offsetMapping.originalToTransformed(offset))
            assertEquals(offset, transformed.offsetMapping.transformedToOriginal(offset))
        }
    }

    @Test
    fun uppercaseDataImageScheme_isAlsoCollapsed() {
        val source = "![step](DATA:IMAGE/PNG;BASE64,QUJD)"

        val transformed = transformation.filter(AnnotatedString(source))

        assertEquals(placeholder, transformed.text.text)
    }
}
