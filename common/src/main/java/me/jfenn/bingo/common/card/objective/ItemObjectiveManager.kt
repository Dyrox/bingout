package me.jfenn.bingo.common.card.objective

import me.jfenn.bingo.common.NBT_BINGO_IGNORE
import me.jfenn.bingo.common.card.BingoCard
import me.jfenn.bingo.common.card.CardGeneratorState
import me.jfenn.bingo.common.card.data.ObjectiveData
import me.jfenn.bingo.common.card.data.rootObjectives
import me.jfenn.bingo.common.card.objective.display.Decoration
import me.jfenn.bingo.common.card.objective.display.ObjectiveDisplay
import me.jfenn.bingo.common.card.objective.display.ObjectiveDisplay.Companion.FORMAT_COUNT
import me.jfenn.bingo.common.card.objective.display.ObjectiveDisplay.Companion.FORMAT_MIN
import me.jfenn.bingo.common.card.objective.display.ObjectiveDisplayService
import me.jfenn.bingo.common.data.ScopedData
import me.jfenn.bingo.common.state.BingoState
import me.jfenn.bingo.common.utils.InventoryVisitor
import me.jfenn.bingo.common.utils.allHeldStacks
import me.jfenn.bingo.common.utils.carriedStacks
import me.jfenn.bingo.common.utils.visitInventories
import me.jfenn.bingo.platform.IPlayerHandle
import me.jfenn.bingo.platform.item.IItemStack
import me.jfenn.bingo.platform.item.IItemStackComponentOps
import me.jfenn.bingo.platform.item.IItemStackFactory
import net.minecraft.server.MinecraftServer
import org.slf4j.Logger
import java.time.Instant
import kotlin.math.max

