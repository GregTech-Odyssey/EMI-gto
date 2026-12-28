package dev.emi.emi.search;

import dev.emi.emi.EmiPort;
import dev.emi.emi.EmiUtil;
import dev.emi.emi.api.stack.EmiIngredient;
import dev.emi.emi.api.stack.EmiStack;
import dev.emi.emi.config.EmiConfig;
import dev.emi.emi.data.EmiAlias;
import dev.emi.emi.data.EmiData;
import dev.emi.emi.registry.EmiStackList;
import dev.emi.emi.runtime.EmiLog;
import dev.emi.emi.runtime.EmiReloadLog;
import dev.emi.emi.screen.EmiScreenManager;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.client.searchtree.SuffixArray;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

public class EmiSearch {
    public static final Pattern TOKENS = Pattern.compile(
            "-?[@#$]?" // Any query can be negated or prefixed with type
                    + "(" // Query contents
                    + "\\/(\\\\.|[^\\\\\\/])+\\/" // Any regex contents, for example `/some thing/`
                    + "|"
                    + "\\\"(\\.|[^\\\"])+\\\"" // Any quoted contents, for example, `"some thing"`
                    + "|"
                    + "[^\\s|]+" // Any raw contents, split on space
                    + "|"
                    + "\\|" // Literal OR symbol
                    + "|"
                    + "\\&" // Literal AND symbol (currently ignored since queries AND by deafult, but parsed)
                    + ")");
    private static volatile SearchWorker currentWorker = null;
    public static volatile Thread searchThread = null;
    public static volatile List<? extends EmiIngredient> stacks = EmiStackList.stacks;
    public static volatile CompiledQuery compiledQuery;
    public static ReferenceOpenHashSet<EmiStack> bakedStacks;
    public static SuffixArray<SearchStack> names, tooltips, mods;
    public static SuffixArray<EmiStack> aliases;

    public static volatile boolean searchBaked;
    public static volatile boolean searchBaking;
    private static final Object BAKE_LOCK = new Object();
    // GTOLib 在无参 bake() 返回时检查 searchBaked，异步结果须在返回后再发布。
    // 仅持有 BAKE_LOCK 的构建线程访问，登出清理不等待索引构建。
    private static BakeRequest pendingBake;
    private static volatile String bakedKey;
    private static volatile List<EmiStack> bakedSource;

    public static synchronized void clear() {
        searchBaked = false;
        compiledQuery = null;
        stacks = List.of();
        bakedSource = null;
        bakedKey = null;
        names = tooltips = mods = null;
        aliases = null;
        bakedStacks = null;
    }

    public static void bakeAsync() {
        var source = EmiStackList.stacks;
        if (searchBaked && source == bakedSource && searchKey().equals(bakedKey))
            return;
        var worker = new Thread(() -> bakeSearch(source), "EMI Search Bake");
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.setDaemon(true);
        worker.start();
    }

    static void bakeSearch(List<EmiStack> source) {
        synchronized (BAKE_LOCK) {
            if (source != EmiStackList.stacks)
                return;
            var key = searchKey();
            if (searchBaked && source == bakedSource && key.equals(bakedKey))
                return;
            searchBaking = true;
            pendingBake = new BakeRequest(source);
            try {
                bake();
                synchronized (EmiSearch.class) {
                    if (source != EmiStackList.stacks || pendingBake.index == null)
                        return;
                    pendingBake.index.publish();
                    bakedSource = source;
                    bakedKey = key;
                    searchBaked = true;
                }
            } catch (Throwable error) {
                EmiLog.error("Error when baking search:", error);
                return;
            } finally {
                pendingBake = null;
                searchBaking = false;
            }
        }
        var client = net.minecraft.client.Minecraft.getInstance();
        client.execute(() -> {
            if (client.level != null && source == EmiStackList.stacks && source == bakedSource)
                update();
        });
    }

    private static String searchKey() {
        var client = net.minecraft.client.Minecraft.getInstance();
        return client.getLanguageManager().getSelected() + '|'
                + String.join(",", client.getResourcePackRepository().getSelectedIds());
    }

    private static final class BakeRequest {
        final List<EmiStack> source;
        SearchIndex index;

        BakeRequest(List<EmiStack> source) {
            this.source = source;
        }
    }

    private record SearchIndex(SuffixArray<SearchStack> names, SuffixArray<SearchStack> tooltips,
            SuffixArray<SearchStack> mods, SuffixArray<EmiStack> aliases, ReferenceOpenHashSet<EmiStack> stacks) {
        void publish() {
            EmiSearch.names = names;
            EmiSearch.tooltips = tooltips;
            EmiSearch.mods = mods;
            EmiSearch.aliases = aliases;
            EmiSearch.bakedStacks = stacks;
        }
    }

