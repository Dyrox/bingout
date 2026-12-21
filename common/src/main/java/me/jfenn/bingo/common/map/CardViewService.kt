package me.jfenn.bingo.common.map

import net.minecraft.world.item.Items
import net.minecraft.world.item.Item
import me.jfenn.bingo.platform.item.IItemStack
import me.jfenn.bingo.common.draft.ProgressDetailsService
import me.jfenn.bingo.common.utils.formatTitle
import me.jfenn.bingo.platform.IAdvancementManager
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.server.MinecraftServer
import me.jfenn.bingo.common.draft.DraftController
import me.jfenn.bingo.common.draft.DraftoutTriggerController
import me.jfenn.bingo.api.state.GameState
import me.jfenn.bingo.common.Permission
import me.jfenn.bingo.common.card.BingoCard
import me.jfenn.bingo.common.card.BingoCardEntry
import me.jfenn.bingo.common.card.CardInventory
import me.jfenn.bingo.common.card.objective.BingoObjective
import me.jfenn.bingo.common.card.objective.display.ItemStyle
import me.jfenn.bingo.common.config.BingoConfig
import me.jfenn.bingo.common.event.packet.ServerPacketEvents
import me.jfenn.bingo.common.options.BingoOptions
import me.jfenn.bingo.common.state.BingoState
import me.jfenn.bingo.common.team.BingoTeam
import me.jfenn.bingo.common.team.BingoTeamKey
import me.jfenn.bingo.common.team.TeamService
import me.jfenn.bingo.common.text.TextProvider
import me.jfenn.bingo.common.utils.seconds
import me.jfenn.bingo.generated.StringKey
import me.jfenn.bingo.integrations.permissions.IPermissionsApi
import me.jfenn.bingo.platform.IMapService
import me.jfenn.bingo.platform.IMinecraftServer
import me.jfenn.bingo.platform.IPlayerHandle
import me.jfenn.bingo.platform.IPlayerManager
import me.jfenn.bingo.platform.item.IItemStackFactory
import me.jfenn.bingo.platform.player.IContainerMenu
import me.jfenn.bingo.platform.player.PlayerProfile
import me.jfenn.bingo.platform.text.Formatting
import me.jfenn.bingo.platform.text.IText
import java.util.*

