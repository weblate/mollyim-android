package org.thoughtcrime.securesms.account

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.signal.storage.database.DatabaseSecret
import org.signal.storage.database.DatabaseSecretSealer
import org.signal.storage.database.DatabaseSecretStore
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

class AccountStorageBrokerTest {
  @get:Rule val folder = TemporaryFolder()
  private val pool = Executors.newCachedThreadPool()
  private val broker = AccountStorageBroker
  private val generation = UUID.randomUUID()

  private class Store : DatabaseSecretStore, DatabaseSecretSealer {
    override var legacyUnencryptedSecret: String? = null
    override var encryptedSecret: String? = null
    override fun seal(secret: ByteArray) = DatabaseSecret.fromBytes(secret).asHex()
    override fun unseal(sealed: String) = DatabaseSecret.fromHex(sealed).asBytes()
    fun binding(openHelpers: AccountStorageBroker.Resources.(DatabaseSecret) -> Unit = {}) =
      AccountStorageBroker.Binding(this, { false }, this, openHelpers)
  }

  @After fun shutdown() {
    pool.shutdownNow()
  }

  @Test fun concurrentAliasesShareOneOpenWhileOtherStoresProgress() {
    val root = folder.newFolder()
    val alias = Files.createSymbolicLink(File(folder.root, "alias").toPath(), root.toPath()).toFile()
    val started = CountDownLatch(1)
    val resume = CountDownLatch(1)
    val first = pool.submit<AccountStorageBroker.Handle> {
      broker.open(root, generation) {
        started.countDown()
        assertTrue(resume.await(10, SECONDS))
        Store().binding()
      }
    }
    assertTrue(started.await(10, SECONDS))
    val second = pool.submit<AccountStorageBroker.Handle> {
      broker.open(alias, generation) { error("duplicate initialization") }
    }
    val other = broker.open(folder.newFolder(), generation) { Store().binding() }
    resume.countDown()
    val handle = first.get(10, SECONDS)
    assertSame(handle, second.get(10, SECONDS))
    assertNotEquals(broker.withSecret(handle) { it.asHex() }, broker.withSecret(other) { it.asHex() })
    assertThrows(IllegalStateException::class.java) { broker.open(root, UUID.randomUUID()) { Store().binding() } }
    broker.drain(handle)
    broker.drain(other)
  }

  @Test fun drainRevokesAdmissionBeforeClosingAndRetiresOldHandles() {
    val root = folder.newFolder()
    val store = Store()
    val closed = CountDownLatch(1)
    val handle = broker.open(root, generation) {
      store.binding { own(Closeable { closed.countDown() }) }
    }
    val started = CountDownLatch(1)
    val finish = CountDownLatch(1)
    val read = pool.submit<String> {
      broker.withSecret(handle) {
        started.countDown()
        assertTrue(finish.await(10, SECONDS))
        it.asHex()
      }
    }
    assertTrue(started.await(10, SECONDS))
    val drain = pool.submit { broker.drain(handle) }
    val deadline = System.nanoTime() + SECONDS.toNanos(5)
    while (runCatching { broker.withSecret(handle) {} }.isSuccess) {
      check(System.nanoTime() < deadline)
      Thread.yield()
    }
    assertFalse(drain.isDone)
    assertEquals(1L, closed.count)
    assertThrows(IllegalStateException::class.java) { broker.open(root, generation) { store.binding() } }
    finish.countDown()
    drain.get(10, SECONDS)
    assertEquals(0L, closed.count)
    val next = broker.open(root, generation) { store.binding() }
    assertNotSame(handle, next)
    assertEquals(read.get(10, SECONDS), broker.withSecret(next) { it.asHex() })
    assertThrows(IllegalStateException::class.java) { broker.withSecret(handle) {} }
    assertThrows(IllegalStateException::class.java) { broker.drain(handle) }
    assertThrows(IllegalStateException::class.java) { broker.withSecret(next) { broker.drain(next) } }
    broker.drain(next)
  }

  @Test fun recursiveOpenUnwindsPartialResourcesInReverseOrderAndAllowsRetry() {
    val root = folder.newFolder()
    val closed = mutableListOf<Int>()
    assertThrows(IllegalStateException::class.java) {
      broker.open(root, generation) {
        Store().binding {
          own(Closeable { closed.add(1) })
          own(Closeable { closed.add(2) })
          broker.open(root, generation) { error("nested open") }
        }
      }
    }
    assertEquals(listOf(2, 1), closed)
    broker.drain(broker.open(root, generation) { Store().binding() })
  }

