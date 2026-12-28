package com.riccardopinato.inviaalpc.transfer

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.BaseColumns
import android.provider.MediaStore
import java.io.OutputStream

class ReceivedFileStore(
    private val context: Context
) {

    internal enum class PublicationState { NOT_ATTEMPTED, ATTEMPTED, CONFIRMED_ZERO, PUBLISHED, ABORTED }

    data class Destination(
        val uri: Uri,
        val displayName: String,
        val output: OutputStream
    ) {
        // One destination is owned by one transfer request.
        internal var publicationState = PublicationState.NOT_ATTEMPTED
    }

    fun create(requestedName: String, mimeType: String?): Destination {
        val resolver = context.contentResolver
        val safeName = FileNameUtils.sanitize(requestedName)

        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType ?: "application/octet-stream")
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                TransferStoragePaths.CURRENT_RELATIVE_PATH
            )
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val uri = resolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            values
        ) ?: error("Impossibile creare il file ricevuto.")

        val output = resolver.openOutputStream(uri, "w") ?: run {
            resolver.delete(uri, null, null)
            error("Impossibile aprire il file ricevuto.")
        }

        return Destination(
            uri = uri,
            displayName = safeName,
            output = output
        )
    }

    fun complete(destination: Destination) {
        complete(destination) { uri ->
            context.contentResolver.update(
                uri,
                ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                },
                null,
                null
            )
        }
    }

    internal fun complete(destination: Destination, publishRow: (Uri) -> Int) {
        synchronized(destination) {
            check(destination.publicationState == PublicationState.NOT_ATTEMPTED) {
                "Pubblicazione già tentata"
            }
            // The provider may commit before a Binder exception reaches the caller.
            destination.publicationState = PublicationState.ATTEMPTED
        }
        val updated = publishRow(destination.uri)
        synchronized(destination) {
            when (updated) {
                0 -> destination.publicationState = PublicationState.CONFIRMED_ZERO
                1 -> destination.publicationState = PublicationState.PUBLISHED
                else -> Unit
            }
        }
        check(updated == 1) { "Impossibile pubblicare il file ricevuto." }
    }

    fun abort(destination: Destination) {
        val mayDelete = synchronized(destination) {
            when (destination.publicationState) {
                PublicationState.NOT_ATTEMPTED, PublicationState.CONFIRMED_ZERO -> {
                    destination.publicationState = PublicationState.ABORTED
                    true
                }
                else -> false
            }
        }
        runCatching { destination.output.close() }
        // A provider exception or unexpected row count is ambiguous. Retain
        // the document even if the provider has not committed publication yet.
        if (mayDelete) runCatching { deleteOwnedPending(destination.uri) }
    }

    @Suppress("DEPRECATION") // setIncludePending also works on minSdk 29.
    private fun deleteOwnedPending(uri: Uri) {
        val resolver = context.contentResolver
        val id = ContentUris.parseId(uri)
        val pendingUri = MediaStore.setIncludePending(uri)
        val idColumn = BaseColumns._ID
        val pendingColumn = MediaStore.MediaColumns.IS_PENDING
        val ownerColumn = MediaStore.MediaColumns.OWNER_PACKAGE_NAME
        val ownedPending = resolver.query(
            pendingUri,
            arrayOf(idColumn, pendingColumn, ownerColumn),
            null,
            null,
            null
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use false
            val rowId = cursor.getColumnIndexOrThrow(idColumn)
            val pending = cursor.getColumnIndexOrThrow(pendingColumn)
            val owner = cursor.getColumnIndexOrThrow(ownerColumn)
            !cursor.isNull(rowId) && cursor.getLong(rowId) == id &&
                !cursor.isNull(pending) && cursor.getInt(pending) == 1 &&
                !cursor.isNull(owner) && cursor.getString(owner) == context.packageName &&
                !cursor.moveToNext()
        } ?: false
        if (!ownedPending) return

        // The local state proves no outstanding update. Repeat predicates as
        // defense in depth; provider query/delete is not an atomic publication fence.
        resolver.delete(
            pendingUri,
            "$idColumn = ? AND $pendingColumn = ? AND $ownerColumn = ?",
            arrayOf(id.toString(), "1", context.packageName)
        )
    }
}
