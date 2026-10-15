package com.jefferyforbes.flowdebugger

import android.app.Activity
import android.content.res.Resources
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import android.view.Window
import com.jefferyforbes.flowdebugger.inspector.LayoutAuditor
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.json.JSONObject
import org.junit.Test

class LayoutAuditorTest {

    @Test
    fun `audit returns error json when decorView is not a viewGroup`() {
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val view = mockk<View>()

        every { activity.window } returns window
        every { window.decorView } returns view

        val jsonResult = LayoutAuditor.audit(activity)
        val json = JSONObject(jsonResult)

        assertThat(json.has("error")).isTrue()
    }

    @Test
    fun `audit correctly identifies touch target violations below 48dp`() {
        val activity = mockk<Activity>()
        val window = mockk<Window>()
        val decorView = mockk<ViewGroup>()
        val resources = mockk<Resources>()
        val displayMetrics = DisplayMetrics().apply {
            density = 2f
            widthPixels = 720
            heightPixels = 1280
        }

        every { activity.window } returns window
        every { window.decorView } returns decorView
        every { activity.resources } returns resources
        every { activity.filesDir } returns mockk(relaxed = true)
        every { activity.getExternalFilesDir(null) } returns null
        every { resources.displayMetrics } returns displayMetrics
        every { decorView.isShown } returns true
        every { decorView.tag } returns null
        every { decorView.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 0
            arr[1] = 0
        }

        // Subview 1: Non-compliant button: 30dp x 30dp (60px x 60px)
        val smallButton = mockk<View>()
        every { smallButton.isShown } returns true
        every { smallButton.tag } returns null
        every { smallButton.id } returns 101
        every { smallButton.isClickable } returns true
        every { smallButton.isLongClickable } returns false
        every { smallButton.isFocusable } returns false
        every { smallButton.width } returns 60
        every { smallButton.height } returns 60
        every { smallButton.paddingLeft } returns 0
        every { smallButton.paddingTop } returns 0
        every { smallButton.paddingRight } returns 0
        every { smallButton.paddingBottom } returns 0
        every { smallButton.layoutParams } returns null
        every { smallButton.resources } returns resources
        every { resources.getResourceEntryName(101) } returns "btn_small"
        every { smallButton.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 20
            arr[1] = 40
        }

        // Subview 2: Compliant button: 50dp x 50dp (100px x 100px)
        val largeButton = mockk<View>()
        every { largeButton.isShown } returns true
        every { largeButton.tag } returns null
        every { largeButton.id } returns 102
        every { largeButton.isClickable } returns true
        every { largeButton.isLongClickable } returns false
        every { largeButton.isFocusable } returns false
        every { largeButton.width } returns 100
        every { largeButton.height } returns 100
        every { largeButton.paddingLeft } returns 0
        every { largeButton.paddingTop } returns 0
        every { largeButton.paddingRight } returns 0
        every { largeButton.paddingBottom } returns 0
        every { largeButton.layoutParams } returns null
        every { largeButton.resources } returns resources
        every { resources.getResourceEntryName(102) } returns "btn_large"
        every { largeButton.getLocationInWindow(any()) } answers {
            val arr = firstArg<IntArray>()
            arr[0] = 20
            arr[1] = 120
        }

        every { decorView.childCount } returns 2
        every { decorView.getChildAt(0) } returns smallButton
        every { decorView.getChildAt(1) } returns largeButton
        every { decorView.width } returns 720
        every { decorView.height } returns 1280
        every { decorView.id } returns 0
        every { decorView.isClickable } returns false
        every { decorView.isLongClickable } returns false
        every { decorView.isFocusable } returns false
        every { decorView.paddingLeft } returns 0
        every { decorView.paddingTop } returns 0
        every { decorView.paddingRight } returns 0
        every { decorView.paddingBottom } returns 0
        every { decorView.layoutParams } returns null

        val jsonResult = LayoutAuditor.audit(activity)
        val json = JSONObject(jsonResult)

        assertThat(json.getInt("touch_target_violations_count")).isEqualTo(1)
        assertThat(json.getInt("total_interactive_elements")).isEqualTo(2)

        val interactive = json.getJSONArray("interactive_elements")
        val item0 = interactive.getJSONObject(0)
        assertThat(item0.getString("id")).isEqualTo("btn_small")
        assertThat(item0.getBoolean("passes_48dp")).isFalse()
        assertThat(item0.getInt("width_dp")).isEqualTo(30)
        assertThat(item0.getInt("height_dp")).isEqualTo(30)

        val item1 = interactive.getJSONObject(1)
        assertThat(item1.getString("id")).isEqualTo("btn_large")
        assertThat(item1.getBoolean("passes_48dp")).isTrue()
        assertThat(item1.getInt("width_dp")).isEqualTo(50)
        assertThat(item1.getInt("height_dp")).isEqualTo(50)
    }
}