  @Test fun throwingOperationClearsBorrowedBytesWithoutDamagingTheCache() {
    val root = folder.newFolder()
    val handle = broker.open(root, generation) { Store().binding() }
    val original = broker.withSecret(handle) { it.asHex() }
    lateinit var borrowed: ByteArray
    assertThrows(IllegalArgumentException::class.java) {
      broker.withSecret(handle) {
        borrowed = it.asBytes()
        borrowed.fill(1)
        throw IllegalArgumentException()
      }
    }
    assertTrue(borrowed.all { it == 0.toByte() })
    assertEquals(original, broker.withSecret(handle) { it.asHex() })
    broker.drain(handle)
  }

  @Test fun failedSecretCommitCannotBeMistakenForDurableStateOnReopen() {
    val root = folder.newFolder()
    val store = Store()
    val failing = object : DatabaseSecretStore by store {
      override var encryptedSecret: String?
        get() = store.encryptedSecret
        set(value) {
          store.encryptedSecret = value
          error("commit failed after updating memory")
        }
    }
    assertThrows(IllegalStateException::class.java) {
      broker.open(root, generation) {
        AccountStorageBroker.Binding(failing, { false }, store) { throw AssertionError("helper saw uncommitted key") }
      }
    }
    assertTrue(store.encryptedSecret != null)
    assertThrows(IllegalStateException::class.java) { broker.open(root, generation) { store.binding() } }
  }

  @Test fun helperFailureRemainsPrimaryWhenCleanupAlsoFails() {
    val root = folder.newFolder()
    val failure = assertThrows(IllegalArgumentException::class.java) {
      broker.open(root, generation) {
        Store().binding {
          own(Closeable { error("close failed") })
          throw IllegalArgumentException("open failed")
        }
      }
    }
    assertEquals("open failed", failure.message)
    assertEquals("close failed", failure.suppressed.single().message)
  }

  @Test fun failedCloseQuarantinesOwnerAndKeepsProcessLock() {
    val root = folder.newFolder()
    val handle = broker.open(root, generation) {
      Store().binding { own(Closeable { error("database close failed") }) }
    }
    assertThrows(IllegalStateException::class.java) { broker.drain(handle) }
    assertThrows(IllegalStateException::class.java) { broker.withSecret(handle) {} }
    assertThrows(IllegalStateException::class.java) { broker.open(root, generation) { Store().binding() } }
    assertFalse(canLockInChild(root))
  }

  @Test fun processLockCoversInitializationAndHelperShutdown() {
    val root = folder.newFolder()
    val handle = broker.open(root, generation) {
      assertFalse(canLockInChild(root))
      Store().binding { own(Closeable { assertFalse(canLockInChild(root)) }) }
    }
    broker.drain(handle)
    assertTrue(canLockInChild(root))
  }

  @Test fun competingProcessPreventsInitializationUntilItExits() {
    val root = folder.newFolder()
    val child = probe(root, "hold")
    try {
      val acquired = pool.submit<String> { child.inputStream.bufferedReader().readLine() }
      assertEquals("true", acquired.get(10, SECONDS))
      assertThrows(IllegalStateException::class.java) {
        broker.open(root, generation) { throw AssertionError("opened without exclusion") }
      }
    } finally {
      child.destroyForcibly()
      assertTrue(child.waitFor(10, SECONDS))
    }
    broker.drain(broker.open(root, generation) { Store().binding() })
  }

  private fun probe(root: File, mode: String): Process {
    val classpath = listOf(LockProbe::class.java, Unit::class.java).joinToString(File.pathSeparator) {
      File(it.protectionDomain.codeSource.location.toURI()).path
    }
    return ProcessBuilder(
      File(System.getProperty("java.home"), "bin/java").path, "-cp", classpath,
      LockProbe::class.java.name, File(root, "owner.lock").path, mode
    ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
  }

  private fun canLockInChild(root: File): Boolean {
    val child = probe(root, "check")
    try {
      assertTrue(child.waitFor(10, SECONDS))
      assertEquals(0, child.exitValue())
      return child.inputStream.bufferedReader().readText().trim().toBooleanStrict()
    } finally {
      child.destroyForcibly()
    }
  }
}

private object LockProbe {
  @JvmStatic fun main(args: Array<String>) {
    RandomAccessFile(args[0], "rw").use {
      println(it.channel.tryLock() != null)
      if (args[1] == "hold") System.`in`.read()
    }
  }
}
