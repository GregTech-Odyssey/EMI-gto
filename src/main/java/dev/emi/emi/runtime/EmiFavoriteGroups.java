package dev.emi.emi.runtime;

import java.util.Collections;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.jetbrains.annotations.Nullable;

import net.minecraft.util.GsonHelper;

import dev.emi.emi.api.EmiHooks;
import dev.emi.emi.api.recipe.EmiRecipe;
import dev.emi.emi.api.stack.EmiIngredient;
import dev.emi.emi.api.stack.FluidEmiStack;
import dev.emi.emi.api.stack.ItemEmiStack;
import dev.emi.emi.api.stack.EmiStack;
import dev.emi.emi.api.stack.serializer.EmiIngredientSerializer;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;

/**
 * 收藏栏书签分组与合成链状态归属。
 * <p>
 * 不变量：
 * <ul>
 *   <li>每个 {@link Group} 的成员按身份（{@code ==}）引用 {@link EmiFavorites#favorites} 中的条目，并在底层列表中保持连续且互不重叠。</li>
 *   <li>写入口统一通过 {@link #rebuildSnapshot()} 生成不可变读视图并经 {@code volatile} 发布，供渲染线程无锁读取。</li>
 * </ul>
 */
public final class EmiFavoriteGroups {
    private static final ObjectArrayList<Group> GROUPS = new ObjectArrayList<>();
    private static volatile Snapshot snapshot = Snapshot.EMPTY;
    private static volatile boolean calculateAll = false;
    private static volatile @Nullable EmiCraftingChain.Plan allPlanCache = null;

    private EmiFavoriteGroups() {}

    public static final class Group {
        final ObjectArrayList<EmiFavorite> members = new ObjectArrayList<>();
        boolean collapsed;
        boolean craftingChain;
        boolean singleAllowed;
        private volatile @Nullable EmiCraftingChain.Plan cachedPlan;

        Group(List<EmiFavorite> initialMembers, boolean collapsed, boolean craftingChain, boolean singleAllowed) {
            this.members.addAll(initialMembers);
            this.collapsed = collapsed;
            this.craftingChain = craftingChain;
            this.singleAllowed = singleAllowed;
        }

        public List<EmiFavorite> members() {
            return Collections.unmodifiableList(members);
        }

        public boolean isCollapsed() {
            return collapsed;
        }

        public boolean isCraftingChain() {
            return craftingChain;
        }

        public EmiCraftingChain.Plan plan() {
            var local = cachedPlan;
            if (local == null) {
                local = EmiCraftingChain.calculate(members);
                cachedPlan = local;
            }
            return local;
        }

        void invalidatePlan() {
            cachedPlan = null;
        }
    }

    public static final class Snapshot {
        static final Snapshot EMPTY = createEmpty();

        public final List<EmiFavorite> displayFavorites;
        public final List<Group> groups;
        final Reference2ObjectOpenHashMap<EmiFavorite, Group> memberToGroup;
        final Reference2IntOpenHashMap<EmiFavorite> displayIndex;
        final Reference2IntOpenHashMap<Group> firstDisplayIndex;
        final Reference2IntOpenHashMap<Group> lastDisplayIndex;
        final int backingSize;

        Snapshot(
                List<EmiFavorite> displayFavorites,
                List<Group> groups,
                Reference2ObjectOpenHashMap<EmiFavorite, Group> memberToGroup,
                Reference2IntOpenHashMap<EmiFavorite> displayIndex,
                Reference2IntOpenHashMap<Group> firstDisplayIndex,
                Reference2IntOpenHashMap<Group> lastDisplayIndex,
                int backingSize) {
            this.displayFavorites = displayFavorites;
            this.groups = groups;
            this.memberToGroup = memberToGroup;
            this.displayIndex = displayIndex;
            this.firstDisplayIndex = firstDisplayIndex;
            this.lastDisplayIndex = lastDisplayIndex;
            this.backingSize = backingSize;
        }