internal class ItemObjectiveManager(
    private val log: Logger,
    private val server: MinecraftServer,
    private val state: BingoState,
    private val itemStackFactory: IItemStackFactory,
    private val componentOps: IItemStackComponentOps,
    private val data: ScopedData,
    private val objectiveDisplayService: ObjectiveDisplayService,
    private val objectiveService: ObjectiveService,
): IObjectiveManager {
    override fun list(): Iterable<String> {
        val dataKeys = data.objectives.rootObjectives
            .filter { (_, it) -> it is ObjectiveData.Item }
            .map { it.key }
        return itemStackFactory.listItems(server) + dataKeys
    }

    override fun listExcludedIds(): Iterable<String> {
        return objectiveService.getAllTeamPlayers()
            .flatMap { (_, player) -> player.allHeldStacks() }
            .map { it.identifier.toString() }
            .asIterable()
    }

    override fun find(id: String, state: CardGeneratorState): BingoObjective.ItemEntry? {
        // If the objective is a data ID
        (data.objectives[id] as? ObjectiveData.Item)
            ?.let { data ->
                BingoObjective.ItemEntry(
                    id = id,
                    data = data,
                    itemCount = data.count.resolve(state),
                )
            }
            ?.takeIf { init(it, isDataObjective = true) }
            ?.let { return it }

        // If the objective is a direct item identifier
        return BingoObjective.ItemEntry(
            id = id,
            data = ObjectiveData.Item(item = id),
        ).takeIf { init(it) }
    }

    private fun init(objective: BingoObjective, isDataObjective: Boolean = false): Boolean {
        if (objective !is BingoObjective.ItemEntry) return false

        val stack = try {
            if (!itemStackFactory.isEnabledInWorld(objective.itemId, server))
                throw IllegalArgumentException()

            itemStackFactory.createStack(objective.itemId, count = objective.itemCount)
        } catch (e: Throwable) {
            if (isDataObjective) {
                log.objectiveError(objective.id, "Item ${objective.itemId} could not be found.")
            }
            return false
        }

        val isComponentsSuccessful = objective.itemComponents?.let { componentOps.setComponentsString(stack, it) } ?: true

        if (!isComponentsSuccessful) {
            log.objectiveError(objective.id, "Item ${objective.itemId} NBT failed to parse")
            return false
        }

        objective.itemStack = stack
        objective.itemCount = objective.itemCount.coerceIn(1, stack.maxCount)

        val display = ObjectiveDisplay.Resolved(
            name = stack.displayName.copy()
                .append(if (objective.itemCount > 1) " x${objective.itemCount}" else ""),
            item = stack,
            decoration = when {
                !objective.itemComponents.isNullOrEmpty() -> Decoration.ADVANCEMENT
                else -> Decoration.NONE
            },
        )
        objective.display = objectiveDisplayService.resolve(
            id = objective.id,
            data = objective.data.display,
            fallback = display,
            substitutions = mapOf(
                FORMAT_COUNT to objective.itemCount.toString(),
                FORMAT_MIN to objective.itemCount.toString(),
            )
        )

        return true
    }

    override fun init(card: BingoCard) {
        for (goal in card.objectivesByInstance<BingoObjective.ItemEntry>()) {
            if (!init(goal)) {
                log.objectiveError(goal.id, "Unable to find item '${goal.itemId}'")
            }
        }
    }

    private fun canSatisfyPartial(stack: IItemStack, objective: BingoObjective.ItemEntry) : Boolean {
        val objectiveStack = objective.itemStack ?: return false
        return stack.item == objectiveStack.item &&
                !stack.hasCustomTag(NBT_BINGO_IGNORE) &&
                componentOps.isDataOverlapping(stack, components = objective.itemComponents)
    }

    private fun countSatisfied(stacks: List<IItemStack>, objective: BingoObjective.ItemEntry) : Int {
        val count = stacks
            .filter { canSatisfyPartial(it, objective) }
            .sumOf { it.count }

        return count
    }

    fun confiscateScoredItem(
        player: IPlayerHandle,
        objective: BingoObjective.ItemEntry,
    ) {
        // Confiscate item stacks until the objective requirements are met
        var countRemaining = objective.itemCount

        visitInventories(player.allInventories) { stack ->
            if (countRemaining <= 0) return@visitInventories InventoryVisitor.BREAK
            if (!canSatisfyPartial(stack, objective)) return@visitInventories InventoryVisitor.SKIP

            val newCount = stack.count - countRemaining
            if (newCount < 0) {
                // the entire stack is consumed, and there are remaining items to confiscate
                countRemaining -= stack.count
                stack.count = 0
                InventoryVisitor.MODIFY
            } else {
                // there are no remaining items to confiscate
                countRemaining = 0
                stack.count = newCount
                InventoryVisitor.BREAK
            }
        }
    }

    /** Updates [BingoObjective.ItemEntry.playersCarrying] for the goals whose items must all be on the player */
    private fun tickCarried(card: BingoCard, now: Instant) {
        val objectives = card.objectivesByInstance<BingoObjective.SomeOfEntry>()
            .filter { it.isCarried }
            .flatMap { it.someOfObjectives }
            .distinct()
            .mapNotNull { card.objectives[it] as? BingoObjective.ItemEntry }
        if (objectives.isEmpty()) return

        for ((team, player) in objectiveService.getTeamPlayers(card)) {
            val stacks = player.carriedStacks().toList()
            for (objective in objectives) {
                if (countSatisfied(stacks, objective) >= objective.itemCount) {
                    objective.playersCarrying.getOrPut(player.uuid) {
                        BingoObjectiveCapture(team = team.key, player = player.profile, instant = now)
                    }
                } else {
                    objective.playersCarrying.remove(player.uuid)
                }
            }
        }
    }

    override fun tick(card: BingoCard) {
        val now = state.updatedAt ?: Instant.MIN

        val playersToItems = objectiveService.getTeamPlayers(card)
            .map { (team, player) ->
                val inventory = player.allHeldStacks().toList()
                Triple(team, player, inventory)
            }

        for (objective in card.objectivesByInstance<BingoObjective.ItemEntry>()) {
            objectiveService.updateTeamsOnceAchieved(objective)

            // team progress is recalculated on each tick...
            objective.teamsProgress.clear()
        }

        // first, we need to check that each player still has all their items
        // and remove them from playersHolding if not
        for (objective in card.objectivesByInstance<BingoObjective.ItemEntry>()) {
            // If the objective is permanent, the objective should remain captured
            if (objective.data.permanent)
                continue

            for ((_, player, inventory) in playersToItems) {
                // if the player has no objectives to lose, skip
                if (!objective.playersHolding.containsKey(player.uuid)) continue

                val count = countSatisfied(inventory, objective)

                // if the player does not have the item anymore, mark it lost
                if (count < objective.itemCount) {
                    objective.playersHolding.remove(player.uuid)
                }
            }
        }

        for ((team, player, inventory) in playersToItems) {
            // check inventory for new collected items
            val objectives = inventory.asSequence()
                .map { it.identifier.toString() }
                .distinct()
                .flatMap { card.itemObjectives[it] ?: emptyList() }

            for (objective in objectives) {
                // count the number of items in the player's inventory that can satisfy this objective
                val count = countSatisfied(inventory, objective)

                // if the item hasn't been achieved and can be satisfied, mark it as collected
                if (count > 0) {
                    objective.teamsSeen += team.key
                } else {
                    continue
                }

                val progress = count / objective.itemCount.coerceAtLeast(1).toFloat()
                objective.teamsProgress.compute(team.key) { _, prev -> max(prev ?: 0f, progress) }

                if (count < objective.itemCount)
                    continue

                if (!objective.playersHolding.containsKey(player.uuid)) {
                    objective.playersHolding[player.uuid] = BingoObjectiveCapture(
                        team = team.key,
                        player = player.profile,
                        instant = now,
                    )
                }
            }
        }

        tickCarried(card, now)

        for (objective in card.objectivesByInstance<BingoObjective.ItemEntry>()) {
            val players = objectiveService.getPlayers(
                card = card,
                playersHolding = objective.playersHolding,
                players = objective.players,
            ).toMutableMap()
            val teams = objectiveService.getTeams(
                players = players
            ).toMutableSet()

            objectiveService.update(
                objective = objective,
                players = players,
                teams = teams,
            )
        }
    }
}