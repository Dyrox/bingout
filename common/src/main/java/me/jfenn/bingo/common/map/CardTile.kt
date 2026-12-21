package me.jfenn.bingo.common.map

import me.jfenn.bingo.common.MOD_ID_BINGO
import me.jfenn.bingo.common.card.tierlist.TierLabel
import me.jfenn.bingo.common.team.BingoTeamKey
import me.jfenn.bingo.platform.IPacketBuf
import me.jfenn.bingo.platform.Identifier
import me.jfenn.bingo.platform.item.IItemStackSerialized
import me.jfenn.bingo.platform.packet.PacketConverter
import me.jfenn.bingo.platform.text.IText
import java.time.Instant

data class CardTile(
    val id: String? = null,
    val image: CardTileImage,
    val imageList: List<CardTileImage> = emptyList(),
    val action: CardTileAction = image.item?.let { CardTileAction.Item(it) }
        ?: CardTileAction.None,
    val itemTier: TierLabel? = null,
    val name: IText? = image.item?.displayName,
    val lore: List<IText> = image.item?.lore ?: emptyList(),
    val isHidden: Boolean = false,
    val isLocked: Boolean = false,
    /**
     * True if the tile should be rendered as flashing in the current tick
     */
    val isFlashingOnMap: Boolean = false,
    /**
     * True if the tile has been recently scored
     */
    val isFlashing: Boolean? = null,
    val progress: Float = 0f,
    val teamKeys: List<BingoTeamKey> = emptyList(),
    /** What the team has done so far for a counting goal (e.g. the animals bred), shown with icons in the tooltip */
    val progressItems: List<ProgressItem> = emptyList(),
) {

    /** One completed thing for a counting goal: its icon (item, spawn egg, ...) and name */
    data class ProgressItem(
        val item: IItemStackSerialized?,
        val name: IText,
        /** For mobs: the entity id, so the client can draw the mob's face (the item is a fallback) */
        val entityId: String? = null,
    ) {
        /** Whether this is a heading (the player that the following items belong to) rather than a thing */
        val isHeader get() = entityId == HEADER_ID

        companion object {
            /** Not an entity: clients that don't know headings draw it as a row without an icon */
            private const val HEADER_ID = "$MOD_ID_BINGO:header"

            fun header(name: IText) = ProgressItem(item = null, name = name, entityId = HEADER_ID)
        }
    }

    @Transient
    var updatedAt: Instant? = null

    @Transient
    internal val mapRenderKey = image.item?.let { item ->
        MapRenderService.TileImageKey(
            name = item.identifier.toString(),
            image = image.mapTexture ?: image.texture,
            count = item.count,
            decoration = image.decoration,
        )
    }

    @Transient
    var clientTooltip: List<IText>? = null

    object V1 : PacketConverter<CardTile> {
        override val id: Identifier = Identifier.of(MOD_ID_BINGO, "card_tile")

        override fun fromPacketBuf(buf: IPacketBuf): CardTile {
            val id = buf.readString().takeIf { it.isNotEmpty() }
            val image = CardTileImage.V1.fromPacketBuf(buf)
            val imageList = buf.readList { CardTileImage.V1.fromPacketBuf(buf) }
            val action = CardTileAction.V1.fromPacketBuf(buf)
            val itemTier = buf.readNullable {
                TierLabel.valueOf(buf.readString())
            }
            val name = buf.readNullable(buf::readText)
            val lore = List(buf.readInt()) { buf.readText() }
            val isHidden = buf.readBoolean()
            val isLocked = buf.readBoolean()
            val isFlashing = buf.readBoolean()
            val progress = buf.readFloat()
            val teamKeys = List(buf.readInt()) {
                BingoTeamKey(buf.readString())
            }
            val progressItems = List(buf.readInt()) {
                ProgressItem(
                    item = buf.readNullable(buf::readItemStack),
                    name = buf.readText(),
                    entityId = buf.readNullable(buf::readString),
                )
            }
            return CardTile(
                id = id,
                image = image,
                imageList = imageList,
                action = action,
                itemTier = itemTier,
                name = name,
                lore = lore,
                isHidden = isHidden,
                isLocked = isLocked,
                isFlashing = isFlashing,
                progress = progress,
                teamKeys = teamKeys,
                progressItems = progressItems,
            )
        }

        override fun toPacketBuf(source: CardTile, dest: IPacketBuf) {
            dest.writeString(source.id.orEmpty())
            CardTileImage.V1.toPacketBuf(source.image, dest)
            dest.writeList(source.imageList) {
                CardTileImage.V1.toPacketBuf(it, dest)
            }
            CardTileAction.V1.toPacketBuf(source.action, dest)
            dest.writeNullable(source.itemTier?.name, dest::writeString)
            dest.writeNullable(source.name, dest::writeText)

            dest.writeInt(source.lore.size)
            for (text in source.lore) {
                dest.writeText(text)
            }

            dest.writeBoolean(source.isHidden)
            dest.writeBoolean(source.isLocked)
            dest.writeBoolean(source.isFlashing ?: false)

            dest.writeFloat(source.progress)

            dest.writeInt(source.teamKeys.size)
            for (team in source.teamKeys) {
                dest.writeString(team.id)
            }

            dest.writeInt(source.progressItems.size)
            for (progressItem in source.progressItems) {
                dest.writeNullable(progressItem.item, dest::writeItemStack)
                dest.writeText(progressItem.name)
                dest.writeNullable(progressItem.entityId, dest::writeString)
            }
        }
    }

    companion object {
        val EMPTY = CardTile(
            image = CardTileImage.EMPTY,
            itemTier = null,
            isHidden = false,
            isLocked = false,
            isFlashing = false,
            teamKeys = emptyList(),
        )
    }
}