        private static Snapshot createEmpty() {
            var dispIdx = new Reference2IntOpenHashMap<EmiFavorite>(0);
            dispIdx.defaultReturnValue(-1);
            var firstIdx = new Reference2IntOpenHashMap<Group>(0);
            firstIdx.defaultReturnValue(-1);
            var lastIdx = new Reference2IntOpenHashMap<Group>(0);
            lastIdx.defaultReturnValue(-1);
            return new Snapshot(
                    List.of(),
                    List.of(),
                    new Reference2ObjectOpenHashMap<>(0),
                    dispIdx,
                    firstIdx,
                    lastIdx,
                    0);
        }

        public @Nullable Group groupOf(EmiFavorite favorite) {
            return memberToGroup.get(favorite);
        }

        public int firstDisplayIndexOf(Group group) {
            return firstDisplayIndex.getInt(group);
        }

        public int lastDisplayIndexOf(Group group) {
            return lastDisplayIndex.getInt(group);
        }
    }

    public static Snapshot snapshot() {
        var current = snapshot;
        if (current.backingSize != EmiFavorites.favorites.size()) {
            rebuildSnapshot();
            current = snapshot;
        }
        return current;
    }

    public static List<EmiFavorite> displayFavorites() {
        if (GROUPS.isEmpty()) {
            return EmiFavorites.favorites;
        }
        return snapshot().displayFavorites;
    }

    public static List<Group> groups() {
        return snapshot().groups;
    }

    public static @Nullable Group groupOf(@Nullable EmiIngredient ingredient) {
        if (!(ingredient instanceof EmiFavorite fav) || GROUPS.isEmpty()) {
            return null;
        }
        return snapshot().groupOf(fav);
    }

    public static int groupIndexOf(EmiFavorite favorite) {
        if (GROUPS.isEmpty()) return -1;
        var group = snapshot().groupOf(favorite);
        if (group == null) return -1;
        for (int i = 0; i < GROUPS.size(); i++) {
            if (GROUPS.get(i) == group) return i;
        }
        return -1;
    }

    public static boolean isCalculateAll() {
        return calculateAll;
    }

    public static void toggleCalculateAll() {
        calculateAll = !calculateAll;
        allPlanCache = null;
        EmiPersistentData.save();
    }

    public static void setCalculateAll(boolean enabled) {
        calculateAll = enabled;
        allPlanCache = null;
    }

    public static EmiCraftingChain.Plan allBookmarksPlan() {
        var local = allPlanCache;
        if (local == null) {
            local = EmiCraftingChain.calculate(EmiFavorites.favorites);
            allPlanCache = local;
        }
        return local;
    }

    public static void clear() {
        GROUPS.clear();
        calculateAll = false;
        allPlanCache = null;
        snapshot = Snapshot.EMPTY;
    }

    public static void invalidateCalculations() {
        allPlanCache = null;
        for (int i = 0; i < GROUPS.size(); i++) {
            GROUPS.get(i).invalidatePlan();
        }
        if (!GROUPS.isEmpty()) {
            rebuildSnapshot();
        }
    }

    public static void onFavoritesMutated() {
        allPlanCache = null;
        for (int i = 0; i < GROUPS.size(); i++) {
            GROUPS.get(i).invalidatePlan();
        }
        rebuildSnapshot();
    }

    public static JsonArray save() {
        rebuildSnapshot();
        var arr = new JsonArray();
        for (int i = 0; i < GROUPS.size(); i++) {
            var g = GROUPS.get(i);
            var obj = new JsonObject();
            if (g.collapsed) obj.addProperty("collapsed", true);
            if (g.craftingChain) obj.addProperty("chain", true);
            if (g.singleAllowed) obj.addProperty("single", true);
            arr.add(obj);
        }
        return arr;
    }