internal class CardViewService(
    private val server: IMinecraftServer,
    private val config: BingoConfig,
    private val options: BingoOptions,
    private val state: BingoState,
    private val playerManager: IPlayerManager,
    private val teamService: TeamService,
    private val mapService: IMapService,
    private val mapRenderService: MapRenderService,
    private val permissions: IPermissionsApi,
    private val textProvider: TextProvider,
    private val packets: ServerPacketEvents,
    private val itemStackFactory: IItemStackFactory,
    private val containerMenuFactory: IContainerMenu.Factory,
    private val minecraftServer: MinecraftServer,
    private val advancementManager: IAdvancementManager,
    private val progressDetails: ProgressDetailsService,
) {

    companion object {
        private val FLASHING_DURATION = 4.seconds
    }

    /**
     * True if the Bingo Card HUD packets are supported by the player's client
     * False if the packets are not supported, or if the player's supported packets are not yet known
     */
    fun supportsCardHud(player: IPlayerHandle): Boolean {
        return config.supportClientHud &&
                (packets.cardDisplayV1.isSupported(player))
    }

    /**
     * Send an empty CardDisplayPacket to clear the HUD state
     */
    fun sendClearDisplayPacket(player: IPlayerHandle) {
        when {
            packets.cardResetV1.send(player, CardResetPacket()) -> {}
            else -> sendCardDisplayPacket(player, emptyMap())
        }
    }

    private fun sendCardDisplayPacket(
        player: IPlayerHandle,
        displayCards: Map<BingoTeamKey?, CardDisplay>,
    ) {
        val packet = CardDisplayPacket(
            display = displayCards,
        )

        when {
            packets.cardDisplayV1.send(player, packet) -> {}
        }
    }

    private fun sendEntireCardTilesPacket(
        player: IPlayerHandle,
        view: CardView,
    ) {
        val tilesPacket = CardTilesPacket(
            teamKey = view.teamKey,
            tiles = view.tiles
                .withIndex()
                .associate { it.index to it.value },
            shouldNotify = false,
        )

        when {
            packets.cardTilesV1.send(player, tilesPacket) -> {}
        }
    }

    fun sendCardShuffledPacket(cardId: UUID) {
        val affectedTeams = buildList {
            if (state.getActiveCard().id == cardId)
                add(null)
            addAll(
                state.getRegisteredTeams()
                    .filter { it.cardId == cardId }
            )
        }

        for (player in playerManager.getPlayers()) {
            val playerTeams = affectedTeams
                .filter { isViewingCard(player, it) }

            for (team in playerTeams) {
                val packet = CardShuffledPacket(team?.key)
                packets.cardShuffledV1.send(player, packet)
            }
        }
    }

    fun sendUpdatePackets(player: IPlayerHandle) {
        if (!supportsCardHud(player))
            return

        val teams = state.getRegisteredTeams()
        val displayTeams = (teams + null)
            .filter { isViewingCard(player, it) }

        val isViewingSpectatorCards = displayTeams.size > 1
        val displayCards = displayTeams.mapNotNull { team ->
            val map = team
                ?.let { teamService.getTeamMap(it) }
                ?: state.getPreviewMap(mapService)

            // If the map view has no tiles, update it first!
            // (this is necessary to populate the display info)
            if (map.view?.tiles?.isEmpty() != true) {
                updateCard(team)
            }

            val display = when {
                // When the player is viewing multiple cards, use player names on the card titles
                // (otherwise, it only shows the team name)
                isViewingSpectatorCards -> map.view?.display?.copy(
                    teamName = getMapName(team, playerName = true)
                )
                else -> map.view?.display
            }

            display?.let { Pair(team?.key, it) }
        }

        sendCardDisplayPacket(player, displayCards.toMap())

        for ((key, display) in displayCards) {
            val map = state.teams[key]
                ?.let { teamService.getTeamMap(it) }
                ?: state.getPreviewMap(mapService)

            map.view?.copy(display = display)
                ?.let { sendEntireCardTilesPacket(player, it) }
        }
    }

    fun isViewingPreviewCard(player: IPlayerHandle) =
        state.state == GameState.PREGAME && options.showPreviewCard && state.isLobbyMode && !teamService.isPlaying(
            player
        )

    fun isViewingTeamCard(player: IPlayerHandle, team: BingoTeam) =
        (state.state == GameState.PLAYING || state.state == DraftController.DRAFTING || (options.showPreviewCard && state.state != GameState.POSTGAME)) && team.includesPlayer(player)

    fun isViewingSpectatorCards(player: IPlayerHandle): Boolean {
        val team = teamService.getPlayerTeam(player)
        val canViewSpectatorCards = (team == null || team.isFinished()) && permissions.hasPermission(
            player,
            Permission.SPECTATOR_VIEW_CARDS
        )
        return when (state.state) {
            // if the state is not POSTGAME, players must have permission to receive the spectator cards
            GameState.STARTING,
            GameState.PRELOADING,
            GameState.LOADING,
            GameState.COUNTDOWN -> options.showPreviewCard && canViewSpectatorCards
            DraftController.DRAFTING -> canViewSpectatorCards
            GameState.PLAYING -> canViewSpectatorCards
            GameState.POSTGAME -> true
            else -> false
        }
    }

    fun isViewingCard(player: IPlayerHandle, team: BingoTeam?): Boolean {
        return (team == null && isViewingPreviewCard(player)) ||
                (team != null && isViewingTeamCard(player, team)) ||
                (team != null && isViewingSpectatorCards(player))
    }

    fun getPlayerCard(player: IPlayerHandle?): BingoCard {
        return player?.let { teamService.getPlayerTeam(it) }
            ?.let { state.getCard(it) }
            ?: state.getActiveCard()
    }

    /** Builds the tile for the first entry of a standalone (preview) card, as it would appear on the board */
    fun getPreviewTile(card: BingoCard): CardTile? {
        val entry = card.entries.firstOrNull() ?: return null
        val objective = card.objectives[entry.objectiveId] ?: return null
        return getTileState(null, entry, objective, card)
    }

    private fun getTileState(
        team: BingoTeam?,
        entry: BingoCardEntry,
        objective: BingoObjective,
        card: BingoCard,
    ): CardTile {
        // Contains the current state of the card; in case the team is the winner, their card reference will be
        // the completed card state rather than the actual state for in-game teams
        val actualCard = state.getCard(card.id)
        val actualObjective = actualCard?.objectives?.get(objective.id)

        val isFreeSpace = objective is BingoObjective.FreeSpace
        val isHidden = card.options.isHiddenItemsMode &&
                (team == null || !objective.hasSeen(team.key)) &&
                !isFreeSpace &&
                // If the team has won or the state is POSTGAME, tiles are no longer hidden
                state.state != GameState.POSTGAME &&
                team?.isFinished() != true
        val isLocked =
            card.options.isLockoutMode && objective.hasAnyAchieved() && team != null && !objective.hasTeamAchieved(team.key)
        val isAchieved = team != null && objective.hasTeamAchieved(team.key)

        val image = (if (isHidden) CardTileImage.EMPTY else entry.display.toCardTileImage())
            .copy(isAchieved = isAchieved)

        // for goals that a single player has to complete, only what counts towards it (not what others obtained)
        val carriedIds = (objective as? BingoObjective.SomeOfEntry)
            ?.takeIf { it.isCarried && team != null }
            ?.let { it.teamsCounted[team?.key].orEmpty() }
        fun isInnerAchieved(inner: BingoObjective) =
            team != null && (carriedIds?.contains(inner.id) ?: inner.hasTeamAchieved(team.key))

        val imageListObjectives = when (objective) {
            is BingoObjective.SomeOfEntry -> objective.someOfObjectives
                .takeIf { !isHidden && objective.display.itemStyle in arrayOf(ItemStyle.ONE_OF, ItemStyle.ALL_OF) }
                ?.mapNotNull { card.objectives[it] }
                ?.sortedBy { innerObjective ->
                    // prefer displaying objectives that are not yet achieved
                    if (isInnerAchieved(innerObjective)) 1 else 0
                }
            else -> emptyList()
        }

        val imageList = imageListObjectives
            ?.map { it.display.toCardTileImage().copy(isAchieved = isInnerAchieved(it)) }
            .orEmpty()

        val (progressCount, progressTarget) = team
            ?.let { getProgressCount(it, objective, card) }
            ?: Pair(0, 0)

        val progressDetails = team
            ?.takeIf { progressTarget > 1 && !isHidden }
            ?.let { getProgressDetails(it, objective, card) }
            .orEmpty()

        // each teammate's own items, if there are several players in the team
        val playerProgress = team
            ?.takeIf { it.players.size > 1 && progressTarget > 1 && !isHidden }
            ?.let { getPlayerProgress(it, objective, card) }

        val lore = if (playerProgress != null) {
            entry.display.lore.orEmpty() // the players' headings contain their progress
        } else if (progressTarget > 1) {
            entry.display.lore.orEmpty() + textProvider.string(
                StringKey.CardObjectiveProgress,
                progressCount.toString(),
                progressTarget.toString(),
            ).formatted(Formatting.GRAY) + formatProgressMore(progressDetails)
        } else entry.display.lore

        val action = when (
            val actionObjective = imageListObjectives?.firstOrNull() ?: objective
        ) {
            is BingoObjective.ItemEntry -> {
                actionObjective.itemStack?.let { CardTileAction.Item(it) }
                    ?: CardTileAction.None
            }
            is BingoObjective.AdvancementEntry -> {
                CardTileAction.Advancement(actionObjective.advancementId)
            }
            else -> CardTileAction.None
        }

        val isFlashing = objective.isFlashing(team?.key, FLASHING_DURATION)

        return CardTile(
            id = objective.id.takeIf { !isHidden },
            image = image,
            imageList = imageList,
            action = action.takeIf { !isHidden } ?: CardTileAction.None,
            itemTier = entry.tier.takeIf { !card.options.isHiddenItemsMode || options.showHiddenTiers || !isHidden },
            name = entry.display.name.takeIf { !isHidden },
            lore = lore.takeIf { !isHidden } ?: emptyList(),
            isHidden = isHidden,
            isLocked = isLocked,
            isFlashingOnMap = isFlashing && (server.ticks / 10) % 2 == 0,
            isFlashing = isFlashing,
            progress = when {
                isAchieved -> 1f
                !isLocked && team != null -> objective.getProgress(team.key)
                else -> 0f
            },
            teamKeys = actualObjective
                ?.takeIf { options.showCompletedItems && state.state != GameState.POSTGAME }
                ?.teamsAchieved?.keys
                ?.filter { it != team?.key }
                ?: emptyList(),
            progressItems = playerProgress?.flatMap { toProgressItems(it) } ?: toProgressItems(progressDetails),
        )
    }

    /** One thing that counts towards a goal, e.g. a bred animal or an eaten food */
    internal class ProgressEntry(
        val id: String,
        val name: IText,
        val count: Int,
        val showCount: Boolean,
        val icon: IItemStack? = null,
        /** Whether the id is an item, even if a mob has the same id (e.g. eating "minecraft:chicken") */
        val isItem: Boolean = false,
    ) {
        /** The entity id, if this entry is a mob (drawn as the mob's face on the client) */
        val entityId: String? get() = Identifier.tryParse(if (':' in id) id else "minecraft:$id")
            ?.takeIf { !isItem && '/' !in id && BuiltInRegistries.ENTITY_TYPE.containsKey(it) }
            ?.toString()
    }

    /** Counters of items (eaten foods, crafted items, ...), rather than mobs or effects */
    private val itemScoreboards = setOf(
        DraftoutTriggerController.SCORE_FOOD, DraftoutTriggerController.SCORE_CRAFTED, DraftoutTriggerController.SCORE_COMPOST,
    )

    /** Whether an inner objective is about an item (not a mob), e.g. "used minecraft:cod" but not "killed minecraft:cod" */
    private fun isItemObjective(inner: BingoObjective): Boolean = when (inner) {
        is BingoObjective.ItemEntry -> true
        is BingoObjective.StatsEntry -> inner.data.statType.let { !it.endsWith("killed") && !it.endsWith("killed_by") }
        else -> false
    }

    /** Icons for biome criteria (e.g. "Visit All Nether Biomes") */
    private val biomeIcons = mapOf(
        "nether_wastes" to "netherrack", "crimson_forest" to "crimson_nylium", "warped_forest" to "warped_nylium",
        "soul_sand_valley" to "soul_sand", "basalt_deltas" to "basalt",
        "lush_caves" to "moss_block", "dripstone_caves" to "pointed_dripstone", "deep_dark" to "sculk",
    )

    /**
     * Icon for a registry id: mobs use their spawn egg (which shows the mob's face), items/blocks themselves,
     * mob effects a potion, biomes a typical block.
     */
    private fun registryIcon(rawId: String, isItem: Boolean = false): IItemStack? {
        val id = Identifier.tryParse(if (':' in rawId) rawId else "minecraft:$rawId") ?: return null
        fun itemOf(path: String) = Identifier.tryParse("${id.namespace}:$path")
            ?.let { BuiltInRegistries.ITEM.getOptional(it).orElse(null) }
        val item: Item? = when {
            !isItem && BuiltInRegistries.ENTITY_TYPE.containsKey(id) -> itemOf("${id.path}_spawn_egg")
            BuiltInRegistries.ITEM.containsKey(id) -> BuiltInRegistries.ITEM.getValue(id)
            BuiltInRegistries.BLOCK.containsKey(id) -> BuiltInRegistries.BLOCK.getValue(id).asItem()
            BuiltInRegistries.MOB_EFFECT.containsKey(id) -> Items.POTION
            else -> biomeIcons[id.path]?.let { itemOf(it) }
        }
        return item?.takeIf { it != Items.AIR }?.let { itemStackFactory.createStack(it) }
    }

    private fun innerIcon(inner: BingoObjective): IItemStack? = when (inner) {
        is BingoObjective.ItemEntry -> registryIcon(inner.itemId, isItem = true)
        is BingoObjective.StatsEntry -> inner.data.statName?.let { registryIcon(it, isItemObjective(inner)) }
        is BingoObjective.AdvancementEntry -> when {
            inner.advancementId.contains(":draftout/mine/") -> registryIcon(inner.advancementId.substringAfterLast('/'))
            else -> inner.advancement?.displayIcon
        }
        else -> inner.display.item
    }

    /** Display name for a registry id (entity, item, block, mob effect, biome), e.g. "minecraft:cow" -> "Cow" */
    private fun registryName(rawId: String, isItem: Boolean = false): IText {
        val id = Identifier.tryParse(if (':' in rawId) rawId else "minecraft:$rawId")
            ?: return textProvider.literal(rawId)
        val key = when {
            !isItem && BuiltInRegistries.ENTITY_TYPE.containsKey(id) -> BuiltInRegistries.ENTITY_TYPE.getValue(id).descriptionId
            BuiltInRegistries.ITEM.containsKey(id) -> BuiltInRegistries.ITEM.getValue(id).descriptionId
            BuiltInRegistries.BLOCK.containsKey(id) -> BuiltInRegistries.BLOCK.getValue(id).descriptionId
            BuiltInRegistries.MOB_EFFECT.containsKey(id) -> BuiltInRegistries.MOB_EFFECT.getValue(id)?.descriptionId
            else -> null
        } ?: "biome.${id.namespace}.${id.path}"
        return textProvider.translatable(key, id.path.formatTitle())
    }

    private fun advancementName(id: String): IText {
        return advancementManager.getAdvancement(minecraftServer, id)?.name
            ?: textProvider.literal(id.substringAfterLast('/').formatTitle())
    }

    /** Name of a sub-goal of a "some of" goal, e.g. "Zombie" for the "killed zombie" statistic */
    private fun innerName(inner: BingoObjective): IText = when (inner) {
        is BingoObjective.ItemEntry -> registryName(inner.itemId, isItem = true)
        is BingoObjective.StatsEntry -> inner.data.statName?.let { registryName(it, isItemObjective(inner)) }
            ?: inner.display.name ?: textProvider.literal(inner.id)
        is BingoObjective.AdvancementEntry -> when {
            // hidden "mine a block" advancements, named after the block
            inner.advancementId.contains(":draftout/mine/") -> registryName(inner.advancementId.substringAfterLast('/'))
            else -> inner.advancement?.name ?: inner.display.name ?: textProvider.literal(inner.id)
        }
        else -> inner.display.name ?: textProvider.literal(inner.id)
    }

    /** What a player has so far for a goal that they have to complete on their own */
    internal class PlayerProgress(
        val profile: PlayerProfile,
        val count: Int,
        val target: Int,
        val entries: List<ProgressEntry>,
    )

    /**
     * What each player of the [team] has so far for a goal that a single player has to complete (e.g. "Obtain 12
     * Unique Dyes", all of them on one player), or null for goals that the team does together.
     */
    internal fun getPlayerProgress(team: BingoTeam, objective: BingoObjective, card: BingoCard): List<PlayerProgress>? {
        if (objective !is BingoObjective.SomeOfEntry || !objective.isCarried || objective.valueMin <= 1) return null
        return team.players.map { player ->
            val entries = objective.playersCounted[player.uuid].orEmpty()
                .mapNotNull { card.objectives[it] }
                .map { toProgressEntry(it) }
            PlayerProgress(player.profile, entries.size.coerceAtMost(objective.valueMin), objective.valueMin, entries)
        }
    }

    private fun toProgressEntry(inner: BingoObjective): ProgressEntry {
        // stats sub-goals (e.g. "killed zombie") are identified by their statistic
        val thingId = (inner as? BingoObjective.StatsEntry)?.data?.statName ?: inner.id
        return ProgressEntry(thingId, innerName(inner), 1, false, innerIcon(inner), isItemObjective(inner))
    }

    /**
     * Which things the [team] has done so far for a counting goal (e.g. the animals bred for "Breed 6 Unique
     * Animals"), or null for goals that don't count distinct things.
     */
    internal fun getProgressDetails(team: BingoTeam, objective: BingoObjective, card: BingoCard): List<ProgressEntry>? {
        return when (objective) {
            is BingoObjective.SomeOfEntry -> {
                if (objective.valueMin <= 1) return null
                // the same inner objectives that SomeOfObjectiveManager counts towards completion
                objective.teamsCounted[team.key].orEmpty()
                    .mapNotNull { card.objectives[it] }
                    .map { toProgressEntry(it) }
            }
            is BingoObjective.ScoreboardEntry -> {
                val details = progressDetails.get(team.players.map { it.uuid }, objective.data.scoreboardName)
                    ?: return null
                details.values.map { (id, count) ->
                    // advancement ids contain a path ("minecraft:story/mine_stone"), registry ids don't
                    val isAdvancement = '/' in id
                    val isItem = objective.data.scoreboardName in itemScoreboards
                    val name = if (isAdvancement) advancementName(id) else registryName(id, isItem)
                    val icon = if (isAdvancement) advancementManager.getAdvancement(minecraftServer, id)?.displayIcon
                        else registryIcon(id, isItem)
                    ProgressEntry(id, name, count, details.showCounts, icon, isItem)
                }
            }
            is BingoObjective.AdvancementEntry -> {
                val advancement = objective.advancement ?: return null
                if (advancement.requirementCount <= 1) return null
                team.players
                    .mapNotNull { playerManager.getPlayer(it.uuid) }
                    .flatMap { advancementManager.getCompletedCriteria(it.player, advancement) }
                    .distinct()
                    .map { ProgressEntry(it, registryName(it), 1, false, registryIcon(it)) }
            }
            else -> null
        }
    }

    private val maxProgressItems = 40

    /** A heading (e.g. "Steve 5/12") and the player's items */
    private fun toProgressItems(player: PlayerProgress): List<CardTile.ProgressItem> {
        val color = if (player.count >= player.target) Formatting.GREEN else Formatting.GOLD
        val heading = textProvider.empty()
            .append(textProvider.player(player.profile.uuid)?.let { textProvider.empty().append(it).append(" ") } ?: textProvider.empty())
            .append(textProvider.literal(player.profile.name))
            .append(textProvider.literal("  ${player.count}/${player.target}").formatted(color))
        return listOf(CardTile.ProgressItem.header(heading)) + toProgressItems(player.entries)
    }

    private fun toProgressItems(entries: List<ProgressEntry>): List<CardTile.ProgressItem> {
        return entries.take(maxProgressItems).map { entry ->
            val name = entry.name.copy()
            if (entry.showCount) name.append(" ×${entry.count}")
            CardTile.ProgressItem(item = entry.icon, name = name, entityId = entry.entityId)
        }
    }

    private fun formatProgressMore(entries: List<ProgressEntry>): List<IText> {
        val more = entries.size - maxProgressItems
        return if (more > 0) listOf(textProvider.string(StringKey.CardObjectiveMore, more).formatted(Formatting.DARK_GRAY))
            else emptyList()
    }

    /**
     * Returns the live (count, target) progress of a counting goal for the [team],
     * e.g. (37, 100) for "Craft 100 Unique Items" - or null for goals that aren't counted.
     */
    internal fun getProgressCount(team: BingoTeam, objective: BingoObjective, card: BingoCard): Pair<Int, Int>? {
        fun fromProgress(target: Int, scale: Int = 1): Pair<Int, Int>? {
            val scaledTarget = target / scale
            if (scaledTarget <= 1) return null
            val count = when {
                objective.hasTeamAchieved(team.key) -> scaledTarget
                // round: the progress is a float fraction (e.g. 53/100 * 100 = 52.99998)
                else -> Math.round(objective.getProgress(team.key) * target) / scale
            }
            return Pair(count.coerceIn(0, scaledTarget), scaledTarget)
        }

        return when (objective) {
            is BingoObjective.SomeOfEntry -> {
                if (objective.valueMin <= 1) return null
                val count = when {
                    objective.hasTeamAchieved(team.key) -> objective.valueMin
                    else -> objective.teamsCounted[team.key].orEmpty().size
                }
                Pair(count.coerceAtMost(objective.valueMin), objective.valueMin)
            }
            is BingoObjective.ScoreboardEntry -> fromProgress(objective.valueMin)
            // advancements with several required criteria, e.g. "Visit All Nether Biomes" (x / 5)
            is BingoObjective.AdvancementEntry -> {
                val target = objective.advancement?.requirementCount ?: return null
                if (target <= 1) return null
                val count = when {
                    objective.hasTeamAchieved(team.key) -> target
                    else -> Math.round(objective.getProgress(team.key) * target)
                }
                Pair(count.coerceIn(0, target), target)
            }
            is BingoObjective.ItemEntry -> fromProgress(objective.itemCount)
            is BingoObjective.StatsEntry -> {
                // display damage in hearts-points (stat is in tenths) and distances in meters (stat is in cm)
                val statName = objective.data.statName.orEmpty()
                val scale = when {
                    statName.endsWith("damage_taken") || statName.endsWith("damage_dealt") -> 10
                    statName.endsWith("_one_cm") -> 100
                    else -> 1
                }
                fromProgress(objective.valueMin, scale)
            }
            else -> null
        }
    }

    private fun getMapName(team: BingoTeam?, playerName: Boolean = false): IText {
        return team?.getName(
            textProvider,
            playerName = playerName,
            symbol = false,
            bracketed = false,
            teamNameKey = StringKey.CardTeamCardTitle
        )
            ?.resetStyle()
            ?: textProvider.string(StringKey.CardPreviewCard)
    }

    private fun getMapView(team: BingoTeam?): CardView {
        val card = team?.let { state.getCard(it) }
            ?: state.getActiveCard()

        return CardView(
            teamKey = team?.key,
            display = CardDisplay(
                teamColor = team?.mapColor,
                teamName = getMapName(team),
                players = team?.players?.map { it.profile } ?: emptyList(),
            ),
            tiles = card.entries
                .map { entry ->
                    val goal = card.objectives[entry.objectiveId]
                    goal?.let { getTileState(team, entry, it, card) }
                        ?: CardTile.EMPTY
                }
                .toMutableList(),
        )
    }

    fun updateCard(
        team: BingoTeam?,
        forceNotFlashing: Boolean = false,
    ) {
        val card = team?.let { state.getCard(it) }
            ?: state.getActiveCard()

        var currentView = getMapView(team)
        val map = team?.let { teamService.getTeamMap(it) } ?: state.getPreviewMap(mapService)

        if (forceNotFlashing) {
            currentView = currentView.copy(
                tiles = map.view?.tiles?.map {
                    it.copy(isFlashingOnMap = false)
                }.orEmpty().toMutableList(),
            )
        }

        // Determine which tiles have been changed since the last update
        val changedTiles = currentView.tiles
            .withIndex()
            .filter { (i, tile) -> tile != map.view?.tiles?.getOrNull(i) }
            .map { it.index }

        if (changedTiles.isEmpty())
            return

        // Re-draw changed tiles on the vanilla map
        map.view = currentView
        mapRenderService.update(team, map, changedTiles)

        val cardTilesPacket = CardTilesPacket(
            teamKey = team?.key,
            tiles = changedTiles.associateWith {
                currentView.tiles[it]
            },
            // prevent flickering items when messing with the lobby menu (PREGAME)
            // or when the card is rerolled (card.ticks)
            shouldNotify = state.state == GameState.PLAYING && card.ticks > 3 && !forceNotFlashing,
        )

        val players = playerManager.getPlayers()
            .filter { isViewingCard(it, team) }

        for (player in players) {
            when {
                packets.cardTilesV1.send(player, cardTilesPacket) -> {}
            }
        }
    }

    fun openCard(player: IPlayerHandle) {
        val team = teamService.getPlayerTeam(player)

        if (packets.cardOpenV1.send(player, CardOpenPacket(team?.key)))
            return

        val view = when {
            !isViewingCard(player, team) -> null
            team == null -> state.previewMap?.view
            else -> team.map?.view
        }

        if (view == null) {
            player.sendHotbarMessage(textProvider.string(StringKey.CardNoCards))
            return
        }

        containerMenuFactory.createInventory(
            inventory = CardInventory(view, itemStackFactory, textProvider),
            name = textProvider.string(StringKey.CardTitle),
            isInteractable = false,
            onClose = {},
        ).let { player.openMenu(it) }
    }
}