package app.stepwise.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.stepwise.data.AppClock
import app.stepwise.data.StepRepository
import app.stepwise.data.db.AppSettings
import app.stepwise.data.db.DailyActivity
import app.stepwise.data.db.PersonalRecord
import app.stepwise.domain.Analytics
import app.stepwise.domain.Comparison
import app.stepwise.domain.Period
import app.stepwise.domain.PeriodStats
import app.stepwise.domain.Periods
import app.stepwise.domain.Records
import app.stepwise.domain.Stats
import com.patrykandpatrick.vico.compose.cartesian.CartesianChartHost
import com.patrykandpatrick.vico.compose.cartesian.axis.HorizontalAxis
import com.patrykandpatrick.vico.compose.cartesian.axis.VerticalAxis
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberColumnCartesianLayer
import com.patrykandpatrick.vico.compose.cartesian.rememberCartesianChart
import com.patrykandpatrick.vico.compose.cartesian.data.CartesianChartModelProducer
import com.patrykandpatrick.vico.compose.cartesian.data.CartesianValueFormatter
import com.patrykandpatrick.vico.compose.cartesian.data.columnSeries
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import javax.inject.Inject

data class Bar(val label: String, val value: Long)

data class StatsUi(
    val period: Period,
    val range: app.stepwise.domain.DateRange,
    val stats: PeriodStats,
    val comparison: Comparison?,
    val bars: List<Bar>,
    val analytics: Analytics,
    val records: List<PersonalRecord>,
    val settings: AppSettings,
    val canGoForward: Boolean,
    val title: String,
    val loaded: Boolean,
)

object ChartData {
    /** Buckets used for the bar chart of each period. Missing days contribute nothing (no data is not zero). */
    fun bars(period: Period, range: app.stepwise.domain.DateRange, rows: List<DailyActivity>): List<Bar> {
        val inRange = rows.filter { it.epochDay in range.from.toEpochDay()..range.to.toEpochDay() }
        return when (period) {
            Period.DAY -> listOf(Bar(range.from.format(DateTimeFormatter.ofPattern("d MMM")), inRange.firstOrNull()?.totalSteps ?: 0))
            Period.WEEK -> (0 until 7).map { i ->
                val d = range.from.plusDays(i.toLong())
                Bar(d.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault()), inRange.firstOrNull { it.epochDay == d.toEpochDay() }?.totalSteps ?: 0)
            }
            Period.MONTH -> (0 until range.days).map { i ->
                val d = range.from.plusDays(i.toLong())
                Bar(d.dayOfMonth.toString(), inRange.firstOrNull { it.epochDay == d.toEpochDay() }?.totalSteps ?: 0)
            }
            Period.YEAR -> (1..12).map { m ->
                Bar(
                    java.time.Month.of(m).getDisplayName(TextStyle.NARROW, Locale.getDefault()),
                    inRange.filter { LocalDate.ofEpochDay(it.epochDay).monthValue == m }.sumOf { it.totalSteps },
                )
            }
            Period.ALL -> {
                val byMonth = inRange.groupBy { YearMonth.from(LocalDate.ofEpochDay(it.epochDay)) }.toSortedMap()
                if (byMonth.size <= 24) byMonth.map { (m, v) -> Bar(m.format(DateTimeFormatter.ofPattern("MMM yy")), v.sumOf { it.totalSteps }) }
                else inRange.groupBy { LocalDate.ofEpochDay(it.epochDay).year }.toSortedMap().map { (y, v) -> Bar(y.toString(), v.sumOf { it.totalSteps }) }
            }
        }
    }

    fun title(period: Period, range: app.stepwise.domain.DateRange): String = when (period) {
        Period.DAY -> Fmt.date(range.from)
        Period.WEEK -> "${Fmt.date(range.from)} - ${Fmt.date(range.to)}"
        Period.MONTH -> range.from.format(DateTimeFormatter.ofPattern("MMMM yyyy"))
        Period.YEAR -> range.from.year.toString()
        Period.ALL -> "All time"
    }
}

