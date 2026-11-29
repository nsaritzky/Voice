@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package voice.features.audiobookshelf.login

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntry
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.IntoSet
import dev.zacsweers.metro.Provides
import voice.core.audiobookshelf.OidcProvider
import voice.core.common.rootGraphAs
import voice.core.strings.R as StringsR
import voice.core.ui.OnboardingButton
import voice.core.ui.OnboardingScaffold
import voice.core.ui.OnboardingStep
import voice.core.ui.R as UiR
import voice.core.ui.VoiceTheme
import voice.features.audiobookshelf.views.CoversHero
import voice.features.audiobookshelf.views.ServerHero
import voice.navigation.Destination
import voice.navigation.NavEntryProvider
import voice.navigation.Origin

@ContributesTo(AppScope::class)
interface AudiobookshelfLoginGraph {
  val audiobookshelfLoginViewModelFactory: AudiobookshelfLoginViewModel.Factory
}

@BindingContainer
@ContributesTo(AppScope::class)
object AudiobookshelfLoginProvider {

  @Provides
  @IntoSet
  fun audiobookshelfLoginNavEntryProvider(): NavEntryProvider<*> =
    NavEntryProvider<Destination.AudiobookshelfLogin> { key ->
      NavEntry(key) {
        AudiobookshelfLogin(origin = key.origin, renew = key.renew)
      }
    }
}

@Composable
private fun AudiobookshelfLogin(
  origin: Origin,
  renew: Boolean,
) {
  val viewModel =
    retain(origin.name, renew) {
      rootGraphAs<AudiobookshelfLoginGraph>()
        .audiobookshelfLoginViewModelFactory
        .create(origin, renew)
    }
  BackHandler(onBack = viewModel::onBack)
  AudiobookshelfLogin(
    state = viewModel.state,
    origin = origin,
    onBack = viewModel::onBack,
    onAddressChange = viewModel::onAddressChange,
    onFindServer = viewModel::onFindServer,
    onUsernameChange = viewModel::onUsernameChange,
    onPasswordChange = viewModel::onPasswordChange,
    onLogin = viewModel::onLogin,
    onOidcLogin = viewModel::onOidcLogin,
    onProxyModeChange = viewModel::onProxyModeChange,
    onProxyClientIdChange = viewModel::onProxyClientIdChange,
    onProxyUsernameChange = viewModel::onProxyUsernameChange,
    onProxyPasswordChange = viewModel::onProxyPasswordChange,
    onOpenProxySettings = viewModel::onOpenProxySettings,
    onProxyBrowserLogin = viewModel::onProxyBrowserLogin,
    onProxyBasicLogin = viewModel::onProxyBasicLogin,
    onLibraryToggle = viewModel::onLibraryToggle,
    onConnect = viewModel::onConnect,
    onRetryLibraries = viewModel::onRetryLibraries,
  )
}

