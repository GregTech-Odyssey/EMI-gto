package dev.emi.emi.screen.tooltip;

import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
import net.minecraft.network.chat.Component;

import dev.emi.emi.EmiPort;
import dev.emi.emi.EmiRenderHelper;
import dev.emi.emi.api.EmiHooks;
import dev.emi.emi.api.render.EmiTooltipComponents;
import dev.emi.emi.api.stack.EmiIngredient;
import dev.emi.emi.api.stack.FluidEmiStack;
import dev.emi.emi.config.EmiConfig;
import dev.emi.emi.config.HelpLevel;
import dev.emi.emi.runtime.EmiCraftingChain;
import dev.emi.emi.runtime.EmiCraftingChain.AmountEntry;
import dev.emi.emi.runtime.EmiCraftingChain.Plan;
import dev.emi.emi.runtime.EmiCraftingChain.SlotRole;
import dev.emi.emi.runtime.EmiCraftingChain.StepBreakdown;
import dev.emi.emi.runtime.EmiCraftingChain.StepSlot;
import dev.emi.emi.runtime.EmiDrawContext;
import dev.emi.emi.screen.MicroTextRenderer;

/**
 * 合成链统筹结果（总产出 / 所需原始材料 / 剩余材料）与 Shift 详细合成拆解的工具提示渲染组件。
 */
public final class CraftingChainTooltipComponent {
    public static final int OUTPUT_BASE_COLOR = 0x772280EE;
    public static final int RAW_INPUT_BASE_COLOR = 0x7722BB44;
    private static final int REMAINDER_BASE_COLOR = 0x44EEAA22;
    private static final int NEUTRAL_SLOT_BORDER = 0x33FFFFFF;
    private static final int MULTIPLIER_TEXT_COLOR = 0xFFFFEE66;
    private static final int MAX_SUMMARY_DISPLAY = 48;
    private static final int MAX_BREAKDOWN_STEPS = 14;
    private static final int MAX_INPUTS_PER_ROW = 7;

    private CraftingChainTooltipComponent() {}

    public static void appendPlanTooltips(
            List<ClientTooltipComponent> list, Plan plan, boolean detailedShiftView, Component title) {
        list.add(EmiTooltipComponents.of(title));
        if (plan.isEmpty()) {
            list.add(EmiTooltipComponents.of(
                    EmiPort.translatable("tooltip.emi.chain.empty").withStyle(ChatFormatting.GRAY)));
            return;
        }

        if (detailedShiftView && !plan.steps().isEmpty()) {
            list.add(EmiTooltipComponents.of(buildLegendText()));
            list.add(new BreakdownGrid(plan.steps()));
            return;
        }

        if (!plan.outputs().isEmpty()) {
            list.add(EmiTooltipComponents.of(
                    EmiPort.translatable("tooltip.emi.chain.outputs").withStyle(ChatFormatting.AQUA)));
            list.add(new SummaryGrid(plan.outputs(), OUTPUT_BASE_COLOR));
        }
        if (!plan.rawInputs().isEmpty()) {
            list.add(EmiTooltipComponents.of(
                    EmiPort.translatable("tooltip.emi.chain.raw_inputs").withStyle(ChatFormatting.GREEN)));
            list.add(new SummaryGrid(plan.rawInputs(), RAW_INPUT_BASE_COLOR));
        }
        if (!plan.remainders().isEmpty()) {
            list.add(EmiTooltipComponents.of(
                    EmiPort.translatable("tooltip.emi.chain.remainders").withStyle(ChatFormatting.GOLD)));
            list.add(new SummaryGrid(plan.remainders(), REMAINDER_BASE_COLOR));
        }
        if (!plan.steps().isEmpty() && EmiConfig.helpLevel.has(HelpLevel.NORMAL)) {
            list.add(EmiTooltipComponents.of(
                    EmiPort.translatable("tooltip.emi.chain.hold_shift").withStyle(ChatFormatting.DARK_GRAY)));
        }
    }

    private static Component buildLegendText() {
        return EmiPort.literal("■ ", ChatFormatting.BLUE)
                .append(EmiPort.translatable("tooltip.emi.chain.legend_output").withStyle(ChatFormatting.GRAY))
                .append(EmiPort.literal("  ■ ", ChatFormatting.GREEN))
                .append(EmiPort.translatable("tooltip.emi.chain.legend_input").withStyle(ChatFormatting.GRAY))
                .append(EmiPort.literal("  □ ", ChatFormatting.DARK_GRAY))
                .append(EmiPort.translatable("tooltip.emi.chain.legend_intermediate").withStyle(ChatFormatting.GRAY));
    }

