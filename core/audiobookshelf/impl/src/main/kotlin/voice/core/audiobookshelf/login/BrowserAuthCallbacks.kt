package voice.core.audiobookshelf.login

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

@SingleIn(AppScope::class)
@Inject
class BrowserAuthCallbacks {

  private val _redirects =
    MutableSharedFlow<String>(
      replay = 1,
      extraBufferCapacity = 1,
      onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

  internal val redirects: Flow<String> = _redirects.asSharedFlow()

  internal fun onRedirect(uri: String) {
    val _ = _redirects.tryEmit(uri)
  }

  internal fun clear() {
    _redirects.resetReplayCache()
  }
}