@Composable
private fun AudiobookshelfLogin(
  state: AudiobookshelfLoginViewState,
  origin: Origin,
  onBack: () -> Unit,
  onAddressChange: (String) -> Unit,
  onFindServer: () -> Unit,
  onUsernameChange: (String) -> Unit,
  onPasswordChange: (String) -> Unit,
  onLogin: () -> Unit,
  onOidcLogin: (OidcProvider) -> Unit,
  onProxyModeChange: (ProxyLoginMode) -> Unit,
  onProxyClientIdChange: (String) -> Unit,
  onProxyUsernameChange: (String) -> Unit,
  onProxyPasswordChange: (String) -> Unit,
  onOpenProxySettings: () -> Unit,
  onProxyBrowserLogin: () -> Unit,
  onProxyBasicLogin: () -> Unit,
  onLibraryToggle: (String) -> Unit,
  onConnect: () -> Unit,
  onRetryLibraries: () -> Unit,
) {
  val step =
    when (origin) {
      Origin.Default -> null
      Origin.Onboarding -> OnboardingStep.AddContent
    }
  when (state) {
    is AudiobookshelfLoginViewState.Address ->
      OnboardingScaffold(
        step = step,
        onBack = onBack,
        title = stringResource(StringsR.string.audiobookshelf_login_address_title),
        subtitle = stringResource(StringsR.string.audiobookshelf_login_address_subtitle),
        hero = { clock -> ServerHero(clock = clock, modifier = Modifier.fillMaxSize()) },
        details = { AddressDetails(state, onAddressChange, onFindServer) },
        actions = {
          BusyButton(
            text = stringResource(StringsR.string.audiobookshelf_login_address_action),
            busy = state.busy,
            enabled = state.address.isNotBlank(),
            onClick = onFindServer,
          )
        },
      )
    is AudiobookshelfLoginViewState.Proxy ->
      OnboardingScaffold(
        step = step,
        onBack = onBack,
        title = stringResource(StringsR.string.audiobookshelf_login_proxy_title),
        subtitle =
          stringResource(StringsR.string.audiobookshelf_login_proxy_subtitle, state.serverName),
        hero = { clock -> ServerHero(clock = clock, modifier = Modifier.fillMaxSize()) },
        details = {
          ProxyDetails(
            state = state,
            onProxyModeChange = onProxyModeChange,
            onProxyClientIdChange = onProxyClientIdChange,
            onProxyUsernameChange = onProxyUsernameChange,
            onProxyPasswordChange = onProxyPasswordChange,
            onProxyBrowserLogin = onProxyBrowserLogin,
            onProxyBasicLogin = onProxyBasicLogin,
          )
        },
        actions = {
          when (state.mode) {
            ProxyLoginMode.Browser ->
              BusyButton(
                text = stringResource(StringsR.string.audiobookshelf_login_proxy_browser_action),
                busy = state.busy,
                enabled = state.clientId.isNotBlank(),
                onClick = onProxyBrowserLogin,
              )
            ProxyLoginMode.Basic -> {
              BusyButton(
                text = stringResource(StringsR.string.audiobookshelf_login_credentials_action),
                busy = state.busy,
                enabled = state.username.isNotBlank(),
                onClick = onProxyBasicLogin,
              )
              if (state.userSettingsUrl != null && !state.busy) {
                OnboardingButton(
                  text = stringResource(StringsR.string.audiobookshelf_login_proxy_open_browser),
                  onClick = onOpenProxySettings,
                  primary = false,
                )
              }
            }
          }
        },
      )
    is AudiobookshelfLoginViewState.Credentials -> {
      val canSignIn = state.passwordLogin || state.oidcProviders.isNotEmpty()
      OnboardingScaffold(
        step = step,
        onBack = onBack,
        title = stringResource(StringsR.string.audiobookshelf_login_credentials_title),
        subtitle =
          if (canSignIn) {
            stringResource(
              StringsR.string.audiobookshelf_login_credentials_subtitle,
              state.serverName,
            )
          } else {
            stringResource(StringsR.string.audiobookshelf_login_credentials_no_password)
          },
        hero = { clock -> ServerHero(clock = clock, modifier = Modifier.fillMaxSize()) },
        details = {
          if (state.passwordLogin) {
            CredentialsDetails(state, onUsernameChange, onPasswordChange, onLogin)
          } else if (state.oidcProviders.isNotEmpty() && state.error != null) {
            Spacer(Modifier.height(16.dp))
            Text(
              modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
              text = state.error.message(),
              color = MaterialTheme.colorScheme.error,
              style = MaterialTheme.typography.bodyMedium,
            )
          }
        },
        actions = {
          if (state.busy) {
            Box(
              modifier = Modifier.fillMaxWidth().height(56.dp),
              contentAlignment = Alignment.Center,
            ) {
              LoadingIndicator(Modifier.size(48.dp))
            }
          } else if (state.passwordLogin) {
            OnboardingButton(
              text = stringResource(StringsR.string.audiobookshelf_login_credentials_action),
              onClick = onLogin,
              enabled = state.username.isNotBlank(),
              trailingArrow = true,
            )
            state.oidcProviders.forEach { provider ->
              OnboardingButton(
                text =
                  stringResource(StringsR.string.audiobookshelf_login_oidc_action, provider.name),
                onClick = { onOidcLogin(provider) },
                primary = false,
              )
            }
          } else if (state.oidcProviders.isNotEmpty()) {
            state.oidcProviders.forEachIndexed { index, provider ->
              OnboardingButton(
                text =
                  stringResource(StringsR.string.audiobookshelf_login_oidc_action, provider.name),
                onClick = { onOidcLogin(provider) },
                primary = index == 0,
                trailingArrow = index == 0,
              )
            }
          }
        },
      )
    }
    is AudiobookshelfLoginViewState.Libraries ->
      OnboardingScaffold(
        step = step,
        onBack = onBack,
        title =
          when {
            state.loading -> stringResource(StringsR.string.audiobookshelf_login_libraries_loading)
            state.failed -> stringResource(StringsR.string.audiobookshelf_login_error_unreachable)
            state.libraries.isEmpty() ->
              stringResource(StringsR.string.audiobookshelf_login_libraries_none)
            else ->
              pluralStringResource(
                StringsR.plurals.audiobookshelf_login_libraries_title,
                state.bookCount,
                state.bookCount,
              )
          },
        subtitle = stringResource(StringsR.string.audiobookshelf_login_libraries_subtitle),
        hero = { clock ->
          if (state.covers.isEmpty()) {
            ServerHero(clock = clock, modifier = Modifier.fillMaxSize())
          } else {
            CoversHero(covers = state.covers, modifier = Modifier.fillMaxSize())
          }
        },
        details = { LibrariesDetails(state, onLibraryToggle) },
        actions = {
          if (state.failed) {
            BusyButton(
              text = stringResource(StringsR.string.audiobookshelf_settings_try_again),
              busy = false,
              enabled = true,
              onClick = onRetryLibraries,
            )
          } else {
            BusyButton(
              text = stringResource(StringsR.string.audiobookshelf_login_libraries_action),
              busy = state.loading || state.busy,
              enabled = state.canConnect,
              onClick = onConnect,
            )
          }
        },
      )
  }
}

