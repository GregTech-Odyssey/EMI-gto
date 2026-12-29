package dev.emi.emi.data;

import com.google.gson.JsonObject;
import dev.emi.emi.EmiPort;
import dev.emi.emi.runtime.EmiLog;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimplePreparableReloadListener;
import net.minecraft.util.GsonHelper;
import net.minecraft.util.profiling.ProfilerFiller;

import java.io.IOException;
import java.io.Reader;
import java.util.function.Consumer;
import java.util.function.Supplier;

public class EmiDataLoader<T> extends SimplePreparableReloadListener<T>
        implements EmiResourceReloadListener {
    private final ResourceLocation id;
    private final String path;
    private final Supplier<T> baseSupplier;
    private final DataConsumer<T> prepare;
    private final Consumer<T> apply;

    public EmiDataLoader(ResourceLocation id, String path, Supplier<T> baseSupplier,
            DataConsumer<T> prepare, Consumer<T> apply) {
        this.id = id;
        this.path = path;
        this.baseSupplier = baseSupplier;
        this.prepare = prepare;
        this.apply = apply;
    }

    @Override
    public T prepare(ResourceManager manager, ProfilerFiller profiler) {
        T t = baseSupplier.get();
        for (ResourceLocation id : EmiPort.findResources(manager, path, i -> i.endsWith(".json"))) {
            if (!id.getNamespace().equals("emi")) {
                continue;
            }
            for (Resource resource : manager.getResourceStack(id)) {
                try {
                    prepare.accept(t, readJson(resource), id);
                } catch (Exception e) {
                    EmiLog.error("Error loading data for " + this.id + " in " + id, e);
                }
            }
        }
        return t;
    }

    static JsonObject readJson(Resource resource) throws IOException {
        try (Reader reader = resource.openAsReader()) {
            return GsonHelper.parse(reader);
        }
    }

    @Override
    public void apply(T t, ResourceManager manager, ProfilerFiller profiler) {
        apply.accept(t);
    }

    @Override
    public ResourceLocation getEmiId() {
        return id;
    }

    public static interface DataConsumer<T> {
        void accept(T t, JsonObject json, ResourceLocation id);
    }
}
