package dev.aah.lab

import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts

/** Request an immediately openable local selection, without persisting the returned grant. */
internal class PickStudioLocalPreview : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}
