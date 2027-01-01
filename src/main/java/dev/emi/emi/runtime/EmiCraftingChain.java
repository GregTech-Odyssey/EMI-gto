package dev.emi.emi.runtime;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

import org.jetbrains.annotations.Nullable;

import com.gto.fastcollection.fastutil.O2OOpenCacheHashMap;

import dev.emi.emi.api.recipe.EmiRecipe;
import dev.emi.emi.api.recipe.EmiResolutionRecipe;
import dev.emi.emi.api.stack.EmiIngredient;
import dev.emi.emi.api.stack.EmiStack;
import dev.emi.emi.bom.BoM;
import it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;

/**
 * 书签分组与全书签合成链的无状态配平计算器，同时负责按 {@link BoM} 默认配方递归收集一键成组条目。
 * 计算结果由 {@link EmiFavoriteGroups} 缓存并按写操作失效，不在渲染帧内重复求解。
 */
public final class EmiCraftingChain {
    private EmiCraftingChain() {}

    public enum SlotRole {
        NONE,
        OUTPUT,
        RAW_INPUT
    }

    public record AmountEntry(EmiIngredient ingredient, long amount) {}

    public record StepSlot(EmiIngredient ingredient, long amount, long batches, SlotRole role) {}

    public record StepBreakdown(
            @Nullable EmiRecipe recipe,
            StepSlot primaryOutput,
            List<StepSlot> extraOutputs,
            List<StepSlot> inputs) {}

    public record MemberSummary(long batches, long producedAmount, SlotRole role) {}

    public record Plan(
            List<AmountEntry> outputs,
            List<AmountEntry> rawInputs,
            List<AmountEntry> remainders,
            List<StepBreakdown> steps,
            Reference2ObjectOpenHashMap<EmiFavorite, MemberSummary> memberSummaries) {
        public static final Plan EMPTY = new Plan(
                List.of(), List.of(), List.of(), List.of(), new Reference2ObjectOpenHashMap<>(0));

        public boolean isEmpty() {
            return outputs.isEmpty() && rawInputs.isEmpty() && remainders.isEmpty() && steps.isEmpty();
        }
    }

    /// 严格比较键，复用 EmiStack.getStrictComparison()，避免临时序列化 NBT
    record StrictKey(EmiStack stack, int hash) {
        static StrictKey of(EmiStack stack) {
            var unit = stack.copy().setAmount(1).setChance(1);
            int h = 31 * unit.getKey().hashCode() + unit.getStrictComparison().getHash(unit);
            return new StrictKey(unit, h);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            return this == obj || obj instanceof StrictKey other && hash == other.hash && stack.isStrictEqual(other.stack);
        }
    }

