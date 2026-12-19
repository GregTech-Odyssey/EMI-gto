package dev.emi.emi.widget;

import java.util.List;


import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;

import dev.emi.emi.EmiPort;
import dev.emi.emi.api.recipe.EmiRecipe;
import dev.emi.emi.api.stack.EmiStack;
import dev.emi.emi.bom.BoM;
import dev.emi.emi.bom.BoM.DefaultStatus;
import dev.emi.emi.config.EmiConfig;
import dev.emi.emi.config.HelpLevel;
import dev.emi.emi.config.SidebarType;
import dev.emi.emi.runtime.EmiFavoriteGroups;
import dev.emi.emi.runtime.EmiHistory;
import dev.emi.emi.screen.EmiScreenManager;
import dev.emi.emi.screen.RecipeScreen;
import dev.emi.emi.screen.tooltip.IngredientTooltipComponent;

public class RecipeDefaultButtonWidget extends RecipeButtonWidget {
    public RecipeDefaultButtonWidget(int x, int y, EmiRecipe recipe) {
        super(x, y, 48, 0, recipe);
    }

    @Override
    public int getTextureOffset(int mouseX, int mouseY) {
        int v = super.getTextureOffset(mouseX, mouseY);
        v += switch (BoM.getRecipeStatus(recipe)) {
            case EMPTY -> 0;
            case PARTIAL -> 60;
            case FULL -> 36;
        };
        return v;
    }

    @Override
    public List<ClientTooltipComponent> getTooltip(int mouseX, int mouseY) {
        List<ClientTooltipComponent> list = new ObjectArrayList<>();
        switch (BoM.getRecipeStatus(recipe)) {
            case PARTIAL:
                List<EmiStack> stacks = new ObjectArrayList<>();
                for (EmiStack stack : recipe.getOutputs()) {
                    if (BoM.getRecipe(stack) == recipe) {
                        stacks.add(stack);
                    }
                }
                if (stacks.size() > 0) {
                    list.add(ClientTooltipComponent
                            .create(EmiPort.ordered(EmiPort.translatable("tooltip.emi.set_default"))));
                    list.add(ClientTooltipComponent
                            .create(EmiPort.ordered(EmiPort.translatable("tooltip.emi.current_defaults"))));
                    list.add(new IngredientTooltipComponent(stacks));
                    break;
                }
            case EMPTY:
                list.add(ClientTooltipComponent
                        .create(EmiPort.ordered(EmiPort.translatable("tooltip.emi.set_default"))));
                break;
            case FULL:
                list.add(ClientTooltipComponent
                        .create(EmiPort.ordered(EmiPort.translatable("tooltip.emi.unset_default"))));
                break;
        }
        if (recipe.getOutputs().size() > 1 && EmiConfig.helpLevel.has(HelpLevel.NORMAL)
                && EmiConfig.defaultStack.isBound()) {
            list.add(ClientTooltipComponent.create(EmiPort.ordered(
                    EmiPort.translatable("tooltip.emi.set_default_stack", EmiConfig.defaultStack.getBindText()))));
        }
        if (EmiConfig.helpLevel.has(HelpLevel.NORMAL) && EmiConfig.favoriteGroup.isBound() && recipe.getId() != null
                && !recipe.getOutputs().isEmpty()) {
            list.add(ClientTooltipComponent.create(EmiPort.ordered(
                    EmiPort.translatable("tooltip.emi.favorite_group_from_default",
                            EmiConfig.favoriteGroup.getBindText()))));
        }
        return list;
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (EmiConfig.favoriteGroup.matchesKey(keyCode, scanCode)
                && EmiFavoriteGroups.createAutoChainGroup(null, recipe)) {
            this.playButtonSound();
            EmiScreenManager.repopulatePanels(SidebarType.FAVORITES);
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseClicked(int mouseX, int mouseY, int button) {
        if (BoM.getRecipeStatus(recipe) == DefaultStatus.FULL) {
            BoM.removeRecipe(recipe);
        } else {
            BoM.addRecipe(recipe);
        }
        this.playButtonSound();
        if (RecipeScreen.resolve != null) {
            EmiHistory.pop();
        }
        return true;
    }
}
