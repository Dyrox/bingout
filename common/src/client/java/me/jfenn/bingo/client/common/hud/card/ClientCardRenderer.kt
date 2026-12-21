package me.jfenn.bingo.client.common.hud.card

import me.jfenn.bingo.client.platform.renderer.TooltipIcon
import me.jfenn.bingo.client.common.hud.card.ClientCardBufferRenderer.Companion.CARD_HEIGHT
import me.jfenn.bingo.client.common.hud.card.ClientCardBufferRenderer.Companion.CARD_WIDTH
import me.jfenn.bingo.client.common.state.BingoHudState
import me.jfenn.bingo.client.common.state.ClientCard
import me.jfenn.bingo.client.platform.renderer.IDrawService
import me.jfenn.bingo.client.platform.renderer.IDrawServiceFactory
import me.jfenn.bingo.client.platform.renderer.use
import me.jfenn.bingo.common.map.CardTile
import me.jfenn.bingo.common.text.TextProvider
import me.jfenn.bingo.generated.StringKey
import me.jfenn.bingo.platform.Identifier
import net.minecraft.client.gui.screens.inventory.tooltip.DefaultTooltipPositioner
import java.time.Instant
import kotlin.math.ceil

internal class ClientCardRenderer(
    private val text: TextProvider,
    private val state: BingoHudState,
    private val cardTileRenderer: CardTileRenderer,
    private val cardBufferRenderer: ClientCardBufferRenderer,
    private val drawServiceFactory: IDrawServiceFactory,
) {

    companion object {
        const val TOOLTIP_MAX_WIDTH = 200

        val CARD_TOOLTIP_ID = Identifier.of("minecraft", "bingo/tooltip")

        private val winColors = listOf(
            0xFF_F5C0A3.toInt(),
            0xFF_A3F5A3.toInt(),
            0xFF_A3F5C7.toInt(),
            0xFF_A3ABF5.toInt(),
            0xFF_CCA3F5.toInt(),
            0xFF_F5A3D6.toInt(),
        )

        fun getWinColor(now: Instant): Int {
            val winIndex = now.epochSecond % winColors.size
            return winColors[winIndex.toInt()]
        }
    }

    fun getItem(
        x: Int,
        y: Int,
        cardScale: Float,
        mouseX: Int,
        mouseY: Int,
    ): Pair<Int, Int>? {
        val startX = x + (11 * cardScale)
        val startY = y + (21 * cardScale)

        val tileX = (mouseX - startX)
            .takeIf { it >= 0f }
            ?.div(20 * cardScale)
            ?.toInt()
            ?.takeIf { it in 0..4 }
            ?: return null

        val tileY = (mouseY - startY)
            .takeIf { it >= 0f }
            ?.div(20 * cardScale)
            ?.toInt()
            ?.takeIf { it in 0..4 }
            ?: return null

        return Pair(tileX, tileY)
    }

    fun draw(
        service: IDrawService,
        card: ClientCard,
        x: Float,
        y: Float,
        z: Int = 0,
        cardScale: Float,
        mouseX: Int = -1,
        mouseY: Int = -1,
        isFocused: Boolean = false,
        isMouseOver: Boolean = false,
        isWinner: Boolean = false,
        isScreenTransition: Boolean = false,
    ) {
        service.matrices.push()
        service.matrices.translate(x, y, z.toFloat())
        service.matrices.scale(cardScale, cardScale, 1f)

        if (!drawServiceFactory.isBufferSupported) {
            if (isScreenTransition) {
                cardBufferRenderer.drawBlankCard(service, card)
            } else {
                cardBufferRenderer.drawCard(service, card)
            }
        } else {
            service.enableBlend()
            card.framebuffer.draw(service, CARD_WIDTH, CARD_HEIGHT)
        }

        if (isWinner) {
            service.matrices.push()
            service.matrices.translate(90f, -4f, 1000f)
            service.matrices.rotate(.25f)

            service.drawText(text.string(StringKey.CardWinner), 0, 0, getWinColor(state.now), true)

            service.matrices.pop()
        }

        if (isFocused) {
            service.drawGuiTexture(
                texture = card.colors.cardTextureOutline,
                x = 0, y = 0,
                u = 0f, v = 0f,
                width = CARD_WIDTH,
                height = CARD_HEIGHT,
                textureWidth = CARD_WIDTH,
                textureHeight = CARD_HEIGHT,
            )
        }

        service.matrices.pop()

        // Render the team's player list if the title is hovered over
        if (
            isMouseOver &&
            mouseX in x.toInt()..(x + CARD_WIDTH*0.7*cardScale).toInt() &&
            mouseY in y.toInt()..(y+20*cardScale).toInt() &&
            card.display.players.isNotEmpty()
        ) {
            service.matrices.push()
            service.matrices.translate(0f, 0f, z + 2000f)
            service.drawTooltip(card.display.players.map { player ->
                text.player(player.uuid)?.let {
                    text.empty().append(it).append(" ").append(player.name)
                } ?: text.literal(player.name)
            }, mouseX, mouseY)
            service.matrices.pop()
        }

        if (isMouseOver) {
            // Render the hover tooltips last, without the matrix translate/transform
            val (tileX, tileY) = getItem(x.toInt(), y.toInt(), cardScale, mouseX, mouseY) ?: return
            val tile = card.view.tile(tileX, tileY) ?: return

            drawTooltip(service, card, tile, mouseX, mouseY, z)
        }
    }

    private fun drawTooltip(
        service: IDrawService,
        card: ClientCard,
        tile: CardTile,
        mouseX: Int,
        mouseY: Int,
        z: Int,
    ) {
        val colors = card.colors
        val tooltip = tile.clientTooltip ?: buildList {
            tile.name?.let { add(it) }
            addAll(
                tile.lore.flatMapIndexed { i, lore ->
                    val isLast = i >= tile.lore.size - 1 // the last item (tile info) should never be wrapped
                    if (isLast) listOf(lore)
                    else service.font.wrapLines(lore, TOOLTIP_MAX_WIDTH)
                }
            )
        }.also {
            tile.clientTooltip = it
        }

        val rows = when (tile.imageList.size) {
            0 -> 0
            in 1..5 -> 1
            in 6..12 -> 2
            in 13..21 -> 3
            in 22..28 -> 4
            else -> 5
        }
        val columns = ceil(tile.imageList.size / rows.toFloat()).toInt()

        if (tooltip.isNotEmpty()) {
            service.matrices.push()
            service.matrices.translate(0f, 0f, z + 2000f)

            // icons + names of what has been done so far (e.g. the animals bred)
            val icons = tile.progressItems.map { TooltipIcon(it.item, it.name, it.entityId, it.isHeader) }
            service.drawTooltipWithIcons(tooltip, icons, mouseX, mouseY)

            if (tile.imageList.isNotEmpty()) {
                val tooltipSize = service.getTooltipSize(tooltip, icons)
                val tooltipWidth = tooltipSize.x
                val tooltipHeight = tooltipSize.y
                val componentHeight = 14 + 20 * rows
                val componentWidth = 14 + 20 * columns

                val tooltipPosition = DefaultTooltipPositioner.INSTANCE.positionTooltip(
                    service.window.scaledWindowWidth,
                    service.window.scaledWindowHeight,
                    mouseX,
                    mouseY,
                    tooltipWidth,
                    tooltipHeight,
                )

                val yAbove = tooltipPosition.y() - componentHeight - 6
                val yBelow = tooltipPosition.y() + tooltipHeight + 6
                val xRight = tooltipPosition.x() + tooltipWidth + 6
                val isBesides = yAbove <= 0 &&
                        yBelow + componentHeight > service.window.scaledWindowHeight &&
                        xRight + componentWidth <= service.window.scaledWindowWidth
                val x = if (isBesides) xRight else tooltipPosition.x() - 4
                val y = when {
                    isBesides -> tooltipPosition.y() - 4
                    yAbove > 0 -> yAbove
                    else -> yBelow
                }

                service.drawTooltipAddon {
                    service.drawNinePatch(
                        texture = CARD_TOOLTIP_ID,
                        x = x, y = y,
                        sliceSize = 7,
                        width = componentWidth,
                        height = componentHeight,
                        textureWidth = 34,
                        textureHeight = 34,
                    )

                    tile.imageList.forEachIndexed { index, cardTileImage ->
                        val row = index / columns
                        val col = index % columns
                        val itemX = x + 8 + 20 * col
                        val itemY = y + 8 + 20 * row

                        service.matrices.use {
                            service.matrices.translate(itemX.toFloat(), itemY.toFloat(), 0f)

                            if (cardTileImage.isAchieved) {
                                service.fill(0, 0, 18, 18, colors.tileAchievedColor.asInt)
                            }

                            cardTileRenderer.renderTileImage(service, cardTileImage, 1, 1)

                            if (cardTileImage.isAchieved) {
                                service.draw()
                                service.overlayFill(
                                    0,
                                    0,
                                    18,
                                    18,
                                    colors.tileAchievedColor.copy(a = colors.tileAchievedColor.a / 4).asIntWithAlpha
                                )
                            }
                        }
                    }
                }
            }

            service.matrices.pop()
        }
    }

}