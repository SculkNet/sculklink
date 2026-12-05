package net.sculknet.sculklink.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.PopupScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.sculknet.sculklink.api.JoinAttempt;
import net.sculknet.sculklink.api.HostDiscovery;
import net.sculknet.sculklink.api.HostDiscoveryListener;
import net.sculknet.sculklink.api.SculkLinkApi;
import net.sculknet.sculklink.api.SculkLinkException;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.mojang.FriendModels.ActionResult;
import net.sculknet.sculklink.mojang.FriendModels.FriendData;
import net.sculknet.sculklink.mojang.FriendModels.FriendDto;
import net.sculknet.sculklink.mojang.FriendsApiClient;
import net.sculknet.sculklink.mojang.FriendsManager;
import java.util.List;
import java.util.UUID;
import org.lwjgl.glfw.GLFW;

public final class FriendsScreen extends Screen implements FriendsListPanel.Actions {
    private static final int OVERLAY_WIDTH = 220;
    private static final int BG_BORDER_WIDTH = 8;
    private static final int TAB_BUTTON_WIDTH = 110;
    private static final int TAB_BUTTON_HEIGHT = 20;
    private static final int WINDOW_MARGIN = 8;
    private static final int LIST_CONTENT_WIDTH = OVERLAY_WIDTH - WINDOW_MARGIN * 2;

    private final Screen parent;
    private final Runnable changeListener;
    private final FriendsListPanel listPanel;

    private boolean showRequestsTab;
    private boolean actionInFlight;
    private HostDiscovery hostDiscovery;
    private int presenceRefreshTicks;
    private AddFriendWidget addFriendWidget;
    private Component statusBanner = Component.empty();
    private int statusColor = 0xAAAAAA;

    private int contentLeft;
    private int contentTop;
    private int contentHeight;
    private int bgLeft;
    private int bgTop;
    private int bgWidth;
    private int bgHeight;
    private int tabLeft;
    private int tabTop;

    public static void openOrConfirm(Minecraft mc, Screen parent) {
        if (mc == null) {
            return;
        }
        if (SculkLink.getFriendsManager().needsOptIn()) {
            mc.setScreen(new FriendsListConfirmScreen(parent, () -> mc.setScreen(new FriendsScreen(parent))));
        } else {
            mc.setScreen(new FriendsScreen(parent));
        }
    }