    public static void renderSlotBase(EmiDrawContext context, int slotX, int slotY, SlotRole role, boolean drawNeutralBorder) {
        int color = switch (role) {
            case OUTPUT -> OUTPUT_BASE_COLOR;
            case RAW_INPUT -> RAW_INPUT_BASE_COLOR;
            case NONE -> 0;
        };
        if (color != 0) {
            context.fill(slotX, slotY, 18, 18, color);
        } else if (drawNeutralBorder) {
            context.fill(slotX, slotY, 18, 1, NEUTRAL_SLOT_BORDER);
            context.fill(slotX, slotY + 17, 18, 1, NEUTRAL_SLOT_BORDER);
            context.fill(slotX, slotY + 1, 1, 16, NEUTRAL_SLOT_BORDER);
            context.fill(slotX + 17, slotY + 1, 1, 16, NEUTRAL_SLOT_BORDER);
        }
    }

    public static void renderSlotQuantities(
            EmiDrawContext context, EmiIngredient ingredient, int iconX, int iconY, long batches, long amount) {
        if (amount > 0 && !ingredient.isEmpty()) {
            var first = ingredient.getEmiStacks().getFirst();
            boolean fluid = first instanceof FluidEmiStack;
            if (!EmiHooks.renderAmount(context.raw(), iconX, iconY, first, amount)) {
                MicroTextRenderer.render(context, amount, fluid, 18, iconX + 17, iconY + 17);
            }
        }
        if (batches > 0) {
            renderMultiplierBadge(context, iconX, iconY, batches);
        }
    }

    public static void renderMultiplierBadge(EmiDrawContext context, int iconX, int iconY, long batches) {
        String label = "×" + formatCompactCount(batches);
        Font font = Minecraft.getInstance().font;
        context.push();
        context.matrices().translate(iconX, iconY, 310);
        context.matrices().scale(0.5f, 0.5f, 1.0f);
        context.raw().drawString(font, label, 0, 0, MULTIPLIER_TEXT_COLOR, true);
        context.pop();
    }

    public static String formatCompactCount(long value) {
        if (value < 1_000L) return Long.toString(value);
        if (value < 1_000_000L) return trimDecimal(value, 1_000.0, "k");
        if (value < 1_000_000_000L) return trimDecimal(value, 1_000_000.0, "M");
        if (value < 1_000_000_000_000L) return trimDecimal(value, 1_000_000_000.0, "B");
        return trimDecimal(value, 1_000_000_000_000.0, "T");
    }

    private static String trimDecimal(long value, double unit, String suffix) {
        double scaled = value / unit;
        if (scaled >= 100.0) {
            return Math.round(scaled) + suffix;
        }
        long tenths = Math.round(scaled * 10.0);
        if (tenths % 10 == 0) {
            return (tenths / 10) + suffix;
        }
        return (tenths / 10) + "." + (tenths % 10) + suffix;
    }

    static void renderStepSlot(EmiDrawContext context, StepSlot slot, int slotX, int slotY, boolean drawNeutralBorder) {
        renderSlotBase(context, slotX, slotY, slot.role(), drawNeutralBorder);
        int flags = EmiIngredient.RENDER_ICON | EmiIngredient.RENDER_REMAINDER;
        context.drawStack(slot.ingredient(), slotX + 1, slotY + 1, flags);
        if (slot.ingredient().getEmiStacks().size() > 1) {
            EmiRenderHelper.renderTag(slot.ingredient(), context, slotX + 1, slotY + 1);
        }
        renderSlotQuantities(context, slot.ingredient(), slotX + 1, slotY + 1, slot.batches(), slot.amount());
    }

    private static final class SummaryGrid implements EmiTooltipComponent {
        private final List<AmountEntry> entries;
        private final int baseColor;
        private final int columns;
        private final int rows;

        SummaryGrid(List<AmountEntry> entries, int baseColor) {
            this.entries = entries;
            this.baseColor = baseColor;
            int shown = Math.min(entries.size(), MAX_SUMMARY_DISPLAY);
            this.columns = shown <= 4 ? Math.max(1, shown) : (shown > 16 ? 8 : 6);
            int baseRows = (shown - 1) / this.columns + 1;
            this.rows = entries.size() > MAX_SUMMARY_DISPLAY ? baseRows + 1 : baseRows;
        }

        @Override
        public int getHeight() {
            int shown = Math.min(entries.size(), MAX_SUMMARY_DISPLAY);
            int gridRows = (shown - 1) / columns + 1;
            int extra = entries.size() > MAX_SUMMARY_DISPLAY ? 11 : 0;
            return gridRows * 19 + extra + 2;
        }

        @Override
        public int getWidth(Font font) {
            int gridW = columns * 19;
            if (entries.size() > MAX_SUMMARY_DISPLAY) {
                var more = EmiPort.translatable("tooltip.emi.chain.more_items", entries.size() - MAX_SUMMARY_DISPLAY);
                gridW = Math.max(gridW, font.width(more));
            }
            return gridW;
        }

