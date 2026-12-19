package dev.emi.emi.screen;

import java.util.List;

import com.mojang.blaze3d.platform.InputConstants;

import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.sounds.SoundEvents;

import dev.emi.emi.EmiPort;
import dev.emi.emi.api.render.EmiTooltipComponents;
import dev.emi.emi.api.stack.EmiIngredient;
import dev.emi.emi.api.widget.Bounds;
import dev.emi.emi.config.EmiConfig;
import dev.emi.emi.config.HelpLevel;
import dev.emi.emi.config.SidebarType;
import dev.emi.emi.input.EmiInput;
import dev.emi.emi.runtime.EmiCraftingChain.SlotRole;
import dev.emi.emi.runtime.EmiDrawContext;
import dev.emi.emi.runtime.EmiFavorite;
import dev.emi.emi.runtime.EmiFavoriteGroups;
import dev.emi.emi.runtime.EmiFavoriteGroups.Group;
import dev.emi.emi.runtime.EmiFavorites;
import dev.emi.emi.screen.EmiScreenManager.ScreenSpace;
import dev.emi.emi.screen.EmiScreenManager.SidebarPanel;
import dev.emi.emi.screen.tooltip.CraftingChainTooltipComponent;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

/**
 * 收藏夹侧边栏的书签分组中括号渲染、组拖拽/合并/移出交互、滚轮调数量以及合成链提示框分发。
 */
public final class FavoriteGroupDisplay {
    private static final int ENTRY_SIZE = 18;
    private static final int BRACKET_GRAY = 0xFF999999;
    private static final int BRACKET_GRAY_HOVER = 0xFFE0E0E0;
    private static final int BRACKET_GREEN = 0xFF33CC44;
    private static final int BRACKET_GREEN_HOVER = 0xFF66FF77;
    private static final int FRAME_GRAY = 0x44999999;
    private static final int FRAME_GREEN = 0x5533CC44;

    private static @Nullable Group pressedGroup;
    private static int pressStartX;
    private static int pressStartY;
    private static boolean draggingGroup;

    private FavoriteGroupDisplay() {}

    public static boolean isDraggingGroup() {
        return draggingGroup && pressedGroup != null;
    }

    public static void renderSpaceGroups(
            EmiDrawContext context, ScreenSpace space, int startIndex, int mouseX, int mouseY) {
        if (space.getType() != SidebarType.FAVORITES || space.search || space.pageSize <= 0) {
            return;
        }
        var snap = EmiFavoriteGroups.snapshot();
        if (snap.groups.isEmpty()) {
            return;
        }
        int pageEnd = Math.min(startIndex + space.pageSize, snap.displayFavorites.size()) - 1;
        if (pageEnd < startIndex) {
            return;
        }

        boolean shiftHeld = EmiInput.isShiftDown();
        context.push();
        context.matrices().translate(0, 0, 210);

        for (int i = 0; i < snap.groups.size(); i++) {
            var group = snap.groups.get(i);
            int gFirst = snap.firstDisplayIndexOf(group);
            int gLast = snap.lastDisplayIndexOf(group);
            if (gFirst < 0 || gLast < startIndex || gFirst > pageEnd) {
                continue;
            }
            int firstLocal = Math.max(0, gFirst - startIndex);
            int lastLocal = Math.min(space.pageSize - 1, gLast - startIndex);
            if (firstLocal > lastLocal) {
                continue;
            }

            boolean bracketHover = isBracketHit(space, firstLocal, lastLocal, mouseX, mouseY);
            boolean groupHover = bracketHover || isSlotInLocalRange(space, firstLocal, lastLocal, mouseX, mouseY);

            if (group.isCraftingChain() && shiftHeld && groupHover) {
                renderShiftGroupSlotBases(context, space, snap.displayFavorites, startIndex, firstLocal, lastLocal, group);
            }

            renderGroupContour(context, space, firstLocal, lastLocal, group.isCraftingChain());
            renderGroupBracket(context, space, firstLocal, lastLocal, group, bracketHover);
        }

        context.pop();
    }

