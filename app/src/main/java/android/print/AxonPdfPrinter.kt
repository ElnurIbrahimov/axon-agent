package android.print

import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor

/**
 * Runs a [PrintDocumentAdapter] (a WebView's) straight into a file, with no print dialog. The SDK
 * hides the callbacks' constructors (they are public in the platform, package-private in the
 * stubs), so this lives in `android.print` to subclass them. [onDone] gets null on success, else
 * the reason; it is called once, on the adapter's thread (the main thread for a WebView).
 */
object AxonPdfPrinter {
    fun print(
        adapter: PrintDocumentAdapter,
        attributes: PrintAttributes,
        output: ParcelFileDescriptor,
        signal: CancellationSignal,
        onDone: (String?) -> Unit,
    ) {
        adapter.onStart()
        val finish: (String?) -> Unit = { error ->
            adapter.onFinish()
            onDone(error)
        }
        adapter.onLayout(null, attributes, signal, object : PrintDocumentAdapter.LayoutResultCallback() {
            override fun onLayoutFinished(info: PrintDocumentInfo, changed: Boolean) {
                adapter.onWrite(arrayOf(PageRange.ALL_PAGES), output, signal, object : PrintDocumentAdapter.WriteResultCallback() {
                    override fun onWriteFinished(pages: Array<out PageRange>) = finish(null)
                    override fun onWriteFailed(error: CharSequence?) = finish("write failed: ${error ?: "unknown"}")
                    override fun onWriteCancelled() = finish("write cancelled")
                })
            }

            override fun onLayoutFailed(error: CharSequence?) = finish("layout failed: ${error ?: "unknown"}")
            override fun onLayoutCancelled() = finish("layout cancelled")
        }, Bundle())
    }
}
