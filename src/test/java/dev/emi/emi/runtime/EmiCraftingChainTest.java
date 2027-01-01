package dev.emi.emi.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

import dev.emi.emi.TestBootstrap;
import dev.emi.emi.api.recipe.EmiRecipe;
import dev.emi.emi.api.recipe.EmiResolutionRecipe;
import dev.emi.emi.api.stack.EmiIngredient;
import dev.emi.emi.api.stack.EmiStack;
import dev.emi.emi.api.stack.ItemEmiStack;
import dev.emi.emi.api.stack.ListEmiIngredient;
import dev.emi.emi.api.stack.TagEmiIngredient;
import dev.emi.emi.bom.BoM;
import dev.emi.emi.stack.EmiItemKey;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;

class EmiCraftingChainTest {
    // 普通 JUnit 没有物品驻留键的 Mixin，同一物品仍须共用同一个键。
    private final Reference2ObjectOpenHashMap<Item, EmiItemKey> keys = new Reference2ObjectOpenHashMap<>();

    @BeforeAll
    static void bootstrap() {
        TestBootstrap.init();
    }

    @Test
    void keepsBothTargetRecipesAndTheirDistinctInputs() {
        var first = recipe(List.of(stack(Items.STONE)), stack(Items.BRICK));
        var second = recipe(List.of(stack(Items.CLAY_BALL)), stack(Items.BRICK));
        var plan = EmiCraftingChain.calculate(List.of(first, second));

        assertEquals(2, plan.outputs().getFirst().amount());
        assertEquals(1, plan.memberSummaries().get(first).batches());
        assertEquals(1, plan.memberSummaries().get(second).batches());
        assertEquals(2, plan.rawInputs().size());
    }

    @Test
    void firstSupplierCoversExtraDemandAfterEachRecipeMeetsItsTarget() {
        var first = recipe(List.of(), stack(Items.BRICK));
        var second = recipe(List.of(), stack(Items.BRICK));
        var demand = new EmiFavorite(stack(Items.BRICK).setAmount(5), null);
        var plan = EmiCraftingChain.calculate(List.of(first, second, demand));

        assertEquals(5, plan.outputs().getFirst().amount());
        assertEquals(4, plan.memberSummaries().get(first).batches());
        assertEquals(1, plan.memberSummaries().get(second).batches());
    }

    @Test
    void explicitDemandOverridesTheBookmarkOfASingleSupplier() {
        var target = recipe(List.of(), stack(Items.BRICK).setAmount(2));
        target.setAmount(10);
        var demand = new EmiFavorite(stack(Items.BRICK).setAmount(3), null);
        var plan = EmiCraftingChain.calculate(List.of(target, demand));

        assertEquals(2, plan.memberSummaries().get(target).batches());
        assertEquals(1, plan.remainders().getFirst().amount());
    }

    @Test
    void keepsExactBatchCountsForLargeIntegerTargets() {
        long amount = (1L << 54) + 1;
        var target = recipe(List.of(), stack(Items.BRICK));
        target.setAmount(amount);
        var plan = EmiCraftingChain.calculate(List.of(target));

        assertEquals(amount, plan.memberSummaries().get(target).batches());
        assertTrue(plan.rawInputs().isEmpty());
    }

    @Test
    void roundsExpectedInputsAndByproductsOnceAcrossRecipes() {
        var first = recipe(List.of(stack(Items.COAL).setChance(0.5f)),
                stack(Items.BRICK), stack(Items.STICK).setChance(0.5f));
        var second = recipe(List.of(stack(Items.COAL).setChance(0.5f)),
                stack(Items.STONE), stack(Items.STICK).setChance(0.5f));
        var plan = EmiCraftingChain.calculate(List.of(first, second));

        assertAll(
                () -> assertEquals(1, plan.rawInputs().getFirst().amount()),
                () -> assertEquals(1, plan.remainders().getFirst().amount()));
    }

    @Test
    void preservesLargeIntegerAmountsWhenCombiningChances() {
        long large = (1L << 54) + 1;
        var first = recipe(List.of(), stack(Items.BRICK), stack(Items.STICK).setAmount(large));
        var second = recipe(List.of(), stack(Items.STONE), stack(Items.STICK).setChance(0.5f));
        assertEquals(large + 1, EmiCraftingChain.calculate(List.of(first, second)).remainders().getFirst().amount());
    }

    @Test
    void recyclingDoesNotCreateAdditionalDemandForIntermediateOutputs() {
        var target = recipe(List.of(stack(Items.STONE).setAmount(9)), stack(Items.BRICK).setAmount(10));
        target.setAmount(100);
        var cycle = recipe(List.of(stack(Items.BRICK)), stack(Items.STONE));
        var plan = EmiCraftingChain.calculate(List.of(target, cycle));

        assertTrue(plan.rawInputs().isEmpty());
        assertEquals(100, plan.memberSummaries().get(target).batches());
        assertEquals(900, plan.memberSummaries().get(cycle).batches());
    }

