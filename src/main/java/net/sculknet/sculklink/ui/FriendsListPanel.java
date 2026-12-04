package net.sculknet.sculklink.ui;

import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.client.resources.PlayerSkin;
import net.minecraft.network.chat.Component;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.mojang.FriendModels.FriendData;
import net.sculknet.sculklink.mojang.FriendModels.FriendDto;
import net.sculknet.sculklink.mojang.FriendModels.PresenceStatus;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

final class FriendsListPanel {
    private static final int FACE_SIZE = 24;
    private static final int ENTRY_PADDING = 4;
    private static final int ROW_HEIGHT = FACE_SIZE + ENTRY_PADDING;
    private static final int SECTION_HEADER_HEIGHT = 14;
    private static final int FOOTER_HEIGHT = 24;
    private static final int SCROLL_STEP_PX = 14;
    private static final int COLOR_GRAY = 0xFFA0A0A0;
    private static final int COLOR_ONLINE = 0xFF00FF00;
    private static final String SAFETY_URL = "https://aka.ms/MCMultiplayerHelp";

    interface Actions {
        void onJoinFriend(FriendDto friend);
        void onConfirmRemoveFriend(FriendDto friend);
        void onAcceptRequest(FriendDto friend);
        void onDeclineOrCancelRequest(FriendDto friend);
        void playClickSound();
    }

    private final List<Button> rowButtons = new ArrayList<>();
    private final Actions actions;

    private int scrollPx;
    private boolean draggingScrollbar;
    private int safetyLinkLeft = -1;
    private int safetyLinkTop = -1;
    private int safetyLinkRight = -1;
    private int safetyLinkBottom = -1;

    FriendsListPanel(Actions actions) {
        this.actions = actions;
    }

    void resetScroll() {
        this.scrollPx = 0;
    }

    void setButtonsEnabled(boolean enabled) {
        for (Button button : rowButtons) {
            button.active = enabled;
        }
    }

    void rebuildRowButtons(boolean showRequestsTab, int contentLeft, int windowMargin, int listContentWidth, int listTop, int listBottom) {
        rowButtons.clear();
        clampScroll(showRequestsTab, listTop, listBottom);

        int entryRight = contentLeft + windowMargin + listContentWidth;
        FriendData data = SculkLink.getFriendsManager().getFriendData();
        if (!showRequestsTab) {
            List<FriendDto> friends = sortedFriends(data);
            for (int i = 0; i < friends.size(); i++) {
                int y = listTop + i * ROW_HEIGHT - scrollPx;
                if (y + ROW_HEIGHT <= listTop || y >= listBottom) {
                    continue;
                }
                FriendDto friend = friends.get(i);
                PresenceStatus status = SculkLink.getFriendsManager().getPresence(friend.profileId());
                int btnY = y + (ROW_HEIGHT - 20) / 2;

                if (status.isJoinable()) {
                    rowButtons.add(Button.builder(Component.translatable("sculklink.ui.friends.join"), b -> actions.onJoinFriend(friend))
                        .bounds(entryRight - 20 - 4 - 36, btnY, 36, 20)
                        .build());
                }

                rowButtons.add(new FriendsSprites.SpriteButton(
                    entryRight - 20, btnY, 20, 20,
                    FriendsSprites.REMOVE, null, 13, 11,
                    Component.literal("-").withStyle(ChatFormatting.WHITE),
                    Component.translatable("sculklink.ui.friends.remove_friend"),
                    b -> actions.onConfirmRemoveFriend(friend)
                ));
            }
        } else {
            List<RequestRow> rows = buildRequestRows(data);
            int curY = listTop - scrollPx;
            for (RequestRow row : rows) {
                int rowH = row.header() != null ? SECTION_HEADER_HEIGHT : ROW_HEIGHT;
                if (row.header() == null && curY + rowH > listTop && curY < listBottom) {
                    int btnY = curY + (ROW_HEIGHT - 20) / 2;
                    if (row.incoming()) {
                        rowButtons.add(new FriendsSprites.SpriteButton(
                            entryRight - 44, btnY, 20, 20,
                            FriendsSprites.ACCEPT, FriendsSprites.ACCEPT_HL, 18, 18,
                            Component.literal("✓").withStyle(ChatFormatting.GREEN),
                            Component.translatable("sculklink.ui.friends.accept"),
                            b -> actions.onAcceptRequest(row.dto())
                        ));
                        rowButtons.add(new FriendsSprites.SpriteButton(
                            entryRight - 20, btnY, 20, 20,
                            FriendsSprites.REJECT, FriendsSprites.REJECT_HL, 18, 18,
                            Component.literal("x").withStyle(ChatFormatting.RED),
                            Component.translatable("sculklink.ui.friends.decline"),
                            b -> actions.onDeclineOrCancelRequest(row.dto())
                        ));
                    } else {
                        rowButtons.add(new FriendsSprites.SpriteButton(
                            entryRight - 20, btnY, 20, 20,
                            FriendsSprites.CANCEL, null, 12, 12,
                            Component.literal("x").withStyle(ChatFormatting.RED),
                            Component.translatable("sculklink.ui.friends.cancel_request"),
                            b -> actions.onDeclineOrCancelRequest(row.dto())
                        ));
                    }
                }
                curY += rowH;
            }
        }
    }

