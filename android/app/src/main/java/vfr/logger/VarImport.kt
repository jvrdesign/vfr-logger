package vfr.logger

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.core.content.IntentCompat
import vfrlog.core.VarFile
import kotlin.concurrent.thread

/** Reads a picked, opened or shared .vfrvars file and hands it to the controller. */
object VarImport {
    /** Blocking (Drive may download first): call from a worker thread. The result is shown as UiState.varsNotice. */
    fun fromUri(context: Context, uri: Uri?) {
        // Only documents another app hands over; never a file path.
        if (uri == null || uri.scheme != "content") {
            LoggerController.varsRefused("no file received")
            return
        }
        val bytes = try {
            context.contentResolver.openInputStream(uri)?.use { it.readNBytes(VarFile.MAX_BYTES + 1) }
        } catch (e: Exception) {
            LoggerController.varsRefused("cannot read the file: $e")
            return
        }
        if (bytes == null) LoggerController.varsRefused("cannot read the file")
        else LoggerController.importVars(context.applicationContext, bytes, displayName(context, uri))
    }

    private fun displayName(context: Context, uri: Uri): String = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: Exception) { null } ?: "file"
}

/**
 * Target of "Open with" and "Share" for .vfrvars files (WhatsApp, Drive, Files).
 * Has no screen: it replaces the stored file and brings up MainActivity, which
 * shows the result. Separate from MainActivity so the main screen never runs
 * inside the other app's task. The type is checked by content, because those
 * apps hand over files with any name and only a generic type.
 */
class ImportActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RunLog.install()     // opening a file can start the app without MainActivity
        val uri = if (intent.action == Intent.ACTION_SEND) IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
        else intent.data
        Toast.makeText(this, "Reading variables…", Toast.LENGTH_SHORT).show()
        thread(name = "var-import") {
            // The read permission for uri lasts as long as this activity, so finish only afterwards.
            VarImport.fromUri(this, uri)
            runOnUiThread {
                startActivity(Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                finish()
            }
        }
    }
}