@Composable
private fun ColumnScope.AddressDetails(
  state: AudiobookshelfLoginViewState.Address,
  onAddressChange: (String) -> Unit,
  onFindServer: () -> Unit,
) {
  val focusRequester = remember { FocusRequester() }
  LaunchedEffect(focusRequester) { focusRequester.requestFocus() }
  Spacer(Modifier.height(24.dp))
  OutlinedTextField(
    modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
    value = state.address,
    onValueChange = onAddressChange,
    enabled = !state.busy,
    singleLine = true,
    label = { Text(stringResource(StringsR.string.audiobookshelf_login_address_label)) },
    placeholder = {
      Text(stringResource(StringsR.string.audiobookshelf_login_address_placeholder))
    },
    isError = state.error != null,
    supportingText =
      state.error?.let { error ->
        {
          Text(
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            text = error.message(),
          )
        }
      },
    keyboardOptions =
      KeyboardOptions(
        keyboardType = KeyboardType.Uri,
        imeAction = ImeAction.Go,
        autoCorrectEnabled = false,
        capitalization = KeyboardCapitalization.None,
      ),
    keyboardActions = KeyboardActions(onGo = { onFindServer() }),
  )
}

@Composable
private fun AddressError.message(): String =
  when (this) {
    AddressError.NotFound -> stringResource(StringsR.string.audiobookshelf_login_error_not_found)
    AddressError.CertificateNotTrusted ->
      stringResource(StringsR.string.audiobookshelf_login_error_certificate)
    AddressError.NotSetUp -> stringResource(StringsR.string.audiobookshelf_login_error_not_set_up)
    is AddressError.TooOld ->
      stringResource(StringsR.string.audiobookshelf_login_error_too_old, version)
  }

