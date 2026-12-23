@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package voice.features.settings.views.sleeptimer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import voice.core.sleeptimer.ShakeSensitivity
import voice.core.strings.R as StringsR
import voice.core.ui.VoiceTheme
import voice.features.settings.views.IslandContentPadding
import voice.features.settings.views.SettingsIsland

@Composable
internal fun ShakeSensitivitySection(
  shakeSensitivity: ShakeSensitivity,
  onShakeSensitivityChange: (ShakeSensitivity) -> Unit,
  modifier: Modifier = Modifier,
) {
  SettingsIsland(
    modifier = modifier,
    title = stringResource(StringsR.string.settings_shake_sensitivity_title),
    containerColor = MaterialTheme.colorScheme.secondaryContainer,
  ) {
    Text(
      modifier = Modifier.padding(horizontal = IslandContentPadding),
      text = stringResource(StringsR.string.settings_shake_sensitivity_summary),
      style = MaterialTheme.typography.bodyMedium,
      color = LocalContentColor.current.copy(alpha = 0.8F),
    )
    Spacer(Modifier.height(12.dp))
    Row(
      modifier =
        Modifier.fillMaxWidth().padding(horizontal = IslandContentPadding).selectableGroup(),
      horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
      ShakeSensitivity.entries.forEachIndexed { index, sensitivity ->
        val label = sensitivity.label()
        val labelStyle = MaterialTheme.typography.labelLarge
        ToggleButton(
          checked = sensitivity == shakeSensitivity,
          onCheckedChange = { onShakeSensitivityChange(sensitivity) },
          modifier = Modifier.weight(1F).semantics { role = Role.RadioButton },
          shapes =
            when (index) {
              0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
              ShakeSensitivity.entries.lastIndex ->
                ButtonGroupDefaults.connectedTrailingButtonShapes()
              else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
            },
          colors =
            ToggleButtonDefaults.colors(
              containerColor = MaterialTheme.colorScheme.surfaceBright,
              contentColor = MaterialTheme.colorScheme.onSurface,
              checkedContainerColor = MaterialTheme.colorScheme.secondary,
              checkedContentColor = MaterialTheme.colorScheme.onSecondary,
            ),
          contentPadding = PaddingValues(horizontal = 4.dp),
        ) {
          Text(
            text = label,
            style = labelStyle,
            maxLines = 1,
            softWrap = false,
            autoSize =
              TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = labelStyle.fontSize),
          )
        }
      }
    }
  }
}

@Composable
private fun ShakeSensitivity.label(): String =
  stringResource(
    when (this) {
      ShakeSensitivity.Low -> StringsR.string.settings_shake_sensitivity_low
      ShakeSensitivity.Medium -> StringsR.string.settings_shake_sensitivity_medium
      ShakeSensitivity.High -> StringsR.string.settings_shake_sensitivity_high
    },
  )

@Composable
@Preview
private fun ShakeSensitivitySectionPreview() {
  VoiceTheme {
    ShakeSensitivitySection(
      shakeSensitivity = ShakeSensitivity.Medium,
      onShakeSensitivityChange = {},
    )
  }
}
