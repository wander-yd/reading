package com.chmouel.liseur.data.koreader

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException

/** Makes [content] the import file of [file], or deletes that file when [content] is null. */
internal fun writeKoreaderImport(context: Context, file: KoreaderFile, content: ByteArray?) {
    val resolver = context.contentResolver
    val present = file.import?.uri?.let(Uri::parse)
    if (content == null) {
        if (present != null && !DocumentsContract.deleteDocument(resolver, present)) {
            throw IOException("Could not delete ${file.importName}")
        }
        return
    }
    val target = present
        ?: DocumentsContract.createDocument(resolver, Uri.parse(file.folder), "application/octet-stream", file.importName)
        ?: throw IOException("Could not create ${file.importName}")
    val output = resolver.openOutputStream(target, "wt") ?: throw IOException("Could not open ${file.importName}")
    output.use { it.write(content) }
}