@HiltViewModel
class StatsViewModel @Inject constructor(private val repo: StepRepository, private val clock: AppClock) : ViewModel() {
    private val period = MutableStateFlow(Period.WEEK)
    private val anchor = MutableStateFlow(clock.today())

    val state: StateFlow<StatsUi?> = combine(period, anchor, repo.observeAll(), repo.observeSettings(), repo.observeRecords()) { p, a, rows, settings, records ->
        val today = clock.today()
        val first = rows.firstOrNull()?.let { LocalDate.ofEpochDay(it.epochDay) }
        val range = Periods.rangeFor(p, a, first)
        val stats = Stats.forRange(rows, range, today)
        val prevRange = Periods.previous(p, range)
        val comparison = prevRange?.let { Stats.compare(stats, Stats.forRange(rows, it, today)) }
        StatsUi(
            period = p, range = range, stats = stats, comparison = comparison,
            bars = ChartData.bars(p, range, rows),
            analytics = Stats.analytics(rows, today, settings.lowThresholdSteps),
            records = records, settings = settings,
            canGoForward = p != Period.ALL && range.to < today,
            title = ChartData.title(p, range), loaded = true,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun setPeriod(p: Period) { period.value = p; anchor.value = clock.today() }
    fun shift(direction: Int) { anchor.value = Periods.shift(period.value, anchor.value, direction).let { if (it > clock.today()) clock.today() else it } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatsScreen(vm: StatsViewModel = hiltViewModel()) {
    val ui by vm.state.collectAsStateWithLifecycle()
    val s = ui
    if (s == null) { LoadingState(); return }
    val miles = s.settings.distanceUnit == "MI"

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            Period.entries.forEachIndexed { i, p ->
                SegmentedButton(
                    selected = s.period == p, onClick = { vm.setPeriod(p) },
                    shape = SegmentedButtonDefaults.itemShape(i, Period.entries.size),
                    label = { Text(p.name.lowercase().replaceFirstChar { it.uppercase() }, maxLines = 1) },
                )
            }
        }
        if (s.period != Period.ALL) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                IconButton(onClick = { vm.shift(-1) }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Previous period") }
                Text(s.title, style = MaterialTheme.typography.titleMedium)
                IconButton(onClick = { vm.shift(1) }, enabled = s.canGoForward) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next period") }
            }
        } else {
            Text(s.title, style = MaterialTheme.typography.titleMedium)
        }

        if (s.stats.daysWithData == 0) {
            EmptyState("No data for this period", "Steps recorded by Stepwise appear here. Days without data are not counted as zero.")
        } else {
            SectionCard { StepsChart(s.bars, "Steps") }
            SummaryCard(s, miles)
        }
        if (s.analytics.lifetimeSteps > 0) AnalyticsCard(s, miles)
    }
}

@Composable
private fun SummaryCard(s: StatsUi, miles: Boolean) {
    val st = s.stats
    SectionCard {
        Text("Summary", style = MaterialTheme.typography.titleSmall)
        LabelValue("Total steps", Fmt.steps(st.totalSteps))
        LabelValue("Average per day with data", st.averageSteps?.let { Fmt.steps(it) } ?: "-")
        LabelValue("Highest day", st.highestDay?.let { "${Fmt.steps(it.totalSteps)} (${Fmt.date(LocalDate.ofEpochDay(it.epochDay))})" } ?: "-")
        LabelValue("Lowest day", st.lowestDay?.let { "${Fmt.steps(it.totalSteps)} (${Fmt.date(LocalDate.ofEpochDay(it.epochDay))})" } ?: "-")
        LabelValue("Goal reached", "${st.goalDays} of ${st.daysWithData} days" + (st.goalPercent?.let { " ($it%)" } ?: ""))
        LabelValue("Distance (estimate)", Fmt.distance(st.distanceMeters, miles))
        if (st.missingDays > 0) {
            Text(
                "${st.missingDays} day(s) in this period have no data and are not counted as zero.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        s.comparison?.let { c ->
            val sign = if (c.deltaSteps >= 0) "+" else "-"
            LabelValue(
                "Versus previous period",
                "$sign${Fmt.steps(kotlin.math.abs(c.deltaSteps))}" + (c.deltaPercent?.let { " ($sign${kotlin.math.abs(it)}%)" } ?: ""),
            )
        }
    }
}

@Composable
private fun AnalyticsCard(s: StatsUi, miles: Boolean) {
    val a = s.analytics
    SectionCard {
        Text("Activity by weekday", style = MaterialTheme.typography.titleSmall)
        val order = DayOfWeek.entries
        val loc = currentLocale()
        StepsChart(order.map { Bar(it.getDisplayName(TextStyle.SHORT, loc), a.weekdayAverages[it] ?: 0) }, "Average steps")
        LabelValue("Weekday average", a.weekdayAverage?.let { Fmt.steps(it) } ?: "-")
        LabelValue("Weekend average", a.weekendAverage?.let { Fmt.steps(it) } ?: "-")
    }
    if (a.monthlyTotals.size > 1) {
        SectionCard {
            Text("Monthly trend", style = MaterialTheme.typography.titleSmall)
            StepsChart(a.monthlyTotals.takeLast(12).map { Bar(it.month.format(DateTimeFormatter.ofPattern("MMM")), it.steps) }, "Steps per month")
        }
    }
    SectionCard {
        Text("Records and totals", style = MaterialTheme.typography.titleSmall)
        LabelValue("Lifetime steps", Fmt.steps(a.lifetimeSteps))
        LabelValue("Lifetime distance (estimate)", Fmt.distance(a.lifetimeDistanceMeters, miles))
        LabelValue("Best month", a.bestMonth?.let { "${it.month.format(DateTimeFormatter.ofPattern("MMM yyyy"))}: ${Fmt.steps(it.steps)}" } ?: "-")
        LabelValue("Best year", a.bestYear?.let { "${it.first}: ${Fmt.steps(it.second)}" } ?: "-")
        LabelValue("Longest streak", "${a.longestStreak} days")
        LabelValue("Current streak", "${a.currentStreak} days")
        LabelValue("Days above goal", a.daysAboveGoal.toString())
        LabelValue("Days below ${Fmt.steps(s.settings.lowThresholdSteps)} steps", a.daysBelowThreshold.toString())
        s.records.forEach { r ->
            val label = when (r.type) {
                Records.BEST_DAY -> "Record: best day"
                Records.BEST_WEEK -> "Record: best week"
                Records.BEST_MONTH -> "Record: best month"
                Records.LONGEST_STREAK -> "Record: longest streak (days)"
                else -> r.type
            }
            LabelValue(label, "${Fmt.steps(r.value)} (${Fmt.date(LocalDate.ofEpochDay(r.epochDay))})")
        }
    }
}

@Composable
fun StepsChart(bars: List<Bar>, seriesName: String) {
    val producer = remember { CartesianChartModelProducer() }
    LaunchedEffect(bars) {
        producer.runTransaction { columnSeries { series(bars.map { it.value }) } }
    }
    val labels = bars.map { it.label }
    val formatter = remember(labels) {
        // Vico throws on a blank label. While the labels and the chart data are briefly out of step (for example when
        // the period changes from 30 day bars to 12 month bars), or when a locale gives an empty short name, fall back
        // to the position number.
        CartesianValueFormatter { _, value, _ ->
            val i = value.toInt()
            labels.getOrNull(i)?.takeIf { it.isNotBlank() } ?: (i + 1).toString()
        }
    }
    CartesianChartHost(
        chart = rememberCartesianChart(
            rememberColumnCartesianLayer(),
            startAxis = VerticalAxis.rememberStart(),
            bottomAxis = HorizontalAxis.rememberBottom(valueFormatter = formatter),
        ),
        modelProducer = producer,
        modifier = Modifier.fillMaxWidth().height(200.dp),
    )
}
