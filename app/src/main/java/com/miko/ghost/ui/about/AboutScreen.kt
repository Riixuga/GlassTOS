package com.miko.ghost.ui.about

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.miko.ghost.BuildConfig
import com.miko.ghost.R
import com.miko.ghost.ui.components.AppIcon
import com.miko.ghost.ui.components.GlassContainer
import com.miko.ghost.ui.components.PageScaffold
import com.miko.ghost.ui.components.PillButton
import com.miko.ghost.ui.components.openUrl
import com.miko.ghost.ui.components.pressable
import com.miko.ghost.ui.settings.RowDivider
import com.miko.ghost.ui.settings.SectionLabel
import com.miko.ghost.ui.theme.Accent
import com.miko.ghost.ui.theme.GlassLayerTheme
import com.miko.ghost.ui.theme.Hairline
import com.miko.ghost.ui.theme.OnInk
import com.miko.ghost.ui.theme.OnInkFaint
import com.miko.ghost.ui.theme.OnInkMuted
import com.miko.ghost.ui.theme.Surface
import com.kyant.shapes.Capsule

@Composable
fun AboutScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val telegramUrl = stringResource(R.string.telegram_url)
    val donateUrl = stringResource(R.string.donate_url)
    PageScaffold(stringResource(R.string.about_title), onBack, largeTitle = false) {
        item(key = "hero") { Identity() }
        item(key = "description") { Description() }
        item(key = "information_label") { SectionLabel(stringResource(R.string.about_information)) }
        item(key = "information") {
            GlassContainer(CardShape, Modifier.fillMaxWidth()) {
                InfoRow(R.drawable.ic_document, stringResource(R.string.about_version), BuildConfig.VERSION_NAME)
                RowDivider()
                InfoRow(R.drawable.ic_person, stringResource(R.string.about_author), stringResource(R.string.about_author_name))
                RowDivider()
                LinkRow(
                    R.drawable.ic_telegram,
                    stringResource(R.string.about_telegram),
                    stringResource(R.string.about_telegram_value),
                    accent = true
                ) { openUrl(context, telegramUrl) }
                RowDivider()
                DonateRow { openUrl(context, donateUrl) }
            }
        }
        item(key = "support_label") { SectionLabel(stringResource(R.string.about_support_section)) }
        item(key = "support") {
            GlassContainer(CardShape, Modifier.fillMaxWidth()) {
                LinkRow(R.drawable.ic_alert, stringResource(R.string.about_bug_report), stringResource(R.string.about_bug_report_hint)) {
                    openUrl(context, telegramUrl)
                }
            }
        }
        item(key = "footer") {
            Text(
                stringResource(R.string.about_footer),
                style = MaterialTheme.typography.labelMedium,
                color = OnInkFaint,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 20.dp, bottom = 8.dp)
            )
        }
    }
}

@Composable
private fun Identity() {
    GlassContainer(CardShape, Modifier.fillMaxWidth()) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 28.dp, bottom = 26.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                Modifier
                    .size(ICON_SIZE)
                    .clip(IconShape)
                    .background(Accent.copy(alpha = ICON_FILL)),
                contentAlignment = Alignment.Center
            ) {
                AppIcon(R.drawable.ic_launcher_monochrome, tint = Accent, size = 48.dp)
            }
            Text(
                stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineLarge,
                color = OnInk,
                modifier = Modifier.padding(top = 16.dp)
            )
            Text(
                stringResource(R.string.version_label, BuildConfig.VERSION_NAME),
                style = MaterialTheme.typography.labelMedium,
                color = Accent,
                modifier = Modifier
                    .padding(top = 10.dp)
                    .clip(Capsule())
                    .background(Accent.copy(alpha = VERSION_FILL))
                    .padding(horizontal = 14.dp, vertical = 5.dp)
            )
            Text(
                stringResource(R.string.about_tagline),
                style = MaterialTheme.typography.bodyMedium,
                color = OnInkMuted,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 12.dp)
            )
        }
    }
}

