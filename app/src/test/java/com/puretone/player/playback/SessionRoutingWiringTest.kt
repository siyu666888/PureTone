package com.puretone.player.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R13-1 接线守卫：MediaSession 的三处 player 绑定**必须**经 [wrapSessionPlayer] 工厂，
 * 禁止把裸 player 装回会话。
 *
 * 为什么用源码文本守卫而非运行时断言：PlaybackManager / CastSessionController 都是
 * final 具体类且 MediaSession 需 Android 运行时，无法在纯 JVM 构造；而这恰恰是
 * R12-4「路由门面只在构造时装一次、运行期 setPlayer 顶掉」那类结构性缺陷——
 * 行为测试只覆盖工厂产物本身（[SessionCommandRouterTest]），覆盖不到这两处调用点，
 * 改回裸 player 仍全绿（R13-5 假绿灯）。本测试把「调用点接线」变成可失败断言。
 */
class SessionRoutingWiringTest {

    /** Gradle 单测的 user.dir 是模块根（.../app），故源码路径相对它为 src/main/java/... */
    private fun source(rel: String): String {
        val moduleRel = rel.removePrefix("app/")
        val f = File(System.getProperty("user.dir"), moduleRel)
        assertTrue("找不到源码文件: ${f.absolutePath}", f.exists())
        return f.readText(Charsets.UTF_8)
    }

    @Test
    fun `交叉淡化换主经工厂包装`() {
        val src = source("app/src/main/java/com/puretone/player/playback/PlaybackManager.kt")
        assertTrue(
            "换主 setPlayer 必须经 wrapSessionPlayer 工厂",
            src.contains("session?.setPlayer(wrapSessionPlayer(sec, this@PlaybackManager))")
        )
        assertTrue(
            "禁止裸 player 顶掉路由门面",
            !src.contains("session?.setPlayer(sec)")
        )
    }

    @Test
    fun `投屏切回经工厂包装`() {
        val src = source("app/src/main/java/com/puretone/player/playback/CastSessionController.kt")
        assertTrue(
            "投屏 setPlayer 必须经 sessionPlayerFor 工厂",
            src.contains("s.setPlayer(sessionPlayerFor(target))")
        )
        assertTrue(
            "禁止裸 player 顶掉路由门面",
            !src.contains("s.setPlayer(target)")
        )
    }

    @Test
    fun `会话构造经工厂包装`() {
        val src = source("app/src/main/java/com/puretone/player/playback/PlaybackService.kt")
        assertTrue(
            "MediaSession.Builder 必须经 wrapSessionPlayer 工厂",
            src.contains("MediaSession.Builder(this, wrapSessionPlayer(player, playbackManager))")
        )
    }

    @Test
    fun `工厂注入投屏控制器`() {
        val src = source("app/src/main/java/com/puretone/player/playback/PlaybackManager.kt")
        assertTrue(
            "CastSessionController 必须拿到工厂 lambda",
            src.contains("sessionPlayerFor = { live -> wrapSessionPlayer(live, this@PlaybackManager) }")
        )
    }

    @Test
    fun `全仓仅三处setPlayer且全部经工厂`() {
        val root = File(System.getProperty("user.dir"), "src/main/java")
        val hits = mutableListOf<String>()
        root.walkTopDown().filter { it.extension == "kt" }.forEach { file ->
            file.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
                if (line.contains(".setPlayer(") && !line.trimStart().startsWith("*") &&
                    !line.trimStart().startsWith("//")) {
                    hits += "${file.name}:${idx + 1}: ${line.trim()}"
                }
            }
        }
        assertEquals("setPlayer 调用点数量应为 2（构造用 Builder 不算），实际=$hits", 2, hits.size)
        hits.forEach { line ->
            assertTrue(
                "存在未经工厂的裸 setPlayer: $line",
                line.contains("wrapSessionPlayer") || line.contains("sessionPlayerFor")
            )
        }
    }
}