@Composable
private fun ColumnScope.CredentialsDetails(
  state: AudiobookshelfLoginViewState.Credentials,
  onUsernameChange: (String) -> Unit,
  onPasswordChange: (String) -> Unit,
  onLogin: () -> Unit,
) {
  val passwordFocus = remember { FocusRequester() }
  val usernameFocus = remember { FocusRequester() }
  LaunchedEffect(Unit) {
    if (state.username.isEmpty()) usernameFocus.requestFocus() else passwordFocus.requestFocus()
  }
  var showPassword by rememberSaveable { mutableStateOf(false) }
  val passwordState = rememberTextFieldState(state.password)
  LaunchedEffect(passwordState) {
    snapshotFlow { passwordState.text.toString() }.collect { onPasswordChange(it) }
  }
  Spacer(Modifier.height(24.dp))
  OutlinedTextField(
    modifier =
      Modifier.fillMaxWidth().focusRequester(usernameFocus).semantics {
        contentType = ContentType.Username
      },
    value = state.username,
    onValueChange = onUsernameChange,
    enabled = !state.busy,
    singleLine = true,
    label = { Text(stringResource(StringsR.string.audiobookshelf_login_username)) },
    keyboardOptions =
      KeyboardOptions(
        keyboardType = KeyboardType.Text,
        imeAction = ImeAction.Next,
        autoCorrectEnabled = false,
        capitalization = KeyboardCapitalization.None,
      ),
    keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }),
  )
  Spacer(Modifier.height(8.dp))
  OutlinedSecureTextField(
    modifier =
      Modifier.fillMaxWidth().focusRequester(passwordFocus).semantics {
        contentType = ContentType.Password
      },
    state = passwordState,
    enabled = !state.busy,
    label = { Text(stringResource(StringsR.string.audiobookshelf_login_password)) },
    textObfuscationMode =
      if (showPassword) TextObfuscationMode.Visible else TextObfuscationMode.RevealLastTyped,
    trailingIcon = {
      IconButton(onClick = { showPassword = !showPassword }) {
        Icon(
          painter =
            painterResource(
              if (showPassword) UiR.drawable.ic_visibility_off else UiR.drawable.ic_visibility,
            ),
          contentDescription =
            stringResource(
              if (showPassword) {
                StringsR.string.audiobookshelf_login_password_hide
              } else {
                StringsR.string.audiobookshelf_login_password_show
              },
            ),
        )
      }
    },
    isError = state.error != null,
    supportingText =
      state.error?.let { error ->
        {
          Text(
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            text = error.message(),
          )
        }
      },
    keyboardOptions =
      KeyboardOptions(
        keyboardType = KeyboardType.Password,
        imeAction = ImeAction.Done,
        autoCorrectEnabled = false,
      ),
    onKeyboardAction = { onLogin() },
  )
}

@Composable
private fun CredentialsError.message(): String =
  stringResource(
    when (this) {
      CredentialsError.WrongCredentials -> StringsR.string.audiobookshelf_login_error_credentials
      CredentialsError.Unreachable -> StringsR.string.audiobookshelf_login_error_unreachable
      CredentialsError.Failed -> StringsR.string.audiobookshelf_login_error_failed
      CredentialsError.OtherAccount -> StringsR.string.audiobookshelf_login_error_other_account
    },
  )

@Composable
private fun ProxyError.message(): String =
  stringResource(
    when (this) {
      ProxyError.WrongCredentials -> StringsR.string.audiobookshelf_login_error_credentials
      ProxyError.Unreachable -> StringsR.string.audiobookshelf_login_error_unreachable
      ProxyError.Failed -> StringsR.string.audiobookshelf_login_error_failed
    },
  )

