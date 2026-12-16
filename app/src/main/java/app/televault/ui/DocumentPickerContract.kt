package app.televault.ui

import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Any-file document picker.
 *
 * OpenMultipleDocuments always puts the input array into
 * EXTRA_MIME_TYPES — even an empty one — and HyperOS DocumentsUI
 * rejects "star/star" there with IllegalArgumentException (0.4.2 phone
 * test) and may treat an empty array as "nothing matches". The
 * plain any-file form is type "star/star" with NO EXTRA_MIME_TYPES
 * extra at all, so strip it here.
 */
class OpenAnyDocuments : ActivityResultContracts.OpenMultipleDocuments() {
    override fun createIntent(
        context: Context,
        input: Array<String>,
    ): Intent = super.createIntent(context, input).apply {
        removeExtra(Intent.EXTRA_MIME_TYPES)
        type = "*/*"
    }
}