    boolean mouseClicked(
        boolean showRequestsTab,
        double mouseX,
        double mouseY,
        int button,
        int contentLeft,
        int windowMargin,
        int listContentWidth,
        int listTop,
        int listBottom
    ) {
        if (button != 0) {
            return false;
        }
        if (!showRequestsTab && mouseX >= safetyLinkLeft && mouseX <= safetyLinkRight
            && mouseY >= safetyLinkTop && mouseY <= safetyLinkBottom) {
            actions.playClickSound();
            Util.getPlatform().openUri(SAFETY_URL);
            return true;
        }

        int barX = contentLeft + windowMargin + listContentWidth + 2;
        if (getMaxScrollPx(showRequestsTab, listTop, listBottom) > 0
            && mouseX >= barX - 1 && mouseX <= barX + 7
            && mouseY >= listTop && mouseY <= listBottom) {
            draggingScrollbar = true;
            updateScrollFromMouseY(showRequestsTab, mouseY, contentLeft, windowMargin, listContentWidth, listTop, listBottom);
            return true;
        }

        if (mouseY >= listTop && mouseY <= listBottom) {
            for (Button rowBtn : rowButtons) {
                if (rowBtn.mouseClicked(mouseX, mouseY, button)) {
                    return true;
                }
            }
        }
        return false;
    }

    boolean mouseDragged(
        boolean showRequestsTab,
        double mouseY,
        int button,
        int contentLeft,
        int windowMargin,
        int listContentWidth,
        int listTop,
        int listBottom
    ) {
        if (draggingScrollbar && button == 0) {
            updateScrollFromMouseY(showRequestsTab, mouseY, contentLeft, windowMargin, listContentWidth, listTop, listBottom);
            return true;
        }
        return false;
    }

    boolean mouseReleased(int button) {
        if (button == 0 && draggingScrollbar) {
            draggingScrollbar = false;
            return true;
        }
        return false;
    }

    boolean mouseScrolled(
        boolean showRequestsTab,
        double scrollY,
        int contentLeft,
        int windowMargin,
        int listContentWidth,
        int listTop,
        int listBottom
    ) {
        if (scrollY != 0 && getMaxScrollPx(showRequestsTab, listTop, listBottom) > 0) {
            scrollPx -= (int) Math.round(scrollY * SCROLL_STEP_PX);
            rebuildRowButtons(showRequestsTab, contentLeft, windowMargin, listContentWidth, listTop, listBottom);
            return true;
        }
        return false;
    }