    record IngredientKey(EmiIngredient ingredient, int hash) {
        static IngredientKey of(EmiIngredient ingredient) {
            var copy = ingredient.copy().setAmount(1).setChance(1);
            var stacks = copy.getEmiStacks();
            int h = stacks.size();
            for (int i = 0; i < stacks.size(); i++) {
                var s = stacks.get(i);
                h = 31 * h + s.getKey().hashCode();
                h = 31 * h + s.getStrictComparison().getHash(s);
            }
            return new IngredientKey(copy, h);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof IngredientKey other) || hash != other.hash) return false;
            var as = ingredient.getEmiStacks();
            var bs = other.ingredient.getEmiStacks();
            if (as.size() != bs.size()) return false;
            for (int i = 0; i < as.size(); i++) {
                if (!as.get(i).isStrictEqual(bs.get(i))) return false;
            }
            return true;
        }
    }

    private static class Rate {
        long exactAmount;
        double expected;

        void add(long amount, float chance) {
            if (chance == 1.0f) {
                exactAmount = satAdd(exactAmount, amount);
            } else {
                // 使用配方声明的十进制概率，避免 0.1f 放大后多算一份。
                expected += amount * Double.parseDouble(Float.toString(chance));
            }
        }

        double effective() {
            return exactAmount + expected;
        }

        long scaled(long batches) {
            return satAdd(satMul(batches, exactAmount), ceilBatches(batches * expected, 1));
        }
    }

    // 整数部分保留 long 精度，同种材料跨配方累加概率部分后再取整。
    private static final class Totals<K> {
        private final Object2LongLinkedOpenHashMap<K> amounts = new Object2LongLinkedOpenHashMap<>();
        private final Object2DoubleOpenHashMap<K> chances = new Object2DoubleOpenHashMap<>();

        void add(K key, Rate rate, long batches) {
            amounts.put(key, satAdd(amounts.getLong(key), satMul(rate.exactAmount, batches)));
            if (rate.expected > 0) chances.addTo(key, rate.expected * batches);
        }

        void remove(K key, Rate rate, long batches) {
            amounts.put(key, amounts.getLong(key) - rate.exactAmount * batches);
            if (rate.expected > 0) chances.addTo(key, -rate.expected * batches);
        }

        void clear() {
            amounts.clear();
            chances.clear();
        }

        long missingBatches(K key, Totals<K> produced, Rate netYield) {
            long deficit = amounts.getLong(key) - produced.amounts.getLong(key);
            double expectedDemand = chances.getDouble(key);
            double expectedOutput = produced.chances.getDouble(key);
            if (expectedDemand == 0 && expectedOutput == 0 && netYield.expected == 0) {
                return deficit > 0 ? Math.ceilDiv(deficit, netYield.exactAmount) : 0;
            }
            double missing = deficit + (expectedDemand - expectedOutput);
            return missing > roundingTolerance(amounts.getLong(key) + expectedDemand)
                    ? ceilBatches(missing, netYield.effective()) : 0;
        }

        Object2LongLinkedOpenHashMap<K> finish() {
            for (var entry : chances.object2DoubleEntrySet()) {
                var key = entry.getKey();
                amounts.put(key, satAdd(amounts.getLong(key), ceilBatches(entry.getDoubleValue(), 1)));
            }
            return amounts;
        }
    }

    private record OutputRate(StrictKey key, Rate rate) {}

    private static final class InputRate extends Rate {
        final EmiIngredient ingredient;
        final @Nullable StrictKey singleKey;
        @Nullable StrictKey resolvedKey;

        InputRate(EmiIngredient ingredient, @Nullable StrictKey singleKey, long exactAmount, float chance) {
            this.ingredient = ingredient.copy().setAmount(1).setChance(1);
            this.singleKey = singleKey;
            add(exactAmount, chance);
        }
    }

    private static final class RecipeStep {
        final EmiFavorite favorite;
        final EmiRecipe recipe;
        final StrictKey primaryKey;
        final Rate primaryPerBatch;
        final ObjectArrayList<OutputRate> outputs;
        final ObjectArrayList<InputRate> inputs;
        boolean target;

        RecipeStep(
                EmiFavorite favorite,
                EmiRecipe recipe,
                StrictKey primaryKey,
                Rate primaryPerBatch,
                ObjectArrayList<OutputRate> outputs,
                ObjectArrayList<InputRate> inputs) {
            this.favorite = favorite;
            this.recipe = recipe;
            this.primaryKey = primaryKey;
            this.primaryPerBatch = primaryPerBatch;
            this.outputs = outputs;
            this.inputs = inputs;
        }

        @Nullable Rate netYield(StrictKey key, Rate output) {
            long consumed = 0;
            double expected = 0;
            for (var input : inputs) {
                if (key.equals(input.resolvedKey)) {
                    consumed = satAdd(consumed, input.exactAmount);
                    expected += input.expected;
                }
            }
            if (consumed == 0 && expected == 0) return output;
            var net = new Rate();
            net.exactAmount = output.exactAmount - consumed;
            net.expected = output.expected - expected;
            if (net.expected == 0) return net.exactAmount > 0 ? net : null;
            return net.effective() > roundingTolerance(output.effective()) ? net : null;
        }
    }

    private record Supplier(int index, Rate netYield) {}

    private record PlainDemand(EmiFavorite favorite, EmiIngredient ingredient, @Nullable StrictKey singleKey, long amount) {}

    /// 一键成组：按目标配方递归展开所有在 BoM 中已设默认配方的中间产物
    public static ObjectArrayList<EmiFavorite> collectDefaultRecipeChain(
            @Nullable EmiIngredient targetStack, @Nullable EmiRecipe rootRecipe) {
        var resolvedRoot = rootRecipe;
        EmiStack primaryOut = EmiStack.EMPTY;
        if (targetStack != null && !targetStack.isEmpty()) {
            primaryOut = targetStack.getEmiStacks().getFirst();
        }
        if (resolvedRoot == null && targetStack != null && !targetStack.isEmpty()) {
            var resolved = resolveDefaultRecipe(targetStack);
            if (resolved != null) {
                primaryOut = resolved.stack();
                resolvedRoot = resolved.recipe();
            }
        }
        if (resolvedRoot == null || resolvedRoot.getId() == null || resolvedRoot.getOutputs().isEmpty()) {
            return new ObjectArrayList<>(0);
        }
        if (primaryOut.isEmpty() || !containsStrictOutput(resolvedRoot, primaryOut)) {
            primaryOut = resolvedRoot.getOutputs().getFirst();
        }
        long rootAmount = targetStack != null && targetStack.getAmount() > 1
                ? targetStack.getAmount()
                : outputAmountFor(resolvedRoot, primaryOut);

        var result = new ObjectArrayList<EmiFavorite>();
        var visited = new ReferenceOpenHashSet<EmiRecipe>();
        var queue = new ObjectArrayList<ResolvedDefault>();
        visited.add(resolvedRoot);
        result.add(new EmiFavorite(primaryOut.copy().setAmount(Math.max(1L, rootAmount)), resolvedRoot));
        enqueueRecipeInputs(resolvedRoot, visited, queue);

        for (int head = 0; head < queue.size(); head++) {
            var current = queue.get(head);
            long batchOut = outputAmountFor(current.recipe(), current.stack());
            result.add(new EmiFavorite(current.stack().copy().setAmount(Math.max(1L, batchOut)), current.recipe()));
            enqueueRecipeInputs(current.recipe(), visited, queue);
        }
        return result;
    }

    private record ResolvedDefault(EmiStack stack, EmiRecipe recipe) {}

    private static void enqueueRecipeInputs(
            EmiRecipe recipe, ReferenceOpenHashSet<EmiRecipe> visited, ObjectArrayList<ResolvedDefault> queue) {
        for (var input : recipe.getInputs()) {
            if (input.isEmpty() || input.getAmount() <= 0 || !Float.isFinite(input.getChance()) || input.getChance() <= 0 || isSelfCatalyst(input)) {
                continue;
            }
            var resolved = resolveDefaultRecipe(input);
            if (resolved != null && resolved.recipe().getId() != null
                    && !resolved.recipe().getOutputs().isEmpty()
                    && visited.add(resolved.recipe())) {
                queue.add(resolved);
            }
        }
    }

    private static @Nullable ResolvedDefault resolveDefaultRecipe(EmiIngredient ingredient) {
        var direct = BoM.getRecipe(ingredient);
        if (direct instanceof EmiResolutionRecipe err) {
            var sub = BoM.getRecipe(err.stack);
            return sub != null && !(sub instanceof EmiResolutionRecipe) ? new ResolvedDefault(err.stack, sub) : null;
        }
        if (direct != null) {
            var out = matchingOutputOrFirst(direct, ingredient);
            return out.isEmpty() ? null : new ResolvedDefault(out, direct);
        }
        var stacks = ingredient.getEmiStacks();
        if (stacks.size() > 1) {
            for (int i = 0; i < stacks.size(); i++) {
                var candidate = stacks.get(i);
                var added = BoM.addedRecipes.get(candidate);
                if (added != null && !(added instanceof EmiResolutionRecipe) && !BoM.disabledRecipes.contains(added)) {
                    return new ResolvedDefault(candidate, added);
                }
            }
            for (int i = 0; i < stacks.size(); i++) {
                var candidate = stacks.get(i);
                var fallback = BoM.getRecipe(candidate);
                if (fallback != null && !(fallback instanceof EmiResolutionRecipe)) {
                    return new ResolvedDefault(candidate, fallback);
                }
            }
        }
        return null;
    }

    /// 对给定收藏序列（单个分组或全部书签）执行合成链自动配平与物料守恒归类
    public static Plan calculate(List<EmiFavorite> favorites) {
        if (favorites.isEmpty()) return Plan.EMPTY;

        var steps = new ObjectArrayList<RecipeStep>(favorites.size());
        var plainDemands = new ObjectArrayList<PlainDemand>();
        // 先按收藏顺序登记主产物对应的配方数，再补入仅作为副产物的键（计数为零）。
        var primaryCounts = new Object2IntLinkedOpenHashMap<StrictKey>();

        for (int i = 0; i < favorites.size(); i++) {
            var fav = favorites.get(i);
            if (fav == null || fav instanceof EmiFavorite.Synthetic || fav.getStack().isEmpty()) {
                continue;
            }
            var recipe = fav.getRecipe();
            if (recipe != null && !recipe.getOutputs().isEmpty()) {
                var step = buildRecipeStep(fav, recipe);
                if (step != null) {
                    steps.add(step);
                    primaryCounts.addTo(step.primaryKey, 1);
                }
            } else {
                var ing = fav.getStack();
                var stacks = ing.getEmiStacks();
                StrictKey singleKey = stacks.size() == 1 && !stacks.getFirst().isEmpty()
                        ? StrictKey.of(stacks.getFirst())
                        : null;
                plainDemands.add(new PlainDemand(fav, ing, singleKey, Math.max(1L, fav.getAmount())));
            }
        }

        if (steps.isEmpty() && plainDemands.isEmpty()) {
            return Plan.EMPTY;
        }

        for (int i = 0; i < steps.size(); i++) {
            var outs = steps.get(i).outputs;
            for (int j = 0; j < outs.size(); j++) {
                primaryCounts.putIfAbsent(outs.get(j).key, 0);
            }
        }

        var plainTargetByKey = new Object2LongLinkedOpenHashMap<StrictKey>();
        var plainTagTargets = new Object2LongLinkedOpenHashMap<IngredientKey>();
        for (int i = 0; i < plainDemands.size(); i++) {
            var pd = plainDemands.get(i);
            if (pd.singleKey != null) {
                plainTargetByKey.put(pd.singleKey, satAdd(plainTargetByKey.getLong(pd.singleKey), pd.amount));
            } else {
                var ik = IngredientKey.of(pd.ingredient);
                plainTagTargets.put(ik, satAdd(plainTagTargets.getLong(ik), pd.amount));
            }
        }

        resolveInputs(steps, primaryCounts);
        int[] components = markTargets(steps, primaryCounts.keySet(), plainTargetByKey.keySet());

        var externalTargets = new Object2LongLinkedOpenHashMap<StrictKey>();
        for (var entry : plainTargetByKey.object2LongEntrySet()) {
            externalTargets.put(entry.getKey(), entry.getLongValue());
        }
        for (int i = 0; i < steps.size(); i++) {
            var step = steps.get(i);
            if (step.target && !plainTargetByKey.containsKey(step.primaryKey)) {
                long requested = Math.max(1L, step.favorite.getAmount());
                externalTargets.put(step.primaryKey, satAdd(externalTargets.getLong(step.primaryKey), requested));
            }
        }

        // 单配方沿用普通收藏的目标量。多条同产物配方各自起算，额外缺口由首个有净产出的供应者补足。
        long[] batches = new long[steps.size()];
        var suppliers = new O2OOpenCacheHashMap<StrictKey, Supplier>();
        for (int i = 0; i < steps.size(); i++) {
            var step = steps.get(i);
            var output = step.primaryPerBatch;
            var net = step.netYield(step.primaryKey, output);
            if (net == null) continue;
            suppliers.putIfAbsent(step.primaryKey, new Supplier(i, net));
            if (step.target) {
                long requested = primaryCounts.getInt(step.primaryKey) == 1
                        ? externalTargets.getLong(step.primaryKey)
                        : Math.max(1L, step.favorite.getAmount());
                batches[i] = output.expected == 0
                        ? Math.ceilDiv(requested, output.exactAmount)
                        : ceilBatches(requested, output.effective());
            }
        }
        for (int i = 0; i < steps.size(); i++) {
            var step = steps.get(i);
            for (var out : step.outputs) {
                if (suppliers.containsKey(out.key)) continue;
                var net = step.netYield(out.key, out.rate);
                if (net != null) suppliers.put(out.key, new Supplier(i, net));
            }
        }

        // shortcut: 回收链额外允许 512 轮迭代，未收敛时退回首次展开的缺料结果，避免无解环无限增产。
        int maxRounds = steps.size() * 2 + 512;
        long[] firstPass = null;
        long[] minimum = batches.clone();
        var produced = new Totals<StrictKey>();
        var demanded = new Totals<StrictKey>();
        for (int round = 0; ; round++) {
            produced.clear();
            demanded.clear();
            demanded.amounts.putAll(externalTargets);
            for (int i = 0; i < steps.size(); i++) {
                long b = batches[i];
                if (b <= 0) continue;
                var step = steps.get(i);
                for (int j = 0; j < step.outputs.size(); j++) {
                    var out = step.outputs.get(j);
                    produced.add(out.key, out.rate, b);
                }
                for (int j = 0; j < step.inputs.size(); j++) {
                    var in = step.inputs.get(j);
                    if (in.resolvedKey != null) {
                        demanded.add(in.resolvedKey, in, b);
                    }
                }
            }

            // 回退后用实际批次重算供需，仍允许已收敛的独立链消除多余批次。
            if (round == maxRounds) {
                trimSurplus(steps, minimum, batches, produced, demanded);
                break;
            }
            boolean[] pending = round == maxRounds - 1 ? new boolean[steps.size()] : null;
            boolean changed = false;
            for (var key : demanded.amounts.keySet()) {
                var supplier = suppliers.get(key);
                if (supplier == null) continue;
                long extraBatches = demanded.missingBatches(key, produced, supplier.netYield);
                if (extraBatches > 0) {
                    if (pending != null) pending[root(components, supplier.index)] = true;
                    batches[supplier.index] = satAdd(batches[supplier.index], extraBatches);
                    for (var out : steps.get(supplier.index).outputs) {
                        produced.add(out.key, out.rate, extraBatches);
                    }
                    changed = true;
                }
            }
            if (!changed) {
                trimSurplus(steps, minimum, batches, produced, demanded);
                break;
            }
            if (round == steps.size()) firstPass = batches.clone();
            if (pending != null) {
                for (int i = 0; i < steps.size(); i++) {
                    if (pending[root(components, i)]) minimum[i] = batches[i] = firstPass[i];
                }
            }
        }

        var producedTotals = new Totals<StrictKey>();
        var consumedTotals = new Totals<StrictKey>();
        var unresolvedTotals = new Totals<IngredientKey>();

        for (int i = 0; i < steps.size(); i++) {
            long b = batches[i];
            if (b <= 0) continue;
            var step = steps.get(i);
            for (int j = 0; j < step.outputs.size(); j++) {
                var out = step.outputs.get(j);
                producedTotals.add(out.key, out.rate, b);
            }
            for (int j = 0; j < step.inputs.size(); j++) {
                var in = step.inputs.get(j);
                if (in.resolvedKey != null) {
                    consumedTotals.add(in.resolvedKey, in, b);
                } else {
                    unresolvedTotals.add(IngredientKey.of(in.ingredient), in, b);
                }
            }
        }

        var totalProduced = producedTotals.finish();
        var totalConsumed = consumedTotals.finish();
        var unresolvedInputs = unresolvedTotals.finish();
        var allKeys = new ObjectLinkedOpenHashSet<StrictKey>();
        allKeys.addAll(externalTargets.keySet());
        allKeys.addAll(totalProduced.keySet());
        allKeys.addAll(totalConsumed.keySet());

        var outputsList = new ObjectArrayList<AmountEntry>();
        var rawInputsList = new ObjectArrayList<AmountEntry>();
        var remaindersList = new ObjectArrayList<AmountEntry>();

        for (var key : allKeys) {
            long prod = totalProduced.getLong(key);
            long cons = totalConsumed.getLong(key);
            long target = externalTargets.getLong(key);

            long net = prod - cons;
            if (target > 0L) {
                outputsList.add(new AmountEntry(key.stack.copy().setAmount(target), target));
            }
            if (net < target) {
                long rawNeed = net < 0 ? satAdd(-net, target) : target - net;
                rawInputsList.add(new AmountEntry(key.stack.copy().setAmount(rawNeed), rawNeed));
            } else if (net > target) {
                long leftover = net - target;
                remaindersList.add(new AmountEntry(key.stack.copy().setAmount(leftover), leftover));
            }
        }

        for (var entry : plainTagTargets.object2LongEntrySet()) {
            long amt = entry.getLongValue();
            if (amt > 0L) {
                var ing = entry.getKey().ingredient.copy().setAmount(amt);
                outputsList.add(new AmountEntry(ing, amt));
                unresolvedInputs.put(entry.getKey(), satAdd(unresolvedInputs.getLong(entry.getKey()), amt));
            }
        }
        for (var entry : unresolvedInputs.object2LongEntrySet()) {
            long amt = entry.getLongValue();
            if (amt > 0L) {
                rawInputsList.add(new AmountEntry(entry.getKey().ingredient.copy().setAmount(amt), amt));
            }
        }

        var breakdowns = new ObjectArrayList<StepBreakdown>(steps.size() + plainDemands.size());
        var memberSummaries = new Reference2ObjectOpenHashMap<EmiFavorite, MemberSummary>(favorites.size());

        for (int i = 0; i < steps.size(); i++) {
            var step = steps.get(i);
            long b = batches[i];
            long primaryAmt = step.primaryPerBatch.scaled(b);
            SlotRole primaryRole = classifyOutputRole(step.primaryKey, totalProduced, totalConsumed, externalTargets);

            memberSummaries.put(step.favorite, new MemberSummary(b, primaryAmt, primaryRole));
            if (b <= 0L) continue;

            var primarySlot = new StepSlot(
                    step.primaryKey.stack.copy().setAmount(Math.max(1L, primaryAmt)),
                    primaryAmt,
                    b,
                    primaryRole);
            var extraSlots = new ObjectArrayList<StepSlot>();
            for (int j = 0; j < step.outputs.size(); j++) {
                var out = step.outputs.get(j);
                if (out.key.equals(step.primaryKey)) continue;
                long amt = out.rate.scaled(b);
                if (amt <= 0L) continue;
                SlotRole role = classifyOutputRole(out.key, totalProduced, totalConsumed, externalTargets);
                extraSlots.add(new StepSlot(out.key.stack.copy().setAmount(amt), amt, 0L, role));
            }

            var inputSlots = new ObjectArrayList<StepSlot>(step.inputs.size());
            for (int j = 0; j < step.inputs.size(); j++) {
                var in = step.inputs.get(j);
                long amt = in.scaled(b);
                if (amt <= 0L) continue;
                if (in.resolvedKey != null) {
                    SlotRole role = classifyInputRole(in.resolvedKey, totalProduced, totalConsumed, externalTargets);
                    inputSlots.add(new StepSlot(in.resolvedKey.stack.copy().setAmount(amt), amt, 0L, role));
                } else {
                    inputSlots.add(new StepSlot(in.ingredient.copy().setAmount(amt), amt, 0L, SlotRole.RAW_INPUT));
                }
            }
            breakdowns.add(new StepBreakdown(step.recipe, primarySlot, extraSlots, inputSlots));
        }

        for (int i = 0; i < plainDemands.size(); i++) {
            var pd = plainDemands.get(i);
            boolean suppliedByRecipe = pd.singleKey != null && totalProduced.getLong(pd.singleKey) > 0L;
            SlotRole role = suppliedByRecipe ? SlotRole.OUTPUT : SlotRole.RAW_INPUT;
            memberSummaries.put(pd.favorite, new MemberSummary(0L, pd.amount, role));
        }

        return new Plan(outputsList, rawInputsList, remaindersList, breakdowns, memberSummaries);
    }

    // 后展开的配方可能已用副产物填补先前的缺口。先撤销靠后的多余批次，再释放其上游需求。
    private static void trimSurplus(ObjectArrayList<RecipeStep> steps, long[] minimum, long[] batches,
                                     Totals<StrictKey> produced, Totals<StrictKey> demanded) {
        // 饱和值无法反推实际余量。
        if (produced.amounts.containsValue(Long.MAX_VALUE) || demanded.amounts.containsValue(Long.MAX_VALUE)) return;
        for (int pass = 0; pass < steps.size(); pass++) {
            boolean changed = false;
            for (int i = steps.size() - 1; i >= 0; i--) {
                long remove = batches[i] - minimum[i];
                if (remove <= 0) continue;
                var step = steps.get(i);
                for (var out : step.outputs) {
                    var net = step.netYield(out.key, out.rate);
                    if (net == null) continue;
                    long extra = produced.amounts.getLong(out.key) - demanded.amounts.getLong(out.key);
                    double supply = produced.chances.getDouble(out.key);
                    double demand = demanded.chances.getDouble(out.key);
                    if (supply == 0 && demand == 0 && net.expected == 0) {
                        remove = Math.min(remove, extra / net.exactAmount);
                    } else {
                        double available = (extra + (supply - demand)) / net.effective();
                        remove = Math.min(remove, (long) Math.floor(available + roundingTolerance(available)));
                    }
                    if (remove <= 0) break;
                }
                if (remove <= 0) continue;
                batches[i] -= remove;
                for (var out : step.outputs) produced.remove(out.key, out.rate, remove);
                for (var in : step.inputs) {
                    if (in.resolvedKey != null) demanded.remove(in.resolvedKey, in, remove);
                }
                changed = true;
            }
            if (!changed) break;
        }
    }

    // 只有实际产出并被消费的材料才连接配方。共享外购原料不会让独立回收链失去目标。
    private static int[] markTargets(ObjectArrayList<RecipeStep> steps, Set<StrictKey> produced, Set<StrictKey> explicit) {
        var firstConsumer = new Object2IntOpenHashMap<StrictKey>();
        firstConsumer.defaultReturnValue(-1);
        int[] parents = new int[steps.size()];
        for (int i = 0; i < steps.size(); i++) {
            parents[i] = i;
            for (var input : steps.get(i).inputs) {
                if (input.resolvedKey != null && produced.contains(input.resolvedKey)) {
                    int other = firstConsumer.putIfAbsent(input.resolvedKey, i);
                    if (other >= 0) connect(parents, i, other);
                }
            }
        }
        for (int i = 0; i < steps.size(); i++) {
            var step = steps.get(i);
            step.target = !firstConsumer.containsKey(step.primaryKey) || explicit.contains(step.primaryKey);
            for (var output : step.outputs) {
                int consumer = firstConsumer.getInt(output.key);
                if (consumer >= 0) connect(parents, i, consumer);
            }
        }

        // 无自然目标的闭环以该连通分量内第一条收藏为目标。
        boolean[] hasTarget = new boolean[steps.size()];
        for (int i = 0; i < steps.size(); i++) {
            if (steps.get(i).target) hasTarget[root(parents, i)] = true;
        }
        for (int i = 0; i < steps.size(); i++) {
            if (parents[i] == i && !hasTarget[i]) steps.get(i).target = true;
        }
        return parents;
    }

    private static void connect(int[] parents, int a, int b) {
        int first = root(parents, a);
        int second = root(parents, b);
        parents[Math.max(first, second)] = Math.min(first, second);
    }

    private static int root(int[] parents, int index) {
        while (parents[index] != index) {
            parents[index] = parents[parents[index]];
            index = parents[index];
        }
        return index;
    }

    private static SlotRole classifyOutputRole(
            StrictKey key,
            Object2LongLinkedOpenHashMap<StrictKey> totalProduced,
            Object2LongLinkedOpenHashMap<StrictKey> totalConsumed,
            Object2LongLinkedOpenHashMap<StrictKey> externalTargets) {
        long prod = totalProduced.getLong(key);
        long cons = totalConsumed.getLong(key);
        long target = externalTargets.getLong(key);
        if (target > 0L && prod > cons) {
            return SlotRole.OUTPUT;
        }
        return SlotRole.NONE;
    }

    private static SlotRole classifyInputRole(
            StrictKey key,
            Object2LongLinkedOpenHashMap<StrictKey> totalProduced,
            Object2LongLinkedOpenHashMap<StrictKey> totalConsumed,
            Object2LongLinkedOpenHashMap<StrictKey> externalTargets) {
        long prod = totalProduced.getLong(key);
        long cons = totalConsumed.getLong(key);
        long target = externalTargets.getLong(key);
        if (prod == 0L || prod < satAdd(cons, target)) {
            return SlotRole.RAW_INPUT;
        }
        return SlotRole.NONE;
    }

    private static @Nullable RecipeStep buildRecipeStep(EmiFavorite favorite, EmiRecipe recipe) {
        var primaryStack = matchingOutputOrFirst(recipe, favorite.getStack());
        if (primaryStack.isEmpty()) return null;
        var primaryKey = StrictKey.of(primaryStack);

        var outputAccum = new LinkedHashMap<StrictKey, Rate>();
        for (var out : recipe.getOutputs()) {
            if (out.isEmpty() || out.getAmount() <= 0 || !Float.isFinite(out.getChance()) || out.getChance() <= 0) continue;
            var key = StrictKey.of(out);
            outputAccum.computeIfAbsent(key, k -> new Rate()).add(out.getAmount(), out.getChance());
        }

        var inputMap = new LinkedHashMap<IngredientKey, InputRate>();
        for (var in : recipe.getInputs()) {
            if (in.isEmpty() || in.getAmount() <= 0 || !Float.isFinite(in.getChance()) || in.getChance() <= 0 || isSelfCatalyst(in)) continue;
            var stacks = in.getEmiStacks();
            StrictKey singleKey = stacks.size() == 1 && !stacks.getFirst().isEmpty()
                    ? StrictKey.of(stacks.getFirst())
                    : null;
            var ik = IngredientKey.of(in);
            var existing = inputMap.get(ik);
            if (existing == null) {
                inputMap.put(ik, new InputRate(in, singleKey, in.getAmount(), in.getChance()));
            } else {
                existing.add(in.getAmount(), in.getChance());
            }

            if (singleKey != null) {
                var rem = stacks.getFirst().getRemainder();
                if (!rem.isEmpty() && rem.getAmount() > 0 && !rem.isStrictEqual(stacks.getFirst())) {
                    var remKey = StrictKey.of(rem);
                    outputAccum.computeIfAbsent(remKey, k -> new Rate())
                            .add(satMul(in.getAmount(), rem.getAmount()), in.getChance());
                }
            }
        }

        var primaryAccum = outputAccum.get(primaryKey);
        if (primaryAccum == null) return null;

        var outputs = new ObjectArrayList<OutputRate>(outputAccum.size());
        for (var entry : outputAccum.entrySet()) {
            var acc = entry.getValue();
            outputs.add(new OutputRate(entry.getKey(), acc));
        }
        var inputs = new ObjectArrayList<InputRate>(inputMap.values());
        return new RecipeStep(favorite, recipe, primaryKey, primaryAccum, outputs, inputs);
    }

    private static void resolveInputs(ObjectArrayList<RecipeStep> steps, Object2IntLinkedOpenHashMap<StrictKey> produced) {
        // 先固定选材，避免靠前配方的返还物改变后续配方的选材顺序。
        for (var step : steps) {
            for (var input : step.inputs) {
                input.resolvedKey = resolveInputKey(input, produced.keySet());
            }
        }
        for (var step : steps) {
            for (var input : step.inputs) {
                if (input.singleKey != null) continue;
                var remainder = choiceRemainder(input);
                if (remainder.isEmpty()) continue;
                var key = StrictKey.of(remainder);
                produced.putIfAbsent(key, 0);
                Rate rate = null;
                for (var output : step.outputs) {
                    if (output.key.equals(key)) {
                        rate = output.rate;
                        break;
                    }
                }
                if (rate == null) {
                    rate = new Rate();
                    step.outputs.add(new OutputRate(key, rate));
                }
                rate.add(satMul(input.exactAmount, remainder.getAmount()), 1);
                rate.expected += input.expected * remainder.getAmount();
            }
        }
    }

    // 未选材时只统计所有候选都能返还的同种、同数量容器。
    private static EmiStack choiceRemainder(InputRate input) {
        EmiStack common = null;
        for (var stack : input.ingredient.getEmiStacks()) {
            if (input.resolvedKey != null && !stack.isStrictEqual(input.resolvedKey.stack)) continue;
            var remainder = stack.getRemainder();
            if (remainder.isEmpty() || remainder.getAmount() <= 0 || remainder.isStrictEqual(stack)) return EmiStack.EMPTY;
            if (common != null && (!common.isStrictEqual(remainder) || common.getAmount() != remainder.getAmount())) {
                return EmiStack.EMPTY;
            }
            common = remainder;
        }
        return common == null ? EmiStack.EMPTY : common;
    }

    private static @Nullable StrictKey resolveInputKey(InputRate input, Set<StrictKey> producedKeys) {
        if (input.singleKey != null) {
            return input.singleKey;
        }
        if (BoM.getRecipe(input.ingredient) instanceof EmiResolutionRecipe err && !err.stack.isEmpty()) {
            // 组外的明确选材属于外购原料。标签重载后只沿用仍然合法的选择。
            for (var candidate : input.ingredient.getEmiStacks()) {
                if (candidate.isStrictEqual(err.stack)) return StrictKey.of(err.stack);
            }
        }
        var stacks = input.ingredient.getEmiStacks();
        for (var key : producedKeys) {
            for (int i = 0; i < stacks.size(); i++) {
                if (stacks.get(i).isStrictEqual(key.stack)) {
                    return key;
                }
            }
        }
        return null;
    }

    private static boolean isSelfCatalyst(EmiIngredient ingredient) {
        var stacks = ingredient.getEmiStacks();
        if (stacks.isEmpty()) return false;
        for (int i = 0; i < stacks.size(); i++) {
            var stack = stacks.get(i);
            if (!stack.getRemainder().isStrictEqual(stack)) {
                return false;
            }
        }
        return true;
    }

    private static boolean containsStrictOutput(EmiRecipe recipe, EmiStack target) {
        for (var out : recipe.getOutputs()) {
            if (out.isStrictEqual(target)) return true;
        }
        return false;
    }

    private static EmiStack matchingOutputOrFirst(EmiRecipe recipe, EmiIngredient target) {
        var outputs = recipe.getOutputs();
        if (outputs.isEmpty()) return EmiStack.EMPTY;
        var targetStacks = target.getEmiStacks();
        for (var out : outputs) {
            for (int i = 0; i < targetStacks.size(); i++) {
                if (out.isStrictEqual(targetStacks.get(i))) {
                    return out;
                }
            }
        }
        return outputs.getFirst();
    }

    public static long outputAmountFor(EmiRecipe recipe, EmiIngredient target) {
        var matched = matchingOutputOrFirst(recipe, target);
        if (matched.isEmpty()) return 1L;
        long total = 0L;
        for (var out : recipe.getOutputs()) {
            if (out.isStrictEqual(matched)) {
                total = satAdd(total, out.getAmount());
            }
        }
        return Math.max(1L, total);
    }

    private static double roundingTolerance(double value) {
        // 容差随数量级变化，但不能吞掉一个完整单位的缺口。
        return Math.min(0.25, 4 * Math.ulp(value));
    }

    private static long ceilBatches(double needed, double perBatch) {
        if (needed <= 0.0 || perBatch <= 0.0) return 0L;
        double raw = needed / perBatch;
        return Math.max(1L, (long) Math.ceil(raw - roundingTolerance(raw)));
    }

    static long satAdd(long a, long b) {
        long r = a + b;
        if (((a ^ r) & (b ^ r)) < 0L) {
            return Long.MAX_VALUE;
        }
        return r;
    }

    static long satMul(long a, long b) {
        if (a <= 0L || b <= 0L) return 0L;
        if (a > Long.MAX_VALUE / b) return Long.MAX_VALUE;
        return a * b;
    }
}