    public static void loadFromFavorites(
            Int2ObjectLinkedOpenHashMap<ObjectArrayList<EmiFavorite>> groupedMembers,
            JsonArray groupMeta,
            boolean calcAll) {
        GROUPS.clear();
        calculateAll = calcAll;
        allPlanCache = null;
        for (var entry : groupedMembers.int2ObjectEntrySet()) {
            int id = entry.getIntKey();
            var list = entry.getValue();
            if (list.isEmpty()) continue;
            boolean collapsed = false;
            boolean chain = false;
            boolean single = false;
            if (id >= 0 && id < groupMeta.size() && groupMeta.get(id).isJsonObject()) {
                JsonObject meta = groupMeta.get(id).getAsJsonObject();
                collapsed = GsonHelper.getAsBoolean(meta, "collapsed", false);
                chain = GsonHelper.getAsBoolean(meta, "chain", false);
                single = GsonHelper.getAsBoolean(meta, "single", false);
            }
            if (list.size() >= 2 || chain || single) {
                GROUPS.add(new Group(list, collapsed, chain, single || list.size() == 1));
            }
        }
        rebuildSnapshot();
    }

    /// 切换分组折叠显示（左键点击 [）
    public static void toggleCollapsed(Group group) {
        group.collapsed = !group.collapsed;
        rebuildSnapshot();
        EmiPersistentData.save();
    }

    /// 切换分组合成链配平状态（右键点击 [）
    public static void toggleCraftingChain(Group group) {
        group.craftingChain = !group.craftingChain;
        group.invalidatePlan();
        rebuildSnapshot();
        EmiPersistentData.save();
    }

    /// 解散分组并保留内部所有收藏条目（Shift + 左键点击 [）
    public static void disbandGroup(Group group) {
        if (GROUPS.remove(group)) {
            rebuildSnapshot();
            EmiPersistentData.save();
        }
    }

    /// 一键成组（Shift + A）：根据目标配方及 BoM 默认中间产物自动生成开启合成链的书签组
    public static boolean createAutoChainGroup(@Nullable EmiIngredient target, @Nullable EmiRecipe recipe) {
        var chainEntries = EmiCraftingChain.collectDefaultRecipeChain(target, recipe);
        if (chainEntries.isEmpty()) {
            return false;
        }
        EmiFavorites.favorites.addAll(chainEntries);
        GROUPS.add(new Group(chainEntries, false, true, chainEntries.size() == 1));
        onFavoritesMutated();
        EmiHooks.onFavoritesChanged();
        EmiPersistentData.save();
        return true;
    }

    /// 左键拖到槽位中心或 Left Alt + 左键拖动：创建新分组或并入已有分组
    public static boolean mergeIntoGroup(EmiFavorite anchor, EmiIngredient incomingRaw, boolean insertBeforeAnchor) {
        var incoming = materializeIncomingFavorite(incomingRaw, true);
        if (incoming == null || incoming == anchor) {
            return false;
        }
        int anchorIdx = identityIndexOf(EmiFavorites.favorites, anchor);
        if (anchorIdx < 0) {
            return false;
        }

        var oldGroup = rawGroupOf(incoming);
        var targetGroup = rawGroupOf(anchor);

        int existingIdx = identityIndexOf(EmiFavorites.favorites, incoming);
        if (existingIdx >= 0) {
            EmiFavorites.favorites.remove(existingIdx);
            if (existingIdx < anchorIdx) {
                anchorIdx--;
            }
        }
        if (oldGroup != null && oldGroup != targetGroup) {
            oldGroup.members.remove(incoming);
            oldGroup.invalidatePlan();
        }

        int insertIdx = insertBeforeAnchor ? anchorIdx : anchorIdx + 1;
        insertIdx = Math.clamp(insertIdx, 0, EmiFavorites.favorites.size());
        EmiFavorites.favorites.add(insertIdx, incoming);

        if (targetGroup != null) {
            targetGroup.members.remove(incoming);
            int memberAnchor = identityIndexOf(targetGroup.members, anchor);
            int memberInsert = memberAnchor < 0
                    ? targetGroup.members.size()
                    : (insertBeforeAnchor ? memberAnchor : memberAnchor + 1);
            targetGroup.members.add(memberInsert, incoming);
            targetGroup.invalidatePlan();
        } else {
            var members = new ObjectArrayList<EmiFavorite>(2);
            if (insertBeforeAnchor) {
                members.add(incoming);
                members.add(anchor);
            } else {
                members.add(anchor);
                members.add(incoming);
            }
            GROUPS.add(new Group(members, false, false, false));
        }

        onFavoritesMutated();
        EmiHooks.onFavoritesChanged();
        EmiPersistentData.save();
        return true;
    }