    void render(
        GuiGraphics graphics,
        Font font,
        Minecraft mc,
        boolean showRequestsTab,
        boolean validSession,
        int contentLeft,
        int overlayWidth,
        int windowMargin,
        int listContentWidth,
        int listTop,
        int listBottom,
        int mouseX,
        int mouseY,
        float partialTick
    ) {
        int centerX = contentLeft + overlayWidth / 2;
        int entryLeft = contentLeft + windowMargin;
        boolean highContrast = mc != null && mc.options.highContrast().get();
        FriendData data = SculkLink.getFriendsManager().getFriendData();
        safetyLinkLeft = safetyLinkRight = safetyLinkTop = safetyLinkBottom = -1;

        graphics.enableScissor(contentLeft, listTop, contentLeft + overlayWidth, listBottom);
        if (validSession && SculkLink.getFriendsManager().isInitialLoading()) {
            int midY = listTop + (listBottom - listTop) / 2 - 10;
            Component loadingText = Component.translatable(
                showRequestsTab ? "sculklink.ui.friends.loading_requests" : "sculklink.ui.friends.loading"
            );
            String[] dotFrames = {"O o o", "o O o", "o o O", "o O o"};
            String dots = dotFrames[(int) ((Util.getMillis() / 300L) % dotFrames.length)];
            graphics.drawCenteredString(font, loadingText, centerX, midY, COLOR_GRAY);
            graphics.drawCenteredString(font, Component.literal(dots), centerX, midY + 12, COLOR_GRAY);
        } else if (!showRequestsTab) {
            List<FriendDto> friends = sortedFriends(data);
            if (friends.isEmpty()) {
                int viewportH = listBottom - listTop;
                boolean hasIllus = FriendsSprites.hasSprite(FriendsSprites.ILLUSTRATION);
                int blockH = (hasIllus ? 48 + 8 : 0) + 46;
                int curY = listTop + Math.max(8, (viewportH - blockH) / 2);
                if (hasIllus) {
                    graphics.blitSprite(FriendsSprites.ILLUSTRATION, centerX - 64, curY, 128, 48);
                    curY += 56;
                }
                graphics.drawCenteredString(font, Component.translatable("sculklink.ui.friends.empty"), centerX, curY, COLOR_GRAY);
                drawSafetyLink(graphics, font, centerX, curY + 22, mouseX, mouseY);
            } else {
                for (int i = 0; i < friends.size(); i++) {
                    int y = listTop + i * ROW_HEIGHT - scrollPx;
                    if (y + ROW_HEIGHT <= listTop || y >= listBottom) {
                        continue;
                    }
                    if (highContrast) {
                        graphics.fill(entryLeft - 4, y, entryLeft + listContentWidth + 4, y + ROW_HEIGHT, 0xFF000000);
                    }
                    FriendDto friend = friends.get(i);
                    PresenceStatus status = SculkLink.getFriendsManager().getPresence(friend.profileId());
                    int statusTextColor = status == PresenceStatus.OFFLINE ? COLOR_GRAY : COLOR_ONLINE;

                    PlayerSkin skin = FriendSkinCache.resolve(friend.profileId(), friend.name());
                    PlayerFaceRenderer.draw(graphics, skin, entryLeft, y + (ROW_HEIGHT - FACE_SIZE) / 2, FACE_SIZE);

                    int textX = entryLeft + FACE_SIZE + ENTRY_PADDING;
                    int nameY = y + ROW_HEIGHT / 3 - 9 / 2;
                    graphics.drawString(font, friend.name(), textX, nameY, 0xFFFFFF);
                    graphics.drawString(font, Component.translatable(status.translationKey()), textX, nameY + 11, statusTextColor);
                }
                int footerY = listTop + friends.size() * ROW_HEIGHT - scrollPx + 4;
                if (footerY < listBottom && footerY + FOOTER_HEIGHT > listTop) {
                    drawSafetyLink(graphics, font, centerX, footerY, mouseX, mouseY);
                }
            }
        } else {
            List<RequestRow> rows = buildRequestRows(data);
            if (rows.isEmpty()) {
                int midY = listTop + (listBottom - listTop) / 2 - 4;
                graphics.drawCenteredString(font, Component.translatable("sculklink.ui.friends.requests_empty"), centerX, midY, COLOR_GRAY);
            } else {
                int curY = listTop - scrollPx;
                for (RequestRow row : rows) {
                    int rowH = row.header() != null ? SECTION_HEADER_HEIGHT : ROW_HEIGHT;
                    if (curY + rowH > listTop && curY < listBottom) {
                        if (row.header() != null) {
                            Component header = row.header().copy().withStyle(ChatFormatting.BOLD, ChatFormatting.UNDERLINE);
                            graphics.drawCenteredString(font, header, centerX, curY + 2, 0xFFFFFF);
                        } else {
                            if (highContrast) {
                                graphics.fill(entryLeft - 4, curY, entryLeft + listContentWidth + 4, curY + ROW_HEIGHT, 0xFF000000);
                            }
                            PlayerSkin skin = FriendSkinCache.resolve(row.dto().profileId(), row.dto().name());
                            PlayerFaceRenderer.draw(graphics, skin, entryLeft, curY + (ROW_HEIGHT - FACE_SIZE) / 2, FACE_SIZE);
                            int nameY = curY + ROW_HEIGHT / 2 - 9 / 2;
                            graphics.drawString(font, row.dto().name(), entryLeft + FACE_SIZE + ENTRY_PADDING, nameY, 0xFFFFFF);
                        }
                    }
                    curY += rowH;
                }
            }
        }

        int clippedMouseX = (mouseY >= listTop && mouseY <= listBottom) ? mouseX : -1;
        int clippedMouseY = (mouseY >= listTop && mouseY <= listBottom) ? mouseY : -1;
        for (Button rowBtn : rowButtons) {
            rowBtn.render(graphics, clippedMouseX, clippedMouseY, partialTick);
        }
        graphics.disableScissor();

        drawScrollbar(graphics, showRequestsTab, contentLeft, windowMargin, listContentWidth, listTop, listBottom);
    }

