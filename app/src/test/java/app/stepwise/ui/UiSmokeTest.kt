package app.stepwise.ui

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import app.stepwise.MainActivity
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Starts the real MainActivity with the real Hilt graph and Room database on the JVM (Robolectric) and walks through
 * every screen. It checks that composition does not crash and that the key texts are present; it cannot replace a
 * test on a physical phone.
 */
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = HiltTestApplication::class)
class UiSmokeTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val compose = createEmptyComposeRule()
    @javax.inject.Inject lateinit var db: app.stepwise.data.db.StepwiseDatabase

    @Before
    fun setUp() {
        hilt.inject()
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
        ActivityScenario.launch(MainActivity::class.java)
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Change goal").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun todayScreenShowsProgressAndTrackingState() {
        compose.onAllNodesWithText("Today")[0].assertIsDisplayed()
        compose.onNodeWithText("Change goal").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Correct steps").performScrollTo().assertIsDisplayed()
        // No sensor and no permission in the test environment: the app must say so instead of showing zeros silently.
        compose.onNodeWithText("No data for this day").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun everySectionOpensWithoutCrashing() {
        listOf("Statistics", "Calendar", "Reminders", "Settings", "Today").forEach { label ->
            compose.onAllNodesWithText(label)[0].performClick()
            compose.waitForIdle()
        }
    }

    @Test
    fun statisticsShowsAllFivePeriodsAndAnEmptyState() {
        compose.onAllNodesWithText("Statistics")[0].performClick()
        listOf("Day", "Week", "Month", "Year", "All").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithText("No data for this period").assertIsDisplayed()
        compose.onNodeWithText("Year").performClick()
        compose.onNodeWithText("All").performClick()
        compose.waitForIdle()
    }

    private fun seed(daysBack: Int, step: Int = 1) {
        val today = java.time.LocalDate.now().toEpochDay()
        kotlinx.coroutines.runBlocking {
            for (i in 0 until daysBack step step) {
                val steps = 3000L + (i * 137L) % 9000
                db.daily().upsert(app.stepwise.data.db.DailyActivity(epochDay = today - i, sensorSteps = steps, totalSteps = steps, sensorTracked = true, goalReached = steps >= 10_000))
            }
        }
        compose.waitForIdle()
    }

    private fun walkThroughPeriods() {
        compose.onAllNodesWithText("Statistics")[0].performClick()
        listOf("Month", "Year", "All", "Week").forEach {
            compose.onNodeWithText(it).performClick()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(1_500)
            compose.waitForIdle()
        }
    }

    @Test
    fun statisticsYearAndAllWithAFewDaysOfData() { seed(5); walkThroughPeriods() }

    @Test
    fun statisticsYearAndAllWithSeveralMonthsOfData() { seed(200); walkThroughPeriods() }

    @Test
    fun statisticsYearAndAllWithSeveralYearsOfData() { seed(1200, 3); walkThroughPeriods() }

    @Test
    fun remindersListsAllNineNotificationTypes() {
        compose.onAllNodesWithText("Reminders")[0].performClick()
        listOf(
            "Daily goal achieved", "Morning progress", "Afternoon progress", "Inactivity reminder", "Evening summary",
            "Weekly summary", "Monthly summary", "Sensor collection warning", "Backup failure warning",
        ).forEach { compose.onNodeWithText(it).performScrollTo().assertIsDisplayed() }
    }

    @Test
    fun settingsShowsGoalBackupExportAndPrivacy() {
        compose.onAllNodesWithText("Settings")[0].performClick()
        listOf("Daily goal", "Step source", "Backup", "Export and import", "Privacy", "Delete data").forEach {
            compose.onNodeWithText(it).performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun calendarWorksWithoutGoogleConnection() {
        compose.onAllNodesWithText("Calendar")[0].performClick()
        compose.onNodeWithText("Connect Google Calendar").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun correctingStepsOpensADialog() {
        compose.onNodeWithText("Correct steps").performScrollTo().performClick()
        compose.onNodeWithText("Total steps").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
    }
}
