package me.jfenn.bingo.client.common.update

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.jfenn.bingo.client.platform.IClient
import me.jfenn.bingo.client.platform.event.model.ScreenEvent
import me.jfenn.bingo.client.platform.event.model.ScreenType
import me.jfenn.bingo.client.platform.screen.IScreenHelper
import me.jfenn.bingo.common.text.TextProvider
import me.jfenn.bingo.common.utils.jsonUnpretty
import me.jfenn.bingo.generated.StringKey
import me.jfenn.bingo.platform.event.IEventBus
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.components.PlainTextButton
import net.minecraft.client.gui.components.StringWidget
import net.minecraft.client.gui.screens.ConfirmLinkScreen
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.network.chat.Component
import org.slf4j.Logger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Shows the installed Bingout version in the bottom left corner of the title screen (above Minecraft's version), with
 * a link to the newer release when GitHub has one (checked once per launch, as the game starts).
 *
 * Simple Update Checker draws a modpack's version on the same line. For the "Yet Another Bingo: Ultimate" modpack, it
 * says nothing about Bingout (which replaces the modpack's Yet Another Bingo), and without a modpack set up it shows a
 * placeholder: that line is hidden. For another modpack, both are shown (Bingout's in the top left corner).
 */
internal class UpdateCheckController(
    private val log: Logger,
    private val client: IClient,
    private val text: TextProvider,
    eventBus: IEventBus,
) {

    companion object {
        private const val LATEST_RELEASE_API = "https://api.github.com/repos/Dyrox/bingout/releases/latest"
        private const val RELEASES_PAGE = "https://github.com/Dyrox/bingout/releases/latest"

        private const val TITLE = "Yet Another Bingo(ut) (Ultimate)"

        /**
         * Simple Update Checker's modpacks whose title screen line Bingout's replaces: "Yet Another Bingo: Ultimate"
         * (Bingout replaces its Yet Another Bingo), and its placeholder when it isn't set up ("My modpack! 1.0.0")
         */
        private val REPLACED_MODPACK_PROJECTS = setOf("yet-another-bingo-ultimate", "some_project")

        private val VERSION_REGEX = Regex("""(\d+)\.(\d+)\.(\d+)""")

        /** "2.16.8-build.ci-18-1+mc26.3" or "v2.16.8" -> [2, 16, 8] */
        fun parseVersion(version: String): List<Int>? {
            return VERSION_REGEX.find(version)?.groupValues?.drop(1)?.map { it.toInt() }
        }

        fun isNewer(latest: List<Int>, current: List<Int>): Boolean {
            for ((l, c) in latest.zip(current)) {
                if (l != c) return l > c
            }
            return false
        }
    }

    private class Release(val version: String, val url: String)

    private var newerRelease: Release? = null

    private fun startCheck() {
        val current = client.modVersion ?: return
        val currentParsed = parseVersion(current) ?: return

        val request = HttpRequest.newBuilder(URI(LATEST_RELEASE_API))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Bingout-update-check")
            .timeout(Duration.ofSeconds(10))
            .GET()
            .build()

        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
            .sendAsync(request, HttpResponse.BodyHandlers.ofString())
            .thenAccept { response ->
                if (response.statusCode() != 200) {
                    log.info("[UpdateCheckController] Could not check for updates (HTTP {})", response.statusCode())
                    return@thenAccept
                }
                val release = jsonUnpretty.parseToJsonElement(response.body()).jsonObject
                val tag = release["tag_name"]?.jsonPrimitive?.content ?: return@thenAccept
                val url = release["html_url"]?.jsonPrimitive?.content ?: RELEASES_PAGE
                val latestParsed = parseVersion(tag) ?: return@thenAccept

                if (isNewer(latestParsed, currentParsed)) {
                    log.info("[UpdateCheckController] Bingout {} is available (installed: {})", tag, current)
                    client.execute {
                        newerRelease = Release(latestParsed.joinToString("."), url)
                        // already on the title screen (the check usually ends while the game is still loading)
                        if (client.screen is TitleScreen) client.screen = TitleScreen()
                    }
                }
            }
            .exceptionally { e ->
                log.info("[UpdateCheckController] Could not check for updates: {}", e.message)
                null
            }
    }

    /** "Yet Another Bingo(ut) (Ultimate) 2.16.21 [Update 2.16.22 available!]" */
    private fun addTitleLine(screen: IScreenHelper) {
        val font = Minecraft.getInstance().font
        val version = client.modVersion?.let { parseVersion(it)?.joinToString(".") } ?: return
        val release = newerRelease
        val name = Component.literal(if (release != null) "$TITLE $version " else "$TITLE $version")
        val update = release?.let {
            Component.empty()
                .append(Component.literal("[").withStyle(ChatFormatting.GRAY))
                .append(text.string(StringKey.UpdateTitleAvailable, it.version).value.copy().withStyle(ChatFormatting.YELLOW))
                .append(Component.literal("]").withStyle(ChatFormatting.GRAY))
        }

        // The line above Minecraft's version (at height - 10). If Simple Update Checker shows another modpack's version
        // there, the top left corner instead: the buttons are right above that line, and both don't fit on it.
        val x = 2
        val y = if (hideReplacedModpackLine()) 2 else screen.height - 20

        screen.addWidget(StringWidget(x, y, font.width(name), font.lineHeight, name, font))
        if (release != null && update != null) {
            screen.addWidget(PlainTextButton(x + font.width(name), y, font.width(update), font.lineHeight, update, {
                ConfirmLinkScreen.confirmLinkNow(screen.screen, URI(release.url))
            }, font))
        }
    }

    /**
     * Hides Simple Update Checker's title screen line and its "update available" message to operators, if it checks
     * a modpack that Bingout's line replaces (its settings are changed in memory only, not in its config file).
     *
     * @return whether its line is still shown (another modpack)
     */
    private fun hideReplacedModpackLine(): Boolean {
        try {
            val user = Class.forName("eu.pb4.simpleupdatechecker.UserConfig").getMethod("get").invoke(null)
            val disableMainMenu = user.javaClass.getField("disableMainMenu")
            val modpack = Class.forName("eu.pb4.simpleupdatechecker.ModpackConfig").getMethod("get").invoke(null)
            if (modpack.javaClass.getField("projectId").get(modpack) in REPLACED_MODPACK_PROJECTS) {
                disableMainMenu.setBoolean(user, true)
                user.javaClass.getField("disableJoinOps").setBoolean(user, true)
            }
            return !disableMainMenu.getBoolean(user)
        } catch (_: ClassNotFoundException) {
            // not installed
        } catch (e: Exception) {
            log.warn("[UpdateCheckController] Could not hide Simple Update Checker's modpack version", e)
        }
        return false
    }

    init {
        hideReplacedModpackLine()
        startCheck()

        eventBus.register(ScreenEvent.AfterInit) {
            if (it.type != ScreenType.TitleScreen) return@register
            addTitleLine(it.screen)
        }
    }
}
