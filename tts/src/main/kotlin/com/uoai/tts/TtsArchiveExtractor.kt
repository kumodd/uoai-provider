package com.uoai.tts

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * Extracts verified `.tar.bz2` TTS model archives safely into [destDir] with canonical Zip-Slip guards.
 * Returns the model root folder containing the `.onnx` / `tokens.txt` files.
 */
object TtsArchiveExtractor {
    fun extractTarBz2(archiveFile: File, destDir: File): File {
        if (destDir.exists()) destDir.deleteRecursively()
        destDir.mkdirs()
        val canonicalRoot = destDir.canonicalFile

        BufferedInputStream(FileInputStream(archiveFile), 64 * 1024).use { rawIn ->
            BZip2CompressorInputStream(rawIn).use { bzIn ->
                TarArchiveInputStream(bzIn).use { tarIn ->
                    val buf = ByteArray(64 * 1024)
                    var entry = tarIn.nextTarEntry
                    while (entry != null) {
                        val outFile = File(canonicalRoot, entry.name)
                        val canonicalOut = outFile.canonicalFile
                        val rootPrefix = canonicalRoot.path + File.separator
                        if (canonicalOut.path != canonicalRoot.path && !canonicalOut.path.startsWith(rootPrefix)) {
                            throw IOException("Blocked unsafe archive entry path: ${entry.name}")
                        }
                        if (entry.isDirectory) {
                            canonicalOut.mkdirs()
                        } else if (!entry.isSymbolicLink && !entry.isLink) {
                            canonicalOut.parentFile?.mkdirs()
                            FileOutputStream(canonicalOut).use { out ->
                                while (true) {
                                    val n = tarIn.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                        entry = tarIn.nextTarEntry
                    }
                }
            }
        }

        // Most sherpa-onnx archives wrap files in a single top-level directory; unwrap cleanly if present.
        val children = destDir.listFiles().orEmpty().filter { it.name != "__MACOSX" }
        if (children.size == 1 && children[0].isDirectory) {
            return children[0]
        }
        return destDir
    }
}
