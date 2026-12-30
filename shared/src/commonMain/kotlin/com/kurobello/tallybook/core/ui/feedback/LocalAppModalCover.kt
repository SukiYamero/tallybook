package com.kurobello.tallybook.core.ui.feedback

import androidx.compose.runtime.compositionLocalOf

/**
 * Whether a sheet, dialog or transition screen drawn above the shell covers it, so shell feedback
 * must wait. The shell knows only about its own modals.
 */
internal val LocalAppModalCover = compositionLocalOf { false }
