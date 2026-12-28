package dev.emi.emi.runtime;

import dev.emi.emi.EmiPort;
import dev.emi.emi.EmiUtil;
import dev.emi.emi.registry.EmiTags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.material.Fluid;
import org.jetbrains.annotations.Nullable;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.UnmodifiableView;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;

// Wrapper around TagKeys
public class EmiTagKey<T> {
    private static final Reference2ObjectOpenHashMap<TagKey<?>, EmiTagKey<?>> KEYS = new Reference2ObjectOpenHashMap<>();
    public static final Map<TagKey<?>, EmiTagKey<?>> CACHE = Collections.synchronizedMap(KEYS);
    private final TagKey<T> raw;
    private volatile Contents<T> contents;
    private final String idString;

    private record Contents<T>(Registry<T> registry, ObjectArrayList<T> values, ReferenceOpenHashSet<T> set) {}

    private EmiTagKey(TagKey<T> raw) {
        this.raw = raw;
        this.idString = raw.location().toString();
        recalculate();
    }

    public void recalculate() {
        refresh(Minecraft.getInstance().level.registryAccess().registry(raw.registry()).orElseThrow());
    }

    private boolean refresh(Registry<T> registry) {
        var holders = registry.getTag(raw).orElse(null);
        var cached = new ObjectArrayList<T>(holders == null ? 0 : holders.size());
        if (holders != null) {
            boolean fluidRegistry = registry == EmiPort.getFluidRegistry();
            for (var holder : holders) {
                var value = holder.value();
                if (!fluidRegistry || ((Fluid) value).isSource(((Fluid) value).defaultFluidState()))
                    cached.add(value);
            }
        }
        var cachedSet = new ReferenceOpenHashSet<T>(cached.size());
        cachedSet.addAll(cached);
        contents = new Contents<>(registry, cached, cachedSet);
        return holders != null;
    }

    public String idString() {
        return idString;
    }

    public TagKey<T> raw() {
        return raw;
    }

    public boolean isOf(Registry<?> registry) {
        return raw.isFor(registry.key());
    }

    public ResourceLocation id() {
        return raw.location();
    }

    public @NotNull Registry<T> registry() {
        return contents.registry;
    }

    public Stream<T> stream() {
        // Compatibility boundary for integrations; internal consumers use the cached collections.
        return contents.values.stream();
    }

    public @NotNull @UnmodifiableView List<@NotNull T> getList() {
        return contents.values;
    }

    public @NotNull @UnmodifiableView Set<@NotNull T> getSet() {
        return contents.set;
    }

    public Component getTagName() {
        String s = getTagTranslationKey();
        if (s == null) {
            return EmiPort.literal("#" + this.id());
        } else {
            return EmiPort.translatable(s);
        }
    }

    public boolean hasTranslation() {
        return getTagTranslationKey() != null;
    }

    private @Nullable String getTagTranslationKey() {
        ResourceLocation registry = raw.registry().location();
        if (registry.getNamespace().equals("minecraft")) {
            String s = translatePrefix("tag." + registry.getPath().replace("/", ".") + ".", this.id());
            if (s != null) {
                return s;
            }
        } else {
            String s = translatePrefix(
                    "tag." + registry.getNamespace() + "." + registry.getPath().replace("/", ".") + ".", this.id());
            if (s != null) {
                return s;
            }
        }
        return translatePrefix("tag.", this.id());
    }

    private static @Nullable String translatePrefix(String prefix, ResourceLocation id) {
        String s = EmiUtil.translateId(prefix, id);
        if (I18n.exists(s)) {
            return s;
        }
        return null;
    }

    public @Nullable ResourceLocation getCustomModel() {
        return EmiTags.MODELED_TAGS.get(raw());
    }

    public boolean hasCustomModel() {
        return getCustomModel() != null;
    }

    @Override
    public int hashCode() {
        return raw().hashCode();
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof EmiTagKey other && raw().equals(other.raw());
    }

    @SuppressWarnings("unchecked")
    public static <T> EmiTagKey<T> of(TagKey<T> raw) {
        return (EmiTagKey<T>) CACHE.computeIfAbsent(raw, key -> new EmiTagKey<>(key));
    }

    public static <T> EmiTagKey<T> of(Registry<T> registry, ResourceLocation id) {
        return of(TagKey.create(registry.key(), id));
    }

    public static <T> Stream<EmiTagKey<T>> fromRegistry(Registry<T> registry) {
        return registry.getTagNames().map(EmiTagKey::of);
    }

    private boolean refreshIfPresent(RegistryAccess access) {
        var current = access.registry(raw.registry()).orElse(null);
        return current != null && refresh(current);
    }

    public static void reload() {
        // TAG_VALUES and plugins use the identity of wrappers for tags that survive a reload.
        var access = Minecraft.getInstance().level.registryAccess();
        synchronized (CACHE) {
            KEYS.values().removeIf(key -> !key.refreshIfPresent(access));
        }
    }
}
