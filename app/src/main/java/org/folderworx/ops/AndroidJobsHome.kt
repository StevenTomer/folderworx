package org.folderworx.ops

import android.content.Context
import android.media.MediaScannerConnection

class AndroidJobsHome(private val context: Context) : JobsHome {
    override fun stayOn() = TransferService.start(context)
    override fun changed(paths: List<String>) = MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null)
}