@Composable
private fun Description() {
    GlassContainer(CardShape, Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 20.dp)) {
            Text(
                stringResource(R.string.about_description),
                style = MaterialTheme.typography.bodyMedium,
                color = OnInkMuted
            )
            Text(
                stringResource(R.string.about_highlights),
                style = MaterialTheme.typography.titleSmall,
                color = OnInk,
                modifier = Modifier.padding(top = 18.dp, bottom = 2.dp)
            )
            Highlight(R.string.about_highlight_shade)
            Highlight(R.string.about_highlight_lockscreen)
            Highlight(R.string.about_highlight_media)
            Highlight(R.string.about_highlight_style)
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 18.dp)
                    .clip(InnerShape)
                    .background(Surface)
                    .border(1.dp, Hairline, InnerShape)
                    .padding(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppIcon(R.drawable.ic_info, tint = Accent, size = 16.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.about_requirements), style = MaterialTheme.typography.titleSmall, color = Accent)
                }
                Text(
                    stringResource(R.string.about_requirements_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = OnInkMuted,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun Highlight(@StringRes text: Int) {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.Top) {
        Box(
            Modifier
                .size(CHECK_SIZE)
                .clip(CircleShape)
                .background(Accent.copy(alpha = ICON_FILL)),
            contentAlignment = Alignment.Center
        ) {
            AppIcon(R.drawable.ic_check, tint = Accent, size = 13.dp)
        }
        Spacer(Modifier.width(10.dp))
        Text(
            stringResource(text),
            style = MaterialTheme.typography.bodySmall,
            color = OnInk,
            modifier = Modifier
                .weight(1f)
                .padding(top = 2.dp)
        )
    }
}

@Composable
private fun InfoRow(@DrawableRes icon: Int, title: String, value: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 20.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconBadge(icon)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = OnInkMuted, maxLines = 1)
            Text(value, style = MaterialTheme.typography.titleSmall, color = OnInk, maxLines = 1, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

@Composable
private fun LinkRow(@DrawableRes icon: Int, title: String, subtitle: String, accent: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .pressable(Role.Button, onClick)
            .padding(start = 16.dp, end = 20.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconBadge(icon)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = OnInkMuted, maxLines = 1)
            Text(subtitle, style = MaterialTheme.typography.titleSmall, color = if (accent) Accent else OnInkMuted, maxLines = 2)
        }
        AppIcon(R.drawable.ic_chevron, tint = OnInkMuted, size = 18.dp)
    }
}

@Composable
private fun DonateRow(onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconBadge(R.drawable.ic_coffee)
        Spacer(Modifier.width(14.dp))
        Text(
            stringResource(R.string.about_donate),
            style = MaterialTheme.typography.titleSmall,
            color = OnInk,
            maxLines = 1,
            modifier = Modifier.weight(1f)
        )
        PillButton(stringResource(R.string.about_donate_button), Accent, onClick, icon = R.drawable.ic_coffee)
    }
}

@Composable
private fun IconBadge(@DrawableRes icon: Int) {
    Box(
        Modifier
            .size(BADGE_SIZE)
            .clip(BadgeShape)
            .background(Accent.copy(alpha = ICON_FILL)),
        contentAlignment = Alignment.Center
    ) {
        AppIcon(icon, tint = Accent, size = 18.dp)
    }
}

@Preview(showSystemUi = true, device = "spec:width=411dp,height=891dp")
@Composable
private fun AboutPreview() {
    GlassLayerTheme(dark = true) {
        AboutScreen(onBack = {})
    }
}

private val CardShape = RoundedCornerShape(28.dp)
private val InnerShape = RoundedCornerShape(18.dp)
private val IconShape = RoundedCornerShape(22.dp)
private val BadgeShape = RoundedCornerShape(13.dp)
private val ICON_SIZE = 80.dp
private val BADGE_SIZE = 38.dp
private val CHECK_SIZE = 22.dp
private const val VERSION_FILL = 0.16f
private const val ICON_FILL = 0.16f
