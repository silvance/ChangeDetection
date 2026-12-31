package com.tscm.changedetection

import android.os.Looper
import android.view.View
import androidx.core.os.bundleOf
import androidx.navigation.NavController
import androidx.navigation.fragment.NavHostFragment
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.tscm.changedetection.ui.seal.SealCheckFragment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Starts the real activity with its real layouts, menu and navigation graph on
 * the JVM, and walks to every screen. Catches the kind of mistake that compiles
 * fine and then crashes the moment the app opens - which is exactly what a
 * sixth bottom-bar item did.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppLaunchTest {

    private fun launch(): MainActivity = Robolectric.buildActivity(MainActivity::class.java).setup().get()

    private fun nav(activity: MainActivity): NavController =
        (activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment).navController

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun mainActivityStartsOnCapture() {
        val activity = launch()
        assertNotNull(activity.findViewById<View>(R.id.bottom_nav))
        assertEquals(R.id.captureFragment, nav(activity).currentDestination?.id)
    }

    @Test
    fun bottomBarFitsAndEveryTabOpens() {
        val activity = launch()
        val bar = activity.findViewById<BottomNavigationView>(R.id.bottom_nav)
        assertTrue("bottom bar holds ${bar.menu.size()} items", bar.menu.size() <= bar.maxItemCount)
        for (i in 0 until bar.menu.size()) {
            val id = bar.menu.getItem(i).itemId
            bar.selectedItemId = id
            idle()
            assertEquals("tab $i", id, nav(activity).currentDestination?.id)
        }
    }

    @Test
    fun moreLeadsToHistoryAndDiagnostics() {
        val activity = launch()
        val bar = activity.findViewById<BottomNavigationView>(R.id.bottom_nav)
        val targets = mapOf(
            R.id.btn_more_history to R.id.historyFragment,
            R.id.btn_more_diagnostics to R.id.alternateAnalysisFragment,
        )
        for ((button, destination) in targets) {
            bar.selectedItemId = R.id.moreFragment
            idle()
            activity.findViewById<View>(button).performClick()
            idle()
            assertEquals(destination, nav(activity).currentDestination?.id)
            nav(activity).popBackStack()
            idle()
            assertEquals(R.id.moreFragment, nav(activity).currentDestination?.id)
        }
    }

    @Test
    fun sealsTabShowsItsEmptyStateAndOpensTheCameraScreen() {
        val activity = launch()
        activity.findViewById<BottomNavigationView>(R.id.bottom_nav).selectedItemId = R.id.sealsFragment
        idle()
        assertNotNull(activity.findViewById<View>(R.id.btn_new_seal))
        assertNotNull(activity.findViewById<View>(R.id.recycler_seals))

        nav(activity).navigate(
            R.id.sealCheckFragment,
            bundleOf(
                SealCheckFragment.ARG_MODE to SealCheckFragment.MODE_ENROL,
                SealCheckFragment.ARG_NAME to "Test seal",
            )
        )
        idle()
        assertEquals(R.id.sealCheckFragment, nav(activity).currentDestination?.id)
        val title = activity.findViewById<android.widget.TextView>(R.id.txt_title)
        assertTrue(title.text.toString(), title.text.contains("Test seal"))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.row_capture).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.row_result).visibility)
    }
}