    @Test
    void keepsExactIntermediateBatchesWhenTheLastBatchIsPartiallyUsed() {
        long amount = (1L << 54) + 1;
        var intermediate = recipe(List.of(), stack(Items.STONE).setAmount(2));
        var target = recipe(List.of(stack(Items.STONE)), stack(Items.BRICK));
        target.setAmount(amount);
        var plan = EmiCraftingChain.calculate(List.of(intermediate, target));

        assertEquals(Math.ceilDiv(amount, 2L), plan.memberSummaries().get(intermediate).batches());
        assertTrue(plan.rawInputs().isEmpty());
        assertEquals(1, plan.remainders().getFirst().amount());
    }

    @Test
    void keepsSingleUnitNetYieldOfLargeIntegerRecipe() {
        long consumed = 1L << 54;
        var supplier = recipe(List.of(stack(Items.STONE).setAmount(consumed)), stack(Items.STONE).setAmount(consumed + 1));
        var target = recipe(List.of(stack(Items.STONE)), stack(Items.BRICK));
        var plan = EmiCraftingChain.calculate(List.of(supplier, target));

        assertEquals(1, plan.memberSummaries().get(supplier).batches());
        assertTrue(plan.rawInputs().isEmpty());
        assertTrue(plan.remainders().isEmpty());
    }

    @Test
    void keepsEachIndependentRecyclingTargetAlongsideAnUnrelatedRecipe() {
        var unrelated = recipe(List.of(stack(Items.COAL)), stack(Items.STICK));
        var first = recipe(List.of(stack(Items.STONE), stack(Items.COAL)), stack(Items.BRICK).setAmount(2));
        var firstLoop = recipe(List.of(stack(Items.BRICK)), stack(Items.STONE));
        var second = recipe(List.of(stack(Items.CLAY_BALL)), stack(Items.DIAMOND).setAmount(2));
        var secondLoop = recipe(List.of(stack(Items.DIAMOND)), stack(Items.CLAY_BALL));
        var plan = EmiCraftingChain.calculate(List.of(unrelated, first, second, firstLoop, secondLoop));

        assertEquals(3, plan.outputs().size());
        assertEquals(2, plan.memberSummaries().get(first).batches());
        assertEquals(2, plan.memberSummaries().get(second).batches());
        assertEquals(3, plan.rawInputs().getFirst().amount());
    }

    @Test
    void keepsExplicitSelectionWhenOnlyAnAlternativeIsProduced() {
        var oak = stack(Items.OAK_PLANKS);
        var birch = stack(Items.BIRCH_PLANKS);
        var tag = mock(EmiTagKey.class);
        when(tag.raw()).thenReturn(ItemTags.PLANKS);
        when(tag.id()).thenReturn(ItemTags.PLANKS.location());
        try (var tags = mockStatic(EmiTagKey.class); var choices = mockStatic(BoM.class)) {
            tags.when(() -> EmiTagKey.of(ItemTags.PLANKS)).thenReturn(tag);
            var planks = new TagEmiIngredient(ItemTags.PLANKS, List.of(oak, birch), 1);
            var target = recipe(List.of(planks), stack(Items.STICK));
            var source = recipe(List.of(stack(Items.BIRCH_LOG)), birch);
            choices.when(() -> BoM.getRecipe(planks)).thenReturn(new EmiResolutionRecipe(planks, oak));
            var plan = EmiCraftingChain.calculate(List.of(target, source));
            var selected = plan.steps().getFirst().inputs().getFirst().ingredient().getEmiStacks();
            assertEquals(1, selected.size());
            assertTrue(selected.getFirst().isStrictEqual(oak));
        }
    }

    @Test
    void countsContainersReturnedByTheSelectedIngredient() {
        var water = stack(Items.WATER_BUCKET).setRemainder(stack(Items.BUCKET));
        var milk = stack(Items.MILK_BUCKET).setRemainder(stack(Items.BUCKET));
        try (var choices = mockStatic(BoM.class)) {
            var input = new ListEmiIngredient(List.of(water, milk), 2);
            var target = recipe(List.of(input), stack(Items.CAKE));
            var plan = EmiCraftingChain.calculate(List.of(target));
            assertEquals(2, plan.remainders().getFirst().amount());
            milk.setRemainder(EmiStack.EMPTY);
            assertTrue(EmiCraftingChain.calculate(List.of(target)).remainders().isEmpty());
            choices.when(() -> BoM.getRecipe(input)).thenReturn(new EmiResolutionRecipe(input, water));
            var selected = EmiCraftingChain.calculate(List.of(target));
            assertEquals(2, selected.remainders().getFirst().amount());
            var consumer = recipe(List.of(stack(Items.BUCKET).setAmount(2)), stack(Items.STONE));
            var reused = EmiCraftingChain.calculate(List.of(target, consumer));
            assertTrue(reused.remainders().isEmpty());
            assertEquals(1, reused.rawInputs().size());
            assertTrue(reused.rawInputs().getFirst().ingredient().getEmiStacks().getFirst().isStrictEqual(water));
        }
    }

