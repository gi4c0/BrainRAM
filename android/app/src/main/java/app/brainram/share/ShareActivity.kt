package app.brainram.share

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import app.brainram.graph
import kotlinx.coroutines.launch

/**
 * Share-sheet target with no UI: text and links become Inbox items, files and
 * images become attachment items. A shared subject is kept above the text.
 */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val intent = intent
        val uris = streams(intent)
        val text = listOfNotNull(
            intent.getStringExtra(Intent.EXTRA_SUBJECT)?.takeIf { s ->
                // Many apps repeat the text as the subject.
                intent.getStringExtra(Intent.EXTRA_TEXT)?.contains(s) != true
            },
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
        ).joinToString("\n").trim()

        // Read access to shared URIs ends with this activity, so it stays (invisibly)
        // until the copy is done. Shared items always land in the Inbox.
        val graph = applicationContext.graph
        graph.scope.launch {
            val ok = runCatching {
                if (uris.isNotEmpty()) graph.repo.captureFiles(uris, text, fileByTag = false)
                else if (text.isNotEmpty()) graph.repo.capture(text, fileByTag = false)
            }.isSuccess
            runOnUiThread {
                Toast.makeText(applicationContext, if (ok) "Saved to Inbox" else "Couldn't save", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun streams(i: Intent): List<Uri> = when (i.action) {
        Intent.ACTION_SEND -> listOfNotNull(
            if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else i.getParcelableExtra(Intent.EXTRA_STREAM)
        )
        Intent.ACTION_SEND_MULTIPLE ->
            (if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else i.getParcelableArrayListExtra(Intent.EXTRA_STREAM)).orEmpty()
        else -> emptyList()
    }
}
