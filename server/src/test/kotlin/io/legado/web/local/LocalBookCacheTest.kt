package io.legado.web.local

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LocalBookCacheTest {
    private class Parser : AutoCloseable {
        val closes = AtomicInteger()

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private class Fixture : AutoCloseable {
        private val directory = Files.createTempDirectory("local-book-cache-").toFile()
        private val files = mutableListOf<File>()
        private val executor = Executors.newFixedThreadPool(2)

        fun file(): File = File.createTempFile("book-", ".fixture", directory).also { files.add(it) }

        fun <T> submit(block: () -> T) = executor.submit(Callable(block))

        override fun close() {
            executor.shutdownNow()
            try {
                assertTrue(executor.awaitTermination(5, SECONDS))
            } finally {
                files.forEach(LocalBookCache::evict)
                directory.deleteRecursively()
            }
        }
    }

    private fun CountDownLatch.awaitPhase() = assertTrue(await(5, SECONDS), "Timed out waiting for the test phase")

    @Test
    fun blockedColdOpenDoesNotBlockWarmReadOrEviction() = Fixture().use { fixture ->
        val cold = fixture.file()
        val warm = fixture.file()
        val warmParser = LocalBookCache.read(warm, { Parser() }) { it }
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pending = fixture.submit {
            LocalBookCache.read(cold, {
                opening.countDown()
                release.await()
                Parser()
            }) { it }
        }
        try {
            opening.awaitPhase()
            fixture.submit {
                assertSame(warmParser, LocalBookCache.read<Parser, Parser>(warm, { error("Expected cache hit") }) { it })
                LocalBookCache.evict(warm)
            }.get(5, SECONDS)
            assertEquals(1, warmParser.closes.get())
            assertFalse(pending.isDone)
        } finally {
            release.countDown()
        }
        assertEquals(0, pending.get(5, SECONDS).closes.get())
    }

    @Test
    fun concurrentSamePathReadsShareOneOpenAndSerializeParserUse() = Fixture().use { fixture ->
        val file = fixture.file()
        val opens = AtomicInteger()
        val opening = CountDownLatch(1)
        val releaseOpen = CountDownLatch(1)
        val reading = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val secondRead = CountDownLatch(1)
        val reads = AtomicInteger()
        val open: (File) -> Parser = {
            opens.incrementAndGet()
            opening.countDown()
            releaseOpen.await()
            Parser()
        }
        val read: (Parser) -> Parser = {
            if (reads.incrementAndGet() == 1) {
                reading.countDown()
                releaseRead.await()
            } else secondRead.countDown()
            it
        }
        val first = fixture.submit { LocalBookCache.read(file, open, read) }
        try {
            opening.awaitPhase()
            val second = fixture.submit {
                secondStarted.countDown()
                LocalBookCache.read(file, open, read)
            }
            secondStarted.awaitPhase()
            releaseOpen.countDown()
            reading.awaitPhase()
            assertFalse(secondRead.await(200, MILLISECONDS))
            releaseRead.countDown()
            assertSame(first.get(5, SECONDS), second.get(5, SECONDS))
            assertEquals(1, opens.get())
        } finally {
            releaseOpen.countDown()
            releaseRead.countDown()
        }
    }

    @Test
    fun replacementDuringOpenDiscardsOldResultAndReopens() = Fixture().use { fixture ->
        val file = fixture.file()
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        val opens = AtomicInteger()
        val stale = Parser()
        val fresh = Parser()
        val pending = fixture.submit {
            LocalBookCache.read(file, {
                if (opens.incrementAndGet() == 1) {
                    opening.countDown()
                    release.await()
                    stale
                } else fresh
            }) { it }
        }
        try {
            opening.awaitPhase()
            val oldModified = file.lastModified()
            file.writeText("replacement")
            assertTrue(file.setLastModified(oldModified + 5_000))
        } finally {
            release.countDown()
        }
        assertSame(fresh, pending.get(5, SECONDS))
        assertEquals(2, opens.get())
        assertEquals(1, stale.closes.get())
        assertEquals(0, fresh.closes.get())
    }

    @Test
    fun explicitEvictionInvalidatesAnInFlightOpenAtTheSameFileVersion() =
        assertNewGenerationWins { _, file -> LocalBookCache.evict(file) }

    @Test
    fun replacingThePathAllowsANewOpenBeforeTheOldOneFinishes() = assertNewGenerationWins { fixture, file ->
        val replacement = fixture.file()
        val current = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        val incoming = Files.readAttributes(replacement.toPath(), BasicFileAttributes::class.java)
        val modified = if (current.fileKey() != null && incoming.fileKey() != null) current.lastModifiedTime()
        else FileTime.fromMillis(current.lastModifiedTime().toMillis() + 5_000)
        Files.setLastModifiedTime(replacement.toPath(), modified)
        Files.move(replacement.toPath(), file.toPath(), REPLACE_EXISTING)
    }

    private fun assertNewGenerationWins(invalidate: (Fixture, File) -> Unit) = Fixture().use { fixture ->
        val file = fixture.file()
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stale = Parser()
        val fresh = Parser()
        val pending = fixture.submit {
            LocalBookCache.read(file, {
                opening.countDown()
                release.await()
                stale
            }) { it }
        }
        try {
            opening.awaitPhase()
            val replacement = fixture.submit {
                invalidate(fixture, file)
                LocalBookCache.read(file, { fresh }) { it }
            }
            assertSame(fresh, replacement.get(5, SECONDS))
            assertFalse(pending.isDone)
        } finally {
            release.countDown()
        }
        assertSame(fresh, pending.get(5, SECONDS))
        assertEquals(1, stale.closes.get())
        assertEquals(0, fresh.closes.get())
        LocalBookCache.evict(file)
        assertEquals(1, fresh.closes.get())
    }

    @Test
    fun failedOpenAllowsLaterReadToRetry() = Fixture().use { fixture ->
        val file = fixture.file()
        assertFailsWith<IllegalArgumentException> {
            LocalBookCache.read<Parser, Parser>(file, { throw IllegalArgumentException("fixture parse failure") }) { it }
        }
        val parser = Parser()
        assertSame(parser, LocalBookCache.read(file, { parser }) { it })
    }
}
