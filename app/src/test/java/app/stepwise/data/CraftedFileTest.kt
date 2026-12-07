package app.stepwise.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

/** Files with a valid checksum can still be hostile; every field must be checked, not just the envelope. */
class CraftedFileTest {
    private fun doc(payload: StepwisePayload) = Codec.encode(payload, 0)
    private fun rejects(p: StepwisePayload) { assertThrows(InvalidDocumentException::class.java) { Codec.decode(doc(p)) } }
    private val day = DayDto(date = "2026-01-01", totalSteps = 100)

    @Test fun validFileIsAccepted() {
        val p = StepwisePayload(days = listOf(day), notifications = listOf(NotificationDto("EVENING_SUMMARY", true, 20, 0)), settings = SettingsDto())
        assertEquals(1, Codec.decode(doc(p)).days.size)
    }

    @Test fun unknownNotificationTypeIsRejected() = rejects(StepwisePayload(notifications = listOf(NotificationDto("X", true, 1, 1))))
    @Test fun badNotificationTimeIsRejected() = rejects(StepwisePayload(notifications = listOf(NotificationDto("EVENING_SUMMARY", true, 25, 0))))
    @Test fun unknownReminderTypeIsRejected() = rejects(StepwisePayload(reminders = listOf(ReminderDto("NOPE", true, 1, 1))))
    @Test fun zeroHeightIsRejected() = rejects(StepwisePayload(settings = SettingsDto(heightCm = 0)))
    @Test fun unknownThemeIsRejected() = rejects(StepwisePayload(settings = SettingsDto(themeMode = "NEON")))
    @Test fun unknownStrategyIsRejected() = rejects(StepwisePayload(settings = SettingsDto(sourceStrategy = "?")))
    @Test fun hugeAdjustmentIsRejected() = rejects(StepwisePayload(days = listOf(day.copy(manualAdjustment = Long.MAX_VALUE))))
    @Test fun negativeGoalIsRejected() = rejects(StepwisePayload(days = listOf(day.copy(dailyGoal = -5))))
    @Test fun formulaDataSourceIsRejected() = rejects(StepwisePayload(days = listOf(day.copy(dataSource = "=HYPERLINK(\"http://x\")"))))
    @Test fun tooManyRemindersAreRejected() =
        rejects(StepwisePayload(reminders = List(Codec.MAX_ROWS + 1) { ReminderDto("DAILY_ACTIVITY", true, 1, 1) }))

    @Test fun csvDataSourceFormulaBecomesImport() {
        val r = Csv.parse("Date,Steps,Data_source\n2026-01-01,100,=1+1\n")
        assertEquals("IMPORT", r.days.single().dataSource)
    }

    @Test fun oversizedStreamIsRefused() {
        val big = ByteArray(2_000)
        assertThrows(IOException::class.java) { ByteArrayInputStream(big).readBounded(1_000) }
        assertEquals(2_000, ByteArrayInputStream(big).readBounded(2_000).size)
    }
}
