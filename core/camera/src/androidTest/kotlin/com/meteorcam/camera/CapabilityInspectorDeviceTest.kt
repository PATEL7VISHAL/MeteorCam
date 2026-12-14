package com.meteorcam.camera

import android.Manifest
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.meteorcam.camera.inspect.CapabilityInspector
import com.meteorcam.session.report.CapabilityReportText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CapabilityInspectorDeviceTest {
    @get:Rule
    val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    @Test
    fun reportMatchesCameraCharacteristics() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(CameraManager::class.java)
        val report = CapabilityInspector(manager).inspect()
        assertTrue(report.cameras.isNotEmpty())
        assertNull(report.error)
        val camera = report.cameras.first { it.error == null }
        val chars = manager.getCameraCharacteristics(camera.cameraId)
        val exposure = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        if (exposure == null) {
            assertNull(camera.exposureTimeMinNs)
            assertNull(camera.exposureTimeMaxNs)
        } else {
            assertEquals(exposure.lower, camera.exposureTimeMinNs)
            assertEquals(exposure.upper, camera.exposureTimeMaxNs)
        }
        assertNull(camera.exposureTimeStepNs)
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        assertEquals(
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps.toSet(),
            camera.rawSensorSupported,
        )
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val raw = map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.map { it.width to it.height }?.toSet() ?: emptySet()
        assertEquals(raw, camera.rawSizes.map { it.width to it.height }.toSet())
        val text = CapabilityReportText.render(report)
        assertTrue(text.contains("does not advertise an exposure-time step") || text.contains("Exposure step:"))
        assertFalse(text.contains("simulated"))
    }
}