    private static void renderShiftGroupSlotBases(
            EmiDrawContext context,
            ScreenSpace space,
            List<EmiFavorite> displayFavorites,
            int startIndex,
            int firstLocal,
            int lastLocal,
            Group group) {
        var plan = group.plan();
        var summaries = plan.memberSummaries();
        for (int local = firstLocal; local <= lastLocal; local++) {
            int dispIdx = startIndex + local;
            if (dispIdx >= displayFavorites.size()) break;
            var fav = displayFavorites.get(dispIdx);
            var summary = summaries.get(fav);
            if (summary == null) continue;

            int sx = space.getRawX(local);
            int sy = space.getRawY(local);
            if (summary.role() != SlotRole.NONE) {
                int tint = summary.role() == SlotRole.OUTPUT ? 0x552280EE : 0x5522BB44;
                context.fill(sx, sy, ENTRY_SIZE, ENTRY_SIZE, tint);
            }
            if (summary.batches() > 0) {
                CraftingChainTooltipComponent.renderMultiplierBadge(context, sx + 1, sy + 1, summary.batches());
            }
        }
    }

    private static void renderGroupContour(
            EmiDrawContext context, ScreenSpace space, int firstLocal, int lastLocal, boolean activeChain) {
        int borderColor = activeChain ? FRAME_GREEN : FRAME_GRAY;
        int firstY = space.getRawY(firstLocal);
        int lastY = space.getRawY(lastLocal);
        if (firstY == lastY) {
            int x0 = Math.min(space.getRawX(firstLocal), space.getRawX(lastLocal));
            int x1 = Math.max(space.getRawX(firstLocal), space.getRawX(lastLocal)) + ENTRY_SIZE;
            context.fill(x0, firstY, x1 - x0, 1, borderColor);
            context.fill(x0, firstY + ENTRY_SIZE - 1, x1 - x0, 1, borderColor);
            context.fill(x1 - 1, firstY + 3, 1, ENTRY_SIZE - 6, borderColor);
        } else {
            for (int local = firstLocal; local <= lastLocal; local++) {
                int sx = space.getRawX(local);
                int sy = space.getRawY(local);
                context.fill(sx, sy, ENTRY_SIZE, 1, borderColor);
                context.fill(sx, sy + ENTRY_SIZE - 1, ENTRY_SIZE, 1, borderColor);
                if (local == lastLocal) {
                    context.fill(sx + ENTRY_SIZE - 1, sy + 3, 1, ENTRY_SIZE - 6, borderColor);
                }
            }
        }
    }

    private static void renderGroupBracket(
            EmiDrawContext context, ScreenSpace space, int firstLocal, int lastLocal, Group group, boolean hovered) {
        int color = group.isCraftingChain()
                ? (hovered ? BRACKET_GREEN_HOVER : BRACKET_GREEN)
                : (hovered ? BRACKET_GRAY_HOVER : BRACKET_GRAY);

        int firstX = space.getRawX(firstLocal);
        int firstY = space.getRawY(firstLocal);
        int lastY = space.getRawY(lastLocal);
        int barWidth = hovered ? 3 : 2;
        int serifWidth = hovered ? 6 : 5;

        if (firstY == lastY || firstX == space.tx) {
            int top = firstY + 1;
            int bottom = lastY + ENTRY_SIZE - 1;
            context.fill(firstX, top, barWidth, bottom - top, color);
            context.fill(firstX, top, serifWidth, 2, color);
            context.fill(firstX, bottom - 2, serifWidth, 2, color);
            if (group.isCollapsed()) {
                int midY = (top + bottom) / 2 - 1;
                context.fill(firstX + barWidth, midY, 3, 2, color);
            }
        } else {
            // 首槽不在行首且跨行：在首槽左侧画起始 [，并在后续整行最左侧画跨行 [
            context.fill(firstX, firstY + 1, barWidth, ENTRY_SIZE - 2, color);
            context.fill(firstX, firstY + 1, serifWidth, 2, color);

            int wrapTop = firstY + ENTRY_SIZE + 1;
            int wrapBottom = lastY + ENTRY_SIZE - 1;
            context.fill(space.tx, wrapTop, barWidth, wrapBottom - wrapTop, color);
            context.fill(space.tx, wrapTop, serifWidth, 2, color);
            context.fill(space.tx, wrapBottom - 2, serifWidth, 2, color);
        }
    }