    /// Right Alt + 左键拖动：将收藏项移出所在分组并放到非分组边界位置
    public static boolean removeFromGroupAndMove(EmiIngredient draggedRaw, int displayEdgeIndex) {
        var fav = materializeIncomingFavorite(draggedRaw, false);
        if (fav == null) return false;

        int rawTarget = displayEdgeToUngroupedBackingIndex(displayEdgeIndex, rawGroupOf(fav));
        var oldGroup = rawGroupOf(fav);
        if (oldGroup != null) {
            oldGroup.members.remove(fav);
            oldGroup.singleAllowed = false;
            oldGroup.invalidatePlan();
        }
        int oldIdx = identityIndexOf(EmiFavorites.favorites, fav);
        if (oldIdx >= 0) {
            EmiFavorites.favorites.remove(oldIdx);
            if (oldIdx < rawTarget) {
                rawTarget--;
            }
        }
        rawTarget = Math.clamp(rawTarget, 0, EmiFavorites.favorites.size());
        EmiFavorites.favorites.add(rawTarget, fav);

        onFavoritesMutated();
        EmiHooks.onFavoritesChanged();
        EmiPersistentData.save();
        return true;
    }

    /// 普通边缘拖拽重排：组内拖动保持组内重排，组外拖动避免意外插入其他分组内部
    public static void reorderAtDisplayEdge(EmiIngredient draggedRaw, int displayEdgeIndex) {
        if (draggedRaw instanceof EmiFavorite.Synthetic) return;
        var draggedFav = draggedRaw instanceof EmiFavorite f ? f : null;
        var sourceGroup = draggedFav != null ? rawGroupOf(draggedFav) : null;

        int rawTarget;
        if (sourceGroup != null && isDisplayEdgeTouchingGroup(displayEdgeIndex, sourceGroup)) {
            rawTarget = displayEdgeToRawIndex(displayEdgeIndex, sourceGroup);
        } else {
            rawTarget = displayEdgeToUngroupedBackingIndex(displayEdgeIndex, sourceGroup);
        }

        var materialized = materializeIncomingFavorite(draggedRaw, sourceGroup != null);
        if (materialized == null) return;

        int oldIdx = identityIndexOf(EmiFavorites.favorites, materialized);
        if (oldIdx >= 0) {
            EmiFavorites.favorites.remove(oldIdx);
            if (oldIdx < rawTarget) {
                rawTarget--;
            }
        }
        rawTarget = Math.clamp(rawTarget, 0, EmiFavorites.favorites.size());
        EmiFavorites.favorites.add(rawTarget, materialized);

        if (sourceGroup != null) {
            // 若在同组范围内重排，按底层新顺序同步组内顺序
            syncGroupOrderFromBacking(sourceGroup);
            sourceGroup.invalidatePlan();
        }
        onFavoritesMutated();
        EmiHooks.onFavoritesChanged();
        EmiPersistentData.save();
    }

    /// 拖动整个分组的 [ 括号移动整组位置
    public static void moveGroupToDisplayEdge(Group group, int displayEdgeIndex) {
        if (group.members.isEmpty()) return;
        int rawTarget = displayEdgeToUngroupedBackingIndex(displayEdgeIndex, group);
        int removedBefore = 0;
        var movingSet = new ReferenceOpenHashSet<>(group.members);
        for (int i = 0; i < EmiFavorites.favorites.size(); i++) {
            if (movingSet.contains(EmiFavorites.favorites.get(i))) {
                if (i < rawTarget) {
                    removedBefore++;
                }
                EmiFavorites.favorites.remove(i--);
            }
        }
        int insertAt = Math.clamp(rawTarget - removedBefore, 0, EmiFavorites.favorites.size());
        EmiFavorites.favorites.addAll(insertAt, group.members);
        onFavoritesMutated();
        EmiHooks.onFavoritesChanged();
        EmiPersistentData.save();
    }