    @Test
    void reusesByproductsRegardlessOfTargetOrder() {
        var book = recipe(List.of(stack(Items.PAPER)), stack(Items.BOOK));
        var bow = recipe(List.of(stack(Items.STRING)), stack(Items.BOW));
        var both = recipe(List.of(stack(Items.IRON_INGOT)), stack(Items.PAPER), stack(Items.STRING));
        var extra = recipe(List.of(stack(Items.WHEAT)), stack(Items.STRING));
        for (var order : List.of(List.of(book, bow, both, extra), List.of(bow, book, both, extra))) {
            var plan = EmiCraftingChain.calculate(order);
            assertEquals(1, plan.rawInputs().size());
            assertTrue(plan.remainders().isEmpty());
            assertEquals(0, plan.memberSummaries().get(extra).batches());
            assertEquals(1, plan.memberSummaries().get(both).batches());
        }
    }

    @Test
    void trimsOnlySurplusBatchesAndReleasesTheirUpstreamInputs() {
        var book = recipe(List.of(stack(Items.PAPER)), stack(Items.BOOK));
        var bow = recipe(List.of(stack(Items.STRING).setAmount(3)), stack(Items.BOW));
        var both = recipe(List.of(stack(Items.IRON_INGOT)), stack(Items.PAPER), stack(Items.STRING).setAmount(2));
        var extra = recipe(List.of(stack(Items.WHEAT)), stack(Items.STRING));
        var upstream = recipe(List.of(stack(Items.WHEAT_SEEDS)), stack(Items.WHEAT));
        var plan = EmiCraftingChain.calculate(List.of(bow, book, both, extra, upstream));

        assertEquals(1, plan.memberSummaries().get(extra).batches());
        assertEquals(1, plan.memberSummaries().get(upstream).batches());
        assertTrue(plan.remainders().isEmpty());
    }

    @Test
    void keepsBalancedChainWhenAnotherCycleCannotConverge() {
        var target = recipe(List.of(stack(Items.STONE).setAmount(9)), stack(Items.BRICK).setAmount(10));
        target.setAmount(100);
        var cycle = recipe(List.of(stack(Items.BRICK)), stack(Items.STONE));
        var a = recipe(List.of(stack(Items.DIRT)), stack(Items.COAL));
        var b = recipe(List.of(stack(Items.COAL)), stack(Items.DIRT));
        var control = EmiCraftingChain.calculate(List.of(target, cycle));
        var both = EmiCraftingChain.calculate(List.of(target, cycle, a, b));
        long normal = control.memberSummaries().get(target).batches();
        long mixed = both.memberSummaries().get(target).batches();
        assertEquals(100, normal);
        assertEquals(normal, mixed);
    }

    @Test
    void movesOnlyTheDraggedRecipeWithTheSameOutput() {
        var first = recipe(List.of(stack(Items.STONE)), stack(Items.BRICK));
        var second = recipe(List.of(stack(Items.CLAY_BALL)), stack(Items.BRICK));
        var anchor = recipe(List.of(stack(Items.COAL)), stack(Items.DIRT));
        EmiFavorites.favorites.addAll(List.of(first, second, anchor));
        try (var data = mockStatic(EmiPersistentData.class)) {
            assertTrue(EmiFavoriteGroups.mergeIntoGroup(first, second, false));
            assertTrue(EmiFavoriteGroups.mergeIntoGroup(second, anchor, false));
            var group = EmiFavoriteGroups.groupOf(anchor);
            assertNotNull(group);
            assertSame(group, EmiFavoriteGroups.groupOf(first));
            assertSame(group, EmiFavoriteGroups.groupOf(second));
            EmiFavoriteGroups.removeFromGroupAndMove(second, 3);
            assertSame(group, EmiFavoriteGroups.groupOf(first));
            assertNull(EmiFavoriteGroups.groupOf(second));
        } finally {
            EmiFavorites.clear();
        }
    }

    private EmiStack stack(Item item) {
        return ItemEmiStack.ofKey(keys.computeIfAbsent(item, (Item value) -> new EmiItemKey(value, null)), 1);
    }

    private static EmiFavorite recipe(List<EmiIngredient> inputs, EmiStack... outputs) {
        var recipe = mock(EmiRecipe.class);
        when(recipe.getInputs()).thenReturn(inputs);
        when(recipe.getOutputs()).thenReturn(List.of(outputs));
        return new EmiFavorite(outputs[0].copy(), recipe);
    }
}
