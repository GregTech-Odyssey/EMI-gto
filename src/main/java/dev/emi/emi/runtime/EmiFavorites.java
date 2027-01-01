package dev.emi.emi.runtime;

import java.util.AbstractList;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.util.GsonHelper;

import dev.emi.emi.EmiPort;
import dev.emi.emi.api.EmiApi;
import dev.emi.emi.api.EmiHooks;
import dev.emi.emi.api.recipe.EmiPlayerInventory;
import dev.emi.emi.api.recipe.EmiRecipe;
import dev.emi.emi.api.recipe.EmiResolutionRecipe;
import dev.emi.emi.api.stack.EmiIngredient;
import dev.emi.emi.api.stack.EmiStack;
import dev.emi.emi.api.stack.serializer.EmiIngredientSerializer;
import dev.emi.emi.bom.ChanceMaterialCost;
import dev.emi.emi.bom.FlatMaterialCost;
import dev.emi.emi.bom.MaterialNode;
import dev.emi.emi.bom.MaterialTree;
import dev.emi.emi.bom.TreeCost;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2LongLinkedOpenHashMap;

public class EmiFavorites {
    public static List<EmiFavorite> favorites = new ObjectArrayList<>();
    public static List<EmiFavorite.Synthetic> syntheticFavorites = new ObjectArrayList<>();
    public static List<EmiFavorite> favoriteSidebar = new FavoriteSidebarList();

    public static JsonArray save() {
        EmiFavoriteGroups.rebuildSnapshot();
        JsonArray arr = new JsonArray();
        for (EmiFavorite fav : favorites) {
            JsonElement stack = EmiIngredientSerializer.getSerialized(fav.getStack());
            if (stack != null) {
                JsonObject obj = new JsonObject();
                obj.add("stack", stack);
                if (fav.getRecipe() != null && fav.getRecipe().getId() != null) {
                    obj.addProperty("recipe", fav.getRecipe().getId().toString());
                }
                int groupIdx = EmiFavoriteGroups.groupIndexOf(fav);
                if (groupIdx >= 0) {
                    obj.addProperty("group", groupIdx);
                }
                arr.add(obj);
            }
        }
        return arr;
    }

    public static void clear() {
        clearContents();
        EmiHooks.onFavoritesChanged();
    }

    private static void clearContents() {
        favorites.clear();
        syntheticFavorites.clear();
        EmiFavoriteGroups.clear();
        dev.emi.emi.screen.FavoriteGroupDisplay.resetDragState();
    }

    public static void load(JsonArray arr) {
        load(arr, new JsonArray(), false);
    }

    public static void load(JsonArray arr, JsonArray groupMeta, boolean calculateAll) {
        clearContents();
        var groupedMembers = new Int2ObjectLinkedOpenHashMap<ObjectArrayList<EmiFavorite>>();
        for (JsonElement el : arr) {
            if (el.isJsonObject()) {
                JsonObject json = el.getAsJsonObject();
                EmiRecipe recipe = null;
                if (GsonHelper.isStringValue(json, "recipe")) {
                    recipe = EmiApi.getRecipeManager().getRecipe(EmiPort.id(GsonHelper.getAsString(json, "recipe")));
                }
                if (GsonHelper.isValidNode(json, "stack")) {
                    EmiIngredient ingredient = EmiIngredientSerializer.getDeserialized(json.get("stack"));
                    if (ingredient.isEmpty()) {
                        continue;
                    }
                    if (ingredient instanceof EmiStack es) {
                        ingredient = es.copy();
                    }
                    var fav = new EmiFavorite(ingredient, recipe);
                    favorites.add(fav);
                    double id = GsonHelper.isNumberValue(json, "group") ? json.get("group").getAsDouble() : -1;
                    int groupId = id == (int) id ? (int) id : -1;
                    if (groupId >= 0) {
                        groupedMembers.computeIfAbsent(groupId, k -> new ObjectArrayList<>()).add(fav);
                    }
                }
            }
        }
        EmiFavoriteGroups.loadFromFavorites(groupedMembers, groupMeta, calculateAll);
        EmiHooks.onFavoritesChanged();
    }

