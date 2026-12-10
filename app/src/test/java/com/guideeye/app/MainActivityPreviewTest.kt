package com.guideeye.app

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityPreviewTest {
    @Test fun previewStartsCollapsedAndCanBeClosedAgain() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup(Bundle().apply {
            putBoolean("paused", true)
        })
        val activity = controller.get()
        val panel = activity.findViewById<View>(R.id.main_preview_panel)
        val button = activity.findViewById<Button>(R.id.main_preview_toggle)
        assertEquals(View.GONE, panel.visibility)
        assertEquals(View.GONE, activity.findViewById<Button>(R.id.main_test_camera_toggle).visibility)
        button.performClick()
        assertEquals(View.VISIBLE, panel.visibility)
        assertEquals(activity.getString(R.string.main_preview_hide), button.text)
        button.performClick()
        assertEquals(View.GONE, panel.visibility)
        controller.pause().stop().destroy()
    }

    @Test fun cameraSourceCanBeSwitchedOnlyInMainFunctionTest() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA)
        val intent = Intent().putExtra(MainActivity.EXTRA_MEASURE_RISK_LATENCY, true)
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent).setup(Bundle().apply {
            putBoolean("paused", true)
        })
        val activity = controller.get()
        val button = activity.findViewById<Button>(R.id.main_test_camera_toggle)
        assertEquals(View.VISIBLE, button.visibility)
        assertEquals(activity.getString(R.string.main_test_use_phone_camera), button.text)
        button.performClick()
        assertEquals(activity.getString(R.string.main_test_use_usb_camera), button.text)
        button.performClick()
        assertEquals(activity.getString(R.string.main_test_use_phone_camera), button.text)
        controller.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "land")
    fun landscapeRestoresExpandedPreview() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup(Bundle().apply {
            putBoolean("paused", true)
            putBoolean("previewOpen", true)
        })
        val activity = controller.get()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.main_preview_panel).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.main_camera_placeholder).visibility)
        controller.pause().stop().destroy()
    }
}
