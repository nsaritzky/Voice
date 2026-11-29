package voice.core.audiobookshelf.login

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import voice.core.common.rootGraphAs

@ContributesTo(AppScope::class)
interface OAuthRedirectGraph {
  val browserAuthCallbacks: BrowserAuthCallbacks
}

class OAuthRedirectActivity : Activity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    deliver(intent)
    finish()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    deliver(intent)
    finish()
  }

  private fun deliver(intent: Intent?) {
    val uri = intent?.dataString ?: return
    rootGraphAs<OAuthRedirectGraph>().browserAuthCallbacks.onRedirect(uri)
  }
}
