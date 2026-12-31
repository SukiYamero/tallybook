package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.navigation.openFirstAvailable
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.onboarding_legal_notice
import tallybook.shared.generated.resources.onboarding_legal_privacy
import tallybook.shared.generated.resources.onboarding_legal_privacy_url
import tallybook.shared.generated.resources.onboarding_legal_terms
import tallybook.shared.generated.resources.onboarding_legal_terms_url

internal data class LegalLink(val label: String, val url: String)

@Composable
internal fun LegalNotice(modifier: Modifier = Modifier) {
  val template = stringResource(Res.string.onboarding_legal_notice)
  val terms = stringResource(Res.string.onboarding_legal_terms)
  val privacy = stringResource(Res.string.onboarding_legal_privacy)
  val termsUrl = stringResource(Res.string.onboarding_legal_terms_url)
  val privacyUrl = stringResource(Res.string.onboarding_legal_privacy_url)
  val linkColor = TallybookTheme.colors.status.info
  val uriHandler = LocalUriHandler.current
  val text =
      remember(template, terms, privacy, termsUrl, privacyUrl, linkColor, uriHandler) {
        legalNoticeText(
            template = template,
            links =
                listOf(
                    LegalLink(terms, termsUrl),
                    LegalLink(privacy, privacyUrl),
                ),
            styles =
                TextLinkStyles(
                    style =
                        SpanStyle(
                            color = linkColor,
                            fontWeight = FontWeight.SemiBold,
                            textDecoration = TextDecoration.Underline,
                        )
                ),
            listener = { link ->
              (link as? LinkAnnotation.Url)?.let { uriHandler.openFirstAvailable(it.url) }
            },
        )
      }
  TallybookText(
      text = text,
      modifier = modifier,
      color = TallybookTheme.colors.foreground.secondary,
      style = TallybookTheme.typography.caption.copy(textAlign = TextAlign.Center),
  )
}

/** Puts each link where its `%n$s` sits in [template], so translations may reorder them. */
internal fun legalNoticeText(
    template: String,
    links: List<LegalLink>,
    styles: TextLinkStyles? = null,
    listener: LinkInteractionListener? = null,
): AnnotatedString = buildAnnotatedString {
  var cursor = 0
  for (match in PLACEHOLDER.findAll(template)) {
    append(template, cursor, match.range.first)
    val link = links.getOrNull(match.groupValues[1].toInt() - 1)
    if (link == null) {
      append(match.value)
    } else {
      withLink(LinkAnnotation.Url(link.url, styles, listener)) { append(link.label) }
    }
    cursor = match.range.last + 1
  }
  append(template, cursor, template.length)
}

private val PLACEHOLDER = Regex("%(\\d+)\\\$s")