    private void drawSafetyLink(GuiGraphics graphics, Font font, int centerX, int startY, int mouseX, int mouseY) {
        Component safetyPrefix = Component.translatable("sculklink.ui.friends.safety_prefix");
        Component safetyLink = Component.translatable("sculklink.ui.friends.safety_link").withStyle(ChatFormatting.UNDERLINE);
        graphics.drawCenteredString(font, safetyPrefix, centerX, startY, COLOR_GRAY);
        int line2Y = startY + 11;
        int linkW = font.width(safetyLink);
        safetyLinkLeft = centerX - linkW / 2;
        safetyLinkRight = centerX + linkW / 2;
        safetyLinkTop = line2Y;
        safetyLinkBottom = line2Y + 10;
        boolean hovered = mouseX >= safetyLinkLeft && mouseX <= safetyLinkRight && mouseY >= safetyLinkTop && mouseY <= safetyLinkBottom;
        graphics.drawCenteredString(font, safetyLink, centerX, line2Y, hovered ? 0xFFFFFF : COLOR_GRAY);
    }

    private void drawScrollbar(
        GuiGraphics graphics,
        boolean showRequestsTab,
        int contentLeft,
        int windowMargin,
        int listContentWidth,
        int listTop,
        int listBottom
    ) {
        int maxScroll = getMaxScrollPx(showRequestsTab, listTop, listBottom);
        if (maxScroll <= 0) {
            return;
        }
        int barX = contentLeft + windowMargin + listContentWidth + 2;
        int barW = 6;
        int trackH = Math.max(10, listBottom - listTop);
        int totalH = getTotalContentHeight(showRequestsTab);
        int thumbH = Math.max(16, (int) ((double) trackH / totalH * trackH));
        int thumbY = listTop + (int) ((double) scrollPx / maxScroll * (trackH - thumbH));

        if (FriendsSprites.hasSprite(FriendsSprites.SCROLLER_BG)) {
            graphics.blitSprite(FriendsSprites.SCROLLER_BG, barX, listTop, barW, trackH);
        } else {
            graphics.fill(barX, listTop, barX + barW, listBottom, 0xFF000000);
        }
        if (FriendsSprites.hasSprite(FriendsSprites.SCROLLER)) {
            graphics.blitSprite(FriendsSprites.SCROLLER, barX, thumbY, barW, thumbH);
        } else {
            graphics.fill(barX, thumbY, barX + barW, thumbY + thumbH, 0xFF808080);
            graphics.fill(barX + 1, thumbY, barX + barW - 1, thumbY + thumbH, 0xFFC0C0C0);
        }
    }

