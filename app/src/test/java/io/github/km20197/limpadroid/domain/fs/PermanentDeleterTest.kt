package io.github.km20197.limpadroid.domain.fs

import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PermanentDeleterTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val deleter = PermanentDeleter()

  @Test
  fun `removes directory tree and reports every removed file`() = runBlocking {
    val root = tmp.newFolder("Download", "LimpaDroid", ".lixeira").toPath()
    val item = Files.createDirectories(root.resolve("20261117").resolve("id-1"))
    Files.writeString(item.resolve("payload"), "1234")
    Files.writeString(root.resolve(".nomedia"), "")

    val removed = deleter.deletePathPermanently(root)

    assertEquals(2, removed.size)
    assertFalse(Files.exists(root, LinkOption.NOFOLLOW_LINKS))
  }

  @Test
  fun `removes single regular file`() = runBlocking {
    val file = Files.writeString(tmp.newFolder("Download").toPath().resolve("foto.jpg"), "dados")

    val removed = deleter.deletePathPermanently(file)

    assertEquals(listOf(file), removed)
    assertFalse(Files.exists(file, LinkOption.NOFOLLOW_LINKS))
  }

  @Test
  fun `removes symbolic link without deleting its target`() = runBlocking {
    val dir = tmp.newFolder("Download").toPath()
    val target = Files.writeString(tmp.root.toPath().resolve("externo.txt"), "preservado")
    val link = Files.createSymbolicLink(dir.resolve("atalho"), target)

    val removed = deleter.deletePathPermanently(link)

    assertEquals(listOf(link), removed)
    assertFalse(Files.exists(link, LinkOption.NOFOLLOW_LINKS))
    assertTrue(Files.exists(target))
    assertEquals("preservado", Files.readString(target))
  }

  @Test
  fun `symbolic link inside removed directory does not delete target outside it`() = runBlocking {
    val dir = tmp.newFolder("Download", "pasta").toPath()
    val target = Files.writeString(tmp.root.toPath().resolve("fora.txt"), "intacto")
    Files.createSymbolicLink(dir.resolve("link"), target)

    deleter.deletePathPermanently(dir)

    assertFalse(Files.exists(dir, LinkOption.NOFOLLOW_LINKS))
    assertTrue(Files.exists(target))
    assertEquals("intacto", Files.readString(target))
  }
}
