package com.cryonum.captusbprint

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Read a bounded producer-owned JSON file. Reject deep or trailing data before publication.
 * Reading the base file directly also avoids AtomicFile.openRead restoring a writer's backup. */
internal object SupportReportJson {
    private val privateFields = setOf("documentname", "documenttitle", "filename", "file", "uri",
        "sourceuri", "contenturi", "path", "filepath", "devicepath", "devicekey", "serial",
        "serialnumber", "serialno", "deviceid", "androidid", "url", "downloadid", "sha256", "sourcesha256",
        "compressedsha256", "sourcedigest", "documenthash", "payload", "raster", "exceptionmessage",
        "sourcefile", "sourcepath", "documentpath", "documenturi", "sheetnames", "account", "email",
        "documentdata", "sourcename", "displayname", "sheetname", "documentbytes", "deviceaddress",
        "devicename", "username", "intent", "jobname", "printjoblabel", "stacktrace", "threadname")
    private val sensitiveText = Regex("""(?i)(?:://|/(?:sdcard|storage|mnt|data|dev/bus/usb)/|@)""")

    fun read(file: File, maxBytes: Int): JSONObject {
        val length = file.length()
        check(length in 1..maxBytes.toLong())
        val bytes = ByteArray(length.toInt())
        file.inputStream().use { input ->
            var offset = 0
            while (offset < bytes.size) {
                val n = input.read(bytes, offset, bytes.size - offset)
                check(n > 0)
                offset += n
            }
            check(input.read() == -1)
        }
        return JsonReader(bytes.inputStream().reader(Charsets.UTF_8)).use { reader ->
            var nodes = 0
            fun value(depth: Int): Any {
                check(depth <= 32 && ++nodes <= 65_536)
                return when (reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> {
                        val item = JSONObject()
                        reader.beginObject()
                        while (reader.hasNext()) {
                            val key = reader.nextName()
                            val data = value(depth + 1)
                            if (key.lowercase().replace("_", "") !in privateFields &&
                                !sensitiveText.containsMatchIn(key)) {
                                check(!item.has(key))
                                item.put(key, data)
                            }
                        }
                        reader.endObject()
                        item
                    }
                    JsonToken.BEGIN_ARRAY -> {
                        val items = JSONArray()
                        reader.beginArray()
                        while (reader.hasNext()) items.put(value(depth + 1))
                        reader.endArray()
                        items
                    }
                    JsonToken.BOOLEAN -> reader.nextBoolean()
                    JsonToken.NUMBER -> reader.nextString().let { it.toLongOrNull() ?: it.toDouble().also { n -> check(n.isFinite()) } }
                    JsonToken.STRING -> reader.nextString().let { if (sensitiveText.containsMatchIn(it)) "[REDACTED]" else it }
                    JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
                    else -> error("INVALID_REPORT")
                }
            }
            val item = value(0) as JSONObject
            check(reader.peek() == JsonToken.END_DOCUMENT)
            item
        }
    }
}