    /// 修饰键 + 滚轮调整单条书签数量
    public static boolean adjustFavoriteAmount(EmiFavorite favorite, int scrollSteps, boolean shift, boolean ctrl) {
        if (scrollSteps == 0 || favorite instanceof EmiFavorite.Synthetic) {
            return false;
        }
        long current = favorite.getAmount();
        long next = computeAdjustedAmount(favorite, current, scrollSteps, shift, ctrl);
        if (next == current) {
            return false;
        }
        favorite.setAmount(next);
        onFavoritesMutated();
        EmiPersistentData.save();
        return true;
    }

    /// 修饰键 + 滚轮在分组 [ 括号上缩放分组目标产物数量
    public static boolean adjustGroupAmount(Group group, int scrollSteps, boolean shift, boolean ctrl) {
        if (scrollSteps == 0 || group.members.isEmpty()) {
            return false;
        }
        boolean anyChanged = false;
        if (group.craftingChain) {
            var plan = group.plan();
            boolean anyOutputRole = false;
            for (int i = 0; i < group.members.size(); i++) {
                var m = group.members.get(i);
                var summary = plan.memberSummaries().get(m);
                if (summary != null && summary.role() == EmiCraftingChain.SlotRole.OUTPUT) {
                    anyOutputRole = true;
                    long next = computeAdjustedAmount(m, m.getAmount(), scrollSteps, shift, ctrl);
                    if (next != m.getAmount()) {
                        m.setAmount(next);
                        anyChanged = true;
                    }
                }
            }
            if (!anyOutputRole) {
                var first = group.members.getFirst();
                long next = computeAdjustedAmount(first, first.getAmount(), scrollSteps, shift, ctrl);
                if (next != first.getAmount()) {
                    first.setAmount(next);
                    anyChanged = true;
                }
            }
        } else {
            for (int i = 0; i < group.members.size(); i++) {
                var m = group.members.get(i);
                long next = computeAdjustedAmount(m, m.getAmount(), scrollSteps, shift, ctrl);
                if (next != m.getAmount()) {
                    m.setAmount(next);
                    anyChanged = true;
                }
            }
        }
        if (anyChanged) {
            onFavoritesMutated();
            EmiPersistentData.save();
        }
        return anyChanged;
    }

    private static long computeAdjustedAmount(
            EmiFavorite favorite, long current, int scrollSteps, boolean shift, boolean ctrl) {
        boolean fluid = !favorite.getStack().isEmpty()
                && favorite.getStack().getEmiStacks().getFirst() instanceof FluidEmiStack;
        long unit = favorite.getRecipe() != null
                ? EmiCraftingChain.outputAmountFor(favorite.getRecipe(), favorite.getStack())
                : (fluid ? 1000L : 1L);

        if (ctrl && !shift) {
            int steps = Math.min(Math.abs(scrollSteps), 30);
            if (scrollSteps > 0) {
                long base = current <= 0L ? unit : current;
                for (int i = 0; i < steps; i++) {
                    base = EmiCraftingChain.satMul(base, 2L);
                }
                return Math.max(1L, base);
            } else {
                long base = Math.max(1L, current);
                return Math.max(1L, base >> steps);
            }
        }

        long step = ctrl && shift ? EmiCraftingChain.satMul(unit, fluid ? 10L : 64L) : unit;
        if (scrollSteps > 0) {
            if (current <= 0L) {
                return Math.max(1L, EmiCraftingChain.satMul(step, scrollSteps));
            }
            if (ctrl && shift && current == unit && step > unit) {
                return Math.max(1L, EmiCraftingChain.satMul(step, scrollSteps));
            }
            return Math.max(1L, EmiCraftingChain.satAdd(current, EmiCraftingChain.satMul(step, scrollSteps)));
        } else {
            long sub = EmiCraftingChain.satMul(step, -scrollSteps);
            return current <= sub ? Math.max(1L, unit == step ? 1L : unit) : current - sub;
        }
    }

