package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.FxTestSupport
import javafx.event.ActionEvent
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Exercises the real JavaFX controls without TestFX's global Stage/window registry.
 * The shared toolkit is started once for the test JVM; controls are constructed and
 * driven on the FX thread, so these tests remain stable alongside native-player tests.
 */
class SearchPageUiTest {
    private val page by lazy(LazyThreadSafetyMode.NONE) {
        FxTestSupport.onFx { SearchPage() }
    }

    @Test
    fun `search field supports typing and submit before View All is opened`() {
        val field = FxTestSupport.onFx { page.automationSearchField() }
        assertEquals("search-query-field", field.id)

        FxTestSupport.onFx {
            field.replaceText(0, field.text.length, "automation query")
            field.fireEvent(ActionEvent())
        }
        assertEquals("automation query", FxTestSupport.onFx { field.text })
    }

    @Test
    fun `View All retry button recovers from a failed provider page`() {
        var attempts = 0
        val viewAll = FxTestSupport.onFx {
            page.automationViewAllForTest(
                firstPage = emptyList(),
                firstHasNext = true,
                fetchPage = { pageNumber ->
                    assertEquals(2, pageNumber)
                    attempts++
                    if (attempts == 1) error("temporary provider failure")
                    com.lagradost.cloudstream3.linux.SearchPageResult(emptyList(), hasNext = false)
                },
            )
        }

        val failureDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < failureDeadline &&
            !FxTestSupport.onFx { viewAll.automationRetryButton().isVisible }) {
            Thread.sleep(25)
        }

        val retry = FxTestSupport.onFx { viewAll.automationRetryButton() }
        assertEquals("view-all-retry", FxTestSupport.onFx { retry.id })
        assertEquals(
            "Couldn't load more results.",
            FxTestSupport.onFx { viewAll.automationStatusLabel().text },
        )
        assertTrue(FxTestSupport.onFx { retry.isVisible })

        // Fire the real JavaFX button action on the application thread.
        FxTestSupport.onFx { retry.fire() }
        val successDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < successDeadline &&
            FxTestSupport.onFx {
                viewAll.automationStatusLabel().text != "That's everything · 0 titles"
            }) {
            Thread.sleep(25)
        }

        assertEquals(
            "That's everything · 0 titles",
            FxTestSupport.onFx { viewAll.automationStatusLabel().text },
        )
        assertTrue(!FxTestSupport.onFx { viewAll.automationHasNext() })
        assertEquals(2, attempts)
    }
}