    public static void renderFavoritesDragOverlay(
            EmiDrawContext context,
            @Nullable SidebarPanel hoveredPanel,
            EmiIngredient draggedStack,
            int mouseX,
            int mouseY,
            float delta) {
        if (draggingGroup && pressedGroup != null) {
            if (hoveredPanel != null) {
                ScreenSpace space = hoveredPanel.getHoveredSpace(mouseX, mouseY);
                if (space != null && space.getType() == SidebarType.FAVORITES && !space.search) {
                    int localEdge = clampDisplayEdgeOnPage(hoveredPanel, space, mouseX, mouseY);
                    if (localEdge >= 0) {
                        context.push();
                        context.matrices().translate(0, 0, 220);
                        context.fill(space.getEdgeX(localEdge) - 1, space.getEdgeY(localEdge), 2, ENTRY_SIZE, 0xFF33FF66);
                        context.pop();
                    }
                }
            }
            var members = pressedGroup.members();
            if (!members.isEmpty()) {
                context.push();
                context.matrices().translate(0, 0, 400);
                members.getFirst().render(context.raw(), mouseX - 8, mouseY - 8, delta, EmiIngredient.RENDER_ICON);
                context.pop();
            }
            return;
        }

        if (draggedStack.isEmpty() || hoveredPanel == null) {
            return;
        }
        ScreenSpace space = hoveredPanel.getHoveredSpace(mouseX, mouseY);
        if (space == null || space.getType() != SidebarType.FAVORITES || space.search) {
            return;
        }

        boolean leftAlt = isLeftAltDown();
        boolean rightAlt = isRightAltDown();
        if (!rightAlt) {
            var mergeTarget = findMergeTarget(hoveredPanel, space, draggedStack, mouseX, mouseY, leftAlt);
            if (mergeTarget != null) {
                int sx = space.getRawX(mergeTarget.localSlot());
                int sy = space.getRawY(mergeTarget.localSlot());
                context.push();
                context.matrices().translate(0, 0, 220);
                context.fill(sx, sy, ENTRY_SIZE, ENTRY_SIZE, 0x5533FF66);
                int barX = mergeTarget.before() ? sx : sx + ENTRY_SIZE - 2;
                context.fill(barX, sy, 2, ENTRY_SIZE, 0xFF33FF66);
                context.pop();
                return;
            }
        }

        int localEdge = clampDisplayEdgeOnPage(hoveredPanel, space, mouseX, mouseY);
        if (localEdge >= 0) {
            int color = rightAlt ? 0xFFFFAA00 : 0xFF00FFFF;
            context.push();
            context.matrices().translate(0, 0, 200);
            context.fill(space.getEdgeX(localEdge) - 1, space.getEdgeY(localEdge), 2, ENTRY_SIZE, color);
            context.pop();
        }
    }

    public static boolean isInterceptingHover(List<SidebarPanel> panels, int mouseX, int mouseY) {
        return findHoveredBracket(panels, mouseX, mouseY) != null;
    }

    public static boolean mouseClicked(List<SidebarPanel> panels, double mouseX, double mouseY, int button) {
        int mx = (int) mouseX;
        int my = (int) mouseY;

        if (button == 1) {
            var headerPanel = findHoveredFavoritesHeader(panels, mx, my);
            if (headerPanel != null) {
                EmiFavoriteGroups.toggleCalculateAll();
                playClickSound();
                EmiScreenManager.repopulatePanels(SidebarType.FAVORITES);
                return true;
            }
        }

        var hit = findHoveredBracket(panels, mx, my);
        if (hit == null) {
            return false;
        }
        if (button == 0) {
            pressedGroup = hit.group();
            pressStartX = mx;
            pressStartY = my;
            draggingGroup = false;
            return true;
        } else if (button == 1) {
            EmiFavoriteGroups.toggleCraftingChain(hit.group());
            playClickSound();
            EmiScreenManager.repopulatePanels(SidebarType.FAVORITES);
            return true;
        }
        return false;
    }

    public static boolean mouseDragged(double mouseX, double mouseY, int button) {
        if (pressedGroup != null && button == 0) {
            if (!draggingGroup) {
                double dx = mouseX - pressStartX;
                double dy = mouseY - pressStartY;
                if (dx * dx + dy * dy >= 16.0) {
                    draggingGroup = true;
                }
            }
            return true;
        }
        return false;
    }

