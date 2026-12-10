/*
 * Copyright 2026 MobileByteLabs · Apache 2.0
 */

package com.mobilebytelabs.kmptoolkit.pdfgenerator

import android.content.Context
import androidx.core.content.FileProvider
import java.io.File

/**
 * The library's own FileProvider, declared in its manifest under `${applicationId}.cmp-pdf.fileprovider`: it shares
 * the PDFs [PdfOutput.Share] and [PdfOutput.Uri] write to `cache/cmp-pdf/`, so a consumer app declares nothing.
 *
 * Created at app start, it also keeps the application [Context] — the one a [PdfGenerator] falls back to when no
 * [PdfGenerator.setContext] call was made (`PdfManagerImpl()`, `pdfModule`).
 */
public class PdfFileProvider : FileProvider() {
    override fun onCreate(): Boolean {
        context?.applicationContext?.let { appContext = it }
        return super.onCreate()
    }

    internal companion object {
        /** The application Context, once the provider has started. */
        @Volatile
        var appContext: Context? = null

        /** Where shared PDFs are written: the folder [PdfFileProvider] shares. */
        fun outputDir(context: Context): File = File(context.cacheDir, "cmp-pdf").apply { mkdirs() }

        /** The provider's authority for [context]'s app. */
        fun authority(context: Context): String = "${context.packageName}.cmp-pdf.fileprovider"
    }
}