    public FriendsScreen(Screen parent) {
        super(Component.translatable("sculklink.ui.friends.title"));
        this.parent = parent;
        this.listPanel = new FriendsListPanel(this);
        this.changeListener = () -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.screen == this) {
                mc.execute(this::refreshRowButtons);
            }
        };
    }

    @Override
    protected void init() {
        SculkLink.getFriendsManager().addChangeListener(changeListener);
        // Query again once friends and presence are loaded, so no host is missed.
        SculkLink.getFriendsManager().refreshAsync().thenRun(() -> Minecraft.getInstance().execute(() -> {
            if (Minecraft.getInstance().screen == this) {
                openHostDiscovery();
            }
        }));
        openHostDiscovery();

        this.contentLeft = (this.width - OVERLAY_WIDTH) / 2;
        this.contentHeight = Math.max(120, this.height - 80);
        this.contentTop = (this.height - this.contentHeight) / 2;
        this.bgLeft = this.contentLeft - BG_BORDER_WIDTH;
        this.bgTop = this.contentTop - BG_BORDER_WIDTH;
        this.bgWidth = OVERLAY_WIDTH + BG_BORDER_WIDTH * 2;
        this.bgHeight = this.contentHeight + BG_BORDER_WIDTH * 2 + 1;
        this.tabLeft = this.contentLeft;
        this.tabTop = this.contentTop - TAB_BUTTON_HEIGHT - 7;

        if (!showRequestsTab) {
            this.addFriendWidget = new AddFriendWidget(
                this.font,
                this.contentLeft,
                this.contentTop,
                OVERLAY_WIDTH,
                WINDOW_MARGIN,
                this::onAddFriend,
                this::addRenderableWidget
            );
            this.addFriendWidget.updateState(actionInFlight);
        } else {
            this.addFriendWidget = null;
        }

        refreshRowButtons();
    }

    private void openHostDiscovery() {
        if (hostDiscovery != null) {
            hostDiscovery.close();
        }
        FriendsManager friends = SculkLink.getFriendsManager();
        friends.clearSignaledHosting();
        List<UUID> candidates = friends.hostingCandidates();
        if (candidates.size() > SculkLinkApi.MAX_DISCOVERY_PROFILES) {
            candidates = candidates.subList(0, SculkLinkApi.MAX_DISCOVERY_PROFILES);
        }
        hostDiscovery = SculkLinkApi.get().findOnlineHosts(candidates, new HostDiscoveryListener() {
            @Override
            public void hostOnline(UUID profileId) {
                friends.onDiscoveredHost(profileId, true);
            }

            @Override
            public void hostOffline(UUID profileId) {
                friends.onDiscoveredHost(profileId, false);
            }
        });
    }

    private void refreshRowButtons() {
        listPanel.rebuildRowButtons(showRequestsTab, contentLeft, WINDOW_MARGIN, LIST_CONTENT_WIDTH, getListTop(), getListBottom());
        if (addFriendWidget != null) {
            addFriendWidget.updateState(actionInFlight);
        }
    }

    private int getListTop() {
        return showRequestsTab ? contentTop : contentTop + AddFriendWidget.TOTAL_HEIGHT;
    }

    private int getListBottom() {
        return contentTop + contentHeight - (hasFooterStatus() ? 12 : 0);
    }

    private boolean hasFooterStatus() {
        boolean validSession = this.minecraft != null && FriendsApiClient.isValidToken(this.minecraft.getUser().getAccessToken());
        return !validSession || !statusBanner.getString().isEmpty();
    }

    private void onAddFriend() {
        if (addFriendWidget == null || !addFriendWidget.canSubmit() || actionInFlight) {
            return;
        }
        String name = addFriendWidget.getTrimmedInput();
        if (name.isEmpty()) {
            return;
        }
        Component invalidReason = addFriendWidget.validateInput(this.minecraft, name);
        if (invalidReason != null) {
            SculkFriendToast.show(null, name, invalidReason);
            return;
        }
        actionInFlight = true;
        addFriendWidget.updateState(true);
        SculkLink.getFriendsManager().sendFriendRequestAsync(name).thenAccept(result ->
            Minecraft.getInstance().execute(() -> {
                actionInFlight = false;
                switch (result) {
                    case SUCCESS -> {
                        if (addFriendWidget != null) {
                            addFriendWidget.clearInput();
                        }
                        setStatus(Component.empty(), 0xAAAAAA);
                        SculkFriendToast.showRequestSent(name);
                        rebuildWidgets();
                    }
                    case UNKNOWN_PROFILE -> {
                        SculkFriendToast.show(null, name, Component.translatable("sculklink.ui.friends.error.unknown_profile"));
                        if (addFriendWidget != null) addFriendWidget.updateState(false);
                    }
                    case CANNOT_ADD_SELF -> {
                        SculkFriendToast.show(null, name, Component.translatable("sculklink.ui.friends.error.self"));
                        if (addFriendWidget != null) addFriendWidget.updateState(false);
                    }
                    case RATE_LIMITED -> {
                        SculkFriendToast.show(null, name, Component.translatable("sculklink.ui.friends.error.rate_limited"));
                        if (addFriendWidget != null) addFriendWidget.updateState(false);
                    }
                    case UNAUTHORIZED -> {
                        setStatus(Component.translatable("sculklink.ui.friends.offline_account"), 0xFF5555);
                        if (addFriendWidget != null) addFriendWidget.updateState(false);
                    }
                    default -> {
                        SculkFriendToast.show(null, name, Component.translatable("sculklink.ui.friends.error.network"));
                        if (addFriendWidget != null) addFriendWidget.updateState(false);
                    }
                }
            })
        );
    }

    @Override
    public void onConfirmRemoveFriend(FriendDto friend) {
        if (this.minecraft == null) {
            return;
        }
        this.minecraft.setScreen(new PopupScreen.Builder(this, Component.translatable("sculklink.ui.friends.remove_confirm.title"))
            .setMessage(Component.translatable("sculklink.ui.friends.remove_confirm.message"))
            .addButton(Component.translatable("sculklink.ui.friends.remove"), popup -> {
                this.minecraft.setScreen(this);
                removeFriend(friend, true);
            })
            .addButton(CommonComponents.GUI_CANCEL, popup -> this.minecraft.setScreen(this))
            .build());
    }

    @Override
    public void onAcceptRequest(FriendDto friend) {
        if (actionInFlight) {
            return;
        }
        actionInFlight = true;
        listPanel.setButtonsEnabled(false);
        SculkLink.getFriendsManager().acceptFriendRequestAsync(friend.profileId()).thenAccept(result ->
            Minecraft.getInstance().execute(() -> {
                actionInFlight = false;
                if (result == ActionResult.SUCCESS) {
                    setStatus(Component.empty(), 0xAAAAAA);
                    SculkFriendToast.showRequestAccepted(friend.profileId(), friend.name());
                    rebuildWidgets();
                } else {
                    setStatus(Component.translatable("sculklink.ui.friends.error.network"), 0xFF5555);
                    listPanel.setButtonsEnabled(true);
                }
            })
        );
    }

    @Override
    public void onDeclineOrCancelRequest(FriendDto friend) {
        removeFriend(friend, false);
    }

    private void removeFriend(FriendDto friend, boolean showRemovedToast) {
        if (actionInFlight) {
            return;
        }
        actionInFlight = true;
        listPanel.setButtonsEnabled(false);
        SculkLink.getFriendsManager().removeOrDeclineFriendAsync(friend.profileId()).thenAccept(result ->
            Minecraft.getInstance().execute(() -> {
                actionInFlight = false;
                if (result == ActionResult.SUCCESS) {
                    setStatus(Component.empty(), 0xAAAAAA);
                    if (showRemovedToast) {
                        SculkFriendToast.showFriendRemoved(friend.profileId(), friend.name());
                    }
                    rebuildWidgets();
                } else {
                    setStatus(Component.translatable("sculklink.ui.friends.error.network"), 0xFF5555);
                    listPanel.setButtonsEnabled(true);
                }
            })
        );
    }

    @Override
    public void onJoinFriend(FriendDto friend) {
        if (actionInFlight) {
            return;
        }
        actionInFlight = true;
        listPanel.setButtonsEnabled(false);
        setStatus(Component.translatable("sculklink.ui.friends.connecting", friend.name()), 0x55FFFF);
        JoinAttempt attempt = SculkLinkApi.get().prepareJoin(friend.profileId());
        attempt.ready().whenComplete((address, err) -> {
            actionInFlight = false;
            listPanel.setButtonsEnabled(true);
            if (err != null) {
                setStatus(Component.translatable("sculklink.ui.friends.join_failed", describeJoinError(err)), 0xFF5555);
                return;
            }
            if (attempt.state() != JoinAttempt.State.READY) {
                return;
            }
            setStatus(Component.literal("Connected via P2P"), 0x55FF55);
            String host = address.getHostString();
            int port = address.getPort();
            ServerData serverData = new ServerData(friend.name() + "'s World", host + ":" + port, ServerData.Type.OTHER);
            ConnectScreen.startConnecting(this, Minecraft.getInstance(), new ServerAddress(host, port), serverData, false, null);
        });
    }

    private static String describeJoinError(Throwable err) {
        Throwable cause = err instanceof java.util.concurrent.CompletionException && err.getCause() != null ? err.getCause() : err;
        if (cause instanceof SculkLinkException e && e.reason() == SculkLinkException.Reason.TIMEOUT) {
            return "Connection timed out";
        }
        String message = cause.getMessage();
        return message != null && !message.isBlank() ? message : cause.getClass().getSimpleName();
    }

    @Override
    public void playClickSound() {
        if (this.minecraft != null) {
            this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
        }
    }

    private void setStatus(Component message, int color) {
        this.statusBanner = message;
        this.statusColor = color;
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0) {
            if (mouseY >= tabTop && mouseY <= tabTop + TAB_BUTTON_HEIGHT) {
                if (mouseX >= tabLeft && mouseX < tabLeft + TAB_BUTTON_WIDTH) {
                    if (showRequestsTab) {
                        playClickSound();
                        showRequestsTab = false;
                        listPanel.resetScroll();
                        rebuildWidgets();
                    }
                    return true;
                }
                if (mouseX >= tabLeft + TAB_BUTTON_WIDTH && mouseX <= tabLeft + TAB_BUTTON_WIDTH * 2) {
                    if (!showRequestsTab) {
                        playClickSound();
                        showRequestsTab = true;
                        listPanel.resetScroll();
                        rebuildWidgets();
                    }
                    return true;
                }
            }

            if (addFriendWidget != null && addFriendWidget.handleProfileCopyClick(this.minecraft, mouseX, mouseY, this::playClickSound)) {
                return true;
            }

            if (listPanel.mouseClicked(showRequestsTab, mouseX, mouseY, button, contentLeft, WINDOW_MARGIN, LIST_CONTENT_WIDTH, getListTop(), getListBottom())) {
                return true;
            }

            boolean insideModal = mouseX >= bgLeft && mouseX <= bgLeft + bgWidth && mouseY >= bgTop && mouseY <= bgTop + bgHeight;
            boolean insideTabs = mouseX >= tabLeft && mouseX <= tabLeft + TAB_BUTTON_WIDTH * 2 && mouseY >= tabTop && mouseY <= bgTop;
            if (!insideModal && !insideTabs) {
                onClose();
                return true;
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (listPanel.mouseDragged(showRequestsTab, mouseY, button, contentLeft, WINDOW_MARGIN, LIST_CONTENT_WIDTH, getListTop(), getListBottom())) {
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (listPanel.mouseReleased(button)) {
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (listPanel.mouseScrolled(showRequestsTab, scrollY, contentLeft, WINDOW_MARGIN, LIST_CONTENT_WIDTH, getListTop(), getListBottom())) {
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (addFriendWidget != null && addFriendWidget.isFocused()
            && (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER)) {
            if (addFriendWidget.canSubmit()) {
                playClickSound();
                onAddFriend();
            }
            return true;
        }
        if (SculkLink.OPEN_FRIENDS_KEY.matches(keyCode, scanCode) && (addFriendWidget == null || !addFriendWidget.isFocused())) {
            onClose();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void resize(Minecraft minecraft, int width, int height) {
        if (parent != null) {
            parent.resize(minecraft, width, height);
        }
        super.resize(minecraft, width, height);
    }

    @Override
    public void tick() {
        super.tick();
        if (++presenceRefreshTicks >= 100) {
            presenceRefreshTicks = 0;
            SculkLink.getFriendsManager().refreshPresenceAsync();
        }
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        if (parent != null) {
            parent.render(graphics, -1, -1, partialTick);
            graphics.flush();
        }
        this.renderBlurredBackground(partialTick);
        graphics.fill(0, 0, this.width, this.height, 0x22000000);
        drawModalFrame(graphics);
        drawTabs(graphics, mouseX, mouseY);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);

        if (addFriendWidget != null) {
            addFriendWidget.render(graphics, this.minecraft, mouseX, mouseY);
        }

        int centerX = contentLeft + OVERLAY_WIDTH / 2;
        boolean validSession = this.minecraft != null && FriendsApiClient.isValidToken(this.minecraft.getUser().getAccessToken());
        if (!validSession) {
            graphics.drawCenteredString(this.font, Component.translatable("sculklink.ui.friends.offline_account"), centerX, contentTop + contentHeight - 9, 0xFF5555);
        } else if (!statusBanner.getString().isEmpty()) {
            graphics.drawCenteredString(this.font, statusBanner, centerX, contentTop + contentHeight - 9, statusColor);
        }

        listPanel.render(
            graphics,
            this.font,
            this.minecraft,
            showRequestsTab,
            validSession,
            contentLeft,
            OVERLAY_WIDTH,
            WINDOW_MARGIN,
            LIST_CONTENT_WIDTH,
            getListTop(),
            getListBottom(),
            mouseX,
            mouseY,
            partialTick
        );
    }

    private void drawTabs(GuiGraphics graphics, int mouseX, int mouseY) {
        FriendData data = SculkLink.getFriendsManager().getFriendData();
        Component friendsLabel = Component.translatable("sculklink.ui.friends.tab.friends");
        Component requestsLabel = Component.translatable("sculklink.ui.friends.tab.requests.count", data.incomingRequests().size());

        boolean hoverFriends = mouseX >= tabLeft && mouseX < tabLeft + TAB_BUTTON_WIDTH
            && mouseY >= tabTop && mouseY <= tabTop + TAB_BUTTON_HEIGHT;
        boolean hoverRequests = mouseX >= tabLeft + TAB_BUTTON_WIDTH && mouseX <= tabLeft + TAB_BUTTON_WIDTH * 2
            && mouseY >= tabTop && mouseY <= tabTop + TAB_BUTTON_HEIGHT;

        drawSingleTab(graphics, tabLeft, tabTop, TAB_BUTTON_WIDTH, TAB_BUTTON_HEIGHT, friendsLabel, !showRequestsTab, hoverFriends);
        drawSingleTab(graphics, tabLeft + TAB_BUTTON_WIDTH, tabTop, TAB_BUTTON_WIDTH, TAB_BUTTON_HEIGHT, requestsLabel, showRequestsTab, hoverRequests);
    }

    private void drawSingleTab(GuiGraphics graphics, int x, int y, int w, int h, Component label, boolean selected, boolean hovered) {
        if (FriendsSprites.hasSprite(FriendsSprites.BUTTON)) {
            ResourceLocation sprite = selected
                ? (hovered && FriendsSprites.hasSprite(FriendsSprites.BUTTON_HL) ? FriendsSprites.BUTTON_HL : FriendsSprites.BUTTON)
                : (hovered && FriendsSprites.hasSprite(FriendsSprites.BUTTON_HL) ? FriendsSprites.BUTTON_HL : FriendsSprites.BUTTON_DISABLED);
            graphics.blitSprite(sprite, x, y, w, h);
        } else {
            int bg = selected ? 0xFF6B6B6B : 0xFF2B2B2B;
            graphics.fill(x, y, x + w, y + h, 0xFF000000);
            graphics.fill(x + 1, y + 1, x + w - 1, y + h, bg);
        }
        int textY = y + (h - 8) / 2 + (selected ? 0 : 1);
        graphics.drawCenteredString(this.font, label, x + w / 2, textY, selected ? 0xFFFFFF : 0xCCCCCC);
        if (selected) {
            int underlineW = Math.min(this.font.width(label), w - 4);
            int ux = x + (w - underlineW) / 2;
            graphics.fill(ux, y + h - 2, ux + underlineW, y + h - 1, 0xFFFFFFFF);
        }
    }

    private void drawModalFrame(GuiGraphics graphics) {
        if (FriendsSprites.hasSprite(FriendsSprites.BACKGROUND)) {
            graphics.blitSprite(FriendsSprites.BACKGROUND, bgLeft, bgTop, bgWidth, bgHeight);
            return;
        }
        int x = bgLeft;
        int y = bgTop;
        int w = bgWidth;
        int h = bgHeight;
        graphics.fill(x - 1, y - 1, x + w + 1, y + h + 1, 0xFF000000);
        graphics.fill(x, y, x + w, y + h, 0xFFC6C6C6);
        graphics.fill(x, y, x + w, y + 2, 0xFFFFFFFF);
        graphics.fill(x, y, x + 2, y + h, 0xFFFFFFFF);
        graphics.fill(x, y + h - 2, x + w, y + h, 0xFF555555);
        graphics.fill(x + w - 2, y, x + w, y + h, 0xFF555555);
        graphics.fill(x + 3, y + 3, x + w - 3, y + h - 3, 0xFF141414);
        graphics.fill(x + 4, y + 4, x + w - 4, y + h - 4, 0xFF313131);
    }

    @Override
    public void removed() {
        SculkLink.getFriendsManager().removeChangeListener(changeListener);
        if (hostDiscovery != null) {
            hostDiscovery.close();
            hostDiscovery = null;
        }
        super.removed();
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) {
            this.minecraft.setScreen(parent);
        }
    }
}
