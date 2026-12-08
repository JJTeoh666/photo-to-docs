package com.jjteo.phototodocs.ui

import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions

/**
 * Google Play services document scanner: runs on the phone, detects page edges, corrects perspective and offers
 * shadow/stain clean-up. Several pages can be scanned in one go, each imported as a separate photo.
 */
internal object PageScanner {
    const val PAGE_LIMIT = 20
    val options: GmsDocumentScannerOptions = GmsDocumentScannerOptions.Builder()
        .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
        .setGalleryImportAllowed(true)
        .setPageLimit(PAGE_LIMIT)
        .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
        .build()
}
