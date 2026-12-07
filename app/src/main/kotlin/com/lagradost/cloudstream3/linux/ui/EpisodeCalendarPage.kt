package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.Library
import javafx.scene.Node
import javafx.scene.layout.GridPane
import javafx.scene.layout.StackPane
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale

/** On-demand calendar shell. Dates are only populated when providers supply actual air dates. */
class EpisodeCalendarPage : StackPane(), Refreshable, Disposable {
    private val body = vbox(18.0)
    private var month = YearMonth.now()
    private val monthLabel = label("", "h2")
    private val schedule = GridPane().apply { hgap = 8.0; vgap = 8.0 }
    private val queue = vbox(10.0)

    init {
        val page = vbox(18.0,
            hbox(12.0,
                button(null, Icons.BACK, "btn-ghost") { Nav.window.back() },
                label("Episode Calendar", "h2"),
                spacer(),
                button(null, Icons.CHEVRON_LEFT, "btn-ghost") { month = month.minusMonths(1); render() },
                monthLabel,
                button(null, Icons.CHEVRON_RIGHT, "btn-ghost") { month = month.plusMonths(1); render() },
                button("Refresh", Icons.REFRESH, "btn-ghost", "btn-small") { render() }),
            body
        ).pad(22.0, 36.0, 42.0, 36.0)
        children += pageScroll(page)
        render()
    }

    override fun onShow() = render()
    override fun dispose() = Unit

    private fun render() {
        monthLabel.text = month.month.getDisplayName(TextStyle.FULL, Locale.getDefault()) + " " + month.year
        schedule.children.clear()
        val weekdays = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        weekdays.forEachIndexed { col, day ->
            schedule.add(label(day, "muted", "small"), col, 0)
        }
        val firstOffset = month.atDay(1).dayOfWeek.value - 1
        val days = month.lengthOfMonth()
        for (day in 1..days) {
            val index = firstOffset + day - 1
            val cell = StackPane(label(day.toString(), "bold")).apply {
                styleClass += "card"
                minWidth = 54.0
                minHeight = 48.0
                maxWidth = Double.MAX_VALUE
                maxHeight = Double.MAX_VALUE
            }
            schedule.add(cell, index % 7, 1 + index / 7)
        }
        val upcoming = Library.nextEpisodeUpdates().filter { !it.continuing && it.episode != null }
        val noDates = vbox(5.0,
            label("No scheduled releases for this month", "bold"),
            label("Your providers currently supply episode numbers and titles, but no reliable air dates. RoarStream won't guess dates or show old episodes as upcoming.", "muted", "small").apply { isWrapText = true }
        ).apply { styleClass += "card"; pad(16.0, 18.0) }
        queue.children.setAll(
            label("NEXT UNWATCHED", "section-label"),
            if (upcoming.isEmpty()) label("Nothing queued", "muted") else vbox(8.0, *upcoming.map { update ->
                val ep = update.episode!!
                val code = listOfNotNull(ep.season?.let { "S$it" }, ep.episode?.let { "E$it" }).joinToString("")
                hbox(12.0,
                    vbox(4.0, label(update.title, "bold"),
                        label(listOf(code, ep.name.orEmpty(), update.provider).filter { it.isNotBlank() }.joinToString(" · "), "muted", "small")),
                    spacer(),
                    button("Open", Icons.OPEN, "btn-ghost", "btn-small") {
                        Nav.open(update.watchEntry.apiName, update.watchEntry.url, update.watchEntry.name, update.watchEntry.posterUrl)
                    }
                )
            }.toTypedArray())
        )
        body.children.setAll(
            label("RELEASE SCHEDULE", "section-label"),
            schedule,
            noDates,
            queue
        )
    }
}
