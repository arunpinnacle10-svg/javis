package expo.modules.jarviscore

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * Shared atomic asset-copy helper so interrupted native/AI extractions never leave corrupt files.
 */
object JarvisAssetUtils {
  fun copyStreamAtomically(
    input: InputStream,
    dest: File,
    minBytes: Long = 1L,
    onBytesCopied: ((Long) -> Unit)? = null
  ): Boolean {
    dest.parentFile?.let { if (!it.exists()) it.mkdirs() }
    val tmp = File(dest.parentFile, "${dest.name}.tmp")
    return try {
      if (tmp.exists()) tmp.delete()
      var copied = 0L
      FileOutputStream(tmp, false).use { output ->
        val buf = ByteArray(256 * 1024)
        while (true) {
          val n = input.read(buf)
          if (n <= 0) break
          output.write(buf, 0, n)
          copied += n
          onBytesCopied?.invoke(copied)
        }
        output.flush()
      }
      if (tmp.length() < minBytes) {
        tmp.delete()
        return false
      }
      if (dest.exists()) dest.delete()
      if (!tmp.renameTo(dest)) {
        tmp.delete()
        return false
      }
      true
    } catch (e: Throwable) {
      try {
        tmp.delete()
      } catch (_: Throwable) {
      }
      throw e
    }
  }

  fun ensureAssetGroup(
    context: Context,
    assetFolder: String,
    destFolder: String,
    files: List<String>,
    markerName: String = ".ready_v2"
  ): File {
    val dir = File(context.filesDir, destFolder)
    if (!dir.exists()) dir.mkdirs()

    val marker = File(dir, markerName)
    val needsRebuild = !marker.exists() || files.any { name ->
      val f = File(dir, name)
      !f.exists() || f.length() == 0L
    }

    if (!needsRebuild) return dir

    if (marker.exists()) marker.delete()
    for (name in files) {
      val dest = File(dir, name)
      val assetPath = if (assetFolder.isEmpty()) name else "$assetFolder/$name"
      val expectedLen = try {
        context.assets.openFd(assetPath).use { it.length }
      } catch (_: Throwable) {
        -1L
      }
      if (!marker.exists() || !dest.exists() || dest.length() == 0L || (expectedLen > 0L && dest.length() != expectedLen)) {
        val ok = context.assets.open(assetPath).use { input ->
          copyStreamAtomically(input, dest, minBytes = 1L)
        }
        if (!ok) {
          throw IllegalStateException("Failed to extract asset: $assetPath")
        }
      }
    }
    marker.writeText("ok", Charsets.UTF_8)
    return dir
  }
}
