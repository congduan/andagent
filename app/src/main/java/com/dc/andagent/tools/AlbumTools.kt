package com.dc.andagent.tools

import android.content.Context
import android.provider.MediaStore
import kotlinx.serialization.json.JsonObject

/**
 * Screenshot detection + oldest-photo stats for cleanup workflows.
 */
class AlbumStatsTool(private val context: Context) : Tool {
    override val name = "album_stats"
    override val description = "Quick photo stats: screenshots count/size, photos per year, blurred candidates skipped."
    override val parameters = schemaOf()

    override suspend fun execute(args: JsonObject): String {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.RELATIVE_PATH,
        )
        var shotCount = 0L; var shotBytes = 0L
        val perYear = mutableMapOf<Int, Pair<Int, Long>>() // year -> (count, bytes)
        context.contentResolver.query(collection, projection, null, null, null)?.use { c ->
            val iSize = c.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val iDate = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
            val iPath = c.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
            while (c.moveToNext()) {
                val size = c.getLong(iSize)
                val path = c.getString(iPath) ?: ""
                val date = c.getLong(iDate) ?: 0L
                if (path.contains("Screenshot", ignoreCase = true)) { shotCount++; shotBytes += size }
                if (date > 0) {
                    val year = java.util.Calendar.getInstance().apply { timeInMillis = date }.get(java.util.Calendar.YEAR)
                    val cur = perYear[year] ?: (0 to 0L)
                    perYear[year] = (cur.first + 1) to (cur.second + size)
                }
            }
        } ?: return "ERROR: cannot access MediaStore (permission denied?)"
        val sb = StringBuilder()
        sb.append("screenshots: $shotCount photos, ${"%.2f".format(shotBytes / 1e9)}GB\n")
        sb.append("by year:\n")
        perYear.toSortedMap().forEach { (y, v) -> sb.append("  $y: ${v.first} photos, ${"%.2f".format(v.second / 1e9)}GB\n") }
        return sb.toString()
    }
}