    public static boolean mouseReleased(List<SidebarPanel> panels, double mouseX, double mouseY, int button) {
        if (pressedGroup == null) {
            return false;
        }
        var group = pressedGroup;
        boolean wasDragging = draggingGroup;
        pressedGroup = null;
        draggingGroup = false;

        if (button != 0) {
            return true;
        }
        int mx = (int) mouseX;
        int my = (int) mouseY;
        if (wasDragging) {
            var panel = EmiScreenManager.getHoveredPanel(mx, my);
            if (panel != null) {
                var space = panel.getHoveredSpace(mx, my);
                if (space != null && space.getType() == SidebarType.FAVORITES && !space.search) {
                    int localEdge = clampDisplayEdgeOnPage(panel, space, mx, my);
                    if (localEdge >= 0) {
                        int globalDispEdge = panel.page * space.pageSize + localEdge;
                        EmiFavoriteGroups.moveGroupToDisplayEdge(group, globalDispEdge);
                        EmiScreenManager.repopulatePanels(SidebarType.FAVORITES);
                    }
                }
            }
            return true;
        }

        var hit = findHoveredBracket(panels, mx, my);
        if (hit != null && hit.group() == group) {
            if (EmiInput.isShiftDown()) {
                EmiFavoriteGroups.disbandGroup(group);
            } else {
                EmiFavoriteGroups.toggleCollapsed(group);
            }
            playClickSound();
            EmiScreenManager.repopulatePanels(SidebarType.FAVORITES);
        }
        return true;
    }

    public static void resetDragState() {
        pressedGroup = null;
        draggingGroup = false;
    }

    public static boolean handleStackDropOnFavorites(
            SidebarPanel panel, ScreenSpace space, EmiIngredient draggedStack, int mx, int my) {
        if (space.search) {
            return false;
        }
        boolean leftAlt = isLeftAltDown();
        boolean rightAlt = isRightAltDown();

        if (rightAlt) {
            int localEdge = clampDisplayEdgeOnPage(panel, space, mx, my);
            if (localEdge >= 0) {
                int dispEdge = panel.page * space.pageSize + localEdge;
                EmiFavoriteGroups.removeFromGroupAndMove(draggedStack, dispEdge);
                EmiScreenManager.repopulatePanels(SidebarType.FAVORITES);
            }
            return true;
        }

        var mergeTarget = findMergeTarget(panel, space, draggedStack, mx, my, leftAlt);
        if (mergeTarget != null) {
            if (EmiFavoriteGroups.mergeIntoGroup(mergeTarget.anchor(), draggedStack, mergeTarget.before())) {
                EmiScreenManager.repopulatePanels(SidebarType.FAVORITES);
            }
            return true;
        }

        int localEdge = clampDisplayEdgeOnPage(panel, space, mx, my);
        if (localEdge >= 0) {
            int dispEdge = panel.page * space.pageSize + localEdge;
            EmiFavoriteGroups.reorderAtDisplayEdge(draggedStack, dispEdge);
            EmiScreenManager.repopulatePanels(SidebarType.FAVORITES);
        }
        return true;
    }

    public static boolean mouseScrolled(List<SidebarPanel> panels, double mouseX, double mouseY, int scrollSteps) {
        if (scrollSteps == 0) {
            return false;
        }
        boolean shift = EmiInput.isShiftDown();
        boolean ctrl = EmiInput.isControlDown();
        if (!shift && !ctrl) {
            return false;
        }
        int mx = (int) mouseX;
        int my = (int) mouseY;

        var bracketHit = findHoveredBracket(panels, mx, my);
        if (bracketHit != null) {
            if (EmiFavoriteGroups.adjustGroupAmount(bracketHit.group(), scrollSteps, shift, ctrl)) {
                EmiScreenManager.repopulatePanels(SidebarType.FAVORITES);
            }
            return true;
        }

        for (int i = 0; i < panels.size(); i++) {
            var panel = panels.get(i);
            if (!panel.isVisible()) continue;
            for (var space : panel.getSpaces()) {
                if (space.getType() != SidebarType.FAVORITES || space.pageSize <= 0 || !space.contains(mx, my)) {
                    continue;
                }
                int raw = space.getRawOffsetFromMouse(mx, my);
                if (raw < 0) continue;
                int index = raw + (space == panel.space ? space.pageSize * panel.page : 0);
                var stacks = space.getStacks();
                if (index >= 0 && index < stacks.size() && stacks.get(index) instanceof EmiFavorite fav
                        && !(fav instanceof EmiFavorite.Synthetic)) {
                    if (EmiFavoriteGroups.adjustFavoriteAmount(fav, scrollSteps, shift, ctrl)) {
                        EmiScreenManager.repopulatePanels(SidebarType.FAVORITES);
                    }
                    return true;
                }
            }
        }
        return false;
    }