        @Override
        public void drawTooltip(EmiDrawContext context, TooltipRenderData render) {
            int limit = Math.min(entries.size(), MAX_SUMMARY_DISPLAY);
            for (int i = 0; i < limit; i++) {
                var entry = entries.get(i);
                int sx = (i % columns) * 19;
                int sy = (i / columns) * 19;
                if (baseColor != 0) {
                    context.fill(sx, sy, 18, 18, baseColor);
                }
                int flags = EmiIngredient.RENDER_ICON | EmiIngredient.RENDER_REMAINDER;
                context.drawStack(entry.ingredient(), sx + 1, sy + 1, flags);
                if (entry.ingredient().getEmiStacks().size() > 1) {
                    EmiRenderHelper.renderTag(entry.ingredient(), context, sx + 1, sy + 1);
                }
                renderSlotQuantities(context, entry.ingredient(), sx + 1, sy + 1, 0L, entry.amount());
            }
            if (entries.size() > MAX_SUMMARY_DISPLAY) {
                int gridRows = (limit - 1) / columns + 1;
                var more = EmiPort.translatable("tooltip.emi.chain.more_items", entries.size() - MAX_SUMMARY_DISPLAY)
                        .withStyle(ChatFormatting.GRAY);
                context.drawTextWithShadow(more, 0, gridRows * 19 + 1);
            }
        }
    }

    private static final class BreakdownGrid implements EmiTooltipComponent {
        private static final int ARROW_GAP = 14;
        private final List<StepBreakdown> steps;
        private final int visibleCount;
        private final int maxOutCols;
        private final int maxInCols;
        private final int totalSlotRows;

        BreakdownGrid(List<StepBreakdown> steps) {
            this.steps = steps;
            this.visibleCount = Math.min(steps.size(), MAX_BREAKDOWN_STEPS);
            int outCols = 1;
            int inCols = 1;
            int rows = 0;
            for (int i = 0; i < visibleCount; i++) {
                var step = steps.get(i);
                int stepOut = 1 + Math.min(2, step.extraOutputs().size());
                int stepIn = step.inputs().size();
                outCols = Math.max(outCols, stepOut);
                inCols = Math.max(inCols, Math.min(MAX_INPUTS_PER_ROW, Math.max(1, stepIn)));
                int inRows = stepIn <= 1 ? 1 : (stepIn - 1) / MAX_INPUTS_PER_ROW + 1;
                rows += inRows;
            }
            this.maxOutCols = outCols;
            this.maxInCols = inCols;
            this.totalSlotRows = rows;
        }

        @Override
        public int getHeight() {
            int extra = steps.size() > visibleCount ? 11 : 0;
            return totalSlotRows * 20 + extra + 2;
        }

        @Override
        public int getWidth(Font font) {
            int w = maxOutCols * 19 + ARROW_GAP + maxInCols * 19;
            if (steps.size() > visibleCount) {
                var more = EmiPort.translatable("tooltip.emi.chain.more_steps", steps.size() - visibleCount);
                w = Math.max(w, font.width(more));
            }
            return w;
        }

        @Override
        public void drawTooltip(EmiDrawContext context, TooltipRenderData render) {
            int inputStartX = maxOutCols * 19 + ARROW_GAP;
            int arrowX = maxOutCols * 19 + 3;
            int curY = 0;

            for (int i = 0; i < visibleCount; i++) {
                var step = steps.get(i);
                renderStepSlot(context, step.primaryOutput(), 0, curY, true);
                int extraLimit = Math.min(2, step.extraOutputs().size());
                for (int e = 0; e < extraLimit; e++) {
                    renderStepSlot(context, step.extraOutputs().get(e), (e + 1) * 19, curY, true);
                }

                context.drawTextWithShadow(EmiPort.literal("←", ChatFormatting.GRAY), arrowX, curY + 5);

                var inputs = step.inputs();
                if (inputs.isEmpty()) {
                    curY += 20;
                    continue;
                }
                for (int j = 0; j < inputs.size(); j++) {
                    int col = j % MAX_INPUTS_PER_ROW;
                    int row = j / MAX_INPUTS_PER_ROW;
                    renderStepSlot(context, inputs.get(j), inputStartX + col * 19, curY + row * 20, true);
                }
                int stepRows = (inputs.size() - 1) / MAX_INPUTS_PER_ROW + 1;
                curY += stepRows * 20;
            }

            if (steps.size() > visibleCount) {
                var more = EmiPort.translatable("tooltip.emi.chain.more_steps", steps.size() - visibleCount)
                        .withStyle(ChatFormatting.GRAY);
                context.drawTextWithShadow(more, 0, curY + 1);
            }
        }
    }
}
