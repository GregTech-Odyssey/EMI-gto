package dev.emi.emi.config;

import dev.emi.emi.EmiPort;
import dev.emi.emi.EmiRenderHelper;
import net.minecraft.network.chat.Component;

public enum FluidUnit implements ConfigEnum {
    LITERS("liters"),
    MILLIBUCKETS("millibuckets");

    public static final int BUCKET = 1000;
    public static final int BOTTLE = 250;

    private final String name;
    private final Component translation;
    private final String amountKey;

    FluidUnit(String name) {
        this.name = name;
        translation = EmiPort.translatable("emi.unit." + name);
        amountKey = "emi.fluid.amount." + name;
    }

    @Override
    public String getName() {
        return name;
    }

    public Component translate(long amount) {
        return EmiPort.translatable(amountKey, EmiRenderHelper.TEXT_FORMAT.format(amount));
    }

    public Component translate(double amount) {
        return translate((long) amount);
    }

    @Override
    public Component getText() {
        return translation;
    }
}
