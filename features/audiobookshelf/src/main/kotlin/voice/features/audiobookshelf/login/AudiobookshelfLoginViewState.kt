package voice.features.audiobookshelf.login

import java.io.File
import voice.core.audiobookshelf.OidcProvider

internal sealed interface AudiobookshelfLoginViewState {

  data class Address(
    val address: String = "",
    val busy: Boolean = false,
    val error: AddressError? = null,
  ) : AudiobookshelfLoginViewState

  data class Credentials(
    val serverName: String,
    val username: String = "",
    val password: String = "",
    val passwordLogin: Boolean = true,
    val oidcProviders: List<OidcProvider> = emptyList(),
    val busy: Boolean = false,
    val error: CredentialsError? = null,
  ) : AudiobookshelfLoginViewState

  data class Proxy(
    val serverName: String,
    val browserAuthAvailable: Boolean,
    val userSettingsUrl: String? = null,
    val mode: ProxyLoginMode =
      if (browserAuthAvailable) ProxyLoginMode.Browser else ProxyLoginMode.Basic,
    val clientId: String = "",
    val username: String = "",
    val password: String = "",
    val busy: Boolean = false,
    val error: ProxyError? = null,
  ) : AudiobookshelfLoginViewState

  data class Libraries(
    val serverName: String,
    val loading: Boolean,
    val libraries: List<LibraryViewState> = emptyList(),
    val covers: List<File> = emptyList(),
    val busy: Boolean = false,
    /** The server didn't answer with its libraries. */
    val failed: Boolean = false,
  ) : AudiobookshelfLoginViewState {
    val bookCount: Int
      get() = libraries.filter { it.selected }.sumOf { it.bookCount }

    val canConnect: Boolean
      get() = !loading && !busy && libraries.any { it.selected }
  }
}

internal data class LibraryViewState(
  val id: String,
  val name: String,
  val bookCount: Int,
  val selected: Boolean,
)

internal sealed interface AddressError {
  data object NotFound : AddressError

  data object CertificateNotTrusted : AddressError

  data object NotSetUp : AddressError

  data class TooOld(val version: String) : AddressError
}

internal enum class ProxyLoginMode {
  Browser,
  Basic,
}

internal enum class ProxyError {
  WrongCredentials,
  Unreachable,
  Failed,
}

internal enum class CredentialsError {
  WrongCredentials,
  Unreachable,
  Failed,

  /** Signing in again only renews the login, another account needs a sign out first. */
  OtherAccount,
}
