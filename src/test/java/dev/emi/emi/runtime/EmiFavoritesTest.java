package dev.emi.emi.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import it.unimi.dsi.fastutil.objects.Reference2LongLinkedOpenHashMap;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.Items;

import dev.emi.emi.TestBootstrap;
import dev.emi.emi.api.EmiHooks;
import dev.emi.emi.api.recipe.EmiRecipe;
import dev.emi.emi.api.stack.Comparison;
import dev.emi.emi.stack.EmiItemKey;
import dev.emi.emi.api.stack.EmiStack;
import dev.emi.emi.api.stack.ItemEmiStack;
import dev.emi.emi.api.stack.serializer.EmiIngredientSerializer;
import dev.emi.emi.bom.MaterialNode;

class EmiFavoritesTest {
    @BeforeAll
    static void bootstrap() {
        TestBootstrap.init();
    }

    @AfterEach
    void clearFavorites() {
        EmiFavorites.clear();
    }

    @Test
    void clearAndLoadEachNotifyOnceAfterClearingTheVisibleList() {
        try (var hooks = mockStatic(EmiHooks.class)) {
            var favorite = new EmiFavorite(ItemEmiStack.ofKey(new EmiItemKey(Items.STICK, null), 1), null);
            EmiFavorites.favorites.add(favorite);
            EmiFavoriteGroups.onFavoritesMutated();
            hooks.when(EmiHooks::onFavoritesChanged).thenAnswer(call -> {
                assertTrue(EmiFavorites.favorites.isEmpty());
                assertTrue(EmiFavorites.favoriteSidebar.isEmpty());
                return null;
            });
            EmiFavorites.clear();
            hooks.verify(EmiHooks::onFavoritesChanged);
            EmiFavorites.favorites.add(favorite);
            EmiFavorites.load(new JsonArray());
            hooks.verify(EmiHooks::onFavoritesChanged, times(2));
        }
    }

    @Test
    void regroupingAndDisbandingPreservesTheUnderlyingFavorites() {
        var first = new EmiFavorite(ItemEmiStack.ofKey(new EmiItemKey(Items.STONE, null), 1), null);
        var second = new EmiFavorite(ItemEmiStack.ofKey(new EmiItemKey(Items.STICK, null), 1), null);
        EmiFavorites.favorites.addAll(List.of(first, second));
        try (var data = mockStatic(EmiPersistentData.class)) {
            assertTrue(EmiFavoriteGroups.mergeIntoGroup(first, second, false));
            var group = EmiFavoriteGroups.groupOf(first);
            assertSame(group, EmiFavoriteGroups.groupOf(second));
            EmiFavoriteGroups.toggleCollapsed(group);
            assertEquals(List.of(first), EmiFavoriteGroups.displayFavorites());
            assertEquals(2, EmiFavorites.favorites.size());
            EmiFavoriteGroups.disbandGroup(group);
            assertTrue(EmiFavoriteGroups.groups().isEmpty());
            assertEquals(List.of(first, second), EmiFavoriteGroups.displayFavorites());
            data.verify(EmiPersistentData::save, times(3));
        }
    }

    @Test
    void droppingAnItemOntoSearchFavoritesPreservesGroupedAmounts() {
        var incoming = ItemEmiStack.ofKey(new EmiItemKey(Items.STONE, null), 1);
        var grouped = new EmiFavorite(incoming.copy().setAmount(17), null);
        var anchor = new EmiFavorite(ItemEmiStack.ofKey(new EmiItemKey(Items.STICK, null), 1), null);
        EmiFavorites.favorites.addAll(List.of(grouped, anchor));
        try (var data = mockStatic(EmiPersistentData.class); var serializer = mockStatic(EmiIngredientSerializer.class)) {
            serializer.when(() -> EmiIngredientSerializer.getDeserialized(any())).thenReturn(incoming);
            assertTrue(EmiFavoriteGroups.mergeIntoGroup(anchor, grouped, false));
            EmiFavorites.addFavoriteAt(incoming, 0);
            EmiFavorites.addFavoriteAt(incoming, 0);
            assertEquals(3, EmiFavorites.favorites.size());
            assertNotNull(EmiFavoriteGroups.groupOf(grouped));
            assertEquals(17, grouped.getAmount());
            assertNull(EmiFavoriteGroups.groupOf(EmiFavorites.favorites.getFirst()));
        }
    }

    @Test
    void oldFavoritesAndInvalidGroupMetadataRemainReadable() {
        var entries = JsonParser.parseString("""
                [{"stack":"stone","group":0},{"stack":"stick","group":0},{"stack":"brick","group":0.5}]
                """).getAsJsonArray();
        var meta = JsonParser.parseString("""
                [{"chain":[],"collapsed":{},"single":1}]
                """).getAsJsonArray();
        try (var serializer = mockStatic(EmiIngredientSerializer.class)) {
            serializer.when(() -> EmiIngredientSerializer.getDeserialized(any())).thenReturn(
                    ItemEmiStack.ofKey(new EmiItemKey(Items.STONE, null), 1),
                    ItemEmiStack.ofKey(new EmiItemKey(Items.STICK, null), 1),
                    ItemEmiStack.ofKey(new EmiItemKey(Items.BRICK, null), 1));
            EmiFavorites.load(entries, meta, true);
            var group = EmiFavoriteGroups.groups().getFirst();
            assertFalse(group.isCollapsed());
            assertFalse(group.isCraftingChain());
            assertEquals(2, group.members().size());
            assertNull(EmiFavoriteGroups.groupOf(EmiFavorites.favorites.getLast()));
            assertTrue(EmiFavoriteGroups.isCalculateAll());

            EmiFavorites.load(JsonParser.parseString("[{\"stack\":\"brick\"}]").getAsJsonArray());
            assertEquals(1, EmiFavoriteGroups.displayFavorites().size());
            assertTrue(EmiFavoriteGroups.groups().isEmpty());
            assertFalse(EmiFavoriteGroups.isCalculateAll());
        }
    }

