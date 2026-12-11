package com.kurobello.tallybook.ui.test

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.v2.runComposeUiTest
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.ui.dataset.DatasetTransitionHost
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import kotlin.test.Test
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erasure_google_working

class DatasetTransitionHostTest {
  @OptIn(ExperimentalTestApi::class)
  @Test
  fun theWorkingTextOfAnErasureIsAPoliteLiveRegion() = runComposeUiTest {
    var working = ""
    setContent {
      TallybookTheme {
        working = stringResource(Res.string.erasure_google_working)
        DatasetTransitionHost(
            state = TransitionState.Working(TransitionKind.EraseGoogleAccount),
            onRetrySelection = {},
        ) {}
      }
    }

    onNode(
            hasText(working) and
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        )
        .assertExists()
  }
}
