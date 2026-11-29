package com.commcrete.stardust.util

import com.commcrete.stardust.room.new_db.message.FileTransferCancellation
import com.commcrete.stardust.util.FileSender.OnFileStatusChange

/**
 * The listener [DataManager] gives each [FileSender]: hands every event to the [caller] that started
 * the send, then to the app-wide [observer], and tells [onSettled] once the send is over.
 */
internal class FileSendForwarder(
    private val caller: OnFileStatusChange,
    /** Read on every event: the app's callbacks can be replaced mid-send. */
    private val observer: () -> OnFileStatusChange?,
    private val onSettled: (sendId: String) -> Unit,
) : OnFileStatusChange {

    override fun finishSending(data: FileUtils.FileTransferData.Send) {
        caller.finishSending(data)
        observer()?.finishSending(data)
        onSettled(data.id)
    }

    override fun startSending(data: FileUtils.FileTransferData.Send) {
        caller.startSending(data)
        observer()?.startSending(data)
    }

    override fun stopSending(data: FileUtils.FileTransferData.Send) {
        caller.stopSending(data)
        observer()?.stopSending(data)
        onSettled(data.id)
    }

    override fun messageSaved(data: FileUtils.FileTransferData.Send) {
        caller.messageSaved(data)
        observer()?.messageSaved(data)
    }

    override fun updateStep(data: FileUtils.FileTransferData.Send, percentage: Int) {
        caller.updateStep(data, percentage)
        observer()?.updateStep(data, percentage)
    }

    override fun failedSending(
        data: FileUtils.FileTransferData.Send,
        failure: FileReceiver.FileFailure,
    ) {
        caller.failedSending(data, failure)
        observer()?.failedSending(data, failure)
        onSettled(data.id)
    }

    override fun cancelledSending(
        data: FileUtils.FileTransferData.Send,
        cancellation: FileTransferCancellation,
    ) {
        caller.cancelledSending(data, cancellation)
        observer()?.cancelledSending(data, cancellation)
        onSettled(data.id)
    }
}
