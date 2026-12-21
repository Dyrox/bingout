package me.jfenn.bingo.client.impl.draw

import me.jfenn.bingo.client.platform.renderer.TooltipIcon
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent
import kotlin.math.ceil

/**
 * Tooltip section listing entries as "icon + name" cells, filled column by column
 * (e.g. the animals bred for a "Breed N Unique Animals" goal), below an optional [header].
 */
class IconGridTooltip private constructor(
    private val header: TooltipIcon?,
    private val entries: List<TooltipIcon>,
    private val rows: Int,
    private val showNames: Boolean,
) : ClientTooltipComponent {

    companion object {
        private const val ROW_HEIGHT = 18
        private const val HEADER_HEIGHT = 12
        private const val ICON_SIZE = 16
        private const val TEXT_GAP = 2
        private const val COLUMN_GAP = 8
        private const val MAX_ROWS = 8
        private const val TOP_PADDING = 2

        /** With headings, the sections are below each other: they get wider instead of taller */
        private const val SECTION_COLUMNS = 3
        /** More rows than this in all sections together don't fit on small screens: only the icons are drawn */
        private const val MAX_SECTION_ROWS = 9
        private const val ICONS_PER_ROW = 10

        /** One section per heading (e.g. a player and their items), or a single one without headings */
        fun create(icons: List<TooltipIcon>): List<IconGridTooltip> {
            if (icons.none { it.isHeader }) {
                return listOf(IconGridTooltip(null, icons, minOf(MAX_ROWS, icons.size), showNames = true))
            }

            val sections = mutableListOf<Pair<TooltipIcon?, MutableList<TooltipIcon>>>()
            for (icon in icons) {
                if (icon.isHeader || sections.isEmpty()) sections += icon.takeIf { it.isHeader } to mutableListOf()
                if (!icon.isHeader) sections.last().second += icon
            }
            fun rowsOf(size: Int, columns: Int) = (size + columns - 1) / columns
            val showNames = sections.sumOf { rowsOf(it.second.size, SECTION_COLUMNS) } <= MAX_SECTION_ROWS
            return sections.map { (header, entries) ->
                val columns = if (showNames) SECTION_COLUMNS else ICONS_PER_ROW
                IconGridTooltip(header, entries, rowsOf(entries.size, columns), showNames)
            }
        }
    }

    private val columns = if (rows > 0) ceil(entries.size / rows.toDouble()).toInt() else 0
    private val columnGap = if (showNames) COLUMN_GAP else TEXT_GAP
    private val headerHeight = if (header != null) HEADER_HEIGHT else 0

    private fun columnEntries(column: Int) = entries.drop(column * rows).take(rows)

    private fun columnWidth(font: Font, column: Int): Int {
        if (!showNames) return ICON_SIZE
        return ICON_SIZE + TEXT_GAP + (columnEntries(column).maxOfOrNull { font.width(it.text.value) } ?: 0)
    }

    override fun getHeight(font: Font): Int = TOP_PADDING + headerHeight + rows * ROW_HEIGHT

    override fun getWidth(font: Font): Int {
        val gridWidth = (0 until columns).sumOf { columnWidth(font, it) } + columnGap * (columns - 1).coerceAtLeast(0)
        return maxOf(gridWidth, header?.let { font.width(it.text.value) } ?: 0)
    }

    /** Calls [action] with the top-left position of each cell */
    private fun forEachCell(font: Font, x: Int, y: Int, action: (TooltipIcon, Int, Int) -> Unit) {
        var columnX = x
        for (column in 0 until columns) {
            columnEntries(column).forEachIndexed { row, entry ->
                action(entry, columnX, y + TOP_PADDING + headerHeight + row * ROW_HEIGHT)
            }
            columnX += columnWidth(font, column) + columnGap
        }
    }

    override fun extractText(graphics: GuiGraphicsExtractor, font: Font, x: Int, y: Int) {
        header?.let { graphics.text(font, it.text.value, x, y + TOP_PADDING + 1, -1, true) }
        if (!showNames) return
        forEachCell(font, x, y) { entry, cellX, cellY ->
            graphics.text(font, entry.text.value, cellX + ICON_SIZE + TEXT_GAP, cellY + (ICON_SIZE - 8) / 2, -1, true)
        }
    }

    override fun extractImage(font: Font, x: Int, y: Int, width: Int, height: Int, graphics: GuiGraphicsExtractor) {
        forEachCell(font, x, y) { entry, cellX, cellY ->
            val drewFace = entry.entityId?.let { MobFaceRenderer.draw(graphics, it, cellX, cellY, ICON_SIZE) } == true
            if (!drewFace) entry.item?.let { graphics.item(it.stack, cellX, cellY) }
        }
    }
}
