package io.github.km20197.limpadroid.domain.fs

import android.content.ContentResolver
import android.content.ContentUris
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Exclusão definitiva de arquivos e diretórios, com remoção do índice MediaStore correspondente.
 * Links simbólicos são removidos como links, sem seguir o destino.
 */
class PermanentDeleter(
  private val mediaStoreDeleteGateway: MediaStoreDeleteGateway = MediaStoreDeleteGateway.NoOp,
  private val contentResolver: ContentResolver? = null,
) {

  /** Remove [path] (arquivo, link ou diretório). Retorna os arquivos removidos. */
  suspend fun deletePathPermanently(path: Path): List<Path> {
    val removed = mutableListOf<Path>()
    withContext(Dispatchers.IO) {
      if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        Files.walkFileTree(
          path,
          object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
              Files.deleteIfExists(file)
              removed.add(file)
              return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
              if (exc != null) throw exc
              Files.deleteIfExists(dir)
              return FileVisitResult.CONTINUE
            }
          },
        )
      } else {
        Files.deleteIfExists(path)
        removed.add(path)
      }
    }
    for (file in removed) {
      deleteSinglePathViaMediaStore(file)
    }
    return removed
  }

  private suspend fun deleteSinglePathViaMediaStore(targetPath: Path): Boolean {
    val resolver = contentResolver
    if (resolver != null) {
      return deletePermanentViaMediaStore(resolver, targetPath)
    }
    return mediaStoreDeleteGateway.findAssociatedUri(targetPath) != null &&
      mediaStoreDeleteGateway.deleteByAssociatedUri(targetPath)
  }

  /**
   * Remove permanentemente o registro MediaStore de [filePath] via ContentResolver.
   * Caminhos vazios, relativos, com `..` ou links simbólicos são rejeitados antes do acesso.
   */
  @Suppress("DEPRECATION")
  suspend fun deletePermanentViaMediaStore(
    resolver: ContentResolver,
    filePath: Path,
  ): Boolean = withContext(Dispatchers.IO) {
    if (!isSafeAbsoluteMediaPath(filePath)) return@withContext false
    val candidates = buildCandidatePathStrings(filePath)
    if (candidates.isEmpty()) return@withContext false

    val filesCollection = MediaStore.Files.getContentUri("external")
    val projection = arrayOf(
      MediaStore.MediaColumns._ID,
      MediaStore.Files.FileColumns.MEDIA_TYPE,
      MediaStore.MediaColumns.DATA,
    )
    val placeholders = candidates.joinToString(",") { "?" }
    val queryArgs = Bundle().apply {
      putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
      putString(
        ContentResolver.QUERY_ARG_SQL_SELECTION,
        "${MediaStore.MediaColumns.DATA} IN ($placeholders)",
      )
      putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, candidates.toTypedArray())
    }

    val cursor = runCatching {
      resolver.query(filesCollection, projection, queryArgs, null)
    }.getOrNull() ?: return@withContext false

    val matchedUris = mutableListOf<Pair<Uri, Uri>>()
    val seenIds = HashSet<Long>()
    cursor.use { c ->
      val idCol = c.getColumnIndex(MediaStore.MediaColumns._ID)
      val mediaTypeCol = c.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE)
      val dataCol = c.getColumnIndex(MediaStore.MediaColumns.DATA)
      if (idCol < 0 || dataCol < 0) return@use

      while (c.moveToNext()) {
        currentCoroutineContext().ensureActive()
        val rowPath = c.getString(dataCol)?.takeIf { it.isNotBlank() } ?: continue
        if (rowPath !in candidates) continue

        val id = c.getLong(idCol)
        if (!seenIds.add(id)) continue

        val mediaType = if (mediaTypeCol >= 0) {
          c.getInt(mediaTypeCol)
        } else {
          MediaStore.Files.FileColumns.MEDIA_TYPE_NONE
        }
        val typedCollection = when (mediaType) {
          MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
          MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
          MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
          else -> filesCollection
        }
        matchedUris.add(
          ContentUris.withAppendedId(typedCollection, id) to
            ContentUris.withAppendedId(filesCollection, id),
        )
      }
    }

    if (matchedUris.isEmpty()) return@withContext false

    val deleteExtras = Bundle().apply {
      putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
    }
    var anyDeleted = false
    for ((primaryUri, filesUri) in matchedUris) {
      currentCoroutineContext().ensureActive()
      val deletedPrimary = tryDeleteMediaUri(resolver, primaryUri, deleteExtras)
      val deleted = if (deletedPrimary > 0) {
        true
      } else if (primaryUri != filesUri) {
        tryDeleteMediaUri(resolver, filesUri, deleteExtras) > 0
      } else {
        false
      }
      if (deleted) {
        anyDeleted = true
      }
    }
    anyDeleted
  }

  @Suppress("DEPRECATION")
  private fun tryDeleteMediaUri(resolver: ContentResolver, uri: Uri, extras: Bundle): Int {
    val withExtras = try {
      resolver.delete(uri, extras)
    } catch (ce: CancellationException) {
      throw ce
    } catch (_: Throwable) {
      0
    }
    if (withExtras > 0) return withExtras

    return try {
      resolver.delete(uri, null, null)
    } catch (ce: CancellationException) {
      throw ce
    } catch (_: Throwable) {
      0
    }
  }

  private fun buildCandidatePathStrings(filePath: Path): Set<String> {
    val result = linkedSetOf<String>()
    val normalized = filePath.toAbsolutePath().normalize().toString()
    if (normalized.isNotBlank()) {
      result.add(normalized)
    }
    runCatching { filePath.toRealPath(LinkOption.NOFOLLOW_LINKS).toString() }
      .getOrNull()
      ?.takeIf { it.isNotBlank() }
      ?.let { result.add(it) }
    return result
  }
}
