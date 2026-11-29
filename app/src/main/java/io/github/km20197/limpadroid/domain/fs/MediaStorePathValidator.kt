package io.github.km20197.limpadroid.domain.fs

import java.nio.file.Files
import java.nio.file.Path

/**
 * Rejeita caminhos que não devem ser consultados ou removidos via MediaStore:
 * vazios, relativos, com segmento `..` ou que sejam link simbólico.
 */
internal fun isSafeAbsoluteMediaPath(path: Path): Boolean {
  if (path.toString().isBlank()) return false
  if (!path.isAbsolute) return false
  if (path.any { it.toString() == ".." }) return false
  if (Files.isSymbolicLink(path)) return false
  return true
}
