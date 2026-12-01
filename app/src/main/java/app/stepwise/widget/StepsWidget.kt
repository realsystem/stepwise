package app.stepwise.widget

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.LocalContext
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.LinearProgressIndicator
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import app.stepwise.MainActivity
import app.stepwise.data.AppClock
import app.stepwise.data.StepRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.text.NumberFormat

/** What the widget shows. Built from the persisted daily record, never from placeholders. */
data class WidgetData(val steps: Long, val goal: Int, val hasData: Boolean) {
    val fraction: Float get() = if (goal <= 0) 0f else (steps.toFloat() / goal).coerceIn(0f, 1f)
    val percent: Int get() = if (goal <= 0) 0 else (steps * 100 / goal).toInt()
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface WidgetEntryPoint {
    fun repository(): StepRepository
    fun clock(): AppClock
}

object WidgetDataLoader {
    suspend fun load(repository: StepRepository, clock: AppClock): WidgetData {
        val today = clock.today()
        val row = repository.day(today)
        return if (row != null) WidgetData(row.totalSteps, row.dailyGoal, true)
        else WidgetData(0, repository.goalFor(today), false)
    }
}

class StepsWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(
        setOf(DpSize(110.dp, 110.dp), DpSize(220.dp, 110.dp), DpSize(220.dp, 220.dp)),
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val ep = EntryPointAccessors.fromApplication(context.applicationContext, WidgetEntryPoint::class.java)
        val data = WidgetDataLoader.load(ep.repository(), ep.clock())
        provideContent { GlanceTheme { WidgetContent(data) } }
    }
}

@Composable
private fun WidgetContent(data: WidgetData) {
    val nf = NumberFormat.getIntegerInstance()
    Column(
        modifier = GlanceModifier.fillMaxSize()
            .background(GlanceTheme.colors.widgetBackground)
            .padding(12.dp)
            .clickable(actionStartActivity(Intent(LocalContext.current, MainActivity::class.java))),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (data.hasData) nf.format(data.steps) else "No data yet",
            style = TextStyle(fontSize = 28.sp, fontWeight = FontWeight.Bold, color = GlanceTheme.colors.onSurface),
        )
        Text(
            "of ${nf.format(data.goal)} steps",
            style = TextStyle(fontSize = 13.sp, color = GlanceTheme.colors.onSurfaceVariant),
        )
        Spacer(GlanceModifier.height(8.dp))
        LinearProgressIndicator(
            progress = data.fraction,
            modifier = GlanceModifier.fillMaxWidth(),
            color = GlanceTheme.colors.primary,
            backgroundColor = GlanceTheme.colors.surfaceVariant,
        )
        Spacer(GlanceModifier.height(4.dp))
        Text(
            "${data.percent}% of goal",
            style = TextStyle(fontSize = 12.sp, color = GlanceTheme.colors.onSurfaceVariant),
        )
    }
}

class StepsWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = StepsWidget()
}