    public static @Nullable CustomTooltip buildCustomTooltip(List<SidebarPanel> panels, int mouseX, int mouseY) {
        var headerPanel = findHoveredFavoritesHeader(panels, mouseX, mouseY);
        if (headerPanel != null) {
            var list = new ObjectArrayList<ClientTooltipComponent>();
            boolean rtl = headerPanel.space != null && headerPanel.space.rtl;
            if (EmiFavoriteGroups.isCalculateAll()) {
                var plan = EmiFavoriteGroups.allBookmarksPlan();
                CraftingChainTooltipComponent.appendPlanTooltips(
                        list,
                        plan,
                        EmiInput.isShiftDown(),
                        EmiPort.translatable("tooltip.emi.chain.all_title").withStyle(ChatFormatting.GREEN));
                if (EmiConfig.helpLevel.has(HelpLevel.NORMAL)) {
                    list.add(EmiTooltipComponents.of(
                            EmiPort.translatable("tooltip.emi.chain.header_toggle_off").withStyle(ChatFormatting.DARK_GRAY)));
                }
                return new CustomTooltip(list, rtl);
            } else if (EmiConfig.helpLevel.has(HelpLevel.NORMAL) && !EmiFavorites.favorites.isEmpty()) {
                list.add(EmiTooltipComponents.of(
                        EmiPort.translatable("tooltip.emi.chain.header_toggle_on").withStyle(ChatFormatting.GRAY)));
                return new CustomTooltip(list, rtl);
            }
        }

        var bracketHit = findHoveredBracket(panels, mouseX, mouseY);
        if (bracketHit != null) {
            var group = bracketHit.group();
            var list = new ObjectArrayList<ClientTooltipComponent>();
            if (group.isCraftingChain()) {
                CraftingChainTooltipComponent.appendPlanTooltips(
                        list,
                        group.plan(),
                        EmiInput.isShiftDown(),
                        EmiPort.translatable("tooltip.emi.chain.group_title", group.members().size())
                                .withStyle(ChatFormatting.GREEN));
            } else {
                list.add(EmiTooltipComponents.of(
                        EmiPort.translatable("tooltip.emi.group.inactive_title", group.members().size())
                                .withStyle(ChatFormatting.GRAY)));
            }
            appendBracketHelpLines(list, group);
            return new CustomTooltip(list, bracketHit.space().rtl);
        }

        if (EmiInput.isShiftDown()) {
            var hoveredGroupSlot = findHoveredGroupBySlot(panels, mouseX, mouseY);
            if (hoveredGroupSlot != null && hoveredGroupSlot.group().isCraftingChain()) {
                var list = new ObjectArrayList<ClientTooltipComponent>();
                CraftingChainTooltipComponent.appendPlanTooltips(
                        list,
                        hoveredGroupSlot.group().plan(),
                        true,
                        EmiPort.translatable("tooltip.emi.chain.detail_title").withStyle(ChatFormatting.AQUA));
                return new CustomTooltip(list, hoveredGroupSlot.space().rtl);
            }
        }
        return null;
    }