    @Test
    void favoriteShortcutRemovesAnExistingItemFavoriteAndPersistsTheChange() {
        var favorite = new EmiFavorite(ItemEmiStack.ofKey(new EmiItemKey(Items.STONE, null), 1), null);
        EmiFavorites.favorites.add(favorite);

        try (var data = mockStatic(EmiPersistentData.class); var hooks = mockStatic(EmiHooks.class)) {
            EmiFavorites.addFavorite(favorite);

            assertTrue(EmiFavorites.favorites.isEmpty());
            data.verify(EmiPersistentData::save);
            hooks.verify(EmiHooks::onFavoritesChanged);
        }
    }

    @Test
    void favoriteShortcutRemovesAnExistingCustomResourceFavorite() {
        var favorite = new EmiFavorite(customStack(null), null);
        EmiFavorites.favorites.add(favorite);

        try (var data = mockStatic(EmiPersistentData.class)) {
            EmiFavorites.addFavorite(favorite);

            assertTrue(EmiFavorites.favorites.isEmpty());
            data.verify(EmiPersistentData::save);
        }
    }

    @Test
    void copiedRecipeFavoriteRemovesOnlyTheMatchingRecipeEntry() {
        var recipe = mock(EmiRecipe.class);
        var ingredient = customStack(null);
        var itemFavorite = new EmiFavorite(ingredient, null);
        var recipeFavorite = new EmiFavorite(ingredient, recipe);
        EmiFavorites.favorites.add(itemFavorite);
        EmiFavorites.favorites.add(recipeFavorite);

        try (var data = mockStatic(EmiPersistentData.class)) {
            EmiFavorites.addFavorite(recipeFavorite.copy());

            assertEquals(1, EmiFavorites.favorites.size());
            assertSame(itemFavorite, EmiFavorites.favorites.getFirst());
        }
    }

    @Test
    void customStringResourceFavoritesMatchByContentWithoutReadingNbt() {
        var firstTag = new CompoundTag();
        firstTag.putString("variant", "first");
        var secondTag = new CompoundTag();
        secondTag.putString("variant", "second");
        var first = new EmiFavorite(customStack(firstTag), null);
        var matchingStack = customStack(secondTag.copy());
        var second = new EmiFavorite(customStack(secondTag), null);
        EmiFavorites.favorites.add(first);
        EmiFavorites.favorites.add(second);

        assertTrue(EmiFavorites.removeFavorite(new EmiFavorite(matchingStack, null)));
        assertEquals(1, EmiFavorites.favorites.size());
        assertSame(first, EmiFavorites.favorites.getFirst());
        verify(matchingStack, never()).getNbt();
    }

    @Test
    void recipeCountsMergeRepeatedInstancesInLastVisitOrder() {
        var firstRecipe = mock(EmiRecipe.class);
        var secondRecipe = mock(EmiRecipe.class);
        var key = new EmiItemKey(Items.STONE, null);
        var root = new MaterialNode(ItemEmiStack.ofKey(key, 1));
        var second = new MaterialNode(ItemEmiStack.ofKey(key, 1));
        var repeated = new MaterialNode(ItemEmiStack.ofKey(key, 1));
        root.recipe = firstRecipe;
        root.neededBatches = 2;
        root.totalNeeded = 5;
        second.recipe = secondRecipe;
        second.neededBatches = 3;
        second.totalNeeded = 7;
        repeated.recipe = firstRecipe;
        repeated.neededBatches = 4;
        repeated.totalNeeded = 11;
        root.children = List.of(second, repeated);
        second.children = List.of();
        repeated.children = List.of();
        var batches = new Reference2LongLinkedOpenHashMap<EmiRecipe>();
        var amounts = new Reference2LongLinkedOpenHashMap<EmiRecipe>();

        EmiFavorites.countRecipes(batches, amounts, root);

        assertEquals(List.of(secondRecipe, firstRecipe), List.copyOf(batches.keySet()));
        assertEquals(List.of(secondRecipe, firstRecipe), List.copyOf(amounts.keySet()));
        assertEquals(6, batches.getLong(firstRecipe));
        assertEquals(16, amounts.getLong(firstRecipe));
        assertEquals(3, batches.getLong(secondRecipe));
        assertEquals(7, amounts.getLong(secondRecipe));
    }

    private static EmiStack customStack(CompoundTag tag) {
        var stack = mock(EmiStack.class, CALLS_REAL_METHODS);
        when(stack.getKey()).thenReturn(tag == null ? "custom_resource" : new String(tag.getString("variant")));
        when(stack.getStrictComparison()).thenReturn(Comparison.COMPARE_STRING);
        doThrow(new AssertionError("String comparison must not serialize NBT")).when(stack).getNbt();
        return stack;
    }
}