    private void updateScrollFromMouseY(
        boolean showRequestsTab,
        double mouseY,
        int contentLeft,
        int windowMargin,
        int listContentWidth,
        int listTop,
        int listBottom
    ) {
        int trackH = Math.max(1, listBottom - listTop);
        double fraction = Math.max(0.0, Math.min(1.0, (mouseY - listTop) / trackH));
        scrollPx = (int) Math.round(fraction * getMaxScrollPx(showRequestsTab, listTop, listBottom));
        rebuildRowButtons(showRequestsTab, contentLeft, windowMargin, listContentWidth, listTop, listBottom);
    }

    private int getTotalContentHeight(boolean showRequestsTab) {
        FriendData data = SculkLink.getFriendsManager().getFriendData();
        if (!showRequestsTab) {
            return data.friends().isEmpty() ? 0 : data.friends().size() * ROW_HEIGHT + FOOTER_HEIGHT;
        }
        int total = 0;
        for (RequestRow row : buildRequestRows(data)) {
            total += row.header() != null ? SECTION_HEADER_HEIGHT : ROW_HEIGHT;
        }
        return total;
    }

    private int getMaxScrollPx(boolean showRequestsTab, int listTop, int listBottom) {
        int viewport = Math.max(1, listBottom - listTop);
        return Math.max(0, getTotalContentHeight(showRequestsTab) - viewport);
    }

    private void clampScroll(boolean showRequestsTab, int listTop, int listBottom) {
        scrollPx = Math.max(0, Math.min(scrollPx, getMaxScrollPx(showRequestsTab, listTop, listBottom)));
    }

    private static List<FriendDto> sortedFriends(FriendData data) {
        List<FriendDto> list = new ArrayList<>(data.friends());
        list.sort(Comparator
            .comparingInt((FriendDto f) -> presenceSortOrder(SculkLink.getFriendsManager().getPresence(f.profileId())))
            .thenComparing(f -> f.name().toLowerCase()));
        return list;
    }

    private static int presenceSortOrder(PresenceStatus status) {
        return switch (status) {
            case PLAYING_HOSTED_SERVER -> 0;
            case PLAYING_SERVER -> 1;
            case PLAYING_REALMS -> 2;
            case PLAYING_OFFLINE -> 3;
            case ONLINE -> 4;
            case OFFLINE -> 5;
        };
    }

    private static List<RequestRow> buildRequestRows(FriendData data) {
        List<RequestRow> rows = new ArrayList<>();
        if (!data.incomingRequests().isEmpty()) {
            rows.add(RequestRow.sectionHeader(Component.translatable("sculklink.ui.friends.incoming")));
            for (FriendDto incoming : data.incomingRequests()) {
                rows.add(new RequestRow(null, incoming, true));
            }
        }
        if (!data.outgoingRequests().isEmpty()) {
            rows.add(RequestRow.sectionHeader(Component.translatable("sculklink.ui.friends.outgoing")));
            for (FriendDto outgoing : data.outgoingRequests()) {
                rows.add(new RequestRow(null, outgoing, false));
            }
        }
        return rows;
    }

    private record RequestRow(Component header, FriendDto dto, boolean incoming) {
        static RequestRow sectionHeader(Component title) {
            return new RequestRow(title, null, false);
        }
    }
}