    private static @Nullable EmiFavorite materializeIncomingFavorite(
            EmiIngredient raw, boolean allowDuplicateUngrouped) {
        if (raw instanceof EmiFavorite.Synthetic) {
            return null;
        }
        if (raw instanceof EmiFavorite.Craftable craftable) {
            raw = craftable.getStack();
        }
        if (raw instanceof EmiFavorite fav) {
            if (identityIndexOf(EmiFavorites.favorites, fav) >= 0) {
                return fav;
            }
            var serialized = EmiIngredientSerializer.getDeserialized(
                    EmiIngredientSerializer.getSerialized(fav.getStack()));
            if (serialized.isEmpty()) return null;
            if (serialized instanceof EmiStack es && fav.getRecipe() != null && fav.getRecipe().getId() != null) {
                es = es.copy();
                if (es instanceof ItemEmiStack ies) {
                    ies.getItemStack().setCount(1);
                }
                return new EmiFavorite(es, fav.getRecipe());
            }
            return new EmiFavorite(serialized, null);
        }

        var deserialized = EmiIngredientSerializer.getDeserialized(EmiIngredientSerializer.getSerialized(raw));
        if (deserialized.isEmpty()) {
            return null;
        }
        if (!allowDuplicateUngrouped) {
            for (int i = 0; i < EmiFavorites.favorites.size(); i++) {
                var existing = EmiFavorites.favorites.get(i);
                if (existing.getRecipe() == null && rawGroupOf(existing) == null
                        && existing.strictEquals(deserialized)) {
                    return existing;
                }
            }
        }
        return new EmiFavorite(deserialized, null);
    }

    public static int displayEdgeToUngroupedBackingIndex(int displayEdge, @Nullable Group movingGroup) {
        var snap = snapshot();
        var disp = snap.displayFavorites;
        if (disp.isEmpty() || displayEdge <= 0) {
            return 0;
        }
        if (displayEdge >= disp.size()) {
            return EmiFavorites.favorites.size();
        }
        var rightFav = disp.get(displayEdge);
        var leftFav = disp.get(displayEdge - 1);
        var rightGroup = snap.groupOf(rightFav);
        var leftGroup = snap.groupOf(leftFav);

        if (rightGroup != null && rightGroup == leftGroup && rightGroup != movingGroup) {
            int gStartDisp = snap.firstDisplayIndexOf(rightGroup);
            int gEndDisp = snap.lastDisplayIndexOf(rightGroup) + 1;
            boolean snapStart = (displayEdge - gStartDisp) <= (gEndDisp - displayEdge);
            var boundaryMember = snapStart
                    ? rightGroup.members.getFirst()
                    : rightGroup.members.getLast();
            int rawIdx = identityIndexOf(EmiFavorites.favorites, boundaryMember);
            return rawIdx < 0 ? EmiFavorites.favorites.size() : (snapStart ? rawIdx : rawIdx + 1);
        }

        if (rightGroup != null && rightGroup != movingGroup) {
            int rawFirst = identityIndexOf(EmiFavorites.favorites, rightGroup.members.getFirst());
            if (rawFirst >= 0) return rawFirst;
        }
        int rawRight = identityIndexOf(EmiFavorites.favorites, rightFav);
        return rawRight >= 0 ? rawRight : EmiFavorites.favorites.size();
    }

    private static boolean isDisplayEdgeTouchingGroup(int displayEdge, Group group) {
        var snap = snapshot();
        int first = snap.firstDisplayIndexOf(group);
        int last = snap.lastDisplayIndexOf(group);
        return first >= 0 && displayEdge >= first && displayEdge <= last + 1;
    }

