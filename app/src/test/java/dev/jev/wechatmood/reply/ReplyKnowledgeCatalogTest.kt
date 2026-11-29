package dev.jev.wechatmood.reply

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ReplyKnowledgeCatalogTest {
    @Test fun `all role references exist in the bundled original knowledge`() {
        val assets = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }
        // 上限跟着公共知识条数走：公共部分 + 最多 3 条专属，以后加公共文件不用改这里。
        // UNSPECIFIED 只有公共部分，正好当基准。
        val maxPaths = ReplyKnowledgeCatalog.paths(ReplyRelationship.UNSPECIFIED).size + 3
        ReplyRelationship.entries.forEach { role ->
            val paths = ReplyKnowledgeCatalog.paths(role)
            assertTrue("unexpected path count ${paths.size} for $role", paths.size in 3..maxPaths)
            assertEquals(paths.distinct(), paths)
            paths.forEach { path -> assertTrue("Missing $path for $role", File(assets, path).readText().isNotBlank()) }
        }
    }

    @Test fun `family and friend roles receive fitting guidance without dating references`() {
        listOf(ReplyRelationship.ELDER, ReplyRelationship.YOUNGER_SIBLING, ReplyRelationship.FAMILY).forEach { role ->
            val paths = ReplyKnowledgeCatalog.paths(role)
            assertTrue(paths.any { it.contains("家庭") })
            assertFalse(paths.any { it.contains("吸引约会") })
            assertTrue(role.guidance.contains("不"))
        }
        assertTrue(ReplyKnowledgeCatalog.paths(ReplyRelationship.CRUSH).any { it.contains("吸引约会") })
        assertTrue(ReplyKnowledgeCatalog.paths(ReplyRelationship.FRIEND).any { it.contains("接话") })
    }
}