    public static void bake() {
        synchronized (BAKE_LOCK) {
            var source = pendingBake == null ? EmiStackList.stacks : pendingBake.source;
            if (source != EmiStackList.stacks) return;
            SearchIndex index;
            boolean old = EmiConfig.appendItemModId;
            EmiConfig.appendItemModId = false;
            try {
                index = collectIndex(source);
            } finally {
                EmiConfig.appendItemModId = old;
            }
            if (index == null || source != EmiStackList.stacks) return;
            index.names.generate();
            index.tooltips.generate();
            index.mods.generate();
            index.aliases.generate();
            if (pendingBake != null) {
                pendingBake.index = index;
            } else {
                synchronized (EmiSearch.class) {
                    if (source == EmiStackList.stacks) index.publish();
                }
            }
        }
    }

    private static SearchIndex collectIndex(List<EmiStack> source) {
        var registryAliases = EmiStackList.registryAliases;
        SuffixArray<SearchStack> names = new SuffixArray<>();
        SuffixArray<SearchStack> tooltips = new SuffixArray<>();
        SuffixArray<SearchStack> mods = new SuffixArray<>();
        SuffixArray<EmiStack> aliases = new SuffixArray<>();
        var bakedStacks = new ReferenceOpenHashSet<EmiStack>(source.size());
        for (EmiStack stack : source) {
            if (source != EmiStackList.stacks) return null;
            try {
                SearchStack searchStack = new SearchStack(stack);
                bakedStacks.add(stack);
                Component name = NameQuery.getText(stack);
                if (name != null) {
                    names.add(searchStack, name.getString().toLowerCase());
                }
                List<Component> tooltip = stack.getTooltipText();
                if (tooltip != null) {
                    for (int i = 1; i < tooltip.size(); i++) {
                        Component text = tooltip.get(i);
                        if (text != null) {
                            tooltips.add(searchStack, text.getString().toLowerCase());
                        }
                    }
                }
                ResourceLocation id = stack.getId();
                if (id != null) {
                    mods.add(searchStack, EmiUtil.getModName(id.getNamespace()).toLowerCase());
                    mods.add(searchStack, id.getNamespace().toLowerCase());
                    names.add(searchStack, id.getPath().toLowerCase());
                }
                if (stack.getItemStack().getItem() == Items.ENCHANTED_BOOK) {
                    for (Enchantment e : EnchantmentHelper.getEnchantments(stack.getItemStack()).keySet()) {
                        ResourceLocation eid = EmiPort.getEnchantmentRegistry().getKey(e);
                        if (eid != null && !eid.getNamespace().equals("minecraft")) {
                            mods.add(searchStack, EmiUtil.getModName(eid.getNamespace()).toLowerCase());
                        }
                    }
                }
            } catch (Exception e) {
                EmiLog.error("EMI caught an exception while baking search for " + stack, e);
            }
        }
        for (Supplier<EmiAlias> supplier : EmiData.aliases) {
            EmiAlias alias = supplier.get();
            for (String key : alias.keys()) {
                if (!I18n.exists(key)) {
                    EmiReloadLog.warn("Untranslated alias " + key);
                }
                String text = I18n.get(key).toLowerCase();
                for (EmiIngredient ing : alias.stacks()) {
                    for (EmiStack stack : ing.getEmiStacks()) {
                        aliases.add(stack.copy().comparison(stack.getStrictComparison()), text);
                    }
                }
            }
        }
        for (EmiAlias.Baked alias : registryAliases) {
            for (Component text : alias.text()) {
                for (EmiIngredient ing : alias.stacks()) {
                    for (EmiStack stack : ing.getEmiStacks()) {
                        aliases.add(stack.copy().comparison(stack.getStrictComparison()), text.getString().toLowerCase());
                    }
                }
            }
        }
        return new SearchIndex(names, tooltips, mods, aliases, bakedStacks);
    }

    public static void update() {
        search(EmiScreenManager.search.getValue());
    }

    public static void search(String query) {
        try {
            List<? extends EmiIngredient> source;
            CompiledQuery compiled;
            synchronized (EmiSearch.class) {
                source = EmiScreenManager.getSearchSource();
                if (!searchBaked) {
                    stacks = source;
                    return;
                }
                compiled = new CompiledQuery(query);
                compiledQuery = compiled;
                if (compiled.isEmpty()) {
                    stacks = source;
                    return;
                }
            }
            List<EmiIngredient> stacks = new ObjectArrayList<>(source.size());
            source.forEach(stack -> {
                List<EmiStack> ess = stack.getEmiStacks();
                if (ess.size() == 1) {
                    if (compiled.test(ess.getFirst())) {
                        stacks.add(stack);
                    }
                }
            });
            synchronized (EmiSearch.class) {
                if (compiledQuery == compiled)
                    EmiSearch.stacks = stacks;
            }
        } catch (Exception e) {
            EmiLog.error("Error when attempting to search:", e);
        }
    }

    public static void apply(SearchWorker worker, List<? extends EmiIngredient> stacks) {
        synchronized (EmiSearch.class) {
            if (worker == currentWorker) {
                EmiSearch.stacks = stacks;
                currentWorker = null;
                searchThread = null;
            }
        }
    }