    private static void appendBracketHelpLines(List<ClientTooltipComponent> list, Group group) {
        if (!EmiConfig.helpLevel.has(HelpLevel.NORMAL)) {
            return;
        }
        if (EmiInput.isAltDown()) {
            list.add(EmiTooltipComponents.of(
                    EmiPort.translatable("tooltip.emi.group.help.collapse").withStyle(ChatFormatting.YELLOW)));
            list.add(EmiTooltipComponents.of(
                    EmiPort.translatable("tooltip.emi.group.help.chain").withStyle(ChatFormatting.YELLOW)));
            list.add(EmiTooltipComponents.of(
                    EmiPort.translatable("tooltip.emi.group.help.disband").withStyle(ChatFormatting.YELLOW)));
            list.add(EmiTooltipComponents.of(
                    EmiPort.translatable("tooltip.emi.group.help.join_leave").withStyle(ChatFormatting.YELLOW)));
            list.add(EmiTooltipComponents.of(
                    EmiPort.translatable("tooltip.emi.group.help.scroll").withStyle(ChatFormatting.YELLOW)));
        } else if (!group.isCraftingChain()) {
            list.add(EmiTooltipComponents.of(
                    EmiPort.translatable("tooltip.emi.group.help.quick").withStyle(ChatFormatting.DARK_GRAY)));
        } else {
            list.add(EmiTooltipComponents.of(
                    EmiPort.translatable("tooltip.emi.group.help.hold_alt").withStyle(ChatFormatting.DARK_GRAY)));
        }
    }

    public record CustomTooltip(List<ClientTooltipComponent> components, boolean rtl) {}

    private record GroupHit(SidebarPanel panel, ScreenSpace space, Group group) {}

    private record MergeTarget(EmiFavorite anchor, int localSlot, boolean before) {}

    private static @Nullable MergeTarget findMergeTarget(
            SidebarPanel panel,
            ScreenSpace space,
            EmiIngredient draggedStack,
            int mx,
            int my,
            boolean forceMergeWithLeftAlt) {
        int local = space.getRawOffsetFromMouse(mx, my);
        if (local < 0) return null;
        var disp = EmiFavoriteGroups.displayFavorites();
        int dispIdx = panel.page * space.pageSize + local;
        if (dispIdx < 0 || dispIdx >= disp.size()) return null;

        var anchor = disp.get(dispIdx);
        if (anchor == draggedStack) return null;

        int sx = space.getRawX(local);
        int sy = space.getRawY(local);
        int relX = mx - sx;
        int relY = my - sy;

        var draggedGroup = EmiFavoriteGroups.groupOf(draggedStack);
        var anchorGroup = EmiFavoriteGroups.groupOf(anchor);
        if (draggedGroup != null && draggedGroup == anchorGroup && !forceMergeWithLeftAlt) {
            // 同组内无 Alt 拖动走常规组内重排
            return null;
        }

        boolean inCenter = relX >= 4 && relX < ENTRY_SIZE - 4 && relY >= 3 && relY < ENTRY_SIZE - 3;
        if (!forceMergeWithLeftAlt && !inCenter) {
            return null;
        }
        boolean before = forceMergeWithLeftAlt && relX < ENTRY_SIZE / 2;
        return new MergeTarget(anchor, local, before);
    }

    private static int clampDisplayEdgeOnPage(SidebarPanel panel, ScreenSpace space, int mx, int my) {
        int dispSize = EmiFavoriteGroups.displayFavorites().size();
        int pageOffset = panel.page * space.pageSize;
        int localEdge = space.getClosestEdge(mx, my);
        if (localEdge + pageOffset > dispSize) {
            localEdge = dispSize - pageOffset;
        }
        if (localEdge + pageOffset > space.getStacks().size()) {
            localEdge = space.getStacks().size() - pageOffset;
        }
        return localEdge;
    }

    public static @Nullable SidebarPanel findHoveredFavoritesHeader(List<SidebarPanel> panels, int mx, int my) {
        for (int i = 0; i < panels.size(); i++) {
            var panel = panels.get(i);
            if (!panel.header || !panel.isVisible() || panel.space == null
                    || panel.getType() != SidebarType.FAVORITES) {
                continue;
            }
            int left = panel.space.tx + 34;
            int right = panel.space.tx + panel.space.tw * ENTRY_SIZE - 16;
            int top = panel.space.ty - 18;
            int bottom = panel.space.ty;
            if (right > left && mx >= left && mx < right && my >= top && my < bottom) {
                return panel;
            }
        }
        return null;
    }