    private static int displayEdgeToRawIndex(int displayEdge, Group sameGroup) {
        var snap = snapshot();
        var disp = snap.displayFavorites;
        if (displayEdge <= snap.firstDisplayIndexOf(sameGroup)) {
            int start = identityIndexOf(EmiFavorites.favorites, sameGroup.members.getFirst());
            return Math.max(0, start);
        }
        if (displayEdge > snap.lastDisplayIndexOf(sameGroup) || displayEdge >= disp.size()) {
            int end = identityIndexOf(EmiFavorites.favorites, sameGroup.members.getLast());
            return end < 0 ? EmiFavorites.favorites.size() : end + 1;
        }
        var targetFav = disp.get(displayEdge);
        int raw = identityIndexOf(EmiFavorites.favorites, targetFav);
        return raw < 0 ? EmiFavorites.favorites.size() : raw;
    }

    private static void syncGroupOrderFromBacking(Group group) {
        var set = new ReferenceOpenHashSet<>(group.members);
        group.members.clear();
        for (int i = 0; i < EmiFavorites.favorites.size(); i++) {
            var fav = EmiFavorites.favorites.get(i);
            if (set.contains(fav)) {
                group.members.add(fav);
            }
        }
    }

    private static @Nullable Group rawGroupOf(EmiFavorite favorite) {
        for (int i = 0; i < GROUPS.size(); i++) {
            var g = GROUPS.get(i);
            if (identityIndexOf(g.members, favorite) >= 0) {
                return g;
            }
        }
        return null;
    }