    public static class CompiledQuery {
        public final Query fullQuery;
        // A frame may still be testing this query when the loader clears the global index.
        private final ReferenceOpenHashSet<EmiStack> indexedStacks = EmiSearch.bakedStacks;

        public CompiledQuery(String query) {
            List<Query> full = new ObjectArrayList<>();
            List<Query> queries = new ObjectArrayList<>();
            Matcher matcher = TOKENS.matcher(query);
            while (matcher.find()) {
                String q = matcher.group();
                boolean negated = q.startsWith("-");
                if (negated) {
                    q = q.substring(1);
                }
                switch (q) {
                    case "" -> {
                        continue;
                    }
                    case "&" -> {
                        // Default behavior
                        continue;
                        // Default behavior
                    }
                    case "|" -> {
                        if (!queries.isEmpty()) {
                            full.add(new LogicalAndQuery(queries));
                            queries = new ObjectArrayList<>();
                        }
                        continue;
                    }
                }
                QueryType type = QueryType.fromString(q);
                Function<String, Query> constructor = type.queryConstructor;
                Function<String, Query> regexConstructor = type.regexQueryConstructor;
                if (type == QueryType.DEFAULT) {
                    List<Function<String, Query>> constructors = new ObjectArrayList<>();
                    List<Function<String, Query>> regexConstructors = new ObjectArrayList<>();
                    constructors.add(constructor);
                    regexConstructors.add(regexConstructor);

                    if (EmiConfig.searchTooltipByDefault) {
                        constructors.add(QueryType.TOOLTIP.queryConstructor);
                        regexConstructors.add(QueryType.TOOLTIP.regexQueryConstructor);
                    }
                    if (EmiConfig.searchModNameByDefault) {
                        constructors.add(QueryType.MOD.queryConstructor);
                        regexConstructors.add(QueryType.MOD.regexQueryConstructor);
                    }
                    if (EmiConfig.searchTagsByDefault) {
                        constructors.add(QueryType.TAG.queryConstructor);
                        regexConstructors.add(QueryType.TAG.regexQueryConstructor);
                    }
                    // TODO add config
                    constructors.add(AliasQuery::new);
                    if (constructors.size() > 1) {
                        constructor = name -> {
                            var alternatives = new ObjectArrayList<Query>(constructors.size());
                            for (var factory : constructors)
                                alternatives.add(factory.apply(name));
                            return new LogicalOrQuery(alternatives);
                        };
                        regexConstructor = name -> {
                            var alternatives = new ObjectArrayList<Query>(regexConstructors.size());
                            for (var factory : regexConstructors)
                                alternatives.add(factory.apply(name));
                            return new LogicalOrQuery(alternatives);
                        };
                    }
                }
                addQuery(q.substring(type.prefix.length()), negated, queries, constructor, regexConstructor);
            }
            if (!queries.isEmpty()) {
                full.add(new LogicalAndQuery(queries));
            }
            if (!full.isEmpty()) {
                fullQuery = new LogicalOrQuery(full);
            } else {
                fullQuery = null;
            }
        }

        public boolean isEmpty() {
            return fullQuery == null;
        }

        public boolean test(EmiStack stack) {
            if (fullQuery == null) {
                return true;
            } else if (indexedStacks.contains(stack)) {
                return fullQuery.matches(stack);
            } else {
                return fullQuery.matchesUnbaked(stack);
            }
        }

        private static void addQuery(String s, boolean negated, List<Query> queries, Function<String, Query> normal,
                Function<String, Query> regex) {
            Query q;
            if (s.length() > 1 && s.startsWith("/") && s.endsWith("/")) {
                q = regex.apply(s.substring(1, s.length() - 1));
            } else if (s.length() > 1 && s.startsWith("\"") && s.endsWith("\"")) {
                q = normal.apply(s.substring(1, s.length() - 1));
            } else {
                q = normal.apply(s);
            }
            q.negated = negated;
            queries.add(q);
        }
    }

    private static class SearchWorker implements Runnable {
        private final String query;
        private final List<? extends EmiIngredient> source;

        public SearchWorker(String query, List<? extends EmiIngredient> source) {
            this.query = query;
            this.source = source;
        }

        @Override
        public void run() {
            try {
                CompiledQuery compiled = new CompiledQuery(query);
                compiledQuery = compiled;
                if (compiled.isEmpty()) {
                    apply(this, source);
                    return;
                }
                List<EmiIngredient> stacks = new ObjectArrayList<>();
                int processed = 0;
                for (EmiIngredient stack : source) {
                    if (processed++ >= 1024) {
                        processed = 0;
                        if (this != currentWorker) {
                            return;
                        }
                    }
                    List<EmiStack> ess = stack.getEmiStacks();
                    // TODO properly support ingredients?
                    if (ess.size() == 1) {
                        EmiStack es = ess.get(0);
                        if (compiled.test(es)) {
                            stacks.add(stack);
                        }
                    }
                }
                apply(this, List.copyOf(stacks));
            } catch (Exception e) {
                EmiLog.error("Error when attempting to search:", e);
            }
        }
    }
}
