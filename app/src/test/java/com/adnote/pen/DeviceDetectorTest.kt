package com.adnote.pen

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceDetectorTest {

    @Test
    fun testDetectXiaomiPad() {
        val info = DeviceDetector.detect(
            manufacturer = "Xiaomi",
            brand = "Xiaomi",
            model = "23049PCD8G",
            device = "pipa",
            onyxRomPresent = false,
        )
        assertEquals(DeviceBrand.XIAOMI, info.brand)
        assertEquals(ScreenCategory.COLOR_SCREEN, info.screenCategory)
    }

    @Test
    fun testDetectVivoPad() {
        val info = DeviceDetector.detect(
            manufacturer = "vivo",
            brand = "vivo",
            model = "PA2170",
            device = "PA2170",
            onyxRomPresent = false,
        )
        assertEquals(DeviceBrand.VIVO, info.brand)
        assertEquals(ScreenCategory.COLOR_SCREEN, info.screenCategory)
    }

    @Test
    fun testDetectIReader() {
        val info = DeviceDetector.detect(
            manufacturer = "iReader",
            brand = "iReader",
            model = "Smart 4",
            device = "Smart4",
            onyxRomPresent = false,
        )
        assertEquals(DeviceBrand.IREADER, info.brand)
        assertEquals(ScreenCategory.EINK, info.screenCategory)
    }

    @Test
    fun testDetectOnyxBoox() {
        val info = DeviceDetector.detect(
            manufacturer = "Onyx",
            brand = "BOOX",
            model = "NoteAir3",
            device = "NoteAir3",
            onyxRomPresent = false,
        )
        assertEquals(DeviceBrand.ONYX, info.brand)
        assertEquals(ScreenCategory.EINK, info.screenCategory)
    }

    @Test
    fun testDetectDedaoReaderMaxVariants() {
        // 场景 1：得到定制品牌标识 (luojilab / iget)
        val byVendor = DeviceDetector.detect(
            manufacturer = "luojilab",
            brand = "iget",
            model = "Max",
            device = "Max",
            onyxRomPresent = false,
        )
        assertEquals(DeviceBrand.ONYX, byVendor.brand)
        assertEquals(ScreenCategory.EINK, byVendor.screenCategory)

        // 场景 2：高通公版字段但系统内置 android.onyx.ViewUpdateHelper 框架类
        val byRomProbe = DeviceDetector.detect(
            manufacturer = "QUALCOMM",
            brand = "Android",
            model = "Max",
            device = "sdm660",
            onyxRomPresent = true,
        )
        assertEquals(DeviceBrand.ONYX, byRomProbe.brand)
        assertEquals(ScreenCategory.EINK, byRomProbe.screenCategory)
    }

    @Test
    fun testDetectHanvon() {
        val info = DeviceDetector.detect(
            manufacturer = "Hanvon",
            brand = "Hanvon",
            model = "N10",
            device = "N10",
            onyxRomPresent = false,
        )
        assertEquals(DeviceBrand.HANVON, info.brand)
        assertEquals(ScreenCategory.EINK, info.screenCategory)
    }

    @Test
    fun testDetectMoanEink() {
        val info = DeviceDetector.detect(
            manufacturer = "Moan",
            brand = "inkPalm",
            model = "inkPalm5",
            device = "inkPalm5",
            onyxRomPresent = false,
        )
        assertEquals(DeviceBrand.OTHER, info.brand)
        assertEquals(ScreenCategory.EINK, info.screenCategory)
    }
}