    public static boolean canFavorite(EmiIngredient stack, EmiRecipe recipe) {
        stack = EmiIngredientSerializer.getDeserialized(EmiIngredientSerializer.getSerialized(stack));
        if (stack.isEmpty()) {
            return false;
        }
        if (recipe != null) {
            return recipe.getId() != null;
        }
        return true;
    }

    private static int indexOf(EmiIngredient stack) {
        for (int i = 0; i < favorites.size(); i++) {
            if (favorites.get(i) == stack) {
                return i;
            }
        }
        EmiRecipe context = EmiApi.getRecipeContext(stack);
        for (int i = 0; i < favorites.size(); i++) {
            EmiFavorite favorite = favorites.get(i);
            if (favorite.getRecipe() == context && favorite.strictEquals(stack)) {
                return i;
            }
        }
        return -1;
    }

    public static boolean removeFavorite(EmiIngredient stack) {
        int index = indexOf(stack);
        if (index != -1) {
            favorites.remove(index);
            EmiFavoriteGroups.onFavoritesMutated();
            EmiHooks.onFavoritesChanged();
            return true;
        }
        return false;
    }

    public static void addFavorite(EmiIngredient stack) {
        addFavorite(stack, null);
    }

    public static void addFavoriteAt(EmiIngredient stack, int offset) {
        if (stack instanceof EmiFavorite.Synthetic) {
            return;
        }
        if (stack instanceof EmiFavorite.Craftable craftable) {
            stack = craftable.stack;
        }
        EmiFavorite favorite;
        if (stack instanceof EmiFavorite fav) {
            int original = indexOf(stack);
            if (original != -1) {
                if (original < offset) {
                    offset--;
                }
                favorites.remove(original);
            }
            favorite = fav;
        } else {
            stack = EmiIngredientSerializer.getDeserialized(EmiIngredientSerializer.getSerialized(stack));
            if (stack.isEmpty()) {
                return;
            }
            for (int i = 0; i < favorites.size(); i++) {
                EmiFavorite fav = favorites.get(i);
                if (fav.getRecipe() == null && EmiFavoriteGroups.groupOf(fav) == null && fav.strictEquals(stack)) {
                    favorites.remove(i--);
                }
            }
            favorite = new EmiFavorite(stack, null);
        }
        if (offset < 0) {
            offset = 0;
        }
        if (offset >= favorites.size()) {
            favorites.add(favorite);
        } else {
            favorites.add(offset, favorite);
        }
        EmiFavoriteGroups.onFavoritesMutated();
        EmiHooks.onFavoritesChanged();
        EmiPersistentData.save();
    }

    public static void addFavorite(EmiIngredient stack, EmiRecipe context) {
        if (stack instanceof EmiFavorite.Synthetic) {
            return;
        }
        if (stack instanceof EmiFavorite.Craftable craftable) {
            stack = craftable.stack;
        }
        if (stack instanceof EmiFavorite f) {
            if (removeFavorite(f)) {
                EmiPersistentData.save();
                return;
            }
            favorites.add(f);
        } else {
            stack = EmiIngredientSerializer.getDeserialized(EmiIngredientSerializer.getSerialized(stack));
            if (stack instanceof EmiStack es && context != null && context.getId() != null) {
                es = es.copy();
                if (!es.isEmpty()) {
                    for (int i = 0; i < favorites.size(); i++) {
                        EmiFavorite fav = favorites.get(i);
                        if (fav.getRecipe() == context && fav.strictEquals(es)) {
                            return;
                        }
                    }
                    favorites.add(new EmiFavorite(es, context));
                }
            } else {
                if (stack.isEmpty()) {
                    return;
                }
                for (int i = 0; i < favorites.size(); i++) {
                    EmiFavorite fav = favorites.get(i);
                    if (fav.getRecipe() == null && fav.strictEquals(stack)) {
                        return;
                    }
                }
                favorites.add(new EmiFavorite(stack, null));
            }
        }
        EmiFavoriteGroups.onFavoritesMutated();
        EmiHooks.onFavoritesChanged();
        EmiPersistentData.save();
    }

    public static void updateSynthetic(EmiPlayerInventory inv) {
        EmiTreeProgress.update(inv);
    }

