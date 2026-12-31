package dev.minis.zipstreamx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MultiPartTest {

    @Test
    fun groupsPartNamedRarOutOfOrder() {
        val urls = listOf(
            "https://h.example/dir/game.part3.rar",
            "https://h.example/dir/game.part1.rar",
            "https://h.example/dir/game.part2.rar",
        )
        assertEquals(
            listOf(
                listOf(
                    "https://h.example/dir/game.part1.rar",
                    "https://h.example/dir/game.part2.rar",
                    "https://h.example/dir/game.part3.rar",
                ),
            ),
            MultiPart.group(urls),
        )
    }

    @Test
    fun groupsNumericZipPartsAndZipTail() {
        assertEquals(
            listOf(
                listOf(
                    "https://h.example/a.z01",
                    "https://h.example/a.z02",
                    "https://h.example/a.zip",
                ),
            ),
            MultiPart.group(
                listOf(
                    "https://h.example/a.zip",
                    "https://h.example/a.z02",
                    "https://h.example/a.z01",
                ),
            ),
        )
        assertEquals(
            listOf(
                listOf(
                    "https://h.example/a.zip.001",
                    "https://h.example/a.zip.002",
                ),
            ),
            MultiPart.group(
                listOf(
                    "https://h.example/a.zip.002",
                    "https://h.example/a.zip.001",
                ),
            ),
        )
    }

    @Test
    fun groupsOldStyleRarVolumes() {
        assertEquals(
            listOf(
                listOf(
                    "https://h.example/a.rar",
                    "https://h.example/a.r00",
                    "https://h.example/a.r01",
                ),
            ),
            MultiPart.group(
                listOf(
                    "https://h.example/a.r01",
                    "https://h.example/a.rar",
                    "https://h.example/a.r00",
                ),
            ),
        )
    }

    @Test
    fun groupsMirrorsOnDifferentHostsByPath() {
        val urls = listOf(
            "https://mirror2.example/files/game.part2.rar",
            "https://mirror1.example/files/game.part1.rar",
        )
        assertEquals(1, MultiPart.group(urls).size)
        assertEquals(2, MultiPart.group(urls).single().size)
    }

    @Test
    fun lonePartAndPlainLinksStaySingletonsInOrder() {
        val urls = listOf(
            "https://h.example/plain.zip",
            "https://h.example/lonely.part1.rar",
            "https://h.example/other.7z",
        )
        assertEquals(urls.map { listOf(it) }, MultiPart.group(urls))
    }

    @Test
    fun queryStringsDoNotBreakGrouping() {
        val urls = listOf(
            "https://h.example/dir/game.part2.rar?dl=1",
            "https://h.example/dir/game.part1.rar?dl=1",
        )
        val groups = MultiPart.group(urls)
        assertEquals(1, groups.size)
        assertEquals(urls.reversed(), groups.single())
    }

    @Test
    fun baseNamesStripPartSuffixes() {
        assertEquals("Game", MultiPart.baseNamePreservingCase("Game.part1.rar"))
        assertEquals("Game", MultiPart.baseNamePreservingCase("Game.z01"))
        assertEquals("Game", MultiPart.baseNamePreservingCase("Game.zip.001"))
        assertEquals("Game", MultiPart.baseNamePreservingCase("Game.r00"))
        assertEquals("Game", MultiPart.baseNamePreservingCase("Game.zip"))
        assertEquals("game", MultiPart.baseName("game.part2.rar"))
    }

    @Test
    fun locateMapsGlobalOffsetsAcrossParts() {
        val sizes = longArrayOf(100, 50, 200)
        assertEquals(0 to 0L, MultiPart.locate(sizes, 0))
        assertEquals(0 to 99L, MultiPart.locate(sizes, 99))
        assertEquals(1 to 0L, MultiPart.locate(sizes, 100))
        assertEquals(1 to 49L, MultiPart.locate(sizes, 149))
        assertEquals(2 to 0L, MultiPart.locate(sizes, 150))
        assertEquals(2 to 199L, MultiPart.locate(sizes, 349))
        assertNull(MultiPart.locate(sizes, 350))
        assertNull(MultiPart.locate(sizes, -1))
    }
}
