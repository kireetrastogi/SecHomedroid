package dev.homedroid

import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Creates a symbolic link, or returns null where the OS refuses (Windows without admin rights
 * or Developer Mode), so tests can skip just the symlink checks there instead of failing.
 */
fun symlinkOrNull(link: Path, target: Path): Path? = try {
    Files.createSymbolicLink(link, target)
} catch (_: FileSystemException) {
    null
} catch (_: UnsupportedOperationException) {
    null
}