    static synchronized void rebuildSnapshot() {
        var backing = EmiFavorites.favorites;
        if (backing.isEmpty()) {
            GROUPS.clear();
            snapshot = Snapshot.EMPTY;
            return;
        }
        if (GROUPS.isEmpty()) {
            var dispIdx = new Reference2IntOpenHashMap<EmiFavorite>(backing.size());
            dispIdx.defaultReturnValue(-1);
            for (int i = 0; i < backing.size(); i++) {
                dispIdx.put(backing.get(i), i);
            }
            var firstIdx = new Reference2IntOpenHashMap<Group>(0);
            firstIdx.defaultReturnValue(-1);
            var lastIdx = new Reference2IntOpenHashMap<Group>(0);
            lastIdx.defaultReturnValue(-1);
            snapshot = new Snapshot(
                    List.copyOf(backing),
                    List.of(),
                    new Reference2ObjectOpenHashMap<>(0),
                    dispIdx,
                    firstIdx,
                    lastIdx,
                    backing.size());
            return;
        }

        var presentInBacking = new ReferenceOpenHashSet<>(backing);
        var claimed = new ReferenceOpenHashSet<EmiFavorite>();
        for (int i = 0; i < GROUPS.size(); i++) {
            var g = GROUPS.get(i);
            for (int j = 0; j < g.members.size(); j++) {
                var m = g.members.get(j);
                if (!presentInBacking.contains(m) || !claimed.add(m)) {
                    g.members.remove(j--);
                    g.invalidatePlan();
                }
            }
            if (g.members.isEmpty() || (g.members.size() == 1 && !g.craftingChain && !g.singleAllowed)) {
                GROUPS.remove(i--);
            }
        }

        if (!GROUPS.isEmpty()) {
            var memberMap = new Reference2ObjectOpenHashMap<EmiFavorite, Group>();
            for (int i = 0; i < GROUPS.size(); i++) {
                var g = GROUPS.get(i);
                for (int j = 0; j < g.members.size(); j++) {
                    memberMap.put(g.members.get(j), g);
                }
            }

            // 保证每个分组在底层 favorites 中按首次出现位置连续排列
            var normalizedBacking = new ObjectArrayList<EmiFavorite>(backing.size());
            var emittedGroups = new ReferenceOpenHashSet<Group>(GROUPS.size());
            var orderedGroups = new ObjectArrayList<Group>(GROUPS.size());

            for (int i = 0; i < backing.size(); i++) {
                var fav = backing.get(i);
                var g = memberMap.get(fav);
                if (g == null) {
                    normalizedBacking.add(fav);
                } else if (emittedGroups.add(g)) {
                    orderedGroups.add(g);
                    // 按 backing 内的相对顺序稳定整理成员
                    var groupSet = new ReferenceOpenHashSet<>(g.members);
                    g.members.clear();
                    for (int k = i; k < backing.size(); k++) {
                        var candidate = backing.get(k);
                        if (groupSet.remove(candidate)) {
                            g.members.add(candidate);
                        }
                    }
                    normalizedBacking.addAll(g.members);
                }
            }
            if (!sameIdentityOrder(backing, normalizedBacking)) {
                backing.clear();
                backing.addAll(normalizedBacking);
            }
            GROUPS.clear();
            GROUPS.addAll(orderedGroups);
        }

        var memberToGroup = new Reference2ObjectOpenHashMap<EmiFavorite, Group>();
        for (int i = 0; i < GROUPS.size(); i++) {
            var g = GROUPS.get(i);
            for (int j = 0; j < g.members.size(); j++) {
                memberToGroup.put(g.members.get(j), g);
            }
        }

        var display = new ObjectArrayList<EmiFavorite>(backing.size());
        var dispIdx = new Reference2IntOpenHashMap<EmiFavorite>(backing.size());
        dispIdx.defaultReturnValue(-1);
        var firstIdx = new Reference2IntOpenHashMap<Group>(GROUPS.size());
        firstIdx.defaultReturnValue(-1);
        var lastIdx = new Reference2IntOpenHashMap<Group>(GROUPS.size());
        lastIdx.defaultReturnValue(-1);

        var handledGroups = new ReferenceOpenHashSet<Group>(GROUPS.size());
        for (int i = 0; i < backing.size(); i++) {
            var fav = backing.get(i);
            var g = memberToGroup.get(fav);
            if (g == null) {
                dispIdx.put(fav, display.size());
                display.add(fav);
            } else if (handledGroups.add(g)) {
                int groupFirst = display.size();
                appendVisibleGroupMembers(g, display, dispIdx);
                int groupLast = display.size() - 1;
                if (groupLast >= groupFirst) {
                    firstIdx.put(g, groupFirst);
                    lastIdx.put(g, groupLast);
                }
            }
        }

        snapshot = new Snapshot(
                List.copyOf(display),
                List.copyOf(GROUPS),
                memberToGroup,
                dispIdx,
                firstIdx,
                lastIdx,
                backing.size());
    }

    private static void appendVisibleGroupMembers(
            Group group, ObjectArrayList<EmiFavorite> display, Reference2IntOpenHashMap<EmiFavorite> dispIdx) {
        if (!group.collapsed || group.members.isEmpty()) {
            for (int i = 0; i < group.members.size(); i++) {
                var m = group.members.get(i);
                dispIdx.put(m, display.size());
                display.add(m);
            }
            return;
        }
        if (group.craftingChain) {
            var plan = group.plan();
            int added = 0;
            for (int i = 0; i < group.members.size(); i++) {
                var m = group.members.get(i);
                var summary = plan.memberSummaries().get(m);
                if (summary != null && summary.role() == EmiCraftingChain.SlotRole.OUTPUT) {
                    dispIdx.put(m, display.size());
                    display.add(m);
                    added++;
                }
            }
            if (added > 0) return;
        }
        var first = group.members.getFirst();
        dispIdx.put(first, display.size());
        display.add(first);
    }

    private static boolean sameIdentityOrder(List<EmiFavorite> a, List<EmiFavorite> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (a.get(i) != b.get(i)) return false;
        }
        return true;
    }

    static int identityIndexOf(List<EmiFavorite> list, EmiFavorite target) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == target) return i;
        }
        return -1;
    }
}