    private static @Nullable GroupHit findHoveredBracket(List<SidebarPanel> panels, int mx, int my) {
        var snap = EmiFavoriteGroups.snapshot();
        if (snap.groups.isEmpty()) return null;

        for (int p = 0; p < panels.size(); p++) {
            var panel = panels.get(p);
            if (!panel.isVisible()) continue;
            for (var space : panel.getSpaces()) {
                if (space.getType() != SidebarType.FAVORITES || space.search || space.pageSize <= 0) {
                    continue;
                }
                int startIndex = space == panel.space ? panel.page * space.pageSize : 0;
                int pageEnd = Math.min(startIndex + space.pageSize, snap.displayFavorites.size()) - 1;
                if (pageEnd < startIndex) continue;

                for (int i = 0; i < snap.groups.size(); i++) {
                    var group = snap.groups.get(i);
                    int gFirst = snap.firstDisplayIndexOf(group);
                    int gLast = snap.lastDisplayIndexOf(group);
                    if (gFirst < 0 || gLast < startIndex || gFirst > pageEnd) continue;

                    int firstLocal = Math.max(0, gFirst - startIndex);
                    int lastLocal = Math.min(space.pageSize - 1, gLast - startIndex);
                    if (firstLocal <= lastLocal && isBracketHit(space, firstLocal, lastLocal, mx, my)) {
                        return new GroupHit(panel, space, group);
                    }
                }
            }
        }
        return null;
    }

    private static @Nullable GroupHit findHoveredGroupBySlot(List<SidebarPanel> panels, int mx, int my) {
        var snap = EmiFavoriteGroups.snapshot();
        if (snap.groups.isEmpty()) return null;

        for (int p = 0; p < panels.size(); p++) {
            var panel = panels.get(p);
            if (!panel.isVisible()) continue;
            for (var space : panel.getSpaces()) {
                if (space.getType() != SidebarType.FAVORITES || space.search || space.pageSize <= 0
                        || !space.contains(mx, my)) {
                    continue;
                }
                int raw = space.getRawOffsetFromMouse(mx, my);
                if (raw < 0) continue;
                int dispIdx = raw + (space == panel.space ? panel.page * space.pageSize : 0);
                if (dispIdx >= 0 && dispIdx < snap.displayFavorites.size()) {
                    var g = snap.groupOf(snap.displayFavorites.get(dispIdx));
                    if (g != null) {
                        return new GroupHit(panel, space, g);
                    }
                }
            }
        }
        return null;
    }

    private static boolean isBracketHit(ScreenSpace space, int firstLocal, int lastLocal, int mx, int my) {
        int firstX = space.getRawX(firstLocal);
        int firstY = space.getRawY(firstLocal);
        int lastY = space.getRawY(lastLocal);

        if (firstY == lastY || firstX == space.tx) {
            int hitLeft = Math.max(0, firstX - 3);
            int hitRight = firstX + 5;
            return mx >= hitLeft && mx < hitRight && my >= firstY && my < lastY + ENTRY_SIZE;
        }
        int headLeft = Math.max(0, firstX - 2);
        if (mx >= headLeft && mx < firstX + 5 && my >= firstY && my < firstY + ENTRY_SIZE) {
            return true;
        }
        int wrapLeft = Math.max(0, space.tx - 3);
        return mx >= wrapLeft && mx < space.tx + 5 && my >= firstY + ENTRY_SIZE && my < lastY + ENTRY_SIZE;
    }

    private static boolean isSlotInLocalRange(ScreenSpace space, int firstLocal, int lastLocal, int mx, int my) {
        if (!space.contains(mx, my)) return false;
        int raw = space.getRawOffsetFromMouse(mx, my);
        return raw >= firstLocal && raw <= lastLocal;
    }

    private static boolean isLeftAltDown() {
        long window = Minecraft.getInstance().getWindow().getWindow();
        return InputConstants.isKeyDown(window, GLFW.GLFW_KEY_LEFT_ALT);
    }

    private static boolean isRightAltDown() {
        long window = Minecraft.getInstance().getWindow().getWindow();
        return InputConstants.isKeyDown(window, GLFW.GLFW_KEY_RIGHT_ALT);
    }

    private static void playClickSound() {
        Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0f));
    }
}
