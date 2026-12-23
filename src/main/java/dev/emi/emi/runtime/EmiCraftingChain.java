package dev.emi.emi.runtime;

import java.util.LinkedHashMap;
import java.util.List;

import org.jetbrains.annotations.Nullable;

import dev.emi.emi.api.recipe.EmiRecipe;
import dev.emi.emi.api.recipe.EmiResolutionRecipe;
import dev.emi.emi.api.stack.EmiIngredient;
import dev.emi.emi.api.stack.EmiStack;
import dev.emi.emi.bom.BoM;
import it.unimi.dsi.fastutil.objects.Object2DoubleLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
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
        boolean exact = true;
        double effective;

        void add(long amount, float chance) {
            if (exact && chance == 1.0f) {
                exactAmount = satAdd(exactAmount, amount);
                effective = exactAmount;
            } else {
                exact = false;
                // 使用配方声明的十进制概率，避免 0.1f 放大后多算一份。
                effective += amount * Double.parseDouble(Float.toString(chance));
            }
        }

        long scaled(long batches) {
            return exact ? satMul(batches, exactAmount) : ceilBatches(batches * effective, 1);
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

        double outputRate(StrictKey key) {
            double sum = 0.0;
            for (int i = 0; i < outputs.size(); i++) {
                var out = outputs.get(i);
                if (out.key.equals(key)) sum += out.rate.effective;
            }
            return sum;
        }

        double netYield(StrictKey key, double output) {
            double sum = 0.0;
            for (int i = 0; i < inputs.size(); i++) {
                var in = inputs.get(i);
                if (key.equals(in.resolvedKey)) sum += in.effective;
            }
            double net = output - sum;
            return net > roundingTolerance(output) ? net : 0;
        }
    }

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
        var producedKeys = new LinkedHashMap<StrictKey, Boolean>();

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
                    producedKeys.putIfAbsent(step.primaryKey, Boolean.TRUE);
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
                producedKeys.putIfAbsent(outs.get(j).key, Boolean.FALSE);
            }
        }

        var consumedInChain = new LinkedHashMap<StrictKey, Boolean>();
        for (int i = 0; i < steps.size(); i++) {
            var inputs = steps.get(i).inputs;
            for (int j = 0; j < inputs.size(); j++) {
                var in = inputs.get(j);
                in.resolvedKey = resolveInputKey(in, producedKeys);
                if (in.resolvedKey != null) {
                    consumedInChain.put(in.resolvedKey, Boolean.TRUE);
                }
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

        boolean anyTargetRecipe = false;
        for (int i = 0; i < steps.size(); i++) {
            var step = steps.get(i);
            if (!consumedInChain.containsKey(step.primaryKey)) {
                step.target = true;
                anyTargetRecipe = true;
            } else if (plainTargetByKey.containsKey(step.primaryKey)) {
                step.target = true;
                anyTargetRecipe = true;
            }
        }
        if (!anyTargetRecipe && !steps.isEmpty()) {
            steps.getFirst().target = true;
        }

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

        var suppliers = new Object2IntOpenHashMap<StrictKey>();
        suppliers.defaultReturnValue(-1);
        for (int i = 0; i < steps.size(); i++) {
            var step = steps.get(i);
            if (step.netYield(step.primaryKey, step.primaryPerBatch.effective) > 0) {
                suppliers.putIfAbsent(step.primaryKey, i);
            }
        }
        for (int i = 0; i < steps.size(); i++) {
            var step = steps.get(i);
            for (var out : step.outputs) {
                if (step.netYield(out.key, out.rate.effective) > 0) suppliers.putIfAbsent(out.key, i);
            }
        }

        long[] batches = new long[steps.size()];
        for (var entry : externalTargets.object2LongEntrySet()) {
            int idx = suppliers.getInt(entry.getKey());
            if (idx >= 0) {
                var step = steps.get(idx);
                batches[idx] = Math.max(batches[idx], ceilBatches(entry.getLongValue(), step.outputRate(entry.getKey())));
            }
        }

        // shortcut: 回收链额外允许 512 轮迭代，未收敛时退回首次展开的缺料结果，避免无解环无限增产。
        int maxRounds = steps.size() * 2 + 512;
        long[] firstPass = null;
        var produced = new Object2DoubleLinkedOpenHashMap<StrictKey>();
        var demanded = new Object2DoubleLinkedOpenHashMap<StrictKey>();
        for (int round = 0; round < maxRounds; round++) {
            produced.clear();
            demanded.clear();
            for (var entry : externalTargets.object2LongEntrySet()) {
                demanded.put(entry.getKey(), (double) entry.getLongValue());
            }
            for (int i = 0; i < steps.size(); i++) {
                long b = batches[i];
                if (b <= 0) continue;
                var step = steps.get(i);
                for (int j = 0; j < step.outputs.size(); j++) {
                    var out = step.outputs.get(j);
                    produced.addTo(out.key, b * out.rate.effective);
                }
                for (int j = 0; j < step.inputs.size(); j++) {
                    var in = step.inputs.get(j);
                    if (in.resolvedKey != null) {
                        demanded.addTo(in.resolvedKey, b * in.effective);
                    }
                }
            }

            boolean changed = false;
            for (var entry : demanded.object2DoubleEntrySet()) {
                var key = entry.getKey();
                double deficit = entry.getDoubleValue() - produced.getDouble(key);
                if (deficit <= roundingTolerance(entry.getDoubleValue())) continue;

                int supplierIdx = suppliers.getInt(key);
                if (supplierIdx < 0) continue;
                var supplier = steps.get(supplierIdx);
                double netYield = supplier.netYield(key, supplier.outputRate(key));

                long extraBatches = ceilBatches(deficit, netYield);
                if (extraBatches > 0) {
                    batches[supplierIdx] = satAdd(batches[supplierIdx], extraBatches);
                    for (var out : supplier.outputs) {
                        produced.addTo(out.key, extraBatches * out.rate.effective);
                    }
                    changed = true;
                }
            }
            if (!changed) break;
            if (round == steps.size()) firstPass = batches.clone();
            if (round == maxRounds - 1) batches = firstPass;
        }

        var totalProduced = new Object2LongLinkedOpenHashMap<StrictKey>();
        var totalConsumed = new Object2LongLinkedOpenHashMap<StrictKey>();
        var unresolvedInputs = new Object2LongLinkedOpenHashMap<IngredientKey>();

        for (int i = 0; i < steps.size(); i++) {
            long b = batches[i];
            if (b <= 0) continue;
            var step = steps.get(i);
            for (int j = 0; j < step.outputs.size(); j++) {
                var out = step.outputs.get(j);
                long amt = out.rate.scaled(b);
                if (amt > 0) {
                    totalProduced.put(out.key, satAdd(totalProduced.getLong(out.key), amt));
                }
            }
            for (int j = 0; j < step.inputs.size(); j++) {
                var in = step.inputs.get(j);
                long amt = in.scaled(b);
                if (amt <= 0) continue;
                if (in.resolvedKey != null) {
                    totalConsumed.put(in.resolvedKey, satAdd(totalConsumed.getLong(in.resolvedKey), amt));
                } else {
                    var ik = IngredientKey.of(in.ingredient);
                    unresolvedInputs.put(ik, satAdd(unresolvedInputs.getLong(ik), amt));
                }
            }
        }

        var allKeys = new LinkedHashMap<StrictKey, Boolean>();
        for (var k : externalTargets.keySet()) allKeys.put(k, Boolean.TRUE);
        for (var k : totalProduced.keySet()) allKeys.put(k, Boolean.TRUE);
        for (var k : totalConsumed.keySet()) allKeys.put(k, Boolean.TRUE);

        var outputsList = new ObjectArrayList<AmountEntry>();
        var rawInputsList = new ObjectArrayList<AmountEntry>();
        var remaindersList = new ObjectArrayList<AmountEntry>();

        for (var key : allKeys.keySet()) {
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

    private static @Nullable StrictKey resolveInputKey(InputRate input, LinkedHashMap<StrictKey, Boolean> producedKeys) {
        if (input.singleKey != null) {
            return input.singleKey;
        }
        if (BoM.getRecipe(input.ingredient) instanceof EmiResolutionRecipe err && !err.stack.isEmpty()) {
            var resolved = StrictKey.of(err.stack);
            if (producedKeys.containsKey(resolved)) {
                return resolved;
            }
        }
        var stacks = input.ingredient.getEmiStacks();
        for (var entry : producedKeys.entrySet()) {
            if (!entry.getValue()) continue;
            var candidate = entry.getKey().stack;
            for (int i = 0; i < stacks.size(); i++) {
                if (stacks.get(i).isStrictEqual(candidate)) {
                    return entry.getKey();
                }
            }
        }
        for (var entry : producedKeys.entrySet()) {
            if (entry.getValue()) continue;
            var candidate = entry.getKey().stack;
            for (int i = 0; i < stacks.size(); i++) {
                if (stacks.get(i).isStrictEqual(candidate)) {
                    return entry.getKey();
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
