package com.macsia.teatiers.ui.board

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.macsia.teatiers.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, sdk = [35], qualifiers = "en-rUS")
class BoardQuantityTest {
    @Test
    fun russianFallbackUsesRussianPluralsAndAnnouncesTheCountOnce() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resources = boardResources(context)
        for ((n, expected) in mapOf(1 to "1 чай", 2 to "2 чая", 8 to "8 чаёв", 11 to "11 чаёв", 21 to "21 чай")) {
            val label = resources.getQuantityString(R.plurals.tea_count, n, n)
            assertEquals(expected, label)
            assertEquals("Подборка Улун, $expected", context.getString(R.string.a11y_board_summary, "Улун", label))
        }
        assertEquals("на 21 подборке", resources.getQuantityString(R.plurals.my_tea_board_count, 21, 21))
    }
}