@Composable
private fun ColumnScope.ProxyDetails(
  state: AudiobookshelfLoginViewState.Proxy,
  onProxyModeChange: (ProxyLoginMode) -> Unit,
  onProxyClientIdChange: (String) -> Unit,
  onProxyUsernameChange: (String) -> Unit,
  onProxyPasswordChange: (String) -> Unit,
  onProxyBrowserLogin: () -> Unit,
  onProxyBasicLogin: () -> Unit,
) {
  val focusRequester = remember { FocusRequester() }
  val passwordFocus = remember { FocusRequester() }
  LaunchedEffect(Unit) { focusRequester.requestFocus() }
  var showPassword by rememberSaveable { mutableStateOf(false) }
  val passwordState = rememberTextFieldState(state.password)
  LaunchedEffect(passwordState) {
    snapshotFlow { passwordState.text.toString() }.collect { onProxyPasswordChange(it) }
  }
  Spacer(Modifier.height(24.dp))
  if (state.browserAuthAvailable) {
    FlowRow(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      ProxyLoginMode.entries.forEach { mode ->
        FilterChip(
          selected = state.mode == mode,
          onClick = { onProxyModeChange(mode) },
          enabled = !state.busy,
          leadingIcon =
            if (state.mode == mode) {
              {
                Icon(
                  painterResource(UiR.drawable.ic_check),
                  contentDescription = null,
                  modifier = Modifier.size(18.dp),
                )
              }
            } else {
              null
            },
          label = {
            Text(
              stringResource(
                when (mode) {
                  ProxyLoginMode.Browser -> StringsR.string.audiobookshelf_login_proxy_browser_mode
                  ProxyLoginMode.Basic -> StringsR.string.audiobookshelf_login_proxy_password_mode
                },
              ),
            )
          },
        )
      }
    }
    Spacer(Modifier.height(8.dp))
  }
  when (state.mode) {
    ProxyLoginMode.Browser ->
      OutlinedTextField(
        modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
        value = state.clientId,
        onValueChange = onProxyClientIdChange,
        enabled = !state.busy,
        singleLine = true,
        label = { Text(stringResource(StringsR.string.audiobookshelf_login_proxy_client_id)) },
        isError = state.error != null,
        supportingText =
          state.error?.let { error ->
            {
              Text(
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                text = error.message(),
              )
            }
          },
        keyboardOptions =
          KeyboardOptions(
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Go,
            autoCorrectEnabled = false,
            capitalization = KeyboardCapitalization.None,
          ),
        keyboardActions = KeyboardActions(onGo = { onProxyBrowserLogin() }),
      )
    ProxyLoginMode.Basic -> {
      OutlinedTextField(
        modifier =
          Modifier.fillMaxWidth().focusRequester(focusRequester).semantics {
            contentType = ContentType.Username
          },
        value = state.username,
        onValueChange = onProxyUsernameChange,
        enabled = !state.busy,
        singleLine = true,
        label = { Text(stringResource(StringsR.string.audiobookshelf_login_username)) },
        isError = state.error != null,
        keyboardOptions =
          KeyboardOptions(
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Next,
            autoCorrectEnabled = false,
            capitalization = KeyboardCapitalization.None,
          ),
        keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }),
      )
      Spacer(Modifier.height(8.dp))
      OutlinedSecureTextField(
        modifier =
          Modifier.fillMaxWidth().focusRequester(passwordFocus).semantics {
            contentType = ContentType.Password
          },
        state = passwordState,
        enabled = !state.busy,
        label = { Text(stringResource(StringsR.string.audiobookshelf_login_password)) },
        textObfuscationMode =
          if (showPassword) TextObfuscationMode.Visible else TextObfuscationMode.RevealLastTyped,
        trailingIcon = {
          IconButton(onClick = { showPassword = !showPassword }) {
            Icon(
              painter =
                painterResource(
                  if (showPassword) UiR.drawable.ic_visibility_off else UiR.drawable.ic_visibility,
                ),
              contentDescription =
                stringResource(
                  if (showPassword) {
                    StringsR.string.audiobookshelf_login_password_hide
                  } else {
                    StringsR.string.audiobookshelf_login_password_show
                  },
                ),
            )
          }
        },
        isError = state.error != null,
        supportingText =
          state.error?.let { error ->
            {
              Text(
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                text = error.message(),
              )
            }
          },
        keyboardOptions =
          KeyboardOptions(
            keyboardType = KeyboardType.Password,
            imeAction = ImeAction.Done,
            autoCorrectEnabled = false,
          ),
        onKeyboardAction = { onProxyBasicLogin() },
      )
    }
  }
}

