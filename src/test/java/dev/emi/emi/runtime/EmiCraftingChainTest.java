package dev.emi.emi.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

import dev.emi.emi.TestBootstrap;
import dev.emi.emi.api.recipe.EmiRecipe;
import dev.emi.emi.api.stack.EmiIngredient;
import dev.emi.emi.api.stack.EmiStack;
import dev.emi.emi.api.stack.ItemEmiStack;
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