    static SyntheticResult calculateSynthetic(MaterialTree tree, EmiPlayerInventory inv, TreeCost total) {
        var result = new ObjectArrayList<EmiFavorite.Synthetic>();
        var originalCosts = total.costs;
        var chancedCosts = total.chanceCosts;
        Reference2LongLinkedOpenHashMap<EmiRecipe> originalBatches = new Reference2LongLinkedOpenHashMap<>();
        Reference2LongLinkedOpenHashMap<EmiRecipe> originalAmounts = new Reference2LongLinkedOpenHashMap<>();
        EmiPlayerInventory emptyInventory = EmiPlayerInventory.empty();
        tree.calculateProgress(emptyInventory);
        countRecipes(originalBatches, originalAmounts, tree.goal);
        tree.calculateProgress(inv);
        Reference2LongLinkedOpenHashMap<EmiRecipe> batches = new Reference2LongLinkedOpenHashMap<>();
        Reference2LongLinkedOpenHashMap<EmiRecipe> amounts = new Reference2LongLinkedOpenHashMap<>();
        countRecipes(batches, amounts, tree.goal);
        boolean hasSomething = false;
        for (var entries = batches.reference2LongEntrySet().fastIterator(); entries.hasNext();) {
            var entry = entries.next();
            EmiRecipe recipe = entry.getKey();
            long amount = amounts.getLong(recipe);
            long batch = entry.getLongValue();
            if (amount == 0) {
                continue;
            }
            hasSomething = true;
            int state = 0;
            var calculationRecipe = tree.getCalculationRecipe(recipe);
            if (inv.canCraftInputs(calculationRecipe.getCalculationInputs(), batch)) {
                state = 2;
            } else if (inv.canCraftInputs(calculationRecipe.getCalculationInputs(), 1)) {
                state = 1;
            }
            result.add(new EmiFavorite.Synthetic(calculationRecipe.getCalculationOutputs().getFirst(), recipe, batch,
                    amount,
                    originalAmounts.getOrDefault(recipe, amount), state));
        }
        if (!hasSomething) {
            return new SyntheticResult(result, true);
        } else {
            for (FlatMaterialCost cost : tree.cost.costs.values()) {
                if (cost.amount > 0) {
                    result.add(new EmiFavorite.Synthetic(cost.ingredient, cost.amount,
                            originalCosts.getOrDefault(cost.ingredient, cost).amount));
                }
            }
            for (ChanceMaterialCost cost : tree.cost.chanceCosts.values()) {
                if (cost.getEffectiveAmount() > 0) {
                    long needed = cost.getEffectiveAmount();
                    if (chancedCosts.containsKey(cost.ingredient)) {
                        ChanceMaterialCost original = chancedCosts.get(cost.ingredient);
                        long done = (long) Math.ceil(original.amount * original.chance - cost.amount * cost.chance);
                        needed = original.getEffectiveAmount() - done;
                    }
                    if (needed > 0) {
                        result.add(new EmiFavorite.Synthetic(cost.ingredient, needed, needed));
                    }
                }
            }
        }
        return new SyntheticResult(result, false);
    }

    record SyntheticResult(ObjectArrayList<EmiFavorite.Synthetic> favorites, boolean complete) {}

    public static void countRecipes(Reference2LongLinkedOpenHashMap<EmiRecipe> batches,
            Reference2LongLinkedOpenHashMap<EmiRecipe> amounts,
            MaterialNode node) {
        if (node.recipe instanceof EmiResolutionRecipe recipe) {
            countRecipes(batches, amounts, node.children.get(0));
            return;
        }
        // Include empty costs for proper sorting
        if (node.recipe != null) {
            batches.putAndMoveToLast(node.recipe, batches.getLong(node.recipe) + node.neededBatches);
            amounts.putAndMoveToLast(node.recipe, amounts.getLong(node.recipe) + node.totalNeeded);
            for (MaterialNode child : node.children) {
                countRecipes(batches, amounts, child);
            }
        }
    }

    private static final class FavoriteSidebarList extends AbstractList<EmiFavorite> {
        @Override
        public EmiFavorite get(int index) {
            var primary = EmiFavoriteGroups.displayFavorites();
            int primarySize = primary.size();
            if (index >= primarySize) {
                return syntheticFavorites.get(index - primarySize);
            }
            return primary.get(index);
        }

        @Override
        public int size() {
            return EmiFavoriteGroups.displayFavorites().size() + syntheticFavorites.size();
        }
    }
}