@Composable
private fun ColumnScope.LibrariesDetails(
  state: AudiobookshelfLoginViewState.Libraries,
  onLibraryToggle: (String) -> Unit,
) {
  // with a single library there is nothing to choose
  if (state.libraries.size < 2) return
  Spacer(Modifier.height(24.dp))
  FlowRow(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    state.libraries.forEach { library ->
      FilterChip(
        selected = library.selected,
        onClick = { onLibraryToggle(library.id) },
        enabled = !state.busy,
        leadingIcon =
          if (library.selected) {
            {
              Icon(
                painterResource(UiR.drawable.ic_check),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
              )
            }
          } else {
            null
          },
        label = {
          Text(
            pluralStringResource(
              StringsR.plurals.audiobookshelf_login_library_chip,
              library.bookCount,
              library.name,
              library.bookCount,
            ),
          )
        },
      )
    }
  }
}

@Composable
private fun BusyButton(
  text: String,
  busy: Boolean,
  enabled: Boolean,
  onClick: () -> Unit,
) {
  if (busy) {
    Box(
      modifier = Modifier.fillMaxWidth().height(56.dp),
      contentAlignment = Alignment.Center,
    ) {
      LoadingIndicator(Modifier.size(48.dp))
    }
  } else {
    OnboardingButton(
      text = text,
      onClick = onClick,
      enabled = enabled,
      trailingArrow = true,
    )
  }
}

@Composable
@Preview
private fun AddressPreview() {
  VoiceTheme {
    AudiobookshelfLogin(
      state =
        AudiobookshelfLoginViewState.Address(
          address = "audiobooks.example.com",
          error = AddressError.NotFound,
        ),
      origin = Origin.Onboarding,
      onBack = {},
      onAddressChange = {},
      onFindServer = {},
      onUsernameChange = {},
      onPasswordChange = {},
      onLogin = {},
      onOidcLogin = {},
      onProxyModeChange = {},
      onProxyClientIdChange = {},
      onProxyUsernameChange = {},
      onProxyPasswordChange = {},
      onOpenProxySettings = {},
      onProxyBrowserLogin = {},
      onProxyBasicLogin = {},
      onLibraryToggle = {},
      onConnect = {},
      onRetryLibraries = {},
    )
  }
}

@Composable
@Preview
private fun LibrariesPreview() {
  VoiceTheme {
    AudiobookshelfLogin(
      state =
        AudiobookshelfLoginViewState.Libraries(
          serverName = "audiobooks.example.com",
          loading = false,
          libraries =
            listOf(
              LibraryViewState(id = "1", name = "Audiobooks", bookCount = 132, selected = true),
              LibraryViewState(id = "2", name = "Kids", bookCount = 24, selected = false),
            ),
        ),
      origin = Origin.Default,
      onBack = {},
      onAddressChange = {},
      onFindServer = {},
      onUsernameChange = {},
      onPasswordChange = {},
      onLogin = {},
      onOidcLogin = {},
      onProxyModeChange = {},
      onProxyClientIdChange = {},
      onProxyUsernameChange = {},
      onProxyPasswordChange = {},
      onOpenProxySettings = {},
      onProxyBrowserLogin = {},
      onProxyBasicLogin = {},
      onLibraryToggle = {},
      onConnect = {},
      onRetryLibraries = {},
    )
  }
}
