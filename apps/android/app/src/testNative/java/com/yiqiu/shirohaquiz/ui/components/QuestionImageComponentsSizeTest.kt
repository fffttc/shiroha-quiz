package com.yiqiu.shirohaquiz.ui.components

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuestionImageComponentsSizeTest {
    private val TOLERANCE = 0.001f

    @Test
    fun imageWidthFillsContainerWidthWhenHeightNotCapped() {
        // 容器宽度 1080，图片 1000×1000，maxPreviewHeight 2000（不触发高度上限）
        // scale = min(1080/1000, 2000/1000) = 1.08 → (1080, 1080)
        val (w, h) = computeImageSize(1080.dp, 1000, 1000, 2000.dp)
        assertEquals(1080f, w.value, TOLERANCE) // 宽度应等于容器宽度
        assertEquals(1080f, h.value, TOLERANCE) // 正方形：高度等于宽度
    }

    @Test
    fun imageScalesDownWhenHeightCapIsTighter() {
        // 容器宽度 1080，图片 1000×2000（高图），maxPreviewHeight 500（触发高度上限）
        // scale = min(1080/1000, 500/2000) = 0.25 → (250, 500)
        val (w, h) = computeImageSize(1080.dp, 1000, 2000, 500.dp)
        assertEquals(250f, w.value, TOLERANCE) // 宽度按等比缩放，不再强制撑满容器
        assertEquals(500f, h.value, TOLERANCE) // 高度被 cap 到 maxPreviewHeight
        assertTrue(h.value <= 500f) // 不超过 maxPreviewHeight
    }

    @Test
    fun wideImageStaysWithinMaxPreviewHeight() {
        // 容器宽度 1080，图片 2000×1000（宽图），maxPreviewHeight 2000
        // scale = min(1080/2000, 2000/1000) = 0.54 → (1080, 540)
        val (w, h) = computeImageSize(1080.dp, 2000, 1000, 2000.dp)
        assertEquals(1080f, w.value, TOLERANCE)
        assertEquals(540f, h.value, TOLERANCE) // 高度按比例缩小
    }

    @Test
    fun ultraWideImageFillsWidthAndHeightWithinLimit() {
        // 用户截图场景：图片 1240×201，容器宽度 360dp，maxPreviewHeight 240dp
        // scale = min(360/1240, 240/201) ≈ 0.2903 → displayW ≈ 360, displayH ≈ 58.3
        val (w, h) = computeImageSize(360.dp, 1240, 201, 240.dp)
        assertEquals(360f, w.value, 1f) // 整张横向铺满容器宽度
        assertTrue(h.value in 57f..59f) // 高度 ≈ 58dp（±1）
        assertTrue(h.value <= 240f) // 不超过 maxPreviewHeight
    }
}
